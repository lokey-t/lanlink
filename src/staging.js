import {randomUUID,createHash} from 'node:crypto';
import {rmdir,mkdir,readFile,writeFile,rename,rm,lstat,readdir,realpath,open,copyFile} from 'node:fs/promises';
import path from 'node:path';
import {constants} from 'node:fs';
import {receiveBulk,receiveQuicFile} from './bulk.js';
import {withAbort} from './abort.js';
import {safeName} from './service.js';
import {previewOrder,validPreview} from './stage-preview.js';
const COUNT=1000,UUID=/^[a-f0-9-]{36}$/i;
export function stagePath(value){
  if(typeof value!=='string'||value.length>1024||value.split('/').length>32)throw Error('文件路径无效');
  return value.split('/').map(safeName).join('/');
}
export function validateStage(o){
  if(!o||!UUID.test(o.id)||!['file','folder'].includes(o.type)||!Array.isArray(o.files)||!Array.isArray(o.directories)||o.files.length+o.directories.length>COUNT)throw Error('暂存文件信息无效');
  const name=safeName(o.name),seen=new Set(),ids=new Set();let size=0;
  const claim=p=>{p=stagePath(p);if(p!==name&&!p.startsWith(name+'/'))throw Error('文件超出分享目录');const k=p.toLowerCase();if(seen.has(k))throw Error('文件名称重复');seen.add(k);return p;};
  const directories=o.directories.map(claim),files=o.files.map(f=>{if(!UUID.test(f.id)||ids.has(f.id)||!Number.isSafeInteger(f.size)||f.size<0)throw Error('文件信息无效');ids.add(f.id);size+=f.size;return {id:f.id,name:safeName(f.name),relative:claim(f.relative),size:f.size};});
  if(!Number.isSafeInteger(size)||o.type==='file'&&(directories.length||files.length!==1||files[0].relative!==name)||o.type==='folder'&&!directories.includes(name))throw Error('文件分享范围无效');
  for(const f of files){if(path.posix.basename(f.relative)!==f.name)throw Error('文件名称不一致');}
  for(const p of [...directories,...files.map(f=>f.relative)]){const parent=path.posix.dirname(p);if(parent!=='.'&&!directories.includes(parent))throw Error('文件父目录无效');}
  return {id:o.id,name,type:o.type,size,files,directories};
}
// Monotonic, per-attempt timing stays out of persisted transfer records.
const receiveStarts = new WeakMap();
function receiveRate(row) {
  if (row.state !== 'receiving' || !row.received) return 0;
  const elapsed = performance.now() - receiveStarts.get(row);
  return elapsed >= 300 ? Math.round(row.received * 1000 / elapsed) : 0;
}

