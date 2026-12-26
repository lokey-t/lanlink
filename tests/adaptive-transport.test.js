import test from 'node:test';
import assert from 'node:assert/strict';
import {randomUUID} from 'node:crypto';
import {AdaptiveMotion, InputQueue, motionRttSample} from '../src/input-queue.js';
import {AdaptiveVideo, VideoFeedback} from '../src/adaptive-video.js';
import {MotionSender, MotionReceiver} from '../src/quic-motion.js';
import {RtcFrameQueue} from '../src/rtc-video.js';
import {QuicVideo} from '../src/quic.js';
import {VideoHost} from '../src/video.js';

test('stable high RTT without backlog does not add mouse pacing latency', () => {
  for (const rttMs of [10, 150, 200, 600]) {
    let now=0;const pacing=new AdaptiveMotion(()=>now);
    for(let i=0;i<50;i++){now+=100;pacing.feedback({rttMs,queued:0});assert.equal(pacing.interval,4);}
  }
});

test('mouse congestion is bounded to 24ms and continuous clean Datagram feedback restores 4ms within two seconds', () => {
  let now=0;const slow=new AdaptiveMotion(()=>now),fast=new AdaptiveMotion(()=>now);
  slow.feedback({rttMs:10,queued:131072});assert.equal(slow.interval,24);assert.equal(fast.interval,4);
  slow.feedback({rttMs:NaN,queued:0});assert.equal(slow.interval,24);
  for(let i=0;i<100;i++){now+=16;slow.feedback({queued:0});}
  assert.equal(slow.interval,4,'healthy movements must not keep resetting recovery');
  now+=120;slow.feedback({rttMs:250});assert.equal(slow.interval,8);
  now+=120;slow.feedback({rttMs:250});assert.equal(slow.interval,12);
  for(let i=0;i<20;i++){now+=120;slow.feedback({rttMs:1000});assert.ok(slow.interval<=16,'RTT alone must not invoke the severe backlog limit');}
});

test('partial and invalid feedback cannot hide fresh queue pressure; stale samples do not pin mouse throttling', () => {
  let now=0;const pacing=new AdaptiveMotion(()=>now);
  pacing.feedback({queued:131072});assert.equal(pacing.interval,24);
  for(let i=0;i<4;i++){now+=100;pacing.feedback({rttMs:10});assert.equal(pacing.interval,24);}
  pacing.feedback({});pacing.feedback({queued:-1});pacing.feedback({delayMs:Infinity});assert.equal(pacing.interval,24);
  for(let i=0;i<25;i++){now+=100;pacing.feedback({rttMs:10});}
  assert.equal(pacing.interval,4);
});

test('a stable slower route replaces the old RTT baseline instead of throttling the peer forever', () => {
  let now=0;const pacing=new AdaptiveMotion(()=>now);pacing.feedback({rttMs:8});
  for(let i=0;i<120;i++){now+=100;pacing.feedback({rttMs:200,queued:0});}
  assert.equal(pacing.baseRtt,200);assert.equal(pacing.interval,4);
  assert.ok(pacing.rttBuckets.length<=20,'RTT history remains bounded during continuous input');
});

test('file, video, acquisition and text work are excluded from mouse network RTT feedback', () => {
  for(const method of ['quicFile','bulkOpen','videoOpen','videoKeep','text','acquire','release','permission-status'])assert.equal(motionRttSample(method),false);
  for(const method of ['linkPing','keepControl'])assert.equal(motionRttSample(method),true);
  for(const kind of ['move','relative','key','button','wheel'])assert.equal(motionRttSample('input',{kind}),true);
});

test('a slow reliable motion acknowledgement is not followed by an extra pacing wait', async () => {
  let now=0,release;const sent=[],gate=new Promise(resolve=>release=resolve);
  const queue=new InputQueue(async(_method,args)=>{sent.push({at:now,...args});if(sent.length===1)await gate;return {};},{adaptive:true,now:()=>now});
  queue.feedback({queued:131072});
  const first=queue.request('input',{kind:'move',x:0,y:0}),next=queue.request('input',{kind:'move',x:1,y:1});
  now=150;release();await Promise.all([first,next]);
  assert.deepEqual(sent.map(m=>m.at),[0,150]);
});

