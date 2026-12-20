import test from 'node:test';
import assert from 'node:assert/strict';
import {EventEmitter} from 'node:events';
import {randomUUID} from 'node:crypto';
import {mkdtemp,mkdir,rm} from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {Service} from '../src/service.js';
import {newToken} from '../src/identity.js';
import {edgePush,virtualScreen} from '../src/external.js';

const pause=ms=>new Promise(resolve=>setTimeout(resolve,ms));
async function until(check,label='condition'){const end=Date.now()+8000;while(!check()){if(Date.now()>end)throw Error('external device '+label+' timed out');await pause(10);}}
// The Bluetooth peripheral is simulated: `hosts` is what the adapter reports.
class Native extends EventEmitter {
  capabilities={host:true,input:true,screen:true,clipboard:true,relativeInput:true,width:1000,height:600};calls=[];hosts=[];sent=[];
  async start(){} close(){}
  async call(method,args){
    this.calls.push({method,args});
    if(method==='capabilities')return this.capabilities;
    if(method==='clipboardGet')return {text:'',files:[]};
    if(method==='hid-status')return {adapterPresent:true,peripheralSupported:true,hidServiceReady:true,advertising:true,hosts:this.hosts.map(host=>({...host}))};
    if(method==='hid-send'){if(!this.hosts.some(host=>host.id===args.host&&host.hostConnected))throw Error('link lost');this.sent.push(...args.reports);return {};}
    return {};
  }
}
const phone=()=>({id:'tablet-radio',hostConnected:true,reportSubscribed:true,bonded:true,ready:true});
async function group(t,names=['Master','Second','Third']){
  const directory=await mkdtemp(path.join(os.tmpdir(),'lanlink-external-')),token=newToken(),all=[];
  t.after(async()=>{await Promise.all(all.map(service=>service.close()));await rm(directory,{recursive:true,force:true});});
  for(const name of names){
    const dir=path.join(directory,name);await mkdir(dir);
    const service=new Service({id:randomUUID(),name,token,edges:{},dwell:0,permissions:{input:true,screen:true,clipboard:true}},dir,new Native(),{host:'127.0.0.1',port:0,noDiscovery:true,noQuic:true});
    all.push(service);await service.start();
  }
  for(let i=0;i<all.length;i++)for(let j=i+1;j<all.length;j++)await all[i].connect('127.0.0.1',all[j].port);
  await until(()=>all.every(service=>service.peers.size===all.length-1&&[...service.peers.values()].every(peer=>peer.info)),'connect');
  await all[0].settings({masterId:all[0].config.id});
  await until(()=>all.every(service=>service.state().masterId===all[0].config.id),'master');
  return all;
}
async function add(requester,master,name='客厅平板'){
  const started=await requester.externals.addStart();
  assert.equal(started.host,master.config.id);assert.equal(started.hostName,'Master');assert.ok(started.name);
  assert.deepEqual(await requester.externals.addStatus(started.requestId),{detected:false,count:0});
  master.native.hosts.push(phone());
  assert.deepEqual(await requester.externals.addStatus(started.requestId),{detected:true,count:1});
  const added=await requester.externals.addFinish(started.requestId,name);
  assert.equal(added.name,name);assert.equal(requester.externals.addNotice(),null);
  return added.id;
}
const visible=(service,id)=>service.state().externalDevices.find(device=>device.id===id);

test('any member adds a Bluetooth device through the master; every member lists it with its computer',async t=>{
  const all=await group(t),[master,second,third]=all;
  const id=await add(second,master);
  await until(()=>all.every(service=>visible(service,id)?.connected),'announce');
  for(const service of all){
    const device=visible(service,id),layout=service.state().layoutDevices.find(entry=>entry.id===id);
    assert.deepEqual({name:device.name,host:device.host,hostName:device.hostName,local:device.local,online:device.online},{name:'客厅平板',host:master.config.id,hostName:'Master',local:service===master,online:true});
    assert.deepEqual(layout,{id,name:'客厅平板',platform:'bluetooth',online:true,external:true,host:master.config.id});
    assert.equal(service.state().masterDevices.some(entry=>entry.id===id),false,'a Bluetooth device can never be the master');
  }
  // The shared canvas accepts it from a member that does not hold the Bluetooth link.
  await third.settings({layoutPositions:{[master.config.id]:{x:0,y:0},[id]:{x:1,y:0}}});
  await until(()=>all.every(service=>service.state().layout.positions[id]?.x===1),'layout');
  assert.equal(master.state().reachableEdges.right,id);
  // Its radio drops: it stays listed, but is offline and no longer an edge target.
  master.native.hosts[0].hostConnected=false;await master.inputTransport.refresh();master.externals.publish();
  await until(()=>all.every(service=>visible(service,id)?.online===false),'offline');
  assert.equal(master.state().reachableEdges.right,undefined);
  // Removal is requested by another member and performed by the computer holding the link.
  await third.externals.remove(id);
  await until(()=>all.every(service=>!visible(service,id)&&!service.state().layout.positions[id]&&!service.state().layoutDevices.some(entry=>entry.id===id)),'removal');
});

