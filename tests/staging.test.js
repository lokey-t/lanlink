import test from 'node:test';import assert from 'node:assert/strict';
import {rename,mkdtemp,mkdir,writeFile,readFile,rm,stat} from 'node:fs/promises';import os from 'node:os';import path from 'node:path';import {randomUUID} from 'node:crypto';import {EventEmitter} from 'node:events';
import {Service} from '../src/service.js';import {newToken} from '../src/identity.js';import {validateStage,Staging} from '../src/staging.js';
import {quicPath} from '../src/quic-native.js';
import {createActions} from '../src/actions.js';

test('chat thumbnails use local file records and never expose paths in transfer lists',async t=>{
  const {a,b,dir}=await pair(t);
  const image=path.join(dir,'photo.jpg'),text=path.join(dir,'notes.txt');
  await writeFile(image,'fixture');await writeFile(text,'fixture');
  await a.staging.share(b.config.id,[image,text]);
  await until(()=>b.staging.list().filter(row=>row.state==='ready').length===2);
  const send=createActions(a,{nativeVideoSurface:true}),receive=createActions(b,{nativeVideoSurface:true});
  const {outgoing}=await send('stage-list'),{files}=await receive('stage-list');
  const id=outgoing.find(row=>row.name==='photo.jpg').id;
  assert(!JSON.stringify([files,outgoing]).includes('rootLocation'));
  assert.equal((await send('stage-thumbnail',{id,sending:true})).path,image);
  await assert.rejects(createActions(a)('stage-thumbnail',{id,sending:true}));
  for(const row of files){
    assert.equal(row.bytesPerSecond,0);
    const result=await receive('stage-thumbnail',{id:row.id});
    if(row.name==='photo.jpg')assert.equal(result.path,(await b.staging.ready(row.id)).path);
    else assert.deepEqual(result,{});
  }
});
const pause=ms=>new Promise(r=>setTimeout(r,ms));async function until(f){const end=Date.now()+6000;while(!f()){if(Date.now()>end)throw Error('timeout');await pause(10);}}
class Native extends EventEmitter{constructor(){super();this.calls=[];this.capabilities={clipboard:true,input:true,screen:true,host:true};}async start(){}async call(m,a){this.calls.push({m,a});return m==='clipboardGet'?{text:'untouched',files:[]}:{};}close(){}}
test('new group preview closes old inbox, stale decisions do nothing, and accepted downloads continue',async t=>{
  const {a,b,dir}=await pair(t),file=path.join(dir,'first.txt'),next=path.join(dir,'next.txt');await writeFile(file,'first');await writeFile(next,'next');
  await a.staging.share(b.config.id,[file],false,randomUUID());const old=b.staging.incoming()[0];assert.ok(old.token);
  await a.staging.share(b.config.id,[next],false,randomUUID());assert.equal(b.staging.incoming().length,1);assert.equal(b.staging.incoming()[0].name,'next.txt');
  await b.staging.decide(old.token,true);assert.equal(b.staging.tasks.size,0);await b.staging.decide(old.token,false);assert.equal(b.staging.incoming().length,1);
  let release;const gate=new Promise(r=>release=r),bytes=a.fileBytes.bind(a);a.fileBytes=async(...args)=>{await gate;return bytes(...args);};
  try{await b.staging.decide(b.staging.incoming()[0].token,true);await until(()=>b.staging.list().some(r=>r.state==='receiving'));
    await a.staging.share(b.config.id,[file],false,randomUUID());assert.equal(b.staging.incoming().length,1);assert.equal(b.staging.list().filter(r=>r.state==='receiving').length,1);
  }finally{release();}
  await until(()=>b.staging.list().some(r=>r.state==='ready'));assert.equal(await readFile((await b.staging.ready(b.staging.list().find(r=>r.state==='ready').id)).path,'utf8'),'next');
  await b.staging.decide(b.staging.incoming()[0].token,false);assert.equal(b.staging.incoming().length,0);assert.equal(b.staging.list().length,1);
});
test('one preview can include multiple files and older group announcements cannot resurrect it',async t=>{
  const {a,b,dir}=await pair(t),paths=[path.join(dir,'one.txt'),path.join(dir,'two.txt')];await Promise.all(paths.map(p=>writeFile(p,'batch')));
  await a.staging.share(b.config.id,paths,false,randomUUID());assert.equal(b.staging.incoming().length,2);assert.equal(new Set(b.staging.incoming().map(r=>r.token)).size,1);const old={...a.staging.preview};
  await a.staging.share(b.config.id,[paths[0]],false,randomUUID());assert.deepEqual(await b.staging.applyPreview(b.getPeer(a.config.id),old),{current:false});assert.equal(b.staging.incoming().length,1);
  await assert.rejects(b.staging.applyPreview(b.getPeer(a.config.id),{...old,group:'other-group'}),/无效/);
});
test('a preview from a different group member replaces the old target inbox',async t=>{
  const {a,b,dir,services}=await pair(t),local=path.join(dir,'C');await mkdir(local);
  const c=new Service({id:randomUUID(),name:'C',token:a.config.token,permissions:{clipboard:true,input:false,screen:false},edges:{}},local,new Native(),{host:'127.0.0.1',port:0,noDiscovery:true,noQuic:true});
  services.push(c);await c.start();c.connect('127.0.0.1',a.port);c.connect('127.0.0.1',b.port);await until(()=>c.peers.get(a.config.id)?.info&&c.peers.get(b.config.id)?.info&&b.peers.get(c.config.id)?.info);
  const first=path.join(dir,'from-a.txt'),second=path.join(dir,'from-c.txt');await writeFile(first,'A');await writeFile(second,'C');
  await a.staging.share(b.config.id,[first],false,randomUUID());assert.equal(b.staging.incoming().length,1);await until(()=>c.staging.preview?.id===a.staging.preview.id);
  await c.staging.share(a.config.id,[second],false,randomUUID());await until(()=>b.staging.incoming().length===0);assert.equal(a.staging.incoming()[0].name,'from-c.txt');assert.equal(a.staging.exports.size,0);
});
async function pair(t,quic=false){const dir=await mkdtemp(path.join(os.tmpdir(),'lanlink-stage-')),token=newToken(),services=[];t.after(async()=>{await Promise.all(services.map(s=>s.close()));await rm(dir,{recursive:true,force:true});});for(const name of ['A','B']){const local=path.join(dir,name);await mkdir(local);const s=new Service({id:randomUUID(),name,token,permissions:{clipboard:true,input:false,screen:false},edges:{}},local,new Native(),{host:'127.0.0.1',port:0,noDiscovery:true,noQuic:!quic});services.push(s);await s.start();}const [a,b]=services;a.connect('127.0.0.1',b.port);await until(()=>a.peers.get(b.config.id)?.info&&b.peers.get(a.config.id)?.info);if(quic)await until(()=>a.peers.get(b.config.id)?.quicConn&&b.peers.get(a.config.id)?.quicConn);return {a,b,dir,services};}
test('file/folder sharing receives into staging without input control or changing clipboard',async t=>{const {a,b,dir}=await pair(t),folder=path.join(dir,'资料');await mkdir(path.join(folder,'子目录'),{recursive:true});await mkdir(path.join(folder,'空目录'));const bytes=Buffer.alloc(430000,71);await writeFile(path.join(folder,'子目录','同名.txt'),bytes);await writeFile(path.join(folder,'同名.txt'),'hello');await a.staging.share(b.config.id,[folder]);await until(()=>b.staging.list()[0]?.state==='ready');const r=b.staging.list()[0],saved=await b.staging.ready(r.id);assert.equal(r.type,'folder');assert.equal(r.count,2);assert.deepEqual(await readFile(path.join(saved.path,'子目录','同名.txt')),bytes);assert.equal((await stat(path.join(saved.path,'空目录'))).isDirectory(),true);assert.equal(a.active,null);assert.equal(b.owner,null);assert.ok(!b.native.calls.some(c=>c.m==='clipboardSet'));await b.staging.tasks.get(r.id);const restored=new Staging(b);await restored.load();assert.equal(restored.list()[0].state,'ready');await b.staging.remove(r.id);assert.equal(b.staging.list().length,0);assert.equal(await readFile(path.join(folder,'同名.txt'),'utf8'),'hello');});
test('sender leaves the queue if the file changes before stage-begin',async t=>{
  const {a,b,dir}=await pair(t),file=path.join(dir,'changed.txt');
  await writeFile(file,'old');
  const begin=a.staging.begin.bind(a.staging);
  a.staging.begin=async(...args)=>{await writeFile(file,'new contents');return begin(...args);};
  await a.staging.share(b.config.id,[file]);
  await until(()=>b.staging.list()[0]?.state==='failed'&&a.staging.outgoingList()[0]?.state==='failed');
  assert.match(a.staging.outgoingList()[0].error,/源文件/);
});

