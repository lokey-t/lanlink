// Start only against a disposable emulator. The normal app account is never used.
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { randomUUID } from 'node:crypto';
import { EventEmitter } from 'node:events';
import { mkdtemp,rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { Service } from '../src/service.js';
import { newToken,saveConfig } from '../src/identity.js';
import { serveAudio } from '../src/stream-audio.js';
import { PassThrough } from 'node:stream';
const serial=process.argv[2];
if(!/^emulator-\d+$/.test(serial))throw Error('Specify emulator serial');
const token=newToken(),dir=await mkdtemp(path.join(tmpdir(),'audio-interoperability-'));
class Native extends EventEmitter { capabilities={};async start(){}async call(){return {}}close(){} }
const service=new Service({name:'Desktop',id:randomUUID(),token,permissions:{},edges:{}},dir,new Native(),{host:'127.0.0.1',port:0,noDiscovery:true,noQuic:true});
let received=false;
service.audioSharing.io={saveConfig,audioAvailable:()=>true,serveAudio:(...args)=>serveAudio(...args,()=>{
  const stream=new EventEmitter();stream.stdout=new PassThrough();
  const timer=setInterval(()=>stream.stdout.write(Buffer.alloc(3840)),20);
  stream.stdout.once('close',()=>clearInterval(timer));return stream;
})};
let poll;
try{
  await service.start();
  poll=setInterval(()=>{
    const p=[...service.peers.values()][0];if(!p)return;
    if(!service.config.audioSharing){
      service.config.audioSharing={group:service.group.data.id,rev:1,grants:{},daily:{out:p.remote.id}};
      service.audioSharing.tick();
    }
    if(service.audioSharing.state()[1]?.playing)received=true;
  },25);
  const {stdout}=await promisify(execFile)('adb',['-s',serial,'shell','am','instrument','-w','-e','audioProbe',String(service.port),'-e','testToken',token,'com.lanlink.app.test/com.lanlink.app.PermissionFlowTest'],{timeout:60000});
  console.log(stdout);
  if(!stdout.includes('PASS: audio page')||!received)throw Error('Android did not confirm desktop PCM');
}finally{clearInterval(poll);await service.close();await rm(dir,{recursive:true,force:true});}