test('input queue coalesces absolute/raw motion within a fresh window without crossing clicks', async () => {
  let now=0,release;const gate=new Promise(resolve=>release=resolve),sent=[];
  const queue=new InputQueue(async(method,args)=>{sent.push(args);if(sent.length===1)await gate;return {};},{now:()=>now});
  const jobs=[queue.request('input',{kind:'key',code:'KeyA',down:true})];
  jobs.push(queue.request('input',{kind:'move',x:.2,y:.2,dx:800,dy:20}));
  now=200;jobs.push(queue.request('input',{kind:'move',x:.5,y:.8,dx:40,dy:5}));
  jobs.push(queue.request('input',{kind:'button',button:0,down:true}));
  jobs.push(queue.request('input',{kind:'move',x:.7,y:.8,dx:10,dy:0}));
  release();await Promise.all(jobs);
  assert.deepEqual(sent.slice(1),[{kind:'move',x:.5,y:.8,dx:40,dy:5},{kind:'button',button:0,down:true},{kind:'move',x:.7,y:.8,dx:10,dy:0}]);
});

test('stalled input discards old raw displacement but retains the final absolute position', async () => {
  let now=0,release;const sent=[],queue=new InputQueue(async(method,args)=>{sent.push(args);if(sent.length===1)await new Promise(resolve=>release=resolve);return {};},{now:()=>now});
  const first=queue.request('input',{kind:'key',code:'KeyA',down:true}),second=queue.request('input',{kind:'move',x:.9,y:.8,dx:900,dy:-200});
  now=500;release();await Promise.all([first,second]);assert.deepEqual(sent[1],{kind:'move',x:.9,y:.8,dx:0,dy:0});
});

test('pacing coalesces bursts and lets a following button flush its preceding position immediately', async () => {
  const calls=[],queue=new InputQueue(async(method,args)=>{calls.push(args);return {};},{adaptive:true});
  queue.feedback({queued:131072});await queue.request('input',{kind:'move',x:0,y:0});
  const pending=[];for(let i=1;i<=20;i++)pending.push(queue.request('input',{kind:'move',x:i/20,y:0}));
  assert.equal(calls.length,1);
  pending.push(queue.request('input',{kind:'button',button:0,down:true}));await Promise.all(pending);
  assert.deepEqual(calls,[{kind:'move',x:0,y:0},{kind:'move',x:1,y:0},{kind:'button',button:0,down:true}]);
});

test('reordered cumulative snapshots cannot replace a newer queued mouse position', async () => {
  let release;const sent=[],queue=new InputQueue(async(method,args)=>{sent.push(args);if(sent.length===1)await new Promise(r=>release=r);return {};});
  const blocker=queue.request('__control',{}),epoch=randomUUID();
  const latest=queue.request('input',{kind:'move',motion:{epoch,seq:3},conn:1});
  await queue.request('input',{kind:'move',motion:{epoch,seq:2},conn:1});release();await Promise.all([blocker,latest]);assert.equal(sent[1].motion.seq,3);
});

test('cumulative motion recovers brief loss but retains only live displacement after a long outage', () => {
  let now=1000;const sender=new MotionSender(()=>now),receiver=new MotionReceiver();
  receiver.accept(sender.move({kind:'relative',dx:10,dy:0}));
  now+=50;sender.move({kind:'relative',dx:40,dy:0});now+=40;
  assert.equal(receiver.accept(sender.move({kind:'relative',dx:20,dy:0}))[0].dx,60);
  for(let i=0;i<20;i++){now+=50;sender.move({kind:'relative',dx:10,dy:0});}
  assert.equal(receiver.accept(sender.snapshot).reduce((sum,m)=>sum+m.dx,0),30);
  now+=10;assert.equal(receiver.accept(sender.move({kind:'relative',dx:-5,dy:0}))[0].dx,-5);
});

