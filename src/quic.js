import {randomBytes,randomUUID,createHash} from 'node:crypto';
import path from 'node:path';
import {QuicNative,quicPath,isQuicBusy} from './quic-native.js';
import {MotionSender,MotionReceiver} from './quic-motion.js';
import {encodeMotion,decodeMotion} from './motion-wire.js';
import {RtcFrameQueue} from './rtc-video.js';
import {controlMethods} from './links.js';
import {InputQueue,motionRttSample,PHONE_MOTION_MS} from './input-queue.js';
const notifyTypes=new Set(['clipboard','clipboard-record','clipboard-inventory','cursor','group-members','group-dissolved','group-removed','control-ended','master-selection','layout-update','edge-glow']);
const wire=v=>Buffer.from(JSON.stringify(v)).toString('base64');
const controlPriority=method=>controlMethods.has(method)||method==='linkPing'||method==='videoKey'?0:127;
export class QuicManager {
  constructor(service){this.service=service;this.connections=new Map();this.offers=new Map();this.opening=new Set();this.videos=new Map();this.qualityPings=new Map();this.qualityReplies=new WeakMap();this.enabled=false;}
  async start(){if(this.service.options?.noQuic||!quicPath())return;try{this.native=new QuicNative();this.info=await this.native.start(path.join(this.service.dir,'quic'),this.service.options?.host?this.service.options.host+':0':'0.0.0.0:0');this.enabled=true;
    this.native.on('connected',e=>{const p=this.offers.get(e.owner);if(p)this.bind(p,e.conn);});
    this.native.on('request',e=>this.incoming(e).catch(error=>{if(process.env.LANLINK_QUIC_DEBUG)process.stderr.write('QUIC incoming failure: '+error.message+' conn '+e.conn+' known '+this.connections.has(e.conn)+'\n');this.native.call('close',{conn:e.conn}).catch(()=>{});}));
    this.native.on('motion',e=>this.motion(e).catch(()=>{}));
    this.native.on('datagram',e=>this.motion(e).catch(()=>{}));this.native.on('video',e=>this.videos.get(e.conn+':'+e.channel)?.receive(e));
    this.native.on('videoMissing',e=>this.videos.get(e.conn+':'+e.channel)?.repairKey(e));
    this.native.on('videoExpired',e=>this.videos.get(e.conn+':'+e.channel)?.onSendDrop?.('expiredNative'));
    this.native.on('stats',e=>{this.connections.get(e.conn)?.inputScheduler?.feedback({queued:e.queued});for(const video of this.videos.values())if(video.conn===e.conn)video.observeQueue(e);});
    this.native.on('closed',e=>{if(!e){this.enabled=false;for(const p of this.connections.values())this.drop(p);}else{const p=this.connections.get(e.conn);if(p)this.drop(p);}});
    this.timer=setInterval(()=>{for(const p of this.service.peers.values()){if(p.quicConn)this.rpc(p,'linkPing',{},2500).catch(error=>{if(!isQuicBusy(error))this.drop(p);});else this.connect(p).catch(()=>{});}},4000);this.timer.unref();
  }catch(e){this.enabled=false;this.native?.close();this.service.log('QUIC 不可用，使用兼容通道：'+e.message);}}
  valid(p){return this.enabled&&!this.service.closing&&!this.service.changingGroup&&!p.closed&&this.service.peers.get(p.remote.id)===p&&!this.service.group.excluded(p.remote.id);}
  async offer(p){if(!this.valid(p))throw Error('QUIC 不可用');const owner=randomUUID(),ticket=randomBytes(32).toString('hex');this.offers.set(owner,p);const timer=setTimeout(()=>this.offers.delete(owner),6500);timer.unref();await this.native.call('ticket',{owner,ticket});return {...this.info,ticket,protocol:1};}
  async connect(p){if(!this.valid(p)||p.fastLink||p.quicConn||this.opening.has(p)||p.info?.capabilities?.quic!==1||this.service.config.id>p.remote.id||(p.quicRetry||0)>Date.now())return;
    this.opening.add(p);let owner;try{const info=await (p.tcpRequest||p.lanRequest||p.request.bind(p))('quicOpen',{},3000);if(!this.valid(p))return;
      if(info.protocol!==1||!Number.isInteger(info.port)||info.port<1||info.port>65535||!/^[a-f0-9]{64}$/.test(info.fingerprint)||!/^[a-f0-9]{64}$/.test(info.ticket))throw Error('QUIC 协商无效');
      const host=p.socket.remoteAddress,address=host.includes(':')?'['+host+']:'+info.port:host+':'+info.port;owner=randomUUID();this.offers.set(owner,p);
      const result=await this.native.call('connect',{address,owner,fingerprint:info.fingerprint,ticket:info.ticket},6000);if(this.valid(p))this.bind(p,result.conn);else await this.native.call('close',{conn:result.conn});
    }catch{p.quicRetry=Date.now()+15000;}finally{if(owner)this.offers.delete(owner);this.opening.delete(p);}}
  bind(p,conn){if(!this.valid(p)){this.native.call('close',{conn}).catch(()=>{});return;}if(p.quicConn===conn)return;if(p.quicConn&&p.quicConn!==conn){this.native.call('close',{conn}).catch(()=>{});return;}p.quicConn=conn;p.quicTx=new MotionSender();p.quicRx=new MotionReceiver();p.inputTx=0;p.inputRx=0;p.heldMotion=null;this.connections.set(conn,p);
    if(!p.tcpRequest){p.tcpRequest=p.lanRequest||p.request.bind(p);p.lanRequest=(method,args={},timeout)=>p.quicConn&&method!=='quicOpen'?this.rpc(p,method,args,timeout):p.tcpRequest(method,args,timeout);
      const send=p.send.bind(p);p.send=value=>{if(p.quicConn&&notifyTypes.has(value.type)){this.rpc(p,'__notify',value,5000).catch(error=>{if(!isQuicBusy(error))this.drop(p);if(!p.closed)send(value);});}else send(value);};
      p.once('closed',()=>this.drop(p));
    }this.service.emit('change');}
  modern(p){return !!(p.quicConn&&this.native?.binaryMotion&&p.info?.capabilities?.motionV2===2);}
  async rpc(p,method,args={},timeout=15000){if(!this.valid(p)||!p.quicConn)throw Error('QUIC 连接已结束');const conn=p.quicConn;
    if(method==='acquire'||method==='inputReset'||method==='release'){
      const phone = p.info?.platform === 'android' && (args.pointerEntry || method === 'inputReset');
      p.quicTx.reset(phone ? PHONE_MOTION_MS : 120);
      p.inputTx=0;args={...args,__motionEpoch:p.quicTx.epoch,...(phone ? {__motionHistoryMs:PHONE_MOTION_MS} : {})};
    }
    if(method==='input'&&['move','relative'].includes(args.kind)){const data=p.quicTx.move(args);if(this.modern(p)){data.afterInput=p.inputTx;try{this.native.sendMotion(conn,encodeMotion(data));}catch(e){if(!isQuicBusy(e)){this.drop(p);throw e;}p.inputScheduler?.feedback({queued:131072});}return {};}try{const result=await this.native.call('datagram',{conn,data:wire(data)},timeout);if(p.quicConn===conn)p.inputScheduler?.feedback({queued:result.queued||0});return {};}catch(e){if(isQuicBusy(e)||/\bDone\b|datagram.*(?:full|congest)/i.test(e.message)){p.inputScheduler?.feedback({queued:131072});return {};}this.drop(p);throw e;}}
    if(method==='input'&&this.modern(p))args={...args,__inputSeq:++p.inputTx,__inputEpoch:p.quicTx.epoch};
    if(method==='input'&&p.quicTx.snapshot)args={...args,__motion:p.quicTx.barrier()};
    const started=performance.now();let r;try{r=await this.native.call('request',{conn,priority:controlPriority(method),data:wire({method,args})},timeout+250);}catch(error){if(method==='input'&&this.modern(p))this.drop(p);throw error;}if(p.quicConn===conn&&motionRttSample(method,args))p.inputScheduler?.feedback({rttMs:performance.now()-started});const data=Buffer.from(r.data,'base64');
    if(method==='quicFile'){if(data[0]!==0)throw Error(data.subarray(1).toString()||'QUIC 文件传输失败');if(data.length<33||!createHash('sha256').update(data.subarray(33)).digest().equals(data.subarray(1,33)))throw Error('QUIC 文件校验失败');return data.subarray(33);}const result=JSON.parse(data);if(result.error){if(method==='input'&&this.modern(p))this.drop(p);throw Error(result.error);}return result.result;
  }
  inputQueue(p){return p.quicInputs ||= new InputQueue(async(method,a)=>a.motion?(p.quicConn===a.conn?this.applyMotion(p,a.motion):undefined):a.run());}
  track(task){return this.service.trackTask?.(task)||task;}
  ordered(p,work){return this.inputQueue(p).request('__control',{run:work});}
  async applyMotion(p,m){if(!this.valid(p)||!p.quicConn)return;
    if(m.afterInput!==undefined){
      if(m.epoch!==p.quicRx.epoch||!Number.isSafeInteger(m.afterInput)||m.afterInput<0||m.afterInput>p.inputRx+1)return;
      if(m.afterInput>p.inputRx){if(!p.heldMotion||m.seq>p.heldMotion.seq)p.heldMotion=m;return;}
    }
const inputs=p.quicRx.accept(m);if(this.service.motionInputs)await this.service.motionInputs(p,inputs);else for(const input of inputs)await this.service.handle(p,'input',input);}
  async qualityPing(peer, timeout) {
    if (!this.valid(peer) || !peer.quicConn) throw Error('QUIC 连接已结束');
    const conn=peer.quicConn, token=randomBytes(8).toString('hex');
    let timer;
    const reply=new Promise((resolve,reject) => {
      timer=setTimeout(() => reject(Error('QUIC Datagram timeout')),timeout);
      this.qualityPings.set(token,{conn,resolve});
    });
    try {
      await Promise.all([reply,this.native.call('datagram',{conn,data:wire({qualityPing:token})},timeout)]);
    } finally { clearTimeout(timer); this.qualityPings.delete(token); }
  }
  async qualityDatagram(peer, conn, value) {
    if (typeof value.qualityAck === 'string') {
      const pending=this.qualityPings.get(value.qualityAck);
      if (pending?.conn === conn) pending.resolve();
      return true;
    }
    if (typeof value.qualityPing !== 'string') return false;
    const now=performance.now(), last=this.qualityReplies.get(peer);
    if (/^[a-f0-9]{16}$/.test(value.qualityPing) && (last === undefined || now-last >= 40)) {
      this.qualityReplies.set(peer,now);
      await this.native.call('datagram',{conn,data:wire({qualityAck:value.qualityPing})},800);
    }
    return true;
  }
  motion(e){return this.track(this.receiveMotion(e));}
  async receiveMotion(e){const p=this.connections.get(e.conn);if(!p||!this.valid(p)||p.quicConn!==e.conn)return;const m=e.bytes?decodeMotion(e.bytes):JSON.parse(Buffer.from(e.data,'base64'));if(!e.bytes && (m?.qualityPing !== undefined || m?.qualityAck !== undefined) && await this.qualityDatagram(p,e.conn,m))return;await this.inputQueue(p).request('input',{kind:m.kind,motion:m,conn:e.conn});}
  incoming(e){return this.track(this.receiveRequest(e));}
  async receiveRequest(e){const p=this.connections.get(e.conn);if(!p||!this.valid(p)||p.quicConn!==e.conn){if(process.env.LANLINK_QUIC_DEBUG)process.stderr.write('QUIC rejected state '+JSON.stringify({conn:e.conn,current:p?.quicConn,enabled:this.enabled,closing:this.service.closing,changing:this.service.changingGroup,closed:p?.closed,primary:p&&this.service.peers.get(p.remote.id)===p,excluded:p&&this.service.group.excluded(p.remote.id)})+'\n');throw Error('QUIC 会话已结束');}const m=JSON.parse(Buffer.from(e.data,'base64'));let bytes;
    const run=async()=>{if(!this.valid(p)||p.quicConn!==e.conn)throw Error('设备连接已结束');const a={...m.args};
      if(['acquire','inputReset','release'].includes(m.method)){p.quicRx.reset();p.inputRx=0;p.heldMotion=null;if(typeof a.__motionEpoch==='string'&&a.__motionEpoch.length===36)p.quicRx.epoch=a.__motionEpoch;delete a.__motionEpoch;}
      const sequence=a.__inputSeq;
      if(m.method==='input'&&sequence!==undefined)this.service.requireOwner?.(p);
      if(sequence!==undefined&&(!Number.isSafeInteger(sequence)||sequence!==p.inputRx+1||a.__inputEpoch!==p.quicRx.epoch))throw Error('输入顺序无效');
      delete a.__inputSeq;delete a.__inputEpoch;
      if(a.__motion){await this.applyMotion(p,a.__motion);delete a.__motion;}
      if(m.method==='quicFile'){this.service.authorize(p,'clipboard');return await (this.service.bulk?.quicBytes(p,a)||this.service.fileBytes(a,p.remote.id));}
      if(m.method==='__notify'){if(!notifyTypes.has(a.type))throw Error('QUIC 消息无效');p.emit('message',a);return {};}
      const result=await this.service.handle(p,m.method,a);
      if(sequence!==undefined){p.inputRx=sequence;const held=p.heldMotion;p.heldMotion=null;if(held)await this.applyMotion(p,held);}
      return result;
    };
    // Heartbeats only renew the existing owner; a slow native acknowledgement
    // must not hold the position/button ordering queue on the receiving side.
    try{const result=controlMethods.has(m.method)&&m.method!=='keepControl'?await this.ordered(p,run):await run();bytes=m.method==='quicFile'?Buffer.concat([Buffer.from([0]),createHash('sha256').update(result).digest(),result]):Buffer.from(JSON.stringify({result}));}
    catch(error){bytes=m.method==='quicFile'?Buffer.concat([Buffer.from([1]),Buffer.from(error.message)]):Buffer.from(JSON.stringify({error:error.message}));}
    if(this.valid(p))await this.native.call('reply',{conn:e.conn,stream:e.stream,data:bytes.toString('base64')});
  }
  video(p,channel){if(!this.valid(p)||!p.quicConn)throw Error('QUIC 串流未就绪');const key=p.quicConn+':'+channel;this.videos.get(key)?.close();const video=new QuicVideo(this,p,p.quicConn,channel);this.videos.set(key,video);return video;}
  drop(p){if(!p?.quicConn)return;const conn=p.quicConn;p.quicConn=0;p.quicRetry=Date.now()+15000;this.connections.delete(conn);for(const [key,v]of this.videos)if(v.conn===conn){v.close();this.videos.delete(key);}this.native?.call('close',{conn},1000).catch(()=>{});
    const cleanup=[this.service.handle(p,'release',{})];if(p.tcpRequest&&!p.closed)cleanup.push(p.tcpRequest('release',{},1500));if(this.service.active===p.remote.id)cleanup.push(this.service.returnLocal());this.service.emit('change');return this.track(Promise.allSettled(cleanup));}
  async reset(){this.offers.clear();const work=[...this.connections.values()].map(p=>this.drop(p));this.native?.call('resetTickets').catch(()=>{});await Promise.all(work);}
  close(){clearInterval(this.timer);this.enabled=false;this.reset().catch(()=>{});this.native?.close();}
}
export class QuicVideo {
  constructor(manager,peer,conn,channel){this.manager=manager;this.peer=peer;this.conn=conn;this.channel=channel;this.assembler={needKey:true};this.queue=new RtcFrameQueue(this.assembler);this.last=-1;this.nativeBytes=0;this.outgoing=[];this.pendingBytes=0;this.sending=false;this.closed=false;}
  // Hold at most one out-of-order delta. Contiguous frames and IDRs never wait.
  reordered=0;
  gapTimeouts=0;
  cancelGap(){
    clearTimeout(this.gapTimer);
    this.held=null;
  }
  expireGap(){
    if(this.closed || !this.held)return;
    this.last=this.held.seq;
    this.cancelGap();
    this.gapTimeouts++;
    this.assembler.needKey=true;
    this.key();
  }
  receive(e){
    if(this.closed)return;
    const b=Buffer.isBuffer(e.data)?e.data:Buffer.from(e.data,'base64');
    const seq=e.sequence;
    if(b.length<16 || b.length>4*1024*1024 || seq<=this.last || this.held?.seq===seq)return;
    const w=b.readUInt16BE(2), h=b.readUInt16BE(4);
    if(b[0]<1 || b[0]>3 || !w || !h || w>4096 || h>4096 || w*h>8388608)return;
    if(b[0]===3 && b[6]===2){this.deliver(b);return;}
    if(this.held){
      const held=this.held;
      if(seq===this.last+1 && performance.now()-held.at<=4){
        this.cancelGap();
        this.accept(seq,b);
        this.accept(held.seq,held.data);
        this.reordered++;
        return;
      }
      if(b[1]===1 || b[0]===1)this.cancelGap();
      else {this.expireGap();if(seq<=this.last)return;}
    }
    if(this.last>=0 && !this.assembler.needKey && seq===this.last+2 && b[0]===2 && !b[1]){
      this.held={seq,data:b,at:performance.now()};
      this.gapTimer=setTimeout(()=>this.expireGap(),4);
      return;
    }
    this.accept(seq,b);
  }
  accept(seq,b){
    if(this.last>=0&&seq!==this.last+1){
      this.assembler.needKey=true;
      this.lostReference=true;
    }
    this.last=seq;
    this.deliver(b);
  }
  deliver(b){
    const codec=['','jpeg','h264','ping'][b[0]],key=!!b[1],width=b.readUInt16BE(2),height=b.readUInt16BE(4);
    if(!codec||width<1||height<1||width>4096||height>4096||width*height>8388608)return;if(codec==='h264'&&this.assembler.needKey&&!key){this.key();return;}if(codec!=='ping')this.assembler.needKey=false;
    const frame={codec,key,width,height,time:Number(b.readBigUInt64BE(8)),data:b.subarray(16)};
    if(codec==='h264' && (b[6]&16)){
      frame.macFrames=true;
      frame.cached=!!(b[6]&8);
      frame.hevc=!!(b[6]&4);
      if(b[6]&1){
        if(b.length<=24){this.assembler.needKey=true;this.key();return;}
        const [x,y,sw,sh]=[16,18,20,22].map(i=>b.readUInt16BE(i));
        if(sw===width && sh===height && x<sw && y<sh)frame.cursor={x,y,sw,sh};
        frame.data=b.subarray(24);
      }
    } else if(codec==='h264' && (b[6]&4))frame.hevc=true;
    this.queue.push(frame);if(this.assembler.needKey)this.key();if(this.waiter&&this.queue.frames.length){const resolve=this.waiter;this.waiter=null;resolve(this.queue.shift());}}
  key(){
    if(this.last>=0)this.lostReference=true;
    const retry = this.peer?.info?.platform === 'android' ? 180 : 500;
    if(Date.now()-(this.keyAt||0)>retry){this.keyAt=Date.now();this.onNeedKey?.();}
  }
  // Sample once per keepalive. A keyframe may have cleared needKey before
  // the poll, even though all intervening pictures were unusable.
  stalled(received){
    const broken=this.lostReference || (this.last>=0 && this.assembler.needKey);
    this.lostReference=false;
    this.lossWindows=broken && received<6 ? (this.lossWindows||0)+1 : 0;
    return this.lossWindows>=2;
  }
  repairKey({sequence,indices}){
    if(this.closed || !this.repair || this.repairSeq!==sequence ||
        !Array.isArray(indices) || !indices.length || indices.length>4 ||
        !indices.every(i=>Number.isInteger(i) && i>=0 && i<512))return;
    this.repairSeq=null;
    if(!this.allowRepair?.())return;
    this.manager.native.call('repair',{conn:this.conn,channel:this.channel,sequence,indices},150)
      .catch(()=>{}); // Deadline and queue limits are enforced by the native sender.
  }
  observeQueue({queued,oldestMs=0,pacedBytes=0}){
    this.queued=queued;
    this.pacedBytes=pacedBytes;
    this.oldestMs=oldestMs;
    if(this.closed || !this.onVideoPressure)return;
    this.onTiming?.('nativeQueue',oldestMs*1000);
    // Two consecutive 100 ms observations distinguish sustained buildup from a burst.
    if(oldestMs>=20 && this.previousAge>=12 && oldestMs>=this.previousAge+4)
      this.onVideoPressure(oldestMs>=60 ? 3 : 1);
    this.previousAge=oldestMs;
  }
  get queued(){return this.nativeBytes + this.pendingBytes;}
  set queued(bytes){this.nativeBytes=bytes;}
  send(frame){
    if(this.closed)return false;
    // Serialize native admission only, never wait for a network ACK. A pipe
    // read can deliver a burst of pictures before the first callback runs.
    if(frame.key){this.clearPending();this.repairSeq=null;}
    if(this.outgoing.length>=16 || this.pendingBytes && this.pendingBytes+frame.data.length>512*1024)return false;
    const b=Buffer.alloc(16);
    b[0]=frame.codec==='h264'?2:frame.codec==='jpeg'?1:3;
    b[1]=frame.key?1:0;
    b.writeUInt16BE(frame.width,2);b.writeUInt16BE(frame.height,4);
    b.writeBigUInt64BE(BigInt(Math.floor(frame.time??Date.now())),8);
    let payload=frame.data;
    if(frame.macFrames) b[6]|=16|(frame.cached?8:0);
    if(frame.hevc) b[6]|=4;
    if(frame.cursor && frame.codec==='h264'){
      const {x,y,sw,sh}=frame.cursor;
      const pointer=Buffer.alloc(8);
      [x,y,sw,sh].forEach((v,i)=>pointer.writeUInt16BE(v,2*i));
      b[6]|=1;
      payload=Buffer.concat([pointer,payload]);
    }
    if(this.repair && frame.codec==='h264' && frame.key) b[7]=3;
    if(this.repair && frame.codec==='ping') b[6]=2;
    const split=this.manager.native.binaryVideo && this.manager.native.enqueueVideoParts && payload.length>0;
    const data=split ? payload : Buffer.concat([b,payload]);
    const size=16+payload.length;
    this.pendingBytes+=size;
    this.outgoing.push({data,header:split?b:undefined,size,at:performance.now()});
    if(!this.sending)void this.flushVideo();
    return true;
  }
  clearPending(){this.outgoing.length=0;this.pendingBytes=0;}
  async flushVideo(){
    this.sending=true;
    try{
      while(!this.closed && this.outgoing.length){
        const {data,header,size,at}=this.outgoing.shift();
        this.pendingBytes-=size;
        this.onTiming?.('localQueue',Math.round((performance.now()-at)*1000));
        if(performance.now()-at>80)throw Error('Expired video frame');
        const result=await this.manager.native.call('video',{conn:this.conn,channel:this.channel,header,data:this.manager.native.binaryVideo?data:data.toString('base64')},3000);
        // The native reply includes the newly admitted frame. The next
        // periodic stats update accounts for any part that actually lingers.
        if(this.repair && (header??data)[1]===1)this.repairSeq=result.sequence;
        this.nativeBytes=Math.max(0,result.queued-size);
        // At most eight ~1 KiB datagrams can be queued below the two-frame
        // video queue. More than 9 KiB ahead of this picture means the
        // previous one is still being fragmented. Free the next frame slot.
        if (!this.closed && this.nativeBytes > 9*1024) this.onVideoPressure?.();
      }
    }catch(error){
      this.clearPending();
      if(!this.closed)this.onSendDrop?.(error.message==='Expired video frame'?'expiredLocal':
        error.message==='video congested'?'congestedNative':isQuicBusy(error)?'busy':'nativeError');
    }finally{this.sending=false;}
  }
  async next(){if(this.closed)throw Error('QUIC 串流已关闭');const f=this.queue.shift();if(f)return f;if(this.assembler.needKey)this.key();return new Promise((resolve,reject)=>{const t=setTimeout(()=>{this.waiter=null;reject(Error('QUIC 等待画面超时'));},5000);this.waiter=f=>{clearTimeout(t);f?resolve(f):reject(Error('QUIC 串流已关闭'));};});}
  close(){if(this.closed)return;this.closed=true;this.cancelGap();this.clearPending();this.waiter?.(null);this.waiter=null;this.queue.clear();const key=this.conn+':'+this.channel;if(this.manager.videos.get(key)===this)this.manager.videos.delete(key);}
}