export class Staging {
  constructor(service){this.service=service;this.rows=new Map();this.exports=new Map();this.sent=new Map();this.tasks=new Map();this.controllers=new Map();this.sharing=new Map();this.saving=new Set();this.ended=new Set();this.tail=Promise.resolve();this.write=Promise.resolve();}
  // Keep only unacknowledged completions, independently of saved or removed files.
  receipts = new Map();
  receiptChecks = new WeakMap();
  get root(){return path.join(this.service.dir,'staging');}
  nextPreview(session){this.previewClock=Math.max(Date.now(),(this.previewClock||0)+1,(this.preview?.revision||0)+1);return {group:this.service.group.data.id,origin:this.service.config.id,id:randomUUID(),revision:this.previewClock};}
  async applyPreview(peer,value){
    const s=this.service;
    if(!validPreview(value,s.group.data.id)||value.origin!==(peer?.remote.id||s.config.id)||s.group.excluded(value.origin))throw Error('预传输信息无效');
    if(this.preview?.group!==value.group)this.preview=null;
    if(this.preview&&previewOrder(value,this.preview)<0)return {current:false};
    if(this.preview&&previewOrder(value,this.preview)===0)return {current:true};
    this.preview={...value};
    for(const [id,r]of this.rows)if(r.state==='pending'&&!this.tasks.has(id)&&r.preview?.id!==value.id)this.rows.delete(id);
    for(const [id,o]of this.exports)if(o.ephemeral&&!o.started&&o.state==='pending'&&o.preview?.id!==value.id){this.exports.delete(id);this.sent.delete(id);s.offers.delete(id);}
    await this.save();s.emit('change');return {current:true};
  }
  announcePreview(){if(this.preview?.origin!==this.service.config.id)return;for(const p of this.service.peers.values())if(!p.closed)p.request('stage-preview',{preview:this.preview},3000).catch(()=>{});}
  incoming(){return this.list().filter(r=>r.state==='pending').map(({files,...r})=>({...r,token:this.rows.get(r.id)?.preview?.id||r.id}));}
  async decide(token,accepted){const pending=[...this.rows.values()].filter(r=>r.state==='pending'&&!this.tasks.has(r.id)&&(r.preview?.id||r.id)===token);for(const r of pending){if(accepted)this.start(r.id).catch(e=>this.service.log(e.message));else{await this.cancel(r.id);await this.remove(r.id);}}return {};}
  async transferSlot(signal){while((this.activeTransfers||0)>=4){await withAbort(new Promise(resolve=>{(this.transferWaiters||=[]).push(resolve);}),signal);signal.throwIfAborted();}signal.throwIfAborted();this.activeTransfers=(this.activeTransfers||0)+1;return ()=>{this.activeTransfers--;const waiting=this.transferWaiters||[];this.transferWaiters=[];for(const resolve of waiting)resolve();};}
  location(row){return path.join(this.root,row.id,row.offer.name);}
  async load(){
    await mkdir(this.root,{recursive:true});
    let snapshot;try{snapshot=JSON.parse(await readFile(path.join(this.root,'state.json'),'utf8'));if(snapshot.version!==1||!['rows','exports','sent'].every(key=>Array.isArray(snapshot[key])))throw Error('记录格式无效');}catch(error){if(error.code!=='ENOENT')throw Error('无法读取暂存记录：'+error.message);}
    if(Array.isArray(snapshot?.receipts))for(const item of snapshot.receipts.slice(-200)){
      if(UUID.test(item?.id)&&typeof item.source==='string'&&item.until>Date.now())
        this.receipts.set(item.source+':'+item.id,item);
    }
    try{const disk=snapshot?snapshot.rows:JSON.parse(await readFile(path.join(this.root,'index.json'),'utf8'));for(const r of disk.slice(0,200)){try{if(!UUID.test(r.id)||typeof r.source!=='string'||r.ephemeral&&r.state==='pending')continue;r.offer=validateStage(r.offer);if(r.state==='receiving')r.state='failed';if(r.state==='ready'&&!(await lstat(this.location(r))).isSymbolicLink()){this.rows.set(r.id,r);}else if(r.state!=='ready')this.rows.set(r.id,r);}catch{}}}catch{}
    try{const disk=snapshot?snapshot.exports:JSON.parse(await readFile(path.join(this.root,'outgoing.json'),'utf8'));for(const o of disk.slice(0,200)){try{const offer=validateStage(o.offer);if(o.group!==this.service.group.data.id||o.until<Date.now()||o.ephemeral&&!o.started||typeof o.target!=='string')continue;const entries=new Map(o.entries);if([...entries.values()].some(e=>typeof e.location!=='string'||!path.isAbsolute(e.location)))continue;if(o.state==='sending'||o.state==='queued'){o.state='failed';o.error='上次发送已中断，请重试';}this.exports.set(offer.id,o);this.service.offers.set(offer.id,{entries,until:o.until,target:o.target,cancelled:o.state==='cancelled'});this.sent.set(offer.id,this.summary(o));}catch{}}}catch{}
    try{const disk=snapshot?snapshot.sent:JSON.parse(await readFile(path.join(this.root,'sent.json'),'utf8'));for(const r of disk.slice(0,200))if(UUID.test(r.id)&&typeof r.target==='string'&&!this.sent.has(r.id))this.sent.set(r.id,r);}catch{}
  }
  save(change={}){
    if(this.closed)return this.write;
    this.write=this.write.catch(()=>{}).then(async()=>{
      this.trimHistory();
      const snapshot={version:1,receipts:[...this.receipts.values()].map(({source,id,until})=>({source,id,until})),rows:[...this.rows.values()].filter(r=>r.id!==change.removeRow).map(r=>r.id===change.hideRow?{...r,hidden:true}:r),exports:[...this.exports.values()].filter(o=>o.offer.id!==change.removeOutgoing),sent:[...this.sent.values()].filter(r=>r.id!==change.removeOutgoing)};
      await mkdir(this.root,{recursive:true});const dest=path.join(this.root,'state.json');await writeFile(dest+'.tmp',JSON.stringify(snapshot));await rename(dest+'.tmp',dest);
      // Candidate removals become visible only after the atomic manifest commit.
      if(change.hideRow)this.rows.get(change.hideRow).hidden=true;
      if(change.removeRow)this.rows.delete(change.removeRow);
      if(change.removeOutgoing){this.exports.delete(change.removeOutgoing);this.service.offers.delete(change.removeOutgoing);this.sent.delete(change.removeOutgoing);}
    });return this.write;
  }
  summary(o){return {id:o.offer.id,name:o.offer.name,type:o.offer.type,size:o.offer.size,count:o.offer.files.length,received:o.state==='completed'?o.offer.size:0,target:o.target,targetName:o.targetName||this.service.peers.get(o.target)?.info?.name||this.service.config.knownDevices?.[o.target]?.name||'设备',state:o.state||'pending',error:o.error||'',created:o.created||Date.now(),rootLocation:o.rootLocation};}
  remember(o,state,error=''){o.state=state;o.error=error;this.sent.set(o.offer.id,this.summary(o));this.service.emit('change');}
  trimHistory(){const finished=[...this.sent.values()].filter(r=>!this.exports.has(r.id)).sort((a,b)=>b.created-a.created);for(const r of finished.slice(100))this.sent.delete(r.id);}
  outgoingList(){return [...this.sent.values()].sort((a,b)=>b.created-a.created).map(({rootLocation,...r})=>({...r,online:!!this.service.peers.get(r.target)&&!this.service.peers.get(r.target).closed}));}
  async close(){clearTimeout(this.receiptFlush);for(const controller of this.controllers.values())controller.abort();await Promise.allSettled([...this.tasks.values()]);await this.save();this.closed=true;}
  list(){return [...this.rows.values()].sort((a,b)=>b.created-a.created).map(r=>({id:r.id,...(r.hidden?{hidden:true}:{}),name:r.offer.name,type:r.offer.type,size:r.offer.size,count:r.offer.files.length,source:r.source,sourceName:r.sourceName,created:r.created,state:r.state==='pending'&&this.tasks.has(r.id)?'queued':r.state,error:r.error||'',received:r.received||0,bytesPerSecond:receiveRate(r),online:!!this.service.peers.get(r.source)&&!this.service.peers.get(r.source).closed,files:r.offer.files.map(f=>({name:f.name,relative:f.relative,size:f.size}))}));}
  prepare(paths,target){const work=(this.preparing||Promise.resolve()).catch(()=>{}).then(()=>this.prepareBatch(paths,target));this.preparing=work;return work;}
  async prepareBatch(paths,target){
    const s=this.service,p=s.getPeer(target);s.authorizeFeature(p,'fileTransfer');await s.access.requireFeature(target,'fileTransfer');if(p.info?.capabilities?.staging!==1)throw Error('请先更新接收设备以使用暂存文件');
    if(!Array.isArray(paths)||!paths.length||paths.length>100||paths.some(p=>typeof p!=='string'||!path.isAbsolute(p)))throw Error('请选择有效的文件或文件夹');
    const result=[],prepared=[];
    for(const [id,o]of this.exports)if(o.until<Date.now()){this.exports.delete(id);s.offers.delete(id);}
    if(this.exports.size+new Set(paths).size>200)throw Error("发送记录已满，请先移除旧的分享记录或稍后重试");
    for(const location of [...new Set(paths)]){
      const info=await lstat(location);if(info.isSymbolicLink()||!info.isFile()&&!info.isDirectory())throw Error('不支持符号链接或特殊文件');
      const name=safeName(path.basename(location)),id=randomUUID(),files=[],directories=[],entries=new Map();
      const walk=async(local,relative)=>{if(files.length+directories.length>=COUNT)throw Error('单个分享项目最多包含 1000 个文件和目录');const st=await lstat(local);if(st.isSymbolicLink())throw Error('文件夹含符号链接，请移除后再分享');if(st.isDirectory()){directories.push(stagePath(relative));for(const child of await readdir(local))await walk(path.join(local,child),relative+'/'+safeName(child));}else if(st.isFile()){const file={id:randomUUID(),name:safeName(path.basename(local)),relative:stagePath(relative),size:st.size};files.push(file);entries.set(file.id,{location:await realpath(local),size:st.size,mtime:st.mtimeMs});}else throw Error('不支持特殊文件');};
      await walk(location,name);const offer=validateStage({id,name,type:info.isDirectory()?'folder':'file',files,directories});
      const until=Date.now()+7*86400000;prepared.push({offer,entries:[...entries],until,target,group:s.group.data.id,rootLocation:location,created:Date.now(),state:'pending',targetName:p.info?.name});result.push(offer);
    }
    for(const o of prepared){this.exports.set(o.offer.id,o);this.remember(o,'pending');s.offers.set(o.offer.id,{entries:new Map(o.entries),until:o.until,target});}
    try{await this.save();}catch(error){for(const o of prepared){this.exports.delete(o.offer.id);s.offers.delete(o.offer.id);this.sent.delete(o.offer.id);}throw error;}return result;
  }
  share(target,paths,start=true,session=null){const key=JSON.stringify([target,paths,start,session]);if(this.sharing.has(key))return this.sharing.get(key);const work=this.shareBatch(target,paths,start,session);this.sharing.set(key,work);work.finally(()=>this.sharing.delete(key)).catch(()=>{});return work;}
  async shareBatch(target,paths,start=true,session=null){
    if(!start){session ||= this.service.active===target?this.service.activeSession?.edgeSession:null;if(!UUID.test(session||''))throw Error('请在本次拖动或鼠标控制会话中发送待传输文件');if(this.ended.has(session))throw Error('本次鼠标操作已结束');}
    const preview=!start?this.nextPreview(session):null;
    const offers=await this.prepare(paths,target);let attempted=null;const accepted=new Set();
    if(!start){for(const offer of offers){this.exports.get(offer.id).ephemeral=session;this.exports.get(offer.id).preview=preview;this.service.offers.get(offer.id).ephemeral=session;}const applied=await this.applyPreview(null,preview);if(!applied.current){for(const offer of offers){this.exports.delete(offer.id);this.sent.delete(offer.id);this.service.offers.delete(offer.id);}await this.save();throw Error('预传输已被新的文件替换');}this.announcePreview();}
    try{const peer=this.service.getPeer(target);for(const offer of offers){if(!start&&this.ended.has(session))throw Error('本次鼠标操作已结束');const o=this.exports.get(offer.id);if(!o||o.state==='cancelled')continue;attempted=offer.id;this.remember(o,start?'queued':'pending');await peer.request('stage-offer',{offer,start,...(!start?{ephemeral:session,preview}:{})},15000);accepted.add(offer.id);if(!start&&this.ended.has(session))throw Error('本次鼠标操作已结束');}}
    catch(error){for(const offer of offers){const o=this.exports.get(offer.id);if(!o||accepted.has(offer.id))continue;const ambiguous=offer.id===attempted&&(/响应超时|连接已断开|设备未连接|设备不在线/.test(error.message)||o.started);this.remember(o,'failed',ambiguous?'未能确认接收状态，可重试或取消':error.message);if(!ambiguous){this.exports.delete(offer.id);this.service.offers.delete(offer.id);}}if(!start)this.end(session);await this.save();throw error;}
    await this.save();return {message:!accepted.size?'发送已取消':start?'已开始发送，接收完成后会更新状态':'待传输文件已添加到对方暂存区'};
  }
  async accept(peer,args){
    this.service.authorize(peer,'clipboard');const offer=validateStage(args.offer);let row=[...this.rows.values()].find(r=>r.source===peer.remote.id&&r.offer.id===offer.id);
    if(args.preview&&!(await this.applyPreview(peer,args.preview)).current)throw Error('预传输已被新的文件替换');
    if(args.preview&&previewOrder(args.preview,this.preview)!==0)throw Error('预传输已被新的文件替换');
    if(row&&!this.rows.has(row.id))row=null;
    if(args.ephemeral!==undefined&&!UUID.test(args.ephemeral))throw Error('拖动会话无效');
    if(!row&&this.receipt(peer,offer.id).state==='ready'){
      // A retry may race a saved file's delayed completion notification.
      return {received:true,state:'ready'};
    }
    if(!row){if(this.rows.size>=200)throw Error('暂存区已满，请先保存或移除文件');row={id:randomUUID(),offer,source:peer.remote.id,sourceName:peer.info?.name||'设备',created:Date.now(),state:'pending',received:0,...(args.ephemeral?{ephemeral:args.ephemeral}:{}),...(args.preview?{preview:args.preview}:{})};this.rows.set(row.id,row);await this.save();this.service.emit('change');}
    else if(JSON.stringify(row.offer)!==JSON.stringify(offer))throw Error('分享项目已改变');
    if(row.state==='ready')peer.request('stage-complete',{id:offer.id},4000).catch(()=>{});
    if(args.start===true&&row.state!=='ready'&&(row.state!=='cancelled'||args.resume===true))this.start(row.id,args.resume===true).catch(e=>this.service.log(e.message));return {id:row.id};
  }
  start(id,resume=true){
    if(this.saving.has(id))return Promise.reject(Error('文件正在保存或移除，请稍后重试'));
    if(this.tasks.has(id)){if(this.controllers.get(id)?.signal.aborted)return this.tasks.get(id).catch(()=>{}).then(()=>this.start(id,resume));return this.tasks.get(id);}
    const controller=new AbortController();this.controllers.set(id,controller);const r=this.rows.get(id);if(r&&r.state!=='ready'){r.state='pending';r.error='';}const turn=Promise.resolve();const work=this.transferSlot(controller.signal).then(async release=>{try{controller.signal.throwIfAborted();return this.rows.has(id)?await this.download(id,controller.signal,resume):{};}finally{release();}}).catch(async error=>{const r=this.rows.get(id);if(r&&r.state!=='ready'){if(r.ephemeral&&!r.started&&!controller.signal.aborted)this.rows.delete(id);else{r.state=controller.signal.aborted?'cancelled':'failed';r.error=controller.signal.aborted?'已取消，可重新传输':error.message;}await this.save();this.service.emit('change');}throw error;});this.tasks.set(id,work);this.tail=Promise.allSettled([turn,work]);work.finally(()=>{this.tasks.delete(id);this.controllers.delete(id);}).catch(()=>{});return work;
  }
  async download(id,signal,resume){
    if(this.closed||this.service.closing)throw Error('传输已取消');const r=this.rows.get(id);if(!r)throw Error('暂存文件不存在');if(r.state==='ready')return {message:'文件已接收'};
    const s=this.service;
    const folder=path.join(this.root,r.id),partial=folder+'.part';
    let p;
    try{
      p=s.getPeer(r.source);s.authorize(p,'clipboard');r.state='receiving';r.received=0;receiveStarts.set(r,performance.now());r.error='';await withAbort(p.request('stage-begin',{id:r.offer.id,resume},4000),signal);signal?.throwIfAborted();r.started=true;await this.save();s.emit('change');
      await rm(partial,{recursive:true,force:true});await rm(folder,{recursive:true,force:true});await mkdir(partial,{recursive:true});
      for(const dir of r.offer.directories)await mkdir(path.join(partial,...dir.split('/')),{recursive:true});
      let lastProgress=performance.now();
      for(const f of r.offer.files){const dest=path.join(partial,...f.relative.split('/'));await mkdir(path.dirname(dest),{recursive:true});const h=await open(dest,'wx');let base=r.received;
        const check=()=>{if(signal?.aborted||this.rows.get(id)!==r||s.closing)throw Error('传输已取消');s.authorize(s.getPeer(r.source),'clipboard');};
        const write=async b=>{check();await h.writeFile(b);},progress=n=>{
          r.received=base+n;
          const now=performance.now();
          if(now-lastProgress>=100){lastProgress=now;s.emit('change');}
        };
        try{const args={offerId:r.offer.id,fileId:f.id,offset:0};if(p.quicConn&&!p.fastLink)await receiveQuicFile(s,p,args,f.size,write,progress,signal);else if(p.info?.capabilities?.bulk===1)await receiveBulk(s,r.source,args,f.size,write,progress,undefined,signal);else{let offset=0;while(offset<f.size){check();const chunk=await withAbort(s.getPeer(r.source).request('fileChunk',{...args,offset}),signal);const b=Buffer.from(chunk.data,'base64');if(!b.length||b.length>192*1024||offset+b.length>f.size||createHash('sha256').update(b).digest('hex')!==chunk.sha256)throw Error('文件校验失败');await write(b);offset+=b.length;progress(offset);}}check();}finally{await h.close();}
      }
      if(signal?.aborted||this.rows.get(id)!==r)throw Error('传输已取消');await rename(partial,folder);
      r.state='ready';r.received=r.offer.size;r.error='';
      const receipt={source:r.source,id:r.offer.id,until:Date.now()+7*86400000,committing:true};
      const key=r.source+':'+receipt.id;
      if(this.receipts.size>=200)this.receipts.delete(this.receipts.keys().next().value);
      this.receipts.set(key,receipt);
      try{await this.save();receipt.committing=false;}
      catch(error){this.receipts.delete(key);r.state='failed';throw error;}
      s.emit('change');
      await this.sendReceipt(key,receipt,p);
      return {message:'文件已接收到暂存区'};
    }catch(e){
      if(!signal?.aborted&&p)p.request('stage-failed',{id:r.offer.id,error:e.message},3000).catch(()=>{});
      await rm(partial,{recursive:true,force:true});
      throw e; // start() persists the failure, including preflight errors.
    }
  }
  async sendReceipt(key,item,peer){
    item.busy=true;
    try{
      await peer.request('stage-complete',{id:item.id},4000);
      if(this.receipts.get(key)===item){
        this.receipts.delete(key);
        // Coalesce successful acknowledgements from a batch into one manifest write.
        if(!this.receiptFlush)this.receiptFlush=setTimeout(()=>{
          this.receiptFlush=null;
          this.save().catch(error=>this.service.log(error.message));
        },500).unref();
      }
    }catch{
      item.delay=Math.min(60000,(item.delay||500)*2);
      item.next=Date.now()+item.delay;
    }finally{item.busy=false;}
  }
  reconcileTransfers(){
    const now=Date.now();
    let budget=4;
    for(const [key,item] of this.receipts){
      if(item.until<=now){this.receipts.delete(key);continue;}
      const peer=this.service.peers.get(item.source);
      if(item.committing||item.busy||item.next>now||!peer||peer.closed)continue;
      void this.sendReceipt(key,item,peer);
      if(!--budget)break;
    }
    // Query only after the last byte. Never infer successful delivery from byte counts.
    for(const [id,o] of this.exports){
      const record=this.sent.get(id),peer=this.service.peers.get(o.target);
      if(o.state!=='sending'||!record||record.received<o.offer.size||!peer||peer.closed)continue;
      const check=this.receiptChecks.get(record);
      if(!check){this.receiptChecks.set(record,{next:now+1500});continue;}
      if(check.next>now)continue;
      check.next=now+15000;
      peer.request('stage-receipt',{id},3000).then(reply=>{
        if(reply?.state==='ready'&&this.sent.get(id)===record&&o.state==='sending')
          return this.complete(peer,id);
      }).catch(()=>{});
      break;
    }
  }
  async ready(id){const r=this.rows.get(id);if(!r||r.state!=='ready')throw Error('文件尚未传输完成');const location=this.location(r);const resolved=await realpath(location),root=await realpath(this.root);if(!resolved.startsWith(root+path.sep))throw Error('暂存文件路径无效');return {path:location,name:r.offer.name,type:r.offer.type};}
  async hide(id){
    if(this.saving.has(id))throw Error('文件正在使用');
    this.saving.add(id);
    try{
      if(this.rows.get(id)?.state!=='ready')throw Error('文件尚未传输完成');
      await this.save({hideRow:id});
      this.service.emit('change');
      return {};
    }finally{this.saving.delete(id);}
  }
  async finishMove(id){
    const row=this.rows.get(id);
    if(!row||row.state!=='ready'||this.saving.has(id))return {};
    // A cancelled drag or a target that only copied the item leaves the source intact.
    this.saving.add(id);
    try{
      try{await lstat(this.location(row));return {};}
      catch(error){if(error.code!=='ENOENT')throw error;}
      await this.save({removeRow:id});
      // Never recursively remove a directory after a drag. The user may have moved another file into it.
      await rmdir(path.join(this.root,id)).catch(()=>{});
      this.service.emit('change');
      return {};
    }finally{this.saving.delete(id);}
  }
  async remove(id,expected){
    const r=this.rows.get(id);if(!r)return {};if(this.saving.has(id))throw Error('正在保存，请稍后移除');this.saving.add(id);
    try{if(expected&&r.state!==expected)throw Error('文件状态已改变，请刷新后重试');if(r.state==='cancelled'&&this.tasks.has(id))await this.tasks.get(id).catch(()=>{});else if(this.tasks.has(id)&&r.state!=='ready'||r.state==='receiving')throw Error('正在传输，请先取消后移除');await this.save({removeRow:id});await rm(path.join(this.root,r.id),{recursive:true,force:true});this.service.emit('change');return {message:'已移除暂存文件，发送端原文件保留'};}finally{this.saving.delete(id);}
  }
  async available(peer,id){const entry=this.service.offers.get(id);if(!entry||entry.target!==peer.remote.id||entry.until<Date.now()||entry.cancelled)return {available:false};try{const location=this.exports.get(id)?.rootLocation;if(location)await lstat(location);for(const file of entry.entries.values()){const st=await lstat(file.location);if(!st.isFile()||st.size!==file.size||st.mtimeMs!==file.mtime)return {available:false};}return {available:true};}catch{return {available:false};}}
  async retract(peer,session){for(const r of [...this.rows.values()])if(r.source===peer.remote.id&&r.ephemeral===session&&r.state==='pending'&&!this.tasks.has(r.id))this.rows.delete(r.id);await this.save();this.service.emit('change');return {};}
  async begin(peer,id,resume=false){const o=this.exports.get(id),entry=this.service.offers.get(id);if(o?.target===peer.remote.id&&entry?.cancelled&&!resume)throw Error('发送已取消，请手动重新传输');if(o?.target===peer.remote.id&&entry&&resume)entry.cancelled=false;if(!o||o.target!==peer.remote.id)throw Error('源文件已删除或分享已结束');
    const available=await this.available(peer,id);
    if(this.exports.get(id)!==o||entry?.cancelled)throw Error('发送已取消，请手动重新传输');
    if(!available.available){
      const error='源文件已删除或分享已结束';
      await this.failed(peer,id,error);
      throw Error(error);
    }
    for(const file of entry.entries.values())file.sentBytes=0;o.started=true;this.remember(o,'sending');await this.save();return {};}
  async complete(peer,id){const o=this.exports.get(id);if(o?.target===peer.remote.id){this.remember(o,'completed');this.exports.delete(id);this.service.offers.delete(id);await this.save();}return {};}
  async failed(peer,id,error){const o=this.exports.get(id);if(o?.target===peer.remote.id){if(o.state!=='cancelled')this.remember(o,'failed',String(error||'接收失败，请重试').slice(0,300));await this.save();}return {};}
  receipt(peer,id){
    const item=this.receipts.get(peer.remote.id+':'+id);
    if(item?.committing)return {received:true,state:'receiving'};
    if(item?.until>Date.now())return {received:true,state:'ready'};
    const row=[...this.rows.values()].find(r=>r.source===peer.remote.id&&r.offer.id===id);return {received:!!row,state:row?.state};}
  async cancel(id,notify=true){const r=this.rows.get(id);if(!r)return {};if(r.state==='ready')throw Error('文件已接收完成，可保存或移除');this.controllers.get(id)?.abort();r.state='cancelled';r.error='已取消，可重新传输';await this.save();this.service.emit('change');if(notify)this.service.peers.get(r.source)?.request('stage-cancel',{id:r.offer.id},3000).catch(()=>{});return {message:'传输已取消，可重新传输'};}
  async cancelOutgoing(id,notify=true){const o=this.exports.get(id);if(!o){if(this.sent.has(id)&&this.sent.get(id).state!=='completed'){this.sent.get(id).state='cancelled';await this.save();}return {};}
    const entry=this.service.offers.get(id);if(entry)entry.cancelled=true;this.service.bulk?.closeOffer(o.target,id);this.remember(o,'cancelled','已取消，可重新发送');await this.save();if(notify)this.service.peers.get(o.target)?.request('stage-cancel',{id},3000).catch(()=>{});return {message:'发送已取消，可重新发送'};
  }
  async remoteCancel(peer,id){if(this.exports.get(id)?.target===peer.remote.id)await this.cancelOutgoing(id,false);for(const r of this.rows.values())if(r.source===peer.remote.id&&r.offer.id===id){if(r.state==='ready')peer.request('stage-complete',{id},3000).catch(()=>{});else await this.cancel(r.id,false);}return {};}
  async retryOutgoing(id){const record=this.sent.get(id);if(!record)throw Error('发送记录已不存在');if(record.state==='completed')return {message:'对方已接收完成'};const o=this.exports.get(id);if(!o){const result=await this.share(record.target,[record.rootLocation]);this.sent.delete(id);await this.save();return result;}
    const peer=this.service.getPeer(o.target);
    this.service.authorize(peer,'clipboard');
    const entry=this.service.offers.get(id);
    if(entry)entry.cancelled=false;
    if(!(await this.available(peer,id)).available)throw Error('源文件已改变或删除，请重新选择发送');
    if(this.sent.get(id)!==record)return {};
    this.remember(o,'queued');
    await this.save();
    try{
      const reply=await peer.request('stage-offer',{offer:o.offer,start:true,resume:true},15000);
      if(reply?.state==='ready'){
        await this.complete(peer,id);
        return {message:'对方已接收完成'};
      }
    }catch(error){
      if(this.exports.get(id)===o&&o.state==='queued'){
        this.remember(o,'failed',error.message);
        await this.save();
      }
      throw error;
    }
    return {message:'已重新开始发送，接收完成后会更新状态'};
  }
  async removeOutgoing(id){const o=this.exports.get(id);if(o)await this.cancelOutgoing(id);await this.save({removeOutgoing:id});this.service.emit('change');return {message:'发送记录已清除，原文件保留'};}
  async cancelPeer(id){for(const r of this.rows.values())if(r.source===id&&['pending','receiving'].includes(r.state))await this.cancel(r.id);for(const o of this.exports.values())if(o.target===id&&['pending','queued','sending'].includes(o.state))await this.cancelOutgoing(o.offer.id);}
  async cancelAll(){for(const id of new Set([...this.rows.values()].map(r=>r.source).concat([...this.exports.values()].map(o=>o.target))))await this.cancelPeer(id);}
  disconnected(id){if(this.service.closing)return;for(const o of this.exports.values())if(o.target===id&&['queued','sending'].includes(o.state))this.remember(o,'failed','设备已离线，重新连接后可重试');this.save().catch(()=>{});}
  async saveTo(id,destination){
    if(typeof destination!=='string'||!path.isAbsolute(destination)||destination.includes('\0'))throw Error('请选择有效的保存位置');if(this.saving.has(id))throw Error('此文件正在保存');this.saving.add(id);let created=false;
    try{const info=await this.ready(id),r=this.rows.get(id),dest=path.resolve(destination),root=await realpath(this.root),parent=await realpath(path.dirname(dest));if(parent===root||parent.startsWith(root+path.sep))throw Error('请选择暂存区以外的保存位置');
      // Exclusive creation protects existing files, including symlinks. Failed
      // saves remove only the new destination and retain the staging original.
      if(info.type==='file'){await copyFile(info.path,dest,constants.COPYFILE_EXCL);created=true;}else{await mkdir(dest);created=true;for(const dir of r.offer.directories){const relative=dir.split('/').slice(1);if(relative.length)await mkdir(path.join(dest,...relative),{recursive:true});}for(const f of r.offer.files)await copyFile(path.join(this.root,r.id,...f.relative.split('/')),path.join(dest,...f.relative.split('/').slice(1)),constants.COPYFILE_EXCL);}
      await this.save({removeRow:id});await rm(path.join(this.root,id),{recursive:true,force:true}).catch(error=>this.service.log('已保存，暂存副本清理失败：'+error.message));this.service.emit('change');return {path:dest,message:'文件已保存'};
    }catch(error){if(created)await rm(destination,{recursive:true,force:true});if(error.code==='EEXIST')throw Error('此位置已有同名文件，请换一个名称');throw error;}finally{this.saving.delete(id);}
  }
  end(session){if(!session)return;this.ended.add(session);if(this.ended.size>512)this.ended.delete(this.ended.values().next().value);const targets=new Set();for(const [id,o]of this.exports)if(o.ephemeral===session){targets.add(o.target);if(!o.started){this.exports.delete(id);this.service.offers.delete(id);this.sent.delete(id);}}for(const target of targets)this.service.peers.get(target)?.request('stage-retract',{session},3000).catch(()=>{});this.save().catch(()=>{});}
  async tick(){if(this.polling)return;this.reconcileTransfers();this.polling=true;try{if(Date.now()-(this.previewAnnounced||0)>3000){this.previewAnnounced=Date.now();this.announcePreview();}let changed=false;for(const r of [...this.rows.values()].filter(r=>r.ephemeral&&r.state==='pending'&&!this.tasks.has(r.id))){let available=false;try{available=(await this.service.getPeer(r.source).request('stage-status',{id:r.offer.id},2500)).available===true;}catch{}if(!available&&r.state==='pending'&&!this.tasks.has(r.id)){this.rows.delete(r.id);changed=true;}}if(changed){await this.save();this.service.emit('change');}}finally{this.polling=false;}}
  clearExports(){this.receipts.clear();this.preview=null;this.previewClock=0;for(const id of this.exports.keys())this.service.offers.delete(id);this.exports.clear();this.sent.clear();this.save().catch(()=>{});}
}
