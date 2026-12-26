import test from 'node:test';
import assert from 'node:assert/strict';
import {keepAliveChecks,keepAliveState,peerAllows,permissions} from '../src/permission-policy.js';
import {groupPermissions} from '../src/permissions.js';

const complete=Object.fromEntries(keepAliveChecks.map(key=>[key,true]));
test('background readiness is a local check and cannot become a peer grant',()=>{
  assert.equal(permissions.includes('keepAlive'),false);
  assert.equal(peerAllows({phone:{keepAlive:true}},'phone','keepAlive'),false);
  for(const platform of ['win32','darwin']){
    assert.deepEqual(keepAliveState(platform),{version:1,required:false,ready:true,status:'保活已完成'});
  }
  for(const platform of [undefined,'','android','other']){
    for(const state of [undefined,{version:1,ready:true},{version:2,checks:complete},{required:false}]){
      assert.equal(keepAliveState(platform,state).ready,false);
    }
  }
});

test('Android readiness ignores missing or failed boot verification from older reports',()=>{
  assert.deepEqual(keepAliveChecks,['enabled','foreground','notification','battery','background','recovery','channel']);
  for(const checks of [complete,{...complete,boot:false}]){
    assert.equal(keepAliveState('android',{version:1,ready:false,checks}).status,'保活正常');
  }
});

test('Android requires positive evidence for every check and immediately reflects revocations',()=>{
  const state={version:1,checks:{...complete},ready:true};
  for(const key of keepAliveChecks){
    for(const invalid of [false,0,1,'true',null,undefined]){
      state.checks[key]=invalid;
      assert.equal(keepAliveState('android',state).ready,false,key);
    }
    delete state.checks[key];
    assert.equal(keepAliveState('android',state).ready,false,key);
    state.checks[key]=true;
    assert.equal(keepAliveState('android',state).status,'保活正常');
  }
});

test('group permission rows drop stale Android readiness when offline and exempt desktops',async()=>{
  const reports={phone:{version:1,keepAlive:{version:1,checks:{...complete}}}};
  const service={config:{id:'self',name:'self',permissions:{},deviceGrants:{}},native:{capabilities:{}},
    consent:{allowed:()=>false},group:{data:{members:{phone:{platform:'android'},mac:{platform:'darwin'}}},excluded:()=>false},
    peers:new Map([['phone',{info:{platform:'android'},request:async()=>reports.phone}]]),refreshCapabilities:async()=>{}};
  const device=async id=>(await groupPermissions(service)).devices.find(d=>d.id===id);
  assert.equal((await device('mac')).keepAlive.ready,true);
  const phone=await device('phone');
  assert.equal(phone.keepAlive.ready,true);
  assert.ok(!phone.permissions.some(row=>row.key==='keepAlive'));
  reports.phone.version=2;
  assert.equal((await device('phone')).keepAlive.ready,false);
  reports.phone.version=1;
  reports.phone.keepAlive.checks.notification=false;
  assert.equal((await device('phone')).keepAlive.ready,false);
  service.peers.clear();
  assert.equal((await device('phone')).keepAlive.status,'保活状态未知');
});
