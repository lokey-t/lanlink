// Run with --src=<snapshot/src> and LANLINK_QUIC set to the matching library
// to compare a saved working tree. Synthetic inputs and loopback traffic only.
import {randomBytes,randomUUID} from 'node:crypto';
import {mkdtemp,rm} from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import {pathToFileURL} from 'node:url';
import {setTimeout as pause} from 'node:timers/promises';
const src=process.argv.find(a=>a.startsWith('--src='))?.slice(6)||'src';
const load=name=>import(pathToFileURL(path.resolve(src,name+'.js')));
const {packBulk,unpackBulk,BULK_CHUNK}=await load('bulk');
const {MotionSender}=await load('quic-motion');
const {BinaryReader}=await load('video-wire');
const {QuicNative}=await load('quic-native');
const round=n=>+n.toFixed(3);
const percentile=(values,p)=>round([...values].sort((a,b)=>a-b)[Math.ceil(p*values.length)-1]);
function bench(name,count,operation){
  const runs=[];
  for(let i=0;i<100;i++)operation();
  for(let r=0;r<5;r++){
    const t=performance.now();
    for(let i=0;i<count;i++)operation();
    runs.push((performance.now()-t)*1000/count);
  }
  console.log(JSON.stringify({src,name,count,medianUs:percentile(runs,.5),runs:runs.map(round)}));
}
const key=randomBytes(32),file=Buffer.alloc(BULK_CHUNK,103),slab=Buffer.allocUnsafe(BULK_CHUNK+52);
const packet=packBulk(key,0,file).subarray(4);
let sequence=1;
const receive=process.argv.includes('--receive');
if(!receive){
  bench('bulk pack',1000,()=>packBulk(key,sequence++,file,slab));
  bench('bulk unpack',1000,()=>unpackBulk(key,0,packet));
}
const scratch=Buffer.allocUnsafe(packet.length);
const chunks=[];
for(let at=0;at<packet.length;at+=16384)chunks.push(packet.subarray(at,at+16384));
const starts=[];
for(let r=0;r<5;r++){
  const reader=new BinaryReader({async *[Symbol.asyncIterator](){while(true)yield* chunks;}});
  const t=performance.now();
  for(let i=0;i<400;i++){
    const body=await reader.read(packet.length,scratch);
    if(receive && unpackBulk(key,0,body).length!==file.length)throw Error('length');
  }
  starts.push((performance.now()-t)*1000/400);
}
console.log(JSON.stringify({src,name:receive?'bulk read and unpack':'bulk fragmented read',medianUs:percentile(starts,.5),runs:starts.map(round)}));
if(receive)process.exit(0);
for(const hz of [125,1000,8000]){
  let i=0;
  const tx=new MotionSender(()=>Math.floor(i++*1000/hz));
  bench('motion '+hz+'Hz',20000,()=>tx.move({kind:'relative',dx:.5,dy:-.125}));
}
const dir=await mkdtemp(path.join(os.tmpdir(),'lanlink-core-benchmark-'));
const a=new QuicNative(),b=new QuicNative(),hold=setInterval(()=>{},1000);
try{
  await a.start(path.join(dir,'a'),'127.0.0.1:0');
  const info=await b.start(path.join(dir,'b'),'127.0.0.1:0');
  const ticket=randomBytes(32).toString('hex');
  await b.call('ticket',{ticket,owner:randomUUID()});
  const {conn}=await a.call('connect',{address:'127.0.0.1:'+info.port,ticket,fingerprint:info.fingerprint,owner:randomUUID()});
  const sent=[],delays=[],warmup=60,n=360,bytes=Buffer.alloc(62516,42);
  let base;
  b.on('video',e=>{
    const buf=Buffer.isBuffer(e.data)?e.data:Buffer.from(e.data,'base64');
    const index=buf.readUInt32BE(16);
    if(index>=warmup)delays.push(performance.now()-sent[index]);
  });
  for(let i=0;i<n+warmup;i++){
    if(i){const wait=sent[0]+i*1000/60-performance.now();if(wait>0)await pause(wait);}
    if(i===warmup)base=process.cpuUsage();
    bytes.writeUInt32BE(i,16);
    sent.push(performance.now());
    await a.call('video',{conn,channel:1,data:a.binaryVideo?bytes:bytes.toString('base64')},3000);
  }
  await pause(100);
  const c=process.cpuUsage(base);
  console.log(JSON.stringify({src,name:'QUIC loopback',binary:!!a.binaryVideo,n,received:delays.length,
    cpuMsPerSecond:round((c.user+c.system)/1000*60/n),p50Ms:percentile(delays,.5),p95Ms:percentile(delays,.95)}));
  if(delays.length!==n)throw Error('missing frames');
}finally{a.close();b.close();clearInterval(hold);await rm(dir,{recursive:true,force:true});}