test('pairing refuses ambiguity, foreign requests and devices that are already bound',async t=>{
  const [master,second,third]=await group(t);
  const started=await second.externals.addStart();
  await assert.rejects(second.externals.addFinish(started.requestId,'x'),/尚未检测到新的蓝牙连接/);
  await assert.rejects(third.getPeer(master.config.id).request('external-pair-status',{requestId:started.requestId}),/添加请求已结束/);
  master.native.hosts.push(phone(),{...phone(),id:'second-radio'});
  await assert.rejects(second.externals.addFinish(started.requestId,'x'),/多个尚未绑定/);
  master.native.hosts.pop();
  const {id}=await second.externals.addFinish(started.requestId,'  ');
  assert.equal(master.externals.get(id).name,'蓝牙设备','a blank name falls back to a readable label');
  const again=await third.externals.addStart();
  assert.deepEqual(await third.externals.addStatus(again.requestId),{detected:false,count:0},'the bound device is not offered again');
  third.externals.addCancel(again.requestId);
  await assert.rejects(third.externals.addStatus(again.requestId),/添加请求已结束/);
  await assert.rejects(second.externals.remove(randomUUID()),/不存在/);
});

test('the master crosses onto its Bluetooth device and a deliberate push past the border returns',async t=>{
  const [master]=await group(t,['Master','Second']);
  const id=await add(master,master);
  await master.settings({layoutPositions:{[master.config.id]:{x:0,y:0},[id]:{x:1,y:0}}});
  await master.inputTransport.refresh();
  master.edge.cooldown=0;master.edge.waitingForLeave=false;master.native.sent.length=0;
  await master.nativeEvent({type:'cursor',x:999,y:300,width:1000,height:600});
  assert.equal(master.active,id);assert.equal(master.activeSession.transport,'bluetooth');assert.equal(master.activeSession.virtual,true);
  const homing=master.native.sent.filter(report=>report[0]===1&&report[1][1]===129);
  assert.equal(homing.length,24,'entering across the right edge parks the device cursor against its left border');
  master.native.sent.length=0;
  await master.nativeEvent({type:'input',kind:'key',code:'KeyA',down:true});
  await master.nativeEvent({type:'input',kind:'key',code:'KeyA',down:false});
  assert.deepEqual(master.native.sent.map(report=>report[1][2]),[4,0]);
  // Reaching the nominal border is not enough; cursor acceleration makes it inexact.
  master.edge.cooldown=0;
  await master.nativeEvent({type:'input',kind:'move',dx:-200,dy:0});
  await master.checkReturnEdge();assert.equal(master.active,id);assert.equal(master.position.x,0);
  await master.nativeEvent({type:'input',kind:'move',dx:0,dy:40});
  assert.ok(master.activeSession.push>0,'sliding along the border keeps the accumulated push');
  await master.nativeEvent({type:'input',kind:'move',dx:-edgePush,dy:0});
  master.edge.cooldown=0;master.edge.waitingForLeave=false;
  await master.checkReturnEdge();await until(()=>!master.returning&&!master.switching,'return');
  assert.equal(master.active,null);
  const last=master.native.sent.slice(-2);
  assert.deepEqual(last,[[1,[0,0,0,0]],[2,[0,0,0,0,0,0,0,0]]],'leaving releases every key and button on the device');
  assert.equal(virtualScreen.width,1920);
});

