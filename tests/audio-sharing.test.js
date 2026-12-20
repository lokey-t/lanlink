import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { mkdtemp,mkdir,readFile,rm } from 'node:fs/promises';
import { randomUUID } from 'node:crypto';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { spawn } from 'node:child_process';
import { createActions } from '../src/actions.js';
import { Service } from '../src/service.js';
import { newToken,saveConfig } from '../src/identity.js';
import { serveAudio,playAudio } from '../src/stream-audio.js';
import { AudioEngine } from '../src/audio-engine.js';

class Native extends EventEmitter {
  capabilities={host:true,input:true,screen:true};
  async start(){} async call(){return {}} close(){}
}
async function until(check) {
  for(let i=0;i<300;i++){if(check())return;await delay(20);}
  assert.fail('Timed out: '+check);
}
const id=s=>s.config.id;
const row=(s,o=s)=>s.audioSharing.state().find(d=>d.id===id(o));
const route=(s,o,kind,target)=>{const {rev,controller}=row(s,o);return s.audioSharing.change({owner:id(o),kind,target:target==='follow'?target:id(target),rev,controller});};
const allow=(s,p,grant,enabled=true)=>s.audioSharing.change({owner:id(s),target:id(p),grant,enabled});
async function setup(t,testing=true){
  const dir=await mkdtemp(path.join(tmpdir(),'lanlink-audio-')), token=newToken(),list=[];
  t.after(async()=>{await Promise.all(list.map(s=>s.close()));await rm(dir,{recursive:true,force:true});});
  for(const name of ['A','B','C']){
    const folder=path.join(dir,name);await mkdir(folder);
    const s=new Service({name,id:randomUUID(),token,permissions:{input:true,screen:true},edges:{}},folder,new Native(),{host:'127.0.0.1',port:0,noDiscovery:true,noQuic:true});
    s.received={mic:0,out:0};s.errors=[];
    // Real media sockets, handshake, packetization and subprocess lifecycle.
    // No system sound or user microphone is opened during the tests.
    const open=(capture,kind)=>{
      const sample=kind==='mic'?29:73;
      // Leave 3 ms of silence at each speaker packet edge for the recovery ramp.
      const fill=kind==='out'?'buf.fill(73,576,3264)':'buf.fill(29)';
      if(capture)return spawn(process.execPath,['-e','const buf=Buffer.alloc(3840);'+fill+';setInterval(()=>process.stdout.write(buf),20)'],{windowsHide:true});
      const player=spawn(process.execPath,['-e','process.stdin.pipe(process.stdout)'],{windowsHide:true});
      const expected=kind==='out'?Buffer.alloc(3840).fill(sample,576,3264):Buffer.alloc(3840,sample);
      let offset=0;
      player.stdout.on('data',b=>{
        for(const byte of b)if(byte!==expected[offset++%3840])s.errors.push(kind);
        s.received[kind]+=b.length;
      });
      return player;
    };
    const engine=new AudioEngine();
    s.audioSharing.io={saveConfig,audioAvailable:()=>true,serveAudio:(...args)=>serveAudio(...args,open,engine),playAudio:(...args)=>playAudio(...args,open,engine)};
    if(testing)s.audioSharing.setMicrophoneTesting(true);
    list.push(s);await s.start();
  }
  for(const [i,a] of list.entries())for(const b of list.slice(i+1))a.connect('127.0.0.1',b.port);
  await until(()=>list.every(s=>list.every(o=>row(s,o)?.ready)));
  return list;
}