test('a late click consumes the motion baseline without replaying an old raw trajectory', () => {
  let now=100;const sender=new MotionSender(()=>now),receiver=new MotionReceiver();
  receiver.accept(sender.move({kind:'move',x:.5,y:.5}));sender.move({kind:'move',x:1,y:1,dx:700,dy:300});
  now+=5000;assert.deepEqual(receiver.accept(sender.barrier()),[{kind:'move',x:1,y:1,dx:0,dy:0}]);
  assert.deepEqual(receiver.accept(sender.snapshot),[]);now+=10;
  assert.equal(receiver.accept(sender.move({kind:'move',x:1,y:1,dx:15,dy:0}))[0].dx,15);
});

test('video feedback reports delay peaks and stalls, while heartbeats cannot erase congestion or inflate recovery', () => {
  let now=10000;const feedback=new VideoFeedback(()=>now);
  feedback.receive({time:now-3600000,codec:'h264'});now+=100;feedback.receive({time:now-3600180,codec:'h264'});
  now+=100;feedback.receive({time:now-3600005,codec:'h264'});feedback.receive({time:now,codec:'ping'});
  const first=feedback.report();assert.equal(first.delayMs,180);assert.equal(first.frames,3);
  now+=2000;const stalled=feedback.report();assert.equal(stalled.stalledMs,2000);assert.equal(stalled.frames,0);
  const adaptive=new AdaptiveVideo(2000000,()=>now);assert.equal(adaptive.feedback(stalled),true);
  const reduced=adaptive.rate;for(let i=0;i<30;i++){now+=1000;feedback.receive({codec:'ping'});adaptive.feedback(feedback.report());}
  assert.equal(adaptive.rate,reduced);
});

test('video bitrate has an initial high RTT budget, bounded decline, and does not recover from stale reports', () => {
  let now=0;const adaptive=new AdaptiveVideo(4000000,()=>now);
  for(let i=0;i<20;i++){now+=1000;adaptive.feedback({delayMs:0,rttMs:350});}
  assert.ok(adaptive.rate>=1500000&&adaptive.rate<=2000000);
  for(let i=0;i<20;i++){now+=2100;adaptive.feedback({delayMs:200,rttMs:350});}assert.equal(adaptive.rate,500000);
  for(let i=0;i<30;i++){now+=1000;adaptive.feedback({delayMs:0,rttMs:10,frames:0,sampleAgeMs:5000});}assert.equal(adaptive.rate,500000);
  assert.equal(new AdaptiveVideo(Infinity).rate,4000000);assert.equal(new AdaptiveVideo(1).rate,500000);
});

test('a consumer that pauses without further incoming frames discards a stale H264 reference chain', () => {
  let now=0;const assembler={needKey:false},queue=new RtcFrameQueue(assembler,()=>now),frame={codec:'h264',key:true,data:Buffer.alloc(10)};
  queue.push(frame);now=200;assert.equal(queue.shift(),null);assert.equal(assembler.needKey,true);
  queue.push(frame);assert.deepEqual(queue.shift(),frame);
});

test('closing a replaced video channel does not remove its successor or another peer channel', () => {
  const manager={videos:new Map()},old=new QuicVideo(manager,{},1,7),replacement=new QuicVideo(manager,{},1,7),other=new QuicVideo(manager,{},2,7);
  manager.videos.set('1:7',replacement);manager.videos.set('2:7',other);old.close();assert.equal(manager.videos.get('1:7'),replacement);assert.equal(manager.videos.get('2:7'),other);replacement.close();other.close();
});

