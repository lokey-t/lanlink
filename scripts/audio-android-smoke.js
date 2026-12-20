// Disposable emulator only. --native-output plays a brief 440 Hz tone on the desktop.
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { randomUUID } from 'node:crypto';
import { EventEmitter } from 'node:events';
import { mkdtemp,rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { Service } from '../src/service.js';
import { newToken,saveConfig } from '../src/identity.js';
import { serveAudio,playAudio } from '../src/stream-audio.js';
import { AdbManager } from '../src/adb.js';
import { PassThrough } from 'node:stream';
const serial=process.argv[2];
const nativeOutput=process.argv.includes('--native-output');
if(!/^emulator-\d+$/.test(serial))throw Error('Specify emulator serial');
const token=newToken(),dir=await mkdtemp(path.join(tmpdir(),'audio-interoperability-'));
class Native extends EventEmitter { capabilities={};async start(){}async call(){return {}}close(){} }
const service=new Service({name:'Desktop',id:randomUUID(),token,permissions:{},edges:{}},dir,new Native(),{host:'127.0.0.1',port:0,noDiscovery:true,noQuic:true});
let received=false,returned=false,audible=0,peak=0,stopped=false;
const adb=new AdbManager(service,{locate:async()=> 'adb'});
const run=(...args)=>promisify(execFile)('adb',['-s',serial,...args],{timeout:60000});
service.audioSharing.io={saveConfig,audioAvailable:()=>true,serveAudio:(...args)=>serveAudio(...args,()=>{
  const stream=new EventEmitter();stream.stdout=new PassThrough();
  const timer=setInterval(()=>stream.stdout.write(Buffer.alloc(3840)),20);
  stream.stdout.once('close',()=>clearInterval(timer));return stream;
}),playAudio:async([{info}],signal,kind,status)=>{
  // The emulator is behind NAT. Map only the negotiated media port.
  const port=Number((await run('forward','tcp:0','tcp:'+info.port)).stdout);
  try{
    const rendered=(live,silent)=>{
      if(nativeOutput && live && !silent)audible+=960;
      status(live,silent);
    };
    await playAudio([{host:'127.0.0.1',info:{...info,port}}],signal,kind,rendered,nativeOutput?undefined:()=>{
      const player=new EventEmitter();player.stdin=new PassThrough();
      player.stdin.on('data',data=>{
        for(let i=0;i<data.length;i+=4){
          const value=Math.abs(data.readInt16LE(i));
          peak=Math.max(peak,value);
          if(value>10)audible++;
        }
      });
      return player;
    });
  }finally{await run('forward','--remove','tcp:'+port);stopped=true;}
}};
let poll;
try{
  await service.start();
  await run('shell','am','start','-W','-n','com.lanlink.app/.MainActivity');
  await adb.authorizeLocal(serial);
  poll=setInterval(()=>{
    const p=[...service.peers.values()][0];if(!p)return;
    if(!service.config.audioSharing){
      service.config.audioSharing={group:service.group.data.id,rev:1,grants:{},daily:{out:p.remote.id}};
      service.audioSharing.tick();
    }
    const phone=service.audioSharing.state()[1];
    if(phone?.playing)received=true;
    if(received&&!returned&&phone?.out===service.config.id){
      returned=true;
      service.config.audioSharing={group:service.group.data.id,rev:2,daily:{out:service.config.id}};
      service.audioSharing.tick();
    }
  },25);
  const {stdout}=await run('shell','am','instrument','-w','-e','audioProbe',String(service.port),'-e','testToken',token,'com.lanlink.app.test/com.lanlink.app.PermissionFlowTest');
  console.log(stdout);
  if(!stdout.includes('PASS: audio page')||!received)throw Error('Android did not confirm desktop PCM');
  // The emulator plays a 2000-peak sine. Nonzero samples alone missed a
  // regression where the entire signal reached the desktop at only 47.
  if(!returned||audible<4800||!stopped||(!nativeOutput && peak<1000))
    throw Error('Android audio failed: '+JSON.stringify({returned,audible,peak,stopped}));
  console.log('PASS: Android playback capture, desktop playout and revocation',nativeOutput?{nativeOutput,audible}:{audible,peak});
}finally{clearInterval(poll);await service.close();await rm(dir,{recursive:true,force:true});}
