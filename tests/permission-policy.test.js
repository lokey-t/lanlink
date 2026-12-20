import test from 'node:test';
import assert from 'node:assert/strict';
import { Consent } from '../src/consent.js';
import { features,required,requirements,checkReport,migratePermissions,permissions,peerAllows,legacyPlaybackBlocked,labels } from '../src/permission-policy.js';

test('every feature checks exactly its declared capabilities and fails closed on missing information',()=>{
  assert.deepEqual(required('remoteDesktop'),['input','screen','audio']);
  assert.deepEqual(required('audioSharing'),['audio']);
  assert.deepEqual(required('microphone'),['microphone']);
  assert.deepEqual(permissions.slice(4),['audio','microphone']);
  assert.deepEqual(permissions.slice(4).map(k=>labels[k]),['扬声器转发','麦克风接管']);
  assert.throws(()=>requirements(['playback']));
  assert.deepEqual(required('touchpad'),['input']);
  for (const feature of Object.keys(features)) {
    const keys=required(feature);
    assert.deepEqual(requirements(keys),keys);
    for (const key of permissions) {
      const report={permissions:Object.fromEntries(permissions.map(k=>[k,{appEnabled:true,systemGranted:true,peerAllowed:k!==key}]))};
      const expected=keys.includes(key)?1:0;
      assert.equal(checkReport(report,keys).denied.length,expected,feature+' '+key);
      for(const flag of ['systemGranted','appEnabled','supported']) {
        report.permissions[key]={[flag]:false,peerAllowed:true,...(flag!=='appEnabled'?{appEnabled:true}:{}),...(flag!=='systemGranted'?{systemGranted:true}:{})};
        assert.equal(checkReport(report,keys).missing.length,expected);
      }
      delete report.permissions[key];
      assert.equal(checkReport(report,keys).missing.length,expected);
    }
  }
  assert.throws(()=>required('constructor'));
  assert.throws(()=>requirements(['input','bogus']));
  assert.equal(peerAllows({},'peer','microphone'),false);
  assert.equal(peerAllows({},'peer','bogus'),false);
});

test('legacy migration is group scoped, idempotent and retains mixed audio permissions and old revoke-all',()=>{
  const config={permissions:{audio:false},deviceGrants:{a:{input:true,screen:false,playback:false},
    b:{input:false,screen:false,clipboard:false,shutdown:false}},audioSharing:{group:'g',rev:23,daily:{out:'a'},
      grants:{a:{manage:false,listen:true,microphone:true},c:{manage:true,listen:false,microphone:false}}}};
  migratePermissions(config,'g');
  const c=new Consent(config.deviceGrants);
  assert.equal(config.permissions.audio,false);
  assert.equal(c.allowed('a','audio'),false);
  assert.equal(legacyPlaybackBlocked(config,'g','a'),true);
  assert.equal(legacyPlaybackBlocked(config,'new','a'),false);
  assert.equal(c.allowed('a','microphone'),true);
  assert.equal(c.allowed('a','clipboard'),false);
  assert.equal(c.allowed('c','input'),true);
  assert.equal(legacyPlaybackBlocked(config,'g','c'),true);
  assert.equal(c.allowed('c','audio'),true);
  for(const key of permissions)assert.equal(c.allowed('b',key),false);
  assert.deepEqual(config.audioSharing,{group:'g',rev:23,daily:{out:'a'}});
  const saved=structuredClone(config);
  migratePermissions(config,'g');assert.deepEqual(config,saved);
  const other={deviceGrants:{},audioSharing:{group:'old',grants:{a:{microphone:true}}}};
  migratePermissions(other,'new');assert.equal(peerAllows(other.deviceGrants,'a','microphone'),false);
});

test('approving one request preserves other denials even if the client sends extra checkboxes',()=>{
  const c=new Consent({p:{audio:false,playback:false,microphone:true,input:false,screen:false}});
  c.request('p','Peer',1,['input']);
  c.decide('p',c.list(2)[0].requestId,true,{input:true,screen:true,playback:true,audio:true},3);
  assert.equal(c.allowed('p','input'),true);
  assert.equal(c.allowed('p','screen'),false);
  assert.equal(c.allowed('p','audio'),false);
  assert.equal(c.allowed('p','playback'),false);
  assert.equal(c.allowed('p','microphone'),true);
});