test('two viewers have independent bitrate controllers, source lifetimes and congestion feedback', async t => {
  const sources=[],service={native:{},authorize(){},options:{host:'127.0.0.1',videoSource(_n,_h,emit,_fail,options){const source={emit,rate:options.bitrate,closed:false,close(){this.closed=true;}};sources.push(source);return source;}},quic:{video(){return {queued:0,send(){return true;},close(){}};}}};
  const host=new VideoHost(service);t.after(()=>host.closeAll());
  const a={remote:{id:randomUUID()},quicConn:1},b={remote:{id:randomUUID()},quicConn:2};
  const first=await host.open(a,{quic:1,h264:true}),second=await host.open(b,{quic:1,h264:true});
  const slow=host.sessions.get(first.id),fast=host.sessions.get(second.id);
  // Bitrate restarts apply to running encoders. An encoder still waiting for
  // its first image is deliberately kept alive to avoid a startup retry loop.
  for(const source of sources)source.emit({codec:'h264',key:true,width:1,height:1,data:Buffer.from('first frame')});
  assert.equal(host.keep(a,first.id,{delayMs:200,rttMs:30}).bitrate,2600000);
  assert.equal(fast.adaptive.rate,4000000);assert.equal(sources[0].closed,true);assert.equal(sources[1].closed,false);
  assert.throws(()=>host.keep(b,first.id,{delayMs:0,rttMs:10}));
  slow.rtc.queued=300000;slow.adaptive.changedAt=-Infinity;sources.at(-1).emit({codec:'h264',key:true,width:1,height:1,data:Buffer.from('frame')});await Promise.resolve();assert.ok(slow.adaptive.rate<2600000);
  host.stop(a,first.id);assert.equal(host.sessions.size,1);assert.equal(host.sessions.get(second.id),fast);assert.equal(sources[1].closed,false);
});

test('JPEG fallback requests smaller compressed captures at the weak-link bitrate', async () => {
  const {captureVideo}=await import('../src/video.js');const requests=[];
  const native={capabilities:{width:1920,height:1080},async call(method,args){requests.push({method,args});return {width:640,height:360,data:Buffer.alloc(100000).toString('base64')};}};
  let source;await new Promise((resolve,reject)=>{source=captureVideo(native,false,()=>resolve(),reject,{bitrate:500000});});source.close();
  assert.deepEqual(requests,[{method:'screen',args:{maxWidth:640,quality:.35}}]);
});

test('an asynchronous QUIC drop suppresses dependent frames even during restart cooldown',async t=>{
  const sent=[];
  const transport={queued:0,send(frame){sent.push(frame);return true;},close(){}};
  let emit;
  const host=new VideoHost({native:{},authorize(){},quic:{video:()=>transport},
    options:{host:'127.0.0.1',videoSource(_native,_h264,output){emit=output;return {close(){}};}}});
  t.after(()=>host.closeAll());
  const info=await host.open({remote:{id:randomUUID()},quicConn:1},{quic:1,h264:true});
  const session=host.sessions.get(info.id);
  const key={codec:'h264',key:true}, delta={codec:'h264',key:false};
  emit(key);
  session.adaptive.changedAt=session.adaptive.now();
  transport.onSendDrop();
  emit(delta);
  assert.equal(session.generation,1);
  assert.deepEqual(sent,[key]);
  emit(key);emit(delta);
  assert.deepEqual(sent,[key,key,delta]);
});

test('QUIC reorders a single late delta without waiting on normal traffic and closes pending gaps',async()=>{
  const video=new QuicVideo({videos:new Map()},{},1,1);
  let requests=0;
  video.onNeedKey=()=>requests++;
  const send=(sequence,key=false)=>{
    const data=Buffer.alloc(17);
    data[0]=2;data[1]=+key;data[16]=sequence;
    data.writeUInt16BE(320,2);data.writeUInt16BE(240,4);
    video.receive({sequence,data});
  };
  send(1,true);send(3);send(3);send(2);send(4);
  assert.deepEqual([1,2,3,4].map(()=>video.queue.shift().data[0]),[1,2,3,4]);
  assert.equal(video.reordered,1);
  assert.equal(requests,0);
  send(6);send(7,true);
  assert.equal(video.queue.shift().data[0],7);
  send(9);
  await new Promise(resolve=>setTimeout(resolve,20));
  assert.equal(requests,1);
  assert.equal(video.gapTimeouts,1);
  send(8);send(10);
  assert.equal(video.queue.shift(),null);
  send(11,true);send(13);video.close();
  assert.equal(video.held,null);
  assert.equal(requests,1);
});