test('normal mode ignores saved mic routes, remote prompts and capture while speakers still work',async t=>{
  const [a,b]=await setup(t,false);
  const local=createActions(a), peer=b.getPeer(id(a));
  const set=enabled=>local('developer-microphone',{enabled});
  await assert.rejects(peer.request('developer-microphone',{enabled:true}));
  await assert.rejects(peer.request('permission-toggle',{permission:'microphone',enabled:true}));
  await assert.rejects(peer.request('permission-guide-open',{permission:'microphone'}));
  await peer.request('permission-prepare',{permissions:['microphone']});
  assert.equal(a.permissionNotice,null);
  await assert.rejects(allow(a,b,'microphone'),/开发者选项/);
  await assert.rejects(route(a,b,'both',a),/开发者选项/);
  await a.setConsent(id(b),{microphone:true});
  b.owner={id:id(a),screen:true,until:Date.now()+60000};
  b.audioSharing.tick();
  await until(()=>a.received.out>0);
  assert.equal(row(b).mic,id(b));
  assert.equal(row(b).virtual,false);
  assert.equal(row(a,b).microphoneRequested,false);
  assert.equal(row(a,b).microphone,false);
  assert.equal(b.received.mic,0);
  b.audioSharing.setMicrophoneTesting(true);
  await until(()=>row(a,b).virtual);
  await assert.rejects(route(b,a,'mic',b),/开发者选项/);
  assert.equal(row(a,b).microphoneRequested,false);
  await set(true);
  await until(()=>b.received.mic>0);
  const before=a.received.out;
  await set(false);
  assert.equal(a.audioSharing.hosts.size,0);
  await until(()=>b.audioSharing.players.size===0 && a.received.out>before);
  assert.equal(a.config.deviceGrants[id(b)].microphone,true);
  await set(true);
  await local('permission-toggle',{id:id(a),permission:'microphone',enabled:false});
  assert.equal(row(a,b).microphoneGranted,true);
  assert.equal(row(a,b).microphone,false);
  await set(false);
  await a.setConsent(id(b),{microphone:false});
  await local('permission-toggle',{id:id(a),permission:'microphone',enabled:true});
  await set(true);
  assert.equal(row(a,b).microphone,false);
  assert.equal(row(a,b).microphoneRequested,false);
});

test('stopping a microphone experiment discards late endpoint probes and one-time grants',async t=>{
  const [a,b]=await setup(t,false);
  let finish, probes=0;
  a.native.disabled=false;
  const audio=a.audioSharing;
  audio.io.probeVirtualInput=()=>new Promise(resolve=>{probes++;finish=resolve;});
  audio.tick();
  assert.equal(probes,0);
  audio.setMicrophoneTesting(true);
  await audio.change({owner:id(a),target:id(b),grant:'microphone',enabled:true,once:true});
  assert.equal(row(a,b).microphone,true);
  audio.setMicrophoneTesting(false);
  finish(true);
  await delay(10);
  assert.equal(audio.virtual,undefined);
  assert.equal(probes,1);
  audio.setMicrophoneTesting(true);
  assert.equal(row(a,b).microphone,false);
  assert.equal(probes,2);
  finish(false);
});

test('forwarding silences only a live source and releases on route change, revocation and reset',async t=>{
  const [a,b]=await setup(t,false);
  const source=b.audioSharing;
  let muted=false;
  source.io.mute={set:on=>{muted=on;}};
  const original=source.io.serveAudio;
  let sending=false;
  source.io.serveAudio=async(...args)=>{
    const host=await original(...args);
    return {info:host.info,close:host.close,get streaming(){return sending && host.streaming;}};
  };
  await route(b,b,'out',a);
  await until(()=>row(b,a).playing);
  assert.equal(muted,false);
  sending=true;source.tick();
  assert.equal(muted,true);
  sending=false;source.tick();
  assert.equal(muted,false);
  sending=true;source.tick();
  await route(b,b,'out',b);
  assert.equal(muted,false);
  await route(b,b,'out',a);
  await until(()=>muted);
  await allow(b,a,'speaker',false);
  assert.equal(muted,false);
  await allow(b,a,'speaker',true);
  await until(()=>muted);
  source.reset();
  assert.equal(muted,false);
});