test('sender confirms delivery even after the receiver saves the file and completion notifications are lost',async t=>{
  const {a,b,dir}=await pair(t),file=path.join(dir,'receipt.txt');
  await writeFile(file,'finished');
  const peer=b.getPeer(a.config.id),request=peer.request.bind(peer);
  peer.request=async(method,...args)=>{
    if(method==='stage-complete')throw Error('timeout');
    return request(method,...args);
  };
  await a.staging.share(b.config.id,[file]);
  await until(()=>b.staging.list()[0]?.state==='ready'&&!b.staging.tasks.size);
  const id=a.staging.outgoingList()[0].id;
  assert.equal(a.staging.outgoingList()[0].state,'sending');
  await b.staging.saveTo(b.staging.list()[0].id,path.join(dir,'saved.txt'));
  assert.equal(b.staging.list().length,0);
  assert.equal(b.staging.receipt({remote:{id:randomUUID()}},id).received,false);
  await until(()=>a.staging.outgoingList()[0].state==='completed');
  assert.equal(await readFile(path.join(dir,'saved.txt'),'utf8'),'finished');
});

test('pending completions survive restart and retry without duplicating the transfer',async t=>{
  const {a,b,dir}=await pair(t),file=path.join(dir,'retry.txt');
  await writeFile(file,'hello');
  const peer=b.getPeer(a.config.id),request=peer.request.bind(peer);
  peer.request=async(method,...args)=>{
    if(method==='stage-complete')throw Error('offline');
    return request(method,...args);
  };
  await a.staging.share(b.config.id,[file]);
  await until(()=>b.staging.list()[0]?.state==='ready'&&!b.staging.tasks.size);
  await b.staging.remove(b.staging.list()[0].id);
  const inbox=new Staging(b);
  await inbox.load();
  assert.equal(inbox.receipts.size,1);
  peer.request=request;
  await inbox.tick();
  await until(()=>!inbox.receipts.size);
  assert.deepEqual(a.staging.outgoingList().map(row=>row.state),['completed']);
});

