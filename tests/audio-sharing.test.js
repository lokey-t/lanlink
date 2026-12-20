import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { mkdtemp,mkdir,readFile,rm } from 'node:fs/promises';
import { randomUUID } from 'node:crypto';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { spawn } from 'node:child_process';
import { Service } from '../src/service.js';
import { newToken,saveConfig } from '../src/identity.js';
import { serveAudio,playAudio } from '../src/stream-audio.js';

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
async function setup(t){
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
      if(capture)return spawn(process.execPath,['-e','setInterval(()=>process.stdout.write(Buffer.alloc(3840,'+sample+')),20)'],{windowsHide:true});
      const player=spawn(process.execPath,['-e','process.stdin.pipe(process.stdout)'],{windowsHide:true});
      player.stdout.on('data',b=>{s.received[kind]+=b.length;if(!b.equals(Buffer.alloc(b.length,sample)))s.errors.push(kind);});
      return player;
    };
    s.audioSharing.io={saveConfig,audioAvailable:()=>true,serveAudio:(...args)=>serveAudio(...args,open),playAudio:(...args)=>playAudio(...args,open)};
    list.push(s);await s.start();
  }
  for(const [i,a] of list.entries())for(const b of list.slice(i+1))a.connect('127.0.0.1',b.port);
  await until(()=>list.every(s=>list.every(o=>row(s,o)?.ready)));
  return list;
}

test('encrypted duplex audio, remote edit permission, transport revocation and no media keys in UI',async t=>{
  const [a,b,c]=await setup(t);
  assert.equal(row(a,b).canManage,false);
  await assert.rejects(route(a,b,'out',a),/「B」.*「A」.*允许管理本机音频/);
  assert.equal(row(b,a).manageRequested,true);
  assert.equal(row(b,c).manageRequested,false);
  assert.equal(row(b,a).manage,false);
  assert.equal(row(b).out,id(b));
  await assert.rejects(a.getPeer(id(b)).request('audio-route',{owner:id(b),grant:'manage',target:id(a),enabled:true}),/本机设置音频授权/);
  assert.equal(row(b,a).manage,false);
  await allow(b,a,'manage');
  await until(()=>row(a,b).rev===row(b).rev);
  assert.equal(row(a,b).canManage,true);
  assert.equal(row(b,a).manageRequested,false);
  assert.equal(row(b).out,id(b),'approval must not replay the denied change');
  assert.equal(row(a,b).manage,false,'approval is directional');
  await route(a,b,'both',a);
  await until(()=>row(a,b).out===id(a));
  assert.equal(a.audioSharing.hosts.size+b.audioSharing.hosts.size,0);
  await allow(a,b,'listen');await allow(a,b,'microphone');
  await until(()=>a.received.out>38400 && b.received.mic>38400);
  assert.deepEqual(a.errors.concat(b.errors),[]);
  assert.deepEqual(c.received,{mic:0,out:0});
  for(const s of [a,b,c])assert.doesNotMatch(JSON.stringify(s.state().audioRoutes),/Host|"key"/);
  await allow(a,b,'microphone',false);
  await until(()=>!a.audioSharing.hosts.size&&!b.audioSharing.players.size);
  assert.equal(a.audioSharing.players.size,1);
  await allow(a,b,'listen',false);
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
  await allow(a,b,'listen');await route(b,b,'out',a);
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
  assert.equal(a.config.audioSharing.grants[id(b)].microphone,false);
  a.getPeer(id(b)).close();await until(()=>!row(a,b)&&!row(b,a));
  a.connect('127.0.0.1',b.port);await until(()=>row(a,b)?.ready);
  assert.equal(row(a,b).microphone,false);
  await allow(b,a,'listen');await allow(c,b,'listen');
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
  await assert.rejects(route(b,b,'both',a),/虚拟输入/);
  assert.equal(row(b).out,id(b));
  await route(b,b,'out',a);await allow(b,a,'manage');
  b.audioSharing.io.commitConfig=async()=>{throw Error('full');};
  await assert.rejects(route(b,b,'out',b),/full/);
  assert.equal(row(b).out,id(a));
  b.config.audioSharing.group='old';
  assert.equal(row(b).out,id(b));assert.equal(row(b,a).manage,false);
});