test('encrypted duplex audio, remote edit permission, transport revocation and no media keys in UI',async t=>{
  const [a,b,c]=await setup(t);
  assert.equal(row(a,b).canForward,true);
  assert.equal(row(a,b).speaker,true);
  assert.equal(row(a,b).microphone,false);
  await allow(b,a,'speaker',false);await allow(a,b,'speaker',false);
  await until(()=>row(a,b).canForward===false);
  assert.equal(row(a,b).canForward,false);
  await assert.rejects(route(a,b,'out',a),/「B」.*「A」.*扬声器转发/);
  assert.equal(row(b,a).speakerRequested,true);
  assert.equal(row(b,c).speakerRequested,false);
  assert.equal(row(b,a).speaker,false);
  assert.equal(row(b).out,id(b));
  await assert.rejects(a.getPeer(id(b)).request('audio-route',{owner:id(b),grant:'speaker',target:id(a),enabled:true}),/本机设置音频授权/);
  assert.equal(row(b,a).speaker,false);
  await allow(b,a,'speaker');
  await until(()=>row(a,b).rev===row(b).rev);
  assert.equal(row(a,b).canForward,true);
  assert.equal(row(b,a).speakerRequested,false);
  assert.equal(row(b).out,id(b),'approval must not replay the denied change');
  assert.equal(row(a,b).speaker,false,'approval is directional');
  await route(a,b,'both',a);
  await until(()=>row(a,b).out===id(a));
  await until(()=>a.received.out>0);
  assert.equal(a.audioSharing.hosts.size,0,'receiving audio does not expose the local mic');
  await allow(a,b,'microphone');
  await until(()=>a.received.out>38400 && b.received.mic>38400);
  assert.deepEqual(a.errors.concat(b.errors),[]);
  assert.deepEqual(c.received,{mic:0,out:0});
  for(const s of [a,b,c])assert.doesNotMatch(JSON.stringify(s.state().audioRoutes),/Host|"key"/);
  await allow(a,b,'microphone',false);
  await until(()=>!a.audioSharing.hosts.size&&!b.audioSharing.players.size);
  assert.equal(a.audioSharing.players.size,1);
  await allow(b,a,'speaker',false);
  await until(()=>!b.audioSharing.hosts.size&&!a.audioSharing.players.size);
});

test('daily and controlled profiles survive split, release, changed controller, pointer control and stale edits',async t=>{
  const [a,b,c]=await setup(t);
  await route(b,b,'out',c);
  const old=row(b);
  b.owner={id:id(a),pointer:false,screen:true,until:Date.now()+30000};
  b.audioSharing.tick();
  assert.equal(row(b).out,id(a));assert.equal(row(b).mic,id(a));
  await assert.rejects(b.audioSharing.change({owner:id(b),controller:'',rev:old.rev,kind:'out',target:id(b)}),/变化/);
  await route(b,b,'mic',c);
  b.owner=null;b.audioSharing.tick();
  assert.equal(row(b).mic,id(b));assert.equal(row(b).out,id(c));
  b.owner={id:id(a),pointer:true,until:Date.now()+30000};
  assert.equal(row(b).out,id(c));
  b.owner={id:id(a),pointer:false,screen:true,until:Date.now()+30000};
  assert.equal(row(b).mic,id(c));assert.equal(row(b).out,id(a));
  b.owner.id=id(c);await route(b,b,'both','follow');b.owner.id=id(a);
  assert.equal(row(b).mic,id(a));assert.equal(row(b).out,id(a));
  b.owner.until=1;
  const saved=JSON.parse(await readFile(path.join(b.dir,'config.json'),'utf8')).audioSharing;
  assert.deepEqual(saved.remote,{mic:'follow',out:'follow'});assert.deepEqual(saved.daily,{out:id(c)});
  assert.equal(row(b).out,id(c));b.owner=null;
});

