// Synthetic pictures only. Exercises the production encoder, encrypted channel and decoder.
import { spawn } from 'node:child_process';
import { writeFile,mkdtemp,rm } from 'node:fs/promises';
import {EventEmitter} from 'node:events';
import os from 'node:os';
import path from 'node:path';
import {QuicManager} from '../src/quic.js';
import { ffmpegPath, chooseEncoder, encoderArgs, AnnexBParser } from '../src/video-codec.js';
import { VideoHost, VideoViewer, syntheticRustCapture } from '../src/video.js';
import { connectVideo } from '../src/video-wire.js';
import { VideoFeedback } from '../src/adaptive-video.js';
const rust = process.argv.includes('--rust');
const exe = ffmpegPath(); if (!rust && !exe) throw Error('Set LANLINK_FFMPEG to an absolute executable path');
const encoder = rust ? 'rust-nvenc' : await chooseEncoder(exe); if (!encoder) throw Error('No H.264 encoder');
const peer = { remote: { id: 'video-fixture' } };
const mobile = process.argv.includes('--cadence');
const recoverySoak = mobile && process.argv.includes('--soak');
const androidRecovery = process.argv.includes('--android') && process.argv.includes('--quic') && process.argv.includes('--recovery');
const cycle = Number(process.env.LANLINK_VIDEO_CYCLE || 900);
if (!Number.isSafeInteger(cycle) || cycle < 180) throw Error('Invalid congestion cycle');
if (rust && !(androidRecovery || mobile && process.argv.includes('--quic'))) throw Error('Use --rust with --quic and --cadence or --android --recovery');
let faultChannel, firstOpen, lastSparse = -Infinity, faultInjected = false;
let dimensions = process.argv.includes('--android') && process.argv.includes('--hd') ? [1280,720] : [320,240];
if (rust && androidRecovery && process.argv.includes('--full-hd')) dimensions=[1920,1080];
const source = (_native, _h264, emit, failure, options = {}) => {
  const cadence = mobile || androidRecovery ? (options.bitrate < 1e6 ? 20 : options.targetFps) : process.argv.includes('--android') && process.argv.includes('--wide') ? 60 : 30;
  const [width,height]=dimensions;
  if (rust) {
    if (!options.rustCapture || !_h264) throw Error('Unexpected fallback in Rust probe');
    return syntheticRustCapture(width,height,frame=>deliver(frame),failure,options);
  }
  const gop = (recoverySoak || androidRecovery) && options.bitrate > 8e6 ? cadence * 2 : cadence;
  const limits = androidRecovery ? ['-maxrate',String(options.bitrate),'-bufsize',
    String(Math.max(100000,Math.round(options.bitrate*4/Math.max(24,cadence))))] : [];
  const p = spawn(exe, ['-hide_banner', '-loglevel', 'error', '-f', 'lavfi', '-i', `testsrc2=size=${width}x${height}:rate=${cadence}`, '-vf', 'realtime', '-an', '-c:v', encoder, ...encoderArgs(encoder, options.bitrate), '-bf', '0', '-g', String(gop), '-b:v', String(options.bitrate || 4000000), ...limits, '-bsf:v', 'h264_metadata=aud=insert', '-f', 'h264', '-flush_packets', '1', 'pipe:1'], { windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
  const parser = new AnnexBParser((data, key) => deliver({data,key,codec:'h264',width,height}));
  function deliver(frame) {
    if (androidRecovery && performance.now()-firstOpen >= 15000) {
      // Suppress frames before sequence allocation, including after an
      // encoder restart. Only a fresh QUIC channel clears this fault.
      const current = [...host.sessions.values()][0]?.rtc?.channel;
      if (!faultInjected && current) {
        faultChannel = current;
        faultInjected = true;
        console.log('Starting sparse IDR fault');
      }
      if (current === faultChannel) {
        if (!frame.key || performance.now()-lastSparse < 1900) return;
        lastSparse = performance.now();
      }
    }
    emit(frame);
  }
  p.stdout.on('data', d => parser.push(d)); p.stderr.on('data', d => process.stderr.write(d)); p.on('error', failure);
  return { close() { p.kill(); } };
};
const hostService=Object.assign(new EventEmitter(),{native:{},options:{host:'127.0.0.1',videoSource:source},authorize(p){if(p!==peer)throw Error('Unknown fixture');}});
const host = new VideoHost(hostService);
const control = Object.assign(new EventEmitter(),{socket:{remoteAddress:'127.0.0.1'},send(){},request:async(method,args)=>method==='quicOpen'?hostService.quic.offer(peer):method==='videoOpen'?host.open(peer,args):method==='videoKeep'?host.keep(peer,args.id,args.feedback):method==='videoKey'?host.keep(peer,args.id,{needKey:true}):method==='linkPing'||method==='release'?{}:host.stop(peer,args.id)});
let quicDir,quicClient;const viewerService={getPeer:()=>control};
const androidQuic = process.argv.includes('--android') && process.argv.includes('--quic');
if(process.argv.includes('--quic')){
  quicDir=await mkdtemp(path.join(os.tmpdir(),'lanlink-quic-video-'));peer.remote.id='a';control.remote={id:'b'};control.info={capabilities:{quic:1}};peer.info={capabilities:{quic:1}};Object.setPrototypeOf(peer,EventEmitter.prototype);EventEmitter.call(peer);peer.send=()=>{};
  peer.request=async()=>({});peer.socket={remoteAddress:'127.0.0.1'};
  const base=(id,p)=>({dir:path.join(quicDir,id),config:{id},group:{excluded:()=>false},peers:new Map([[p.remote.id,p]]),log(){},async returnLocal(){}});
  Object.assign(hostService,base('b',peer));hostService.handle=async(p,method,args)=>control.tcpFixture(method,args);control.tcpFixture=control.request;
  if (androidQuic) {
    if (androidRecovery) {
      hostService.handle = async (p,method,args) => {
        if (method === 'videoOpen') {
          if (!args.quic) throw Error('Expected QUIC');
          firstOpen ??= performance.now();
          console.log('QUIC media open',Math.round(performance.now()-firstOpen),args.maxFps,args.resumeBitrate);
        }
        if (method === 'videoKeep') {
          const second = Math.floor((performance.now()-firstOpen)/1000);
          const report = args.feedback;
          if (second%cycle>=40 && second%cycle<60) report.delayMs=180;
          else if (second%7===2) report.delayMs=Math.max(report.delayMs,45);
          const result = host.keep(p,args.id,report);
          const sample = host.sessions.get(args.id).stats.history.at(-1);
          console.log(JSON.stringify({second,encoded:sample.encoded,rejected:sample.rejected,blocked:sample.blocked,waiting:sample.waiting,
            generation:sample.generation,skipRequested:sample.skipRequested,drops:sample.rejected?sample.drops:undefined,
            received:report.frames,displayed:report.presented,submitted:report.submitted,
            decoded:report.decoded,decoderStarts:report.decoderStarts,adaptiveResizes:report.adaptiveResizes,
            acceptedAvc:report.acceptedAvc,inputTimeouts:report.inputTimeouts,
            bytes:report.bytes,mbps:result.bitrate/1e6,delay:report.delayMs,rtt:report.rttMs}));
          return result;
        }
        if (method === 'videoKey') console.log('IDR request');
        return control.tcpFixture(method,args);
      };
    }
    hostService.quic = new QuicManager(hostService);
    await hostService.quic.start();
    await writeFile('.tools/video-test-session.json', JSON.stringify(await hostService.quic.offer(peer)));
    await new Promise((resolve,reject)=>{
      const timer=setTimeout(()=>reject(Error('Android connection timeout')),8000);
      hostService.once('change',()=>{clearTimeout(timer);resolve();});
    });
  } else {
  quicClient=Object.assign(new EventEmitter(),base('a',control),{options:{host:'127.0.0.1'},async handle(){return {};}});
  hostService.quic=new QuicManager(hostService);quicClient.quic=new QuicManager(quicClient);await hostService.quic.start();await quicClient.quic.start();await quicClient.quic.connect(control);if(!control.quicConn)throw Error('Native QUIC negotiation failed');control.request=control.lanRequest;viewerService.quic=quicClient.quic;
  }
}
if(process.argv.includes('--rtc'))control.info={capabilities:{rtcVideo:1}};
if (mobile) {
  // Reproduce a fast phone's negotiation. Measure complete AVC frames before
  // decoding so a slow desktop JPEG conversion cannot skew delivery gaps.
  dimensions = [1920,1080];
  const channel = quicClient ? quicClient.quic.video(control, 1) : null;
  let connection, timer;
  try {
    const info = await host.open(peer, {h264:true, maxFps:60, maxBitrate:20_000_000, quic:channel ? 1 : undefined});
    connection = channel || await connectVideo('127.0.0.1', info);
    const session = host.sessions.get(info.id), feedback = new VideoFeedback(Date.now, () => performance.now());
    if (channel) channel.onNeedKey = () => host.keep(peer, info.id, {needKey:true});
    const gaps = [], windows = [];
    const totals = {rejected:0,blocked:0,skipRequested:0};
    let last;
    const started = performance.now();
    timer = setInterval(() => {
      const report = feedback.report();
      // One short delay peak every seven seconds, without sustained backlog.
      report.rttMs = 10;
      if (windows.length % 7 === 2) report.delayMs = Math.max(recoverySoak ? 45 : 95, report.delayMs);
      if (recoverySoak && windows.length % cycle >= 30 && windows.length % cycle < 50) report.delayMs = 180;
      host.keep(peer, info.id, report);
      if (channel) {
        const sample = session.stats.history.at(-1);
        for (const key of Object.keys(totals)) totals[key] += sample[key];
        if (sample.rejected) console.log(JSON.stringify({second:windows.length+1,drops:sample.drops}));
      }
      windows.push({frames:report.frames, fps:session.sourceFps, mbps:session.sourceRate/1e6, peak:report.delayMs});
      if (recoverySoak && windows.length % 30 === 0) console.log(JSON.stringify({second:windows.length, ...windows.at(-1),
        minFrames:Math.min(...windows.slice(-30).map(w=>w.frames)), restarts:session.generation-1}));
    }, 1000);
    const duration = recoverySoak ? Number(process.env.LANLINK_VIDEO_SECONDS || 3600) : 18;
    while (windows.length < duration) {
      const frame = await connection.next();
      if (recoverySoak) frame.time -= Math.floor((performance.now()-started)/20000);
      feedback.receive(frame);
      if (frame.codec === 'ping') continue;
      const now = performance.now();
      if (last != null) gaps.push(now - last);
      last = now;
    }
    gaps.sort((a,b) => a-b);
    if (recoverySoak) {
      const restored = [];
      for(let i=50;i+120<=duration;i+=cycle) restored.push(windows.slice(i,i+120).findIndex(w=>w.mbps>=16 && w.frames>=48));
      const stalls = windows.filter(w=>w.frames<=1).length;
      console.log(JSON.stringify({seconds:(performance.now()-started)/1000,restored,stalls,total:windows.reduce((n,w)=>n+w.frames,0)}));
      if (restored.includes(-1) || stalls || windows.at(-1).mbps<16) throw Error('Sustained recovery failed');
    }
    if (rust && session.generation !== 1) throw Error('Rust encoder restarted');
    console.log(JSON.stringify({encoder, transport:channel?'quic':'tcp', ...totals, windows:recoverySoak?undefined:windows, restarts:session.generation-1,
      p95Ms:Math.round(gaps[Math.floor(gaps.length*.95)]), maxMs:Math.round(gaps.at(-1)), over100ms:gaps.filter(g=>g>100).length}));
  } finally {
    clearInterval(timer);
    connection?.socket?.destroy();
    channel?.close();
    await host.closeAll();
    if(quicClient){quicClient.quic.close();hostService.quic.close();await rm(quicDir,{recursive:true,force:true});}
  }
} else if (androidRecovery) {
  const seconds = Number(process.env.LANLINK_VIDEO_SECONDS || 180);
  try {
    // Android polls once per second in guest time. Leave margin for
    // scheduler jitter and stop promptly when its QUIC connection closes.
    const deadline = performance.now()+(seconds*1.1+15)*1000;
    while (performance.now() < deadline && (!firstOpen || peer.quicConn)) {
      await new Promise(resolve=>setTimeout(resolve,500));
    }
  } finally {
    await host.closeAll();
    hostService.quic.close();
    await rm(quicDir,{recursive:true,force:true});
  }
} else if (process.argv.includes('--android')) {
  const info = await host.open(peer, { h264: true, quic: androidQuic ? 1 : undefined,
    maxFps: process.argv.includes('--wide') ? 60 : 30,
    maxBitrate: process.argv.includes('--wide') ? 20000000 : undefined });
  if (!androidQuic) await writeFile('.tools/video-test-session.json', JSON.stringify(info));
  console.log('Android synthetic stream ready; encoder=' + encoder);
  const keep = setInterval(() => { try { host.keep(peer, info.id); } catch {} }, 2500);
  setTimeout(async () => { clearInterval(keep); host.closeAll(); hostService.quic?.close(); if(quicDir)await rm(quicDir,{recursive:true,force:true}); }, androidQuic ? 20000 : 90000);
} else {
  const viewer = new VideoViewer(viewerService); const times = [], start = performance.now(); let firstFrame, reduced;
  try {
    await viewer.open('fixture');if(process.argv.includes('--rtc')&&!viewer.sessions.get('fixture').rtc)throw Error('WebRTC must be negotiated');if(process.argv.includes('--quic')&&!viewer.sessions.get('fixture').rtc?.manager)throw Error('QUIC must be negotiated');
    for (let i = 0; i < 120; i++) { if (i === 50) { const id=[...host.sessions.keys()][0]; const before=host.sessions.get(id).adaptive.rate; const update=host.keep(peer,id,{delayMs:180,rttMs:20}); if(update.bitrate!==Math.round(before*.65/100000)*100000) throw Error('Adaptive bitrate failed'); reduced=before/1e6+' → '+update.bitrate/1e6+' Mbps'; } const frame = await viewer.next('fixture'); if (frame.codec !== 'h264' || frame.width !== 320 || !Buffer.from(frame.data, 'base64').subarray(0, 2).equals(Buffer.from([255,216]))) throw Error('Decoded frame invalid'); firstFrame ??= performance.now(); if (i >= 30) times.push(performance.now()); }
    const fps = 89 * 1000 / (times.at(-1) - times[0]); if (fps < 15) throw Error('Synthetic throughput below 15 fps: ' + fps);
    if(process.argv.includes('--soak')){
      dimensions=[720,1600];[...host.sessions.values()][0].restart();
      const buckets=[],end=Date.now()+180000;let at=performance.now(),count=0,measured=[];
      while(Date.now()<end){const frame=await viewer.next('fixture');if(frame.unchanged)continue;count++;measured.push(frame.fps);
        // A short consumer scheduling stall must not repeatedly lose the IDR.
        if(count%90===0)await new Promise(r=>setTimeout(r,90));
        const now=performance.now();if(now-at>=15000){const actual=count*1000/(now-at),reported=measured.reduce((a,b)=>a+b,0)/measured.length;buckets.push({fps:+actual.toFixed(1),reported:+reported.toFixed(1),pending:viewer.sessions.get('fixture').rtc?.queue.frames.length||0});console.log(JSON.stringify({soakBucket:buckets.at(-1)}));if(actual<15)throw Error('Sustained stream below 15 fps');if(Math.abs(actual-reported)>6)throw Error('Recent delivered FPS diverges from throughput');at=now;count=0;measured=[];}}
      console.log(JSON.stringify({soak:'PASS',seconds:180,resolution:'720x1600',buckets}));dimensions=[320,240];[...host.sessions.values()][0].restart();
    }
    const session=[...host.sessions.values()][0], connection=viewer.sessions.get('fixture').connection;
    for(const next of [[240,640],[640,240],[320,240]]) {
      dimensions=next;session.restart();let matched=0,deadline=Date.now()+8000;
      while(matched<8 && Date.now()<deadline) {
        const frame=await viewer.next('fixture');if(frame.width!==next[0] || frame.height!==next[1])continue;
        const jpeg=Buffer.from(frame.data,'base64');let size;
        for(let offset=2;offset+9<jpeg.length;) { const marker=jpeg[offset+1],length=jpeg.readUInt16BE(offset+2);if([0xc0,0xc1,0xc2].includes(marker)){size=[jpeg.readUInt16BE(offset+7),jpeg.readUInt16BE(offset+5)];break;} if(length<2)break;offset+=2+length; }
        if(!size || size[0]!==next[0] || size[1]!==next[1])throw Error('Decoded JPEG retained stale dimensions: '+size+' expected '+next);
        matched++;
      }
      if(matched<8 || viewer.sessions.get('fixture').connection!==connection)throw Error('Rotation must recover on the same media connection');
    }
    // Drop the live media socket, then negotiate a new encrypted stream and decoder.
    for (const session of host.sessions.values()){if(session.rtc)session.rtc.close();else session.active?.destroy();}
    await new Promise(resolve => setTimeout(resolve,100));
    await viewer.close('fixture'); await viewer.open('fixture');
    const recovered = await viewer.next('fixture');
    if(recovered.codec !== 'h264' || recovered.width !== 320) throw Error('H.264 recovery failed');
    console.log(JSON.stringify({ result: 'PASS', encoder, adaptiveBitrate: reduced + '; decoder continued after encoder restart', rotation: '240x640 → 640x240 → 320x240, decoded pixels match metadata, same connection', decodedFrames: times.length, firstFrameMs: Math.round(firstFrame - start), decodedFps: Math.round(fps * 10) / 10, note: 'Loopback synthetic throughput, not input-to-display latency' }));
  } finally { await viewer.closeAll(); host.closeAll();if(quicClient){quicClient.quic.close();hostService.quic.close();await rm(quicDir,{recursive:true,force:true});} }
}