test('retrying a saved transfer with a delayed receipt does not create a second inbox entry',async t=>{
  const {a,b,dir}=await pair(t),file=path.join(dir,'saved-once.txt');
  await writeFile(file,'once');
  const peer=b.getPeer(a.config.id),request=peer.request.bind(peer);
  peer.request=async(method,...args)=>{
    if(method==='stage-complete')throw Error('offline');
    return request(method,...args);
  };
  await a.staging.share(b.config.id,[file]);
  await until(()=>b.staging.list()[0]?.state==='ready'&&!b.staging.tasks.size);
  const id=a.staging.outgoingList()[0].id;
  await b.staging.saveTo(b.staging.list()[0].id,path.join(dir,'copy.txt'));
  a.staging.disconnected(b.config.id);
  await a.staging.retryOutgoing(id);
  assert.deepEqual(b.staging.list(),[]);
  assert.equal(a.staging.outgoingList()[0].state,'completed');
  await a.staging.failed(a.getPeer(b.config.id),id,'late failure');
  assert.equal(a.staging.outgoingList()[0].state,'completed');
});

test('drag offers remain metadata-only and disappear when source deletes or mouse session ends',async t=>{const {a,b,dir}=await pair(t),file=path.join(dir,'pending.txt'),session=randomUUID();await writeFile(file,'private');let reads=0;const original=a.fileBytes.bind(a);a.fileBytes=async(...args)=>{reads++;return original(...args);};await a.staging.share(b.config.id,[file],false,session);assert.equal(b.staging.list()[0].state,'pending');assert.equal(reads,0);await rm(file);await b.staging.tick();assert.equal(b.staging.list().length,0);await writeFile(file,'restored');await a.staging.share(b.config.id,[file],false,session);assert.equal(b.staging.list().length,1);a.staging.end(session);await until(()=>b.staging.list().length===0);});
test('started drag transfer survives session ending; exports reject other recipients and revoked sharing',async t=>{const {a,b,dir}=await pair(t),file=path.join(dir,'data.bin'),bytes=Buffer.alloc(390000,31);await writeFile(file,bytes);const session=randomUUID();await a.staging.share(b.config.id,[file],false,session);const id=b.staging.list()[0].id,offer=[...a.staging.exports.values()][0].offer;await assert.rejects(a.fileBytes({offerId:offer.id,fileId:offer.files[0].id,offset:0},'another-device'),/指定设备/);await b.staging.start(id);a.staging.end(session);await pause(30);assert.equal(b.staging.list()[0].state,'ready');assert.deepEqual(await readFile((await b.staging.ready(id)).path),bytes);b.config.permissions.clipboard=false;await assert.rejects(a.staging.share(b.config.id,[file]),/授权|开启|就绪/);});
test('staging manifest rejects escaping, duplicate and conflicting paths, and imprecise file sizes',()=>{const base={id:randomUUID(),name:'a',type:'folder',directories:['a'],files:[{id:randomUUID(),name:'b',relative:'a/b',size:10}]};assert.equal(validateStage(base).size,10);assert.equal(validateStage({...base,files:[{...base.files[0],size:2**40}]}).size,2**40);for(const modified of [{files:[{...base.files[0],relative:'a/../b'}]},{files:[{...base.files[0],relative:'outside/b'}]},{directories:['a','a/b']},{files:[base.files[0],{...base.files[0],id:randomUUID()}]},{files:[{...base.files[0],size:Number.MAX_SAFE_INTEGER+1}]}])assert.throws(()=>validateStage({...base,...modified}));});