test('QUIC attaches negotiated metadata and permits one bounded repair only on a live lease',async()=>{
  const calls=[];
  const native={binaryVideo:true,async call(op,args){calls.push([op,args]);return {sequence:4,queued:0};}};
  const v=new QuicVideo({videos:new Map(),native},{},1,2);
  const frame={codec:'h264',width:320,height:240,key:true,data:Buffer.from([99])};
  v.send(frame);await Promise.resolve();
  assert.equal(calls[0][1].data.length,17);
  assert.equal(calls[0][1].data.readUInt16BE(6),0);
  v.repair=true;
  v.send({...frame,cursor:{x:300,y:32,sw:1920,sh:1080},hevc:true});await Promise.resolve();
  const bytes=calls[1][1].data;
  assert.equal(bytes.readUInt16BE(6),0x503);
  assert.deepEqual([16,18,20,22].map(i=>bytes.readUInt16BE(i)),[300,32,1920,1080]);
  assert.equal(bytes[24],99);
  v.allowRepair=()=>true;
  const missing={sequence:4,indices:[0,2]};
  v.repairKey({...missing,sequence:3});
  v.repairKey({...missing,indices:[0,1,2,3,4]});
  v.repairKey(missing);v.repairKey(missing);
  assert.deepEqual(calls.map(c=>c[0]),['video','video','repair']);
  v.allowRepair=()=>false;
  v.send(frame);await Promise.resolve();v.repairKey(missing);
  assert.equal(calls.length,4);
  v.close();
});

test('QUIC only skips ahead on rising age across multiple samples',()=>{
  const v=new QuicVideo({videos:new Map()},{},1,2), skips=[];
  v.onVideoPressure=count=>skips.push(count);
  for(const oldestMs of [30,0,12,22,20,68,0])v.observeQueue({queued:16384,oldestMs});
  assert.deepEqual(skips,[1,3]);
  v.close();
});

test('Android QUIC retries a missing key promptly without decoding broken deltas or flooding requests', t=>{
  let now=10000;
  t.mock.method(Date,'now',()=>now);
  for(const platform of ['android','darwin']){
    const video=new QuicVideo({videos:new Map()},{info:{platform}},1,3);
    let requests=0;
    video.onNeedKey=()=>requests++;
    const deliver=(sequence,key=false)=>{
      const data=Buffer.alloc(17);
      data[0]=2;data[1]=Number(key);
      data.writeUInt16BE(320,2);data.writeUInt16BE(240,4);
      video.receive({sequence,data});
    };
    deliver(0,true);
    assert.ok(video.queue.shift().key);
    deliver(2);
    assert.equal(requests,0);
    video.expireGap();
    now+=100;deliver(3);
    assert.equal(requests,1);
    now+=100;deliver(4);
    assert.equal(requests,platform==='android'?2:1);
    assert.equal(video.queue.frames.length,0);
    deliver(5,true);deliver(6);
    assert.equal(video.queue.frames.length,2);
    assert.equal(video.assembler.needKey,false);
    video.close();
  }
});

test('QUIC distinguishes quiet desktops from repeated loss even when IDRs clear needKey',()=>{
  const video=new QuicVideo({videos:new Map()}, {},1,1);
  const packet=Buffer.alloc(17);
  packet[0]=2;packet[1]=1;packet.writeUInt16BE(320,2);packet.writeUInt16BE(240,4);
  const key=sequence=>video.receive({sequence,data:packet.toString('base64')});
  for(let i=0;i<8;i++){key(i);assert.equal(video.stalled(1),false);}
  key(10);assert.equal(video.stalled(1),false);
  key(13);assert.equal(video.assembler.needKey,false);assert.equal(video.stalled(1),true);
  key(16);assert.equal(video.stalled(30),false);
  key(19);assert.equal(video.stalled(1),false);
  video.close();
});

