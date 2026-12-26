// Windows. Run from LanLink project root with LANLINK_FFMPEG set to an absolute path.
// Synthetic data only. No desktop capture, device access or remote peers.
import {createRequire} from 'node:module';
import {pathToFileURL} from 'node:url';
import path from 'node:path';
import {randomBytes} from 'node:crypto';
import os from 'node:os';
import cp from 'node:child_process';
import {setTimeout as pause} from 'node:timers/promises';
const local=file=>pathToFileURL(path.resolve('src',file+'.js'));
const require=createRequire(local('video'));
const koffi=require('koffi'), k=koffi.load('kernel32.dll');
const open=k.func('void *OpenProcess(uint32_t,int,uint32_t)');
const times=k.func('int GetProcessTimes(void *,void *,void *,void *,void *)');
const close=k.func('int CloseHandle(void *)');
const mapping=k.func('void *CreateFileMappingW(intptr_t,void *,uint32_t,uint32_t,uint32_t,str16)');
const cpu=h=>{
  if(!h)return 0;
  const b=Buffer.alloc(32);
  if(!times(h,b,b.subarray(8),b.subarray(16),b.subarray(24))) throw Error('GetProcessTimes');
  return Number(b.readBigUInt64LE(16)+b.readBigUInt64LE(24))/1e4;
};

const {ffmpegPath,chooseEncoder,encoderArgs,AvcTagParser,createDecoder}=await import(local('video-codec'));
const {openVideoSurface}=await import(local('video-surface'));
const exe=ffmpegPath(),encoder=await chooseEncoder(exe);
if(!encoder)throw Error('Set LANLINK_FFMPEG to an absolute path with an available H.264 encoder');
console.log(JSON.stringify({cpu:os.cpus()[0].model,node:process.version,encoder,exe}));
const round=v=>+v.toFixed(3);
const quant=(a,p)=>round([...a].sort((a,b)=>a-b)[Math.ceil(p*a.length)-1]);
const quick=process.argv.includes('--quick');
const count=quick?40:240,warmup=quick?30:60;
function sample(width,height){
  const result=cp.spawnSync(exe,['-hide_banner','-loglevel','error','-f','lavfi','-i','testsrc2=size='+width+'x'+height+':rate=60','-frames:v',String(count+warmup),'-an','-c:v',encoder,...encoderArgs(encoder,30000000),'-bf','0','-g','120','-b:v','30000000','-maxrate','30000000','-bufsize','2000000','-bsf:v','h264_metadata=aud=insert','-f','flv','-flvflags','no_duration_filesize','pipe:1'],{windowsHide:true,maxBuffer:64*1024*1024});
  if(result.status!==0)throw result.error||Error(result.stderr.toString());
  const frames=[];
  new AvcTagParser((data,key)=>frames.push({data,key,width,height,codec:'h264'})).push(result.stdout);
  if(frames.length!==count+warmup||!frames[0].key)throw Error('unexpected sample');
  console.log(JSON.stringify({width,height,encodedMbps:round(frames.reduce((n,f)=>n+f.data.length,0)*8*60/frames.length/1e6)}));
  return frames;
}
async function replay(frames,mode,reference){
  const {width,height}=frames[0];
  const name='Local\\LanLinkVideo-'+randomBytes(16).toString('hex');
  const map=mapping(-1,null,4,0,33554432,name);
  if(!map)throw Error('mapping');
  const surface=openVideoSurface(name);
  if(!surface){close(map);throw Error('openVideoSurface');}
  const self=open(4096,0,process.pid);
  let ff,rust,r0,read=0,begin,n0,f0,failure,done,bytes=0;
  const delays=[],copies=[],sent=[];
  const decoder=createDecoder(exe,data=>{
    const t=performance.now();
    if(mode==='direct'){
      // Ready means the worker has fenced its GPU blit. No CPU readback in this mode.
      if(!data.texture)throw Error('Missing shared texture');
      data.release();
    }else{
      surface.write(data);
      let sample=0;
      for(let j=0;j<64;j++) sample=((sample<<5)|(sample>>>27))^data.readUInt32LE(Math.floor((data.length/4-1)*j/63)*4);
      if(mode==='legacy'||reference[read]===undefined)reference[read]=sample;
      else if(reference[read]!==sample)throw Error('pixel sample mismatch at '+read);
    }
    const end=performance.now();
    if(read>=warmup){delays.push(end-sent[read]);copies.push(end-t);bytes+=data.length||0;}
    read++;
    if(read===warmup){ff=mode==='direct'?null:open(4096,0,decoder.codecPid);rust=decoder.native?open(4096,0,decoder.pid):null;begin=end;n0=cpu(self);f0=cpu(ff);r0=rust?cpu(rust):0;}
    if(read===frames.length)done={width,height,mode,frames:delays.length,fps:round(count*1000/(end-begin)),totalCpuMs:round((cpu(self)-n0+cpu(ff)-f0+(rust?cpu(rust)-r0:0))/count),rustCpuMs:round((rust?cpu(rust)-r0:0)/count),nodeCpuMsPerFrame:round((cpu(self)-n0)/count),ffmpegCpuMsPerFrame:round((cpu(ff)-f0)/count),outputMiBsAt60:round(bytes/count*60/2**20),finalStepMeanMs:round(copies.reduce((a,b)=>a+b,0)/count),p50Ms:quant(delays,.5),p95Ms:quant(delays,.95)};
  },e=>failure=e,{width,height,borrow:mode!=='legacy',hardware:mode==='gpu',direct:mode==='direct'});

  try{
    if(mode==='direct'&&!decoder.direct)throw Error('Build the DXVA worker first');
    if(mode!=='legacy'&&!decoder.native)throw Error('Build native/core first');
    for(const f of frames){
      if(failure)throw failure;
      if(sent.length) {
        const wait=sent[0]+sent.length*1000/60-performance.now();
        if(wait>0)await pause(wait);
      }
      sent.push(performance.now());
      if(!decoder.push(f))throw failure||Error('frame rejected');
    }
    while(!done&&!failure&&performance.now()-sent.at(-1)<4000)await pause(5);
    if(!done)throw failure||Error('received '+read+' frames');
    console.log(JSON.stringify(done));
  }finally{await decoder.close();surface.close();for(const h of [self,ff,map,rust])if(h)close(h);}
}
for(const [w,h] of quick?[[640,360]]:[[1920,1080],[2560,1440]]){
  const frames=sample(w,h);
  const modes=process.argv.includes('--compare-direct') ? ['rust','direct'] : ['legacy','rust',...(process.argv.includes('--gpu')?['gpu']:[]),...(process.argv.includes('--direct')?['direct']:[])],reference=[];
  for(const mode of quick?modes:[...modes,...modes.reverse()]){
    try { await replay(frames,mode,reference); }
    catch(error){
      if(!process.argv.includes('--compare-direct'))throw error;
      console.log(JSON.stringify({width:w,height:h,mode,error:error.message}));
      process.exitCode=1;
    }
  }
}