test('after the master changes, the new master reaches the device through the computer that holds its link',async t=>{
  const all=await group(t),[host,second,third]=all;
  const id=await add(host,host);
  await until(()=>all.every(service=>visible(service,id)?.connected),'announce');
  await second.settings({masterId:second.config.id,layoutPositions:{[second.config.id]:{x:0,y:0},[id]:{x:1,y:0}}});
  await until(()=>all.every(service=>service.state().masterId===second.config.id&&service.state().layout.positions[id]),'new master');
  assert.equal(visible(second,id).host,host.config.id,'the device stays bound to the computer it paired with');
  second.edge.cooldown=0;second.edge.waitingForLeave=false;host.native.sent.length=0;
  await second.nativeEvent({type:'cursor',x:999,y:300,width:1000,height:600});
  assert.equal(second.active,id);assert.equal(second.activeSession.transport,'relay');assert.equal(second.activeSession.hostId,host.config.id);
  assert.equal(host.owner,null,'relaying does not hand the host computer itself to the controller');
  assert.equal(host.native.sent.filter(report=>report[1][1]===129).length,24);
  host.native.sent.length=0;
  await second.nativeEvent({type:'input',kind:'button',button:0,down:true});
  await second.nativeEvent({type:'input',kind:'move',dx:30,dy:-4});
  await second.nativeEvent({type:'input',kind:'button',button:0,down:false});
  await until(()=>host.native.sent.length>=3,'relayed reports');
  assert.deepEqual(host.native.sent,[[1,[1,0,0,0]],[1,[1,30,252,0]],[1,[0,0,0,0]]]);
  // Only the controller that holds the lease may drive the device.
  await assert.rejects(third.getPeer(host.config.id).request('external-acquire',{id,session:randomUUID()}),/CONTROL_CONFLICT/);
  await assert.rejects(third.getPeer(host.config.id).request('external-input',{id,session:second.activeSession.edgeSession,input:{kind:'key',code:'KeyA',down:true}}),/请先取得控制权/);
  await assert.rejects(host.switchTo(id,'right',true),/CONTROL_CONFLICT/);
  await second.tick();assert.equal(second.active,id,'the relay lease renews through the host');
  // The Bluetooth link drops: the host ends the relay and the controller comes home.
  host.native.hosts[0].hostConnected=false;await host.inputTransport.refresh();
  await second.nativeEvent({type:'input',kind:'key',code:'KeyB',down:true});
  await until(()=>second.active===null&&!second.returning,'link loss');
  assert.equal(host.externals.relays.size,0);
  await until(()=>visible(second,id)?.online===false,'offline state');
  await assert.rejects(second.switchTo(id,'right',true),/BLUETOOTH_NOT_READY/);
  // With its computer gone the device cannot be driven at all.
  host.native.hosts[0].hostConnected=true;await host.inputTransport.refresh();host.externals.publish();
  await until(()=>visible(second,id)?.online===true,'online again');
  await host.close();all.shift();
  await until(()=>!second.peers.has(host.config.id),'host offline');
  const offline=visible(second,id);
  assert.deepEqual({hostOnline:offline.hostOnline,online:offline.online,name:offline.name},{hostOnline:false,online:false,name:'客厅平板'});
  assert.equal(second.state().reachableEdges.right,undefined);
  await assert.rejects(second.switchTo(id,'right',true),/不在线/);
  await assert.rejects(second.externals.remove(id),/不在线/);
});

test('a relayed session ends when its controller disconnects and honours a revoked grant',async t=>{
  const all=await group(t),[host,second]=all;
  const id=await add(host,host);
  await until(()=>visible(second,id)?.connected,'announce');
  await second.settings({masterId:second.config.id});
  await until(()=>host.state().masterId===second.config.id,'master');
  await second.switchTo(id,'right',true);
  assert.equal(host.externals.busy(id),true);assert.deepEqual(second.position,{x:.5,y:.5},'a session started from the menu begins mid-screen');
  await host.setConsent(second.config.id,{input:false});
  await assert.rejects(host.getPeer(second.config.id)&&second.getPeer(host.config.id).request('external-keep',{id,session:second.activeSession.edgeSession}),/CONSENT_DENIED/);
  await second.tick();await until(()=>second.active===null,'revoked');
  await host.setConsent(second.config.id,{input:true});
  await second.switchTo(id,'right',true);assert.equal(host.externals.busy(id),true);
  await second.close();all.splice(all.indexOf(second),1);
  await until(()=>host.externals.relays.size===0,'controller gone');
  assert.deepEqual(host.native.sent.slice(-2),[[1,[0,0,0,0]],[2,[0,0,0,0,0,0,0,0]]]);
});

test('a member that joins while the Bluetooth computer is offline still learns the device from others',async t=>{
  const all=await group(t),[host,second,third]=all;
  const id=await add(host,host);
  await until(()=>visible(second,id)&&visible(third,id),'announce');
  // Third forgets what it learned, and the computer holding the link goes away.
  await third.close();third.config.externalDevices={};
  await host.close();
  const directory=third.dir,fresh=new Service(third.config,directory,new Native(),{host:'127.0.0.1',port:0,noDiscovery:true,noQuic:true});
  all.splice(0,all.length,second,fresh);await fresh.start();await fresh.connect('127.0.0.1',second.port);
  await until(()=>visible(fresh,id),'hint');
  assert.deepEqual({host:visible(fresh,id).host,online:visible(fresh,id).online},{host:host.config.id,online:false});
});