test('native capture updates rate and requests IDR in place, with cold recovery if unanswered',async t=>{
  const commands=[], peer={remote:{id:randomUUID()},quicConn:1};
  const transport={manager:{},queued:0,send(){return true;},close(){}};
  let emit;
  const host=new VideoHost({native:{},authorize(){},quic:{video:()=>transport},
    options:{host:'127.0.0.1',videoSource(_native,_h264,output){
      emit=output;return {command(value){commands.push(value);return true;},close(){}};
    }}});
  t.after(()=>host.closeAll());
  const {id}=await host.open(peer,{quic:1,h264:true});
  const session=host.sessions.get(id);
  const key={codec:'h264',key:true,width:2,height:2,data:Buffer.alloc(1)};
  emit(key);
  session.adaptive.set(5000000);host.keep(peer,id,{});
  assert.deepEqual(commands,[5000000]);
  session.keyAt=Date.now()-400;host.keep(peer,id,{needKey:true});
  assert.deepEqual(commands,[5000000,0]);
  emit(key);
  session.adaptive.changedAt=-Infinity; // Outside the rate-change cooldown.
  session.keyAt=Date.now()-400;host.keep(peer,id,{needKey:true});
  assert.deepEqual(commands,[5000000,0,3300000,0]);
  assert.equal(session.generation,1);
  session.keyAt=0;host.keep(peer,id,{needKey:true});
  assert.equal(session.generation,2);
  emit(key);
  session.adaptive.set(500000);host.keep(peer,id,{});
  assert.equal(session.generation,3);
});

test('binary QUIC sends the original payload and a separate header and classifies native congestion',async()=>{
  const seen=[],drops=[];
  const native={binaryVideo:true,enqueueVideoParts(){},async call(op,args){
    seen.push(args);
    if (seen.length===2) throw Error('video congested');
    return {queued:args.data.length+16};
  }};
  const video=new QuicVideo({videos:new Map(),native},{},1,3);
  video.onSendDrop=reason=>drops.push(reason);
  const data=Buffer.alloc(800,1);
  video.send({codec:'h264',key:true,width:1920,height:1080,data,time:1234});
  video.send({codec:'h264',key:false,width:1920,height:1080,data,time:1235});
  assert.equal(video.queued,816);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(seen[0].data,data);
  assert.equal(seen[0].header.toString('hex'),'020107800438000000000000000004d2');
  assert.equal(video.queued,0);
  assert.deepEqual(drops,['congestedNative']);
  video.close();
});

test('a previous partially sent picture signals pressure before the two-frame queue rejects',async()=>{
  const bytes=[8192,12000,16000];
  const native={binaryVideo:true,async call(_,args){return {queued:args.data.length+bytes.shift()};}};
  const video=new QuicVideo({videos:new Map(),native},{},1,3);
  let pressure=0;
  video.onVideoPressure=()=>pressure++;
  const send=()=>video.send({codec:'h264',key:false,width:1920,height:1080,data:Buffer.alloc(40000)});
  send(); await Promise.resolve();
  assert.equal(pressure,0);
  send(); await Promise.resolve();
  assert.equal(pressure,1);
  send(); video.close(); await Promise.resolve();
  assert.equal(pressure,1);
});

test('a burst of video frames is admitted in order without counting the latest IDR as backlog',async()=>{
  const seen=[], releases=[];
  const manager={videos:new Map(),native:{call(_,args){
    const data=Buffer.from(args.data,'base64');
    seen.push(data[16]);
    return new Promise(resolve=>releases.push(()=>resolve({queued:data.length})));
  }}};
  const video=new QuicVideo(manager,{},1,3);
  const send=i=>video.send({codec:'h264',key:i===0,width:10,height:10,data:Buffer.alloc(100,i)});
  for(let i=0;i<7;i++)assert.equal(send(i),true);
  assert.deepEqual(seen,[0]);
  assert.equal(video.queued,6*116);
  for(let i=0;i<7;i++){releases.shift()();await Promise.resolve();}
  assert.deepEqual(seen,[0,1,2,3,4,5,6]);
  assert.equal(video.queued,0);
  send(0);send(1);video.close();releases.shift()();await Promise.resolve();
  assert.equal(seen.length,8);
});
