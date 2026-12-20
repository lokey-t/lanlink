import test from 'node:test';
import assert from 'node:assert/strict';
import {Service} from '../src/service.js';
import {EdgeSwitch} from '../src/edge.js';
import {AdbManager} from '../src/adb.js';
import {createActions} from '../src/actions.js';

test('phone controls require active ownership and forward only known operations',async()=>{
  const calls=[];
  const peer={info:{capabilities:{remoteDisplay:1}},request:async(method,args)=>calls.push({method,args})};
  const service={active:'phone',getPeer:()=>peer};
  const call=createActions(service);
  for(const operation of ['lock','volume-up','volume-down','panel','shake']){
    await call('remote-display',{id:'phone',operation,extra:true});
    assert.deepEqual(calls.at(-1),{method:'remote-display',args:{operation}});
  }
  service.active=null;
  await assert.rejects(call('remote-display',{id:'phone',operation:'lock'}));
  service.active='phone';
  await assert.rejects(call('remote-display',{id:'phone',operation:'invalid'}));
  await assert.rejects(call('remote-display',{id:'phone',operation:'keep-bright',enabled:'false'}));
  assert.equal(calls.length,5);
  for(const enabled of [true,false]){
    await call('remote-display',{id:'phone',operation:'keep-bright',enabled,extra:true});
    assert.deepEqual(calls.at(-1).args,{operation:'keep-bright',enabled});
  }
});

test('shake only targets a verified emulator and restores its previous acceleration on exit',async()=>{
  for(const interrupted of [false,true]){
    const peer={},events=[];
    const service={active:'phone',getPeer:()=>peer,links:{verifyUsb:async(id,s)=>s==='emulator-5586'}};
    const adb=new AdbManager(service,{locate:async()=>'adb',wait:async()=>{if(interrupted)service.active=null;}});
    adb.command=async(_,args)=>{
      if(args[0]==='devices')return 'List of devices attached\nemulator-5554 device\nemulator-5586 device\n';
      assert.equal(args[1],'emulator-5586');
      if(args[4]==='get')return 'acceleration = 1:2:3\nOK\n';
      events.push(args.at(-1));return 'OK\n';
    };
    if(interrupted)await assert.rejects(adb.shakeEmulator('phone',peer));
    else await adb.shakeEmulator('phone',peer);
    assert.equal(events.length,interrupted?2:7);
    assert.equal(events.at(-1),'1:2:3');
  }
});

test('shake availability requires a verified sensor and probing never changes it',async()=>{
  const peer={info:{capabilities:{remoteDisplay:1}},request:async()=>({tools:true,emulator:true})};
  const service={active:'phone',getPeer:()=>peer,links:{verifyUsb:async()=>true}};
  const adb=service.adb=new AdbManager(service,{locate:async()=>'adb'});
  const calls=[];
  adb.command=async(_,args)=>{
    calls.push(args);
    return args[0]==='devices'?'emulator-5586 device\n':'acceleration = 0:0:9.81\nOK\n';
  };
  const call=createActions(service);
  for(let i=0;i<2;i++)assert.equal((await call('remote-display',{id:'phone',operation:'status'})).shakeSupported,true);
  assert.equal(calls.length,2);
  assert.equal(calls[1][4],'get');
  service.links.verifyUsb=async()=>false;
  assert.equal(await adb.supportsShake('phone',{}),false);
});

test('remote docking wins over zero-delay edge switching only in the reserved segment',async()=>{
  const service=Object.create(Service.prototype);
  service.edge=new EdgeSwitch();
  service.syncLocalGame=()=>{};
  let attempts=0;
  service.isEdgeMaster=()=>{attempts++;return false;};
  const cursor=y=>service.nativeEvent({type:'cursor',x:0,y,width:1920,height:1080});
  const call=createActions(service);
  const reserve=args=>call('remote-dock',{id:'remote',...args});
  await reserve({dragging:true});
  await cursor(900);
  assert.equal(attempts,0);
  await reserve({rect:{left:0,top:100,right:14,bottom:420}});
  service.edge.candidate='left:peer';
  service.edge.progress={edge:'left',progress:0.8};
  await cursor(300);
  assert.equal(service.edge.candidate,null);
  assert.equal(service.edge.progress,null);
  assert.equal(attempts,0);
  await cursor(900);
  assert.equal(attempts,1);
  service.remoteDocks.get('remote').until=0;
  await cursor(300);
  assert.equal(attempts,2);
  await reserve({rect:{left:0,top:100,right:14,bottom:420}});
  await reserve({});
  await cursor(300);
  assert.equal(attempts,3);
});

test('a negotiated click validates the entire gesture before ordered native input',async()=>{
  const calls=[],peer={remote:{id:'phone'}};
  const service=Object.assign(Object.create(Service.prototype),{
    group:{excluded:()=>false},currentPeer:()=>true,authorize(){},edge:new EdgeSwitch(),
    cancelEdgeFeedback(){},native:{call(method,args){calls.push(args);}}
  });
  const tap={kind:'click',button:0,x:.2,y:.6};
  await assert.rejects(service.handle(peer,'input',tap));
  service.owner={id:'phone',until:Date.now()+4000};
  await assert.rejects(service.handle(peer,'input',{...tap,y:2}));
  await assert.rejects(service.handle(peer,'input',{...tap,button:4}));
  assert.deepEqual(calls,[]);
  await service.handle(peer,'input',tap);
  assert.deepEqual(calls,[{kind:'move',x:.2,y:.6},{kind:'button',button:0,down:true},{kind:'button',button:0,down:false}]);
});