test('local game guards live edges, leaves manual control available and respects opt-out',async t=>{
  const [master,target]=await group(t,['Master','Target']);
  await master.settings({layoutPositions:{[master.config.id]:{x:0,y:0},[target.config.id]:{x:1,y:0}}});
  const sample=(x,gameActive)=>master.nativeEvent({type:'cursor',gameActive,x,y:300,width:1000,height:600});
  master.edge.cooldown=0;master.edge.waitingForLeave=false;
  await sample(500,true);await sample(999,true);
  assert.equal(master.active,null);
  assert.equal(master.edge.progress,null);
  await sample(999,false);
  assert.equal(master.active,null);
  await sample(500,false);await sample(999,false);
  assert.equal(master.active,target.config.id);
  assert.equal(master.activeSession.game,false,'ordinary foreground does not lock by default');
  await master.returnLocal();
  await sample(500,true);
  await master.switchTo(target.config.id);
  assert.equal(master.activeSession.game,false,'a game on the controller does not pin another desktop');
  await master.returnLocal();
  await master.settings({gameMode:false});
  master.edge.cooldown=0;
  await sample(500,true);await sample(999,true);
  assert.equal(master.active,target.config.id);
  assert.equal(master.state().gameMode,false);
});

test('game mode sends raw distance, pins the session to its target and uses a faster motion floor',async t=>{
  const [master,target]=await group(t,['Master','Target']);
  assert.equal(master.state().gameMode,true);
  const notices=[];
  for(const device of [master,target])device.on('edge-feedback',event=>{if(event.phase==='game')notices.push(device.config.id);});
  const sample=(device,gameActive,x=500)=>device.nativeEvent({type:'cursor',gameActive,x,y:300,width:1000,height:600});
  await sample(master,true,999);
  await sample(master,true,999);
  assert.equal(master.active,null);
  assert.deepEqual(notices,[master.config.id]);
  await sample(master,false,999);
  assert.equal(master.active,null,'leave the edge before rearming');
  await sample(master,false);
  await sample(target,true);
  await master.settings({layoutPositions:{[master.config.id]:{x:0,y:0},[target.config.id]:{x:1,y:0}}});
  assert.equal(master.state().gameMode,true);assert.equal(target.identity().capabilities.gameMode,1);
  master.edge.cooldown=0;master.edge.waitingForLeave=false;
  await master.nativeEvent({type:'cursor',x:999,y:300,width:1000,height:600});
  assert.equal(master.active,target.config.id);assert.equal(target.owner.game,true);assert.equal(master.activeSession.game,true);
  assert.equal(master.getPeer(target.config.id).inputScheduler.pacing.floor,1);
  target.native.calls.length=0;
  await master.nativeEvent({type:'input',kind:'move',dx:-4000,dy:12});
  const injected=target.native.calls.filter(call=>call.method==='input'||call.method==='inputBatch').flatMap(call=>call.args.inputs||[call.args]);
  assert.deepEqual(injected,[{kind:'relative',dx:-4000,dy:12}],'a pointer-locked game receives distance, not a clamped position');
  master.edge.cooldown=0;master.edge.waitingForLeave=false;
  await master.checkReturnEdge();await pause(30);
  assert.equal(master.active,target.config.id,'pushing against the entry edge does not leave a game session');
  assert.deepEqual(notices,[master.config.id,target.config.id]);
  await sample(target,false);
  await until(()=>master.activeSession.game===false,'target left game');
  assert.equal(master.active,target.config.id);
  await pause(40);await sample(target,true);
  await until(()=>master.activeSession.game===true,'target entered a game during control');
  await master.settings({gameMode:false});assert.equal(master.active,target.config.id);
  assert.equal(target.owner.game,false);assert.equal(master.getPeer(target.config.id).inputScheduler.pacing.floor,4);
  target.native.calls.length=0;
  await master.nativeEvent({type:'input',kind:'move',dx:10,dy:0});
  assert.equal(target.native.calls.find(call=>call.method==='input').args.kind,'move');
});

test('one stalled renewal on a live connection keeps the session; a second one ends it',async t=>{
  const [master,target]=await group(t,['Master','Target']);
  await master.switchTo(target.config.id,'right',true);
  const peer=master.getPeer(target.config.id),request=peer.request;let stalled=true;
  peer.request=(method,...args)=>method==='keepControl'&&stalled?Promise.reject(Error('设备响应超时')):request(method,...args);
  await Promise.all([master.tick(),master.tick()]);
  assert.equal(master.active,target.config.id,'overlapping ticks count a shared stall once');
  assert.ok(master.native.calls.some(call=>call.method==='heartbeat'),'local capture stays leased across the stall');
  stalled=false;await master.tick();assert.equal(master.activeSession.leaseMisses,0);
  stalled=true;await master.tick();assert.equal(master.active,target.config.id);
  master.activeSession.leaseMissAt=0;await master.tick();
  assert.equal(master.active,null,'a renewal that keeps failing ends control');
  await master.switchTo(target.config.id,'right',true);
  master.getPeer(target.config.id).request=(method,...args)=>method==='keepControl'?Promise.reject(Error('请先取得控制权')):request(method,...args);
  await master.tick();assert.equal(master.active,null,'a lease the target no longer holds is never tolerated');
});