test('offline, automatic reconnect and user replacement while offline; stale rev cannot overwrite',async t=>{
  const [a,b,c]=await setup(t);
  await route(b,b,'out',a);
  await until(()=>a.received.out>0);
  b.getPeer(id(a)).close();await until(()=>!row(a,b)&&!row(b,a));
  assert.equal(row(b).outStatus,'等待上线');
  b.connect('127.0.0.1',a.port);
  await until(()=>row(b,a)?.ready && a.audioSharing.players.get('out:'+id(b))?.live);
  b.getPeer(id(a)).close();await until(()=>!row(a,b)&&!row(b,a));
  const old=row(b);await route(b,b,'out',c);
  b.connect('127.0.0.1',a.port);
  await until(()=>row(b,a)?.ready);
  await assert.rejects(b.audioSharing.change({owner:id(b),controller:'',rev:old.rev,kind:'out',target:id(a)}),/变化/);
  assert.equal(row(b).out,id(c));assert.equal(a.audioSharing.players.size,0);
});

test('one-connection mic grant expires after reconnect and output chains pause before any loopback',async t=>{
  const [a,b,c]=await setup(t);
  await route(b,b,'mic',a);
  await a.audioSharing.change({owner:id(a),target:id(b),grant:'microphone',enabled:true,once:true});
  await until(()=>b.received.mic>0);
  assert.equal(a.config.deviceGrants[id(b)].microphone,false);
  a.getPeer(id(b)).close();await until(()=>!row(a,b)&&!row(b,a));
  a.connect('127.0.0.1',b.port);await until(()=>row(a,b)?.ready);
  assert.equal(row(a,b).microphone,false);
  await route(b,b,'out',c);
  await until(()=>c.received.out>0);
  await route(a,a,'out',b);
  await until(()=>row(a).outStatus==='防回声暂停');
  assert.equal(b.received.out,0);
  await route(b,b,'out',b);await until(()=>b.received.out>0);
});

test('missing virtual endpoint, atomic pair failure, persistence failure and group isolation',async t=>{
  const [a,b]=await setup(t);
  b.audioSharing.io.probeVirtualInput=async()=>false;
  await assert.rejects(route(b,b,'both',a),/「B」.*LanLink 虚拟麦克风/);
  assert.equal(row(b).out,id(b));
  await route(b,b,'out',a);await allow(b,a,'speaker');
  b.audioSharing.io.commitConfig=async()=>{throw Error('full');};
  await assert.rejects(route(b,b,'out',b),/full/);
  assert.equal(row(b).out,id(a));
  b.config.audioSharing.group='old';
  assert.equal(row(b).out,id(b));assert.equal(row(b,a).speaker,true);assert.equal(row(b,a).microphone,false);
});

test('virtual microphone loss stops only mic, reappearance respects explicit withdrawal',async t=>{
  const [a,b]=await setup(t);
  b.native.disabled=false;
  b.audioSharing.virtual=true;
  b.audioSharing.io.probeVirtualInput=async()=>true;
  await allow(a,b,'microphone');
  await route(b,b,'both',a);
  await until(()=>a.received.out>0 && b.received.mic>0);
  b.audioSharing.io.probeVirtualInput=async()=>false;
  b.audioSharing.nextProbe=0;
  b.audioSharing.tick();
  await until(()=>!row(b).virtual && !a.audioSharing.hosts.size && !b.audioSharing.players.size);
  assert.match(row(b).micStatus,/LanLink 虚拟麦克风未就绪/);
  const before=a.received.out;
  await allow(a,b,'microphone',false);
  b.audioSharing.io.probeVirtualInput=async()=>true;
  b.audioSharing.nextProbe=0;
  b.audioSharing.tick();
  await until(()=>row(a,b).virtual && a.received.out>before);
  assert.equal(row(a,b).microphone,false);
  assert.equal(a.audioSharing.hosts.size,0);
  assert.equal(b.audioSharing.players.size,0);
});