test('session ending during a transfer retains its source offer and completes the same transfer',async t=>{const {a,b,dir}=await pair(t),file=path.join(dir,'inflight.bin'),bytes=Buffer.alloc(480000,27),session=randomUUID();await writeFile(file,bytes);await a.staging.share(b.config.id,[file],false,session);let entered=false;let release;const gate=new Promise(r=>release=r),original=a.fileBytes.bind(a);a.fileBytes=async(...args)=>{entered=true;await gate;return original(...args);};const id=b.staging.list()[0].id,work=b.staging.start(id);try{await until(()=>entered);assert.equal(b.staging.list()[0].state,'receiving');a.staging.end(session);await pause(20);assert.equal(b.staging.list().length,1);assert.equal(a.staging.exports.size,1);}finally{release();}await work;assert.deepEqual(await readFile((await b.staging.ready(id)).path),bytes);});

test('source restart does not revive an unstarted drag offer; receiver restart drops the pending entry',async t=>{const {a,b,dir}=await pair(t),file=path.join(dir,'transient.txt'),session=randomUUID();await writeFile(file,'drag');await a.staging.share(b.config.id,[file],false,session);const sender=new Staging(a),receiver=new Staging(b);a.offers.clear();await sender.load();await receiver.load();assert.equal(sender.exports.size,0);assert.equal([...a.offers.values()].filter(o=>o.target).length,0);assert.equal(receiver.list().length,0);});

test('failed preflight reports an ordinary transfer failure but removes a vanished transient source',async t=>{const {a,b,dir}=await pair(t),file=path.join(dir,'deleted.txt');await writeFile(file,'removed');await a.staging.share(b.config.id,[file],false,randomUUID());const id=b.staging.list()[0].id;await rm(file);await assert.rejects(b.staging.start(id),/源文件/);assert.equal(b.staging.list().length,0);await writeFile(file,'retry');await a.staging.share(b.config.id,[file],false,randomUUID());const next=b.staging.list()[0].id;b.peers.get(a.config.id).closed=true;await assert.rejects(b.staging.start(next),/不在线/);assert.equal(b.staging.list().length,0);});

test('staging files use native QUIC reliable streams and preserve content hashes',{skip:!quicPath()},async t=>{const {a,b,dir}=await pair(t,true),file=path.join(dir,'quic.bin'),bytes=Buffer.alloc(700001,93);await writeFile(file,bytes);let calls=0;const rpc=b.quic.rpc.bind(b.quic);b.quic.rpc=(p,m,args)=>{if(m==='quicFile')calls++;return rpc(p,m,args);};await a.staging.share(b.config.id,[file]);await until(()=>b.staging.list()[0]?.state==='ready');assert.ok(calls>=4);assert.deepEqual(await readFile((await b.staging.ready(b.staging.list()[0].id)).path),bytes);});

test('ending a drag during manifest preparation cannot publish a stale pending entry',async t=>{const {a,b,dir}=await pair(t),file=path.join(dir,'cancelled.txt'),session=randomUUID();await writeFile(file,'never offered');let release;const gate=new Promise(r=>release=r),prepare=a.staging.prepare.bind(a.staging);let entered=false;a.staging.prepare=async(...args)=>{entered=true;await gate;return prepare(...args);};const work=a.staging.share(b.config.id,[file],false,session);await until(()=>entered);a.staging.end(session);release();await assert.rejects(work,/操作已结束/);assert.equal(b.staging.list().length,0);assert.equal(a.staging.exports.size,0);assert.equal([...a.offers.values()].filter(o=>o.target).length,0);});

