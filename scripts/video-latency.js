// Two-machine fixture. Pass the serve process's first line directly to the
// receiver on stdin over a private channel. It contains a one-use QUIC ticket.
import { spawnSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { EventEmitter } from 'node:events';
import { readFileSync, writeFileSync, mkdtempSync, rmSync } from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { QuicManager } from '../src/quic.js';
import { VideoHost, VideoViewer } from '../src/video.js';

const [, , role, route, address] = process.argv;
if (!['serve','receive'].includes(role) || !['quic','tcp'].includes(route)) throw Error('Expected serve|receive quic|tcp [host]');
const serving = role === 'serve', id = serving ? 'b' : 'a', other = serving ? 'a' : 'b';
const wide = !process.argv.includes('--legacy');
const dir = mkdtempSync(path.join(tmpdir(),'lanlink-latency-'));
const peer = Object.assign(new EventEmitter(), {
  remote:{id:other}, info:{capabilities:{quic:1}}, socket:{remoteAddress:address}, send(){}, async request(){return {};}
});
const service = Object.assign(new EventEmitter(), {
  dir, config:{id}, group:{excluded:()=>false}, peers:new Map([[other,peer]]),
  native:{disabled:true}, options:{}, log:console.error, async returnLocal(){},
  authorize(p,scope){if (p!==peer || scope!=='screen') throw Error('Fixture only');},
  getPeer:()=>peer, async handle(){return {};}
});
const q = service.quic = new QuicManager(service);

// Replace ScreenCaptureKit with synthetic frames. The production VT encoder,
// framing, key requests and static refresh remain in use. Stamp each input
// with 32 bits of wall time for measurement after decoding to BGRA.
async function synthetic() {
  const swift = readFileSync('native/macos/StreamVideo.swift','utf8');
  const start = swift.indexOf('let content = try await SCShareableContent');
  const config = swift.indexOf('let config = SCStreamConfiguration()');
  const timer = swift.indexOf('let timer = DispatchSource.makeTimerSource');
  if (start < 0 || config <= start || timer <= config) throw Error('Unexpected capture implementation');
  const main = swift.slice(0,start) + 'let captureRate = fps\n' +
    swift.slice(swift.indexOf('let attributes =',start),config) + `
    var n = 0
    let motion = DispatchSource.makeTimerSource(queue: captureQueue)
    motion.schedule(deadline: .now(), repeating: .microseconds(1_000_000 / Int(fps)))
    motion.setEventHandler { [self] in
        n += 1
        if n > Int(fps)*3 && n <= Int(fps)*4 { return }
        var buffer: CVPixelBuffer?
        let attrs = [kCVPixelBufferIOSurfacePropertiesKey as String: [:]] as CFDictionary
        guard CVPixelBufferCreate(nil, Int(width), Int(height), kCVPixelFormatType_32BGRA, attrs, &buffer) == 0, let image = buffer else { exit(2) }
        CVPixelBufferLockBaseAddress(image, [])
        let p = CVPixelBufferGetBaseAddress(image)!.assumingMemoryBound(to: UInt32.self)
        let stride = CVPixelBufferGetBytesPerRow(image)/4
        let stamp = UInt64(Date().timeIntervalSince1970 * 1000)
        for y in 0..<Int(height) {
            for x in 0..<Int(width) {
                let v = UInt32(((x+n*6) ^ (y+n)) & 255)
                p[y*stride+x] = 0xff000000 | (v * 0x010101)
                if y < 32 && x < 1024 { p[y*stride+x] = (stamp >> (x/32)) & 1 == 0 ? 0xff000000 : 0xffffffff }
            }
        }
        CVPixelBufferUnlockBaseAddress(image, [])
        lastImage = image
        encode(image, at: CMClockGetTime(CMClockGetHostTimeClock()))
    }
    motion.resume()
    self.motionTimer = motion
    ` + swift.slice(timer).replace('func stream(_ stream: SCStream, didStop','private var motionTimer: DispatchSourceTimer?\n    func stream(_ stream: SCStream, didStop') +
    '\nStreamVideo.run(CommandLine.arguments.dropFirst(2))\n';
  if (main.includes('SCShareableContent') || main.includes('startCapture(')) throw Error('Synthetic source required');
  const file = path.join(dir,'main.swift'), binary = path.join(dir,'synthetic');
  writeFileSync(file,main);
  const build = spawnSync('xcrun',['swiftc','-O','-swift-version','5',file,'-o',binary]);
  if (build.status) throw Error(String(build.stderr));
  const copy = new URL('../src/fixture-'+randomUUID()+'.js',import.meta.url);
  const code = readFileSync('src/video.js','utf8').replace(/const macBridge = .*;/,'const macBridge = '+JSON.stringify(binary)+';')
    .replace('async function runMacCapture','export async function runMacCapture');
  if (!code.includes(binary)) throw Error('Fixture bridge unavailable');
  writeFileSync(copy,code,{flag:'wx'});
  const {runMacCapture} = await import(copy);
  rmSync(copy);
  return (_,h264,emit,fail,options)=>{
    if (!h264) throw Error('Expected AVC');
    const abort = new AbortController(), control = {close(){abort.abort();}};
    runMacCapture(1280,720,options.targetFps,options.bitrate,abort.signal,emit,control).catch(fail);
    return control;
  };
}

async function serve(){
  service.options.videoSource = await synthetic();
  const host = new VideoHost(service);
  service.handle = async (p,method,a)=>{
    if(method==='clock')return {now:Date.now()};
    if(method==='videoOpen')return host.open(p,{h264:true,quic:a.quic,
      maxFps:wide ? a.maxFps : 30, maxBitrate:wide ? a.maxBitrate : 8000000});
    if(method==='videoKeep')return host.keep(p,a.id,a.feedback);
    if(method==='videoKey')return host.keep(p,a.id,{needKey:true});
    if(method==='videoStop')host.stop(p,a.id);
    return {};
  };
  console.log(JSON.stringify(await q.offer(peer)));
  await new Promise(resolve=>setTimeout(resolve,18000));
  host.closeAll();
}
async function receive(){
  const offer=JSON.parse(readFileSync(0,'utf8'));
  peer.request=async()=>offer;
  await q.connect(peer);
  if(!peer.quicConn)throw Error('QUIC control failed');
  peer.request=peer.lanRequest;
  if(route==='tcp')peer.info.platform='darwin';
  let rtt=Infinity, offset=0;
  for(let i=0;i<10;i++){
    const a=Date.now(), sample=await peer.request('clock'), b=Date.now();
    if(b-a<rtt){rtt=b-a;offset=sample.now-(a+b)/2;}
  }
  const koffi=createRequire(import.meta.url)('koffi'), kernel=koffi.load('kernel32.dll');
  const name='Local\\LanLinkVideo-'+randomUUID().replaceAll('-','');
  const handle=kernel.func('void *CreateFileMappingW(intptr_t, void *, uint32_t, uint32_t, uint32_t, str16)')(-1,null,4,0,4096*2048*4,name);
  const ptr=kernel.func('void *MapViewOfFile(void *, uint32_t, uint32_t, uint32_t, size_t)')(handle,4,0,0,1280*32*4);
  const pixels=Buffer.from(koffi.view(ptr,1280*32*4));
  const viewer=new VideoViewer(service), start=Date.now(), latency=[], transit=[], gaps=[], buckets=[];
  let previous, first, forcedAt, recovery, forcedKey;
  try {
    await viewer.open('test',false,name);
    const session=viewer.sessions.get('test'), feedback=session.feedback, original=feedback.receive.bind(feedback);
    feedback.receive=frame=>{
      if(frame.codec==='h264'){
        transit.push(Date.now()+offset-frame.time);
        if(forcedAt && frame.key)forcedKey??=Date.now()-forcedAt;
      }
      original(frame);
    };
    while(Date.now()-start<9000){
      const frame=await viewer.next('test');
      if(frame.unchanged)continue;
      if(!frame.surface||frame.transport!==route||frame.width!==1280)throw Error('Unexpected surface or route');
      const now=Date.now();
      first??=now;
      if(previous)gaps.push(now-previous);
      previous=now;
      let stamp=0;
      for(let i=0;i<32;i++)if(pixels[(1280*16+i*32+16)*4]>128)stamp+=2**i;
      const delay=(now+offset-stamp)|0;
      if(Math.abs(delay)>2000)throw Error('Invalid frame timestamp '+delay);
      latency.push(delay);
      const index=Math.floor((now-first)/1000);
      buckets[index]=(buckets[index]||0)+1;
      if(forcedKey!=null)recovery??=now-forcedAt;
      if(!forcedAt&&now-first>5500){
        forcedAt=now;
        await peer.request('videoKey',{id:session.info.id});
      }
    }
    const stats=a=>{a.sort((a,b)=>a-b);return [a[Math.floor(a.length/2)],a[Math.floor(a.length*.95)],a.at(-1)];};
    console.log(JSON.stringify({route,rtt,first:first-start,frames:latency.length,buckets,sendToReceive:stats(transit),encodeToSurface:stats(latency),gaps:stats(gaps),forcedKey,recovery,bitrate:session.bitrate}));
  } finally {
    await viewer.closeAll();
    kernel.func('int UnmapViewOfFile(void *)')(ptr);
    kernel.func('int CloseHandle(void *)')(handle);
  }
}
try {
  await q.start();
  if(serving)await serve();else await receive();
} finally {
  q.close();
  rmSync(dir,{recursive:true,force:true});
}