test('desktop preflight and acquisition enforce audio, revocation stops control without disabling touchpad',async t=>{
  const [a,b]=await setup(t), peer=a.getPeer(id(b));
  await b.setConsent(id(a),{audio:false});
  await assert.rejects(a.access.prepare(id(b),'remoteDesktop'),/B.*扬声器转发/);
  await assert.rejects(peer.request('acquire',{screen:true}),/扬声器转发/);
  assert.equal(b.owner,null);
  await peer.request('acquire',{screen:false});
  assert.equal(b.owner.id,id(a));
  await peer.request('release');
  await b.setConsent(id(a),{audio:true});
  await peer.request('acquire',{screen:true});
  await assert.rejects(a.setConsent(id(b),{playback:false}),/权限无效/);
  await a.setConsent(id(b),{audio:false});
  assert.equal(a.audioSharing.accept(id(b)),true);
  await b.setConsent(id(a),{audio:false});
  assert.equal(b.owner,null);
  await b.settings({permissions:{audio:false}});
  await b.setConsent(id(a),{audio:true});
  await assert.rejects(peer.request('acquire',{screen:true}),/扬声器转发/);
  assert.equal(b.config.permissions.audio,false);
});

test('microphone prompts only before the first decision, survives reconnect and respects later revocation',async t=>{
  const [a,b]=await setup(t);
  await route(b,b,'mic',a);
  await until(()=>row(a,b).microphoneRequested);
  await allow(a,b,'microphone');
  await until(()=>a.audioSharing.canSend(a.getPeer(id(b)),'mic'));
  const saved=JSON.parse(await readFile(path.join(a.dir,'config.json'),'utf8'));
  assert.equal(saved.deviceGrants[id(b)].microphone,true);
  a.getPeer(id(b)).close();await until(()=>!a.peers.has(id(b))&&!b.peers.has(id(a)));
  a.connect('127.0.0.1',b.port);
  await until(()=>row(a,b)?.ready && row(a,b).microphone);
  await allow(a,b,'microphone',false);
  await until(()=>!a.audioSharing.canSend(a.getPeer(id(b)),'mic'));
  assert.equal(row(a,b).microphoneRequested,false);
  assert.equal(row(a,b).microphone,false);
});

test('speaker forwarding is checked at the source for the actual recipient; microphone is independent',async t=>{
  const [a,b,c]=await setup(t);
  await allow(a,b,'speaker',false);
  await until(()=>row(c,a).rev===row(a).rev);
  await assert.rejects(route(c,a,'out',b),/扬声器/);
  assert.equal(row(a).out,id(a));
  await a.settings({permissions:{audio:false}});
  await allow(a,b,'microphone');
  await route(a,b,'mic',a);
  await until(()=>b.received.mic>0);
  await route(b,b,'out',a);
  await until(()=>a.received.out>0);
  await b.settings({permissions:{audio:false}});
  await until(()=>!a.audioSharing.players.size);
  assert.equal(a.audioSharing.canSend(a.getPeer(id(b)),'mic'),true);
  await a.setConsent(id(b),{microphone:false});
  await until(()=>!b.audioSharing.players.size);
});

test('old incoming refusal is scoped to the recipient and only the local user can lift it',async t=>{
  const [a,b,c]=await setup(t);
  a.config.legacyPlaybackDisabled=true;
  assert.equal(a.audioSharing.accept(id(b)),false);
  assert.equal(row(a,b).speaker,true);
  await assert.rejects(b.getPeer(id(a)).request('audio-route',{owner:id(a),target:id(b),grant:'restorePlayback',enabled:true}),/本机设置音频授权/);
  assert.equal(a.audioSharing.accept(id(b)),false);
  await allow(a,b,'restorePlayback');
  assert.equal(a.audioSharing.accept(id(b)),true);
  assert.equal(a.audioSharing.accept(id(c)),false);
  assert.equal(row(a,b).microphone,false);
});