test('edge file sharing cancels the local OS drag, binds metadata to control, and retracts on return',async t=>{const {a,b,dir}=await pair(t),file=path.join(dir,'edge.txt'),session=randomUUID();await writeFile(file,'preserved original');a.config.master=true;a.config.edges.right=b.config.id;a.active=b.config.id;a.activeSession={edgeSession:session};const actions=createActions(a);await actions('stage-edge',{id:b.config.id,edge:'right',files:[file]});assert.ok(a.native.calls.some(c=>c.m==='file-drag-cancel'));assert.equal(b.staging.list()[0].state,'pending');assert.equal([...b.staging.rows.values()][0].ephemeral,session);await a.returnLocal();await until(()=>b.staging.list().length===0);assert.equal(await readFile(file,'utf8'),'preserved original');});

test('completed Mac edge drop preserves the source and does not cancel the successful OS drag',{skip:process.platform!=='darwin'},async t=>{
  const {a,b,dir}=await pair(t),file=path.join(dir,'mac-drop.txt'),session=randomUUID();
  await writeFile(file,'original stays here');a.config.master=true;a.config.edges.right=b.config.id;
  a.active=b.config.id;a.activeSession={edgeSession:session};
  await createActions(a)('stage-edge',{id:b.config.id,edge:'right',files:[file],dragCompleted:true});
  assert.equal(a.native.calls.some(c=>c.m==='file-drag-cancel'),false);
  assert.equal(b.staging.list().length,1);assert.equal(b.staging.list()[0].state,'pending');
  assert.equal(await readFile(file,'utf8'),'original stays here');
  await a.returnLocal();await until(()=>b.staging.list().length===0);
});

// More than the Android RPC worker count must queue without holding control workers.
test('a large multi-file share queues receivers and completes every source exactly once',async t=>{const {a,b,dir}=await pair(t),paths=[];for(let i=0;i<12;i++){const file=path.join(dir,'batch-'+i+'.bin');await writeFile(file,Buffer.alloc(220001+i,i));paths.push(file);}const bytes=a.fileBytes.bind(a);let release;const gate=new Promise(r=>release=r);let held=false;a.fileBytes=async(...args)=>{held=true;await gate;return bytes(...args);};try{await a.staging.share(b.config.id,paths);await until(()=>b.staging.list().length===12&&b.staging.list().filter(r=>r.state==='receiving').length===4);assert.equal(b.staging.list().filter(r=>r.state==='receiving').length,4);assert.equal(b.staging.list().filter(r=>r.state==='queued').length,8);assert.deepEqual(await b.getPeer(a.config.id).request('linkPing',{}),{});}finally{release();}await until(()=>b.staging.list().every(r=>r.state==='ready')).catch(e=>{console.error(b.staging.list().map(r=>({name:r.name,state:r.state,error:r.error})));throw e;});for(let i=0;i<12;i++){const row=b.staging.list().find(r=>r.name==='batch-'+i+'.bin');assert.deepEqual(await readFile((await b.staging.ready(row.id)).path),Buffer.alloc(220001+i,i));}await until(()=>a.staging.exports.size===0);});

test('hiding a transfer retains the local copy and only a finished move forgets it',async t=>{
  const {a,b,dir}=await pair(t),file=path.join(dir,'source.txt');
  await writeFile(file,'original');
  await a.staging.share(b.config.id,[file]);
  await until(()=>b.staging.list()[0]?.state==='ready');
  const receive=createActions(b,{nativeVideoSurface:true}),send=createActions(a,{nativeVideoSurface:true});
  const {id}=b.staging.list()[0],sent=a.staging.outgoingList()[0].id;
  const source={id:sent,sending:true};
  await assert.rejects(createActions(a)('stage-path',source));
  assert.equal((await send('stage-path',source)).path,file);
  await assert.rejects(receive('stage-remove',{id,expected:'pending'}));
  await receive('stage-hide',{id});
  const restored=new Staging(b);
  await restored.load();
  assert.equal(restored.list()[0].hidden,true);
  assert.equal(await readFile((await restored.ready(id)).path,'utf8'),'original');
  const copy=path.join(dir,'copy.txt');
  await send('stage-copy-original',{...source,destination:copy});
  await assert.rejects(send('stage-copy-original',{...source,destination:copy}));
  assert.equal(await readFile(copy,'utf8'),'original');
  await receive('stage-finish-move',{id});
  assert.equal(b.staging.list()[0].hidden,true);
  const moved=path.join(dir,'moved.txt');
  await rename((await receive('stage-path',{id})).path,moved);
  await receive('stage-finish-move',{id});
  assert.equal(b.staging.list().length,0);
  await send('stage-outgoing-remove',{id:sent});
  for(const name of [file,moved])assert.equal(await readFile(name,'utf8'),'original');
});
