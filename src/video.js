import net from 'node:net';
import { availableParallelism } from 'node:os';
import { existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import {performance} from 'node:perf_hooks';
import { randomBytes, randomUUID } from 'node:crypto';
import { spawn } from 'node:child_process';
import { BinaryReader, packFrame, serverHandshake, connectVideo } from './video-wire.js';
import { ffmpegPath, chooseEncoder, encoderArgs, AvcTagParser, AnnexBParser, createDecoder, stopVideoProcess } from './video-codec.js';
import { AdaptiveFrameRate, AdaptiveVideo, VideoFeedback, VIDEO_RATE, rateCeiling, startRate } from './adaptive-video.js';
import {RtcVideo} from './rtc-video.js';
import {FramePacer, FrameRate} from './frame-rate.js';
import {openVideoSurface} from './video-surface.js';
import {audioAvailable, playAudio, serveAudio} from './stream-audio.js';
const macBridge = fileURLToPath(new URL('../native/macos/LanLinkBridge', import.meta.url));

// The Swift bridge sends a length, key flag and Annex B payload. Read each
// fragmented IDR into one buffer. Neither a partial write nor a delta before
// the first key can establish that the encoder is producing usable pictures.
export async function readMacFrames(pipe, signal, emit) {
  const reader = new BinaryReader(pipe);
  let started = false;
  let timer = setTimeout(() => pipe.destroy(Error('等待原生画面超时')), 3000);
  try {
    while (!signal.aborted) {
      const size = (await reader.read(4)).readUInt32BE();
      if (size < 2 || size >= 4 * 1024 * 1024) throw Error('原生画面帧长度无效');
      const packet = await reader.read(size);
      if (signal.aborted) return;
      const key = packet[0] === 1;
      if (!started) {
        if (!key) continue;
        started = true;
        clearTimeout(timer);
        timer = setTimeout(() => pipe.destroy(Error('原生画面停止输出')), 2000);
      } else timer.refresh();
      emit(packet.subarray(1), key);
    }
  } catch (error) {
    if (!signal.aborted) throw Object.assign(error, {captureStarted:started});
  } finally { clearTimeout(timer); }
}

async function runMacCapture(width, height, fps, bitrate, signal, emit, control) {
  if (signal.aborted) return;
  const child = spawn(macBridge, ['--video-capture', ...[width,height,fps,bitrate].map(String)],
    {stdio:['pipe','pipe','ignore']});
  // Keep the capture session and its last image alive across key requests.
  // Zero means IDR. A nonzero command changes only the average bitrate.
  child.stdin.on('error', () => { delete control.command; });
  control.command = value => {
    if (signal.aborted || !child.stdin.writable || child.stdin.writableNeedDrain) return false;
    const data = Buffer.alloc(4);
    data.writeUInt32BE(value);
    child.stdin.write(data);
    if (value) control.bitrate = value;
    return true;
  };
  const cancel = () => { void stopVideoProcess(child); };
  signal.addEventListener('abort', cancel, {once:true});
  child.on('error', error => child.stdout.destroy(error));
  try {
    await readMacFrames(child.stdout, signal, (data, key) =>
      emit({codec:'h264', width, height, key, data, encoder:'videotoolbox'}));
  } finally {
    delete control.command;
    signal.removeEventListener('abort', cancel);
    await stopVideoProcess(child);
  }
}

// A replaced stream can leave its codec stopping after it leaves sessions. Keep
// every shutdown until completion so an immediate application exit cannot orphan it.
function closeCodec(codec, pending) {
  if (!codec) return;
  let done;
  try { done = Promise.resolve(codec.close()); } catch (error) { done = Promise.reject(error); }
  pending.add(done);
  const finished = () => pending.delete(done);
  done.then(finished, finished);
  return done;
}
async function drainCodecs(pending) {
  while (pending.size) await Promise.allSettled([...pending]);
}

async function runWindowsCapture(exe, args, signal, onFrame, startupMs = 0) {
  if (signal.aborted) return;
  const child = spawn(exe, args, { windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
  let detail = '', timer;
  const abort = () => { void stopVideoProcess(child); };
  signal.addEventListener('abort', abort, { once: true });
  try {
    await new Promise((resolve, reject) => {
      let ended = false, started = false;
      const finish = (error) => {
        if (ended) return;
        ended = true;
        if (signal.aborted || !error) resolve(); else reject(error);
      };
      if (startupMs) timer = setTimeout(() => finish(Error(started ? 'DXGI 停止输出画面' : 'DXGI 等待首个关键帧超时')), startupMs);
      const parser = new AvcTagParser((data, key) => {
        if (ended || signal.aborted || !started && !key) return;
        started = true;
        timer?.refresh();
        onFrame(data, key);
      });
      child.stderr.on('data', data => { detail = (detail + data).slice(-400); });
      child.stdout.on('data', data => {
        if (ended || signal.aborted) return;
        try { parser.push(data); } catch (error) { finish(error); }
      });
      child.on('error', finish);
      child.on('close', () => finish(Error('H.264 采集结束：' + detail.trim())));
    });
  } finally {
    clearTimeout(timer);
    signal.removeEventListener('abort', abort);
    await stopVideoProcess(child);
  }
}

function sameCaptureRange(a,b,largeDisplay) {
  return [1000000,2000000,3000000].every(limit=>(a<limit)===(b<limit)) &&
    (!largeDisplay || (a<16000000)===(b<16000000)) &&
    (a>VIDEO_RATE.legacy)===(b>VIDEO_RATE.legacy);
}

export function captureVideo(native, h264, emit, failure, options = {}) {
  const control = {};
  let stopped = false, process, timer, wake, closing;
  const abort = new AbortController();
  const pause = ms => stopped ? Promise.resolve() : new Promise(resolve => { wake=resolve;timer=setTimeout(()=>{wake=null;timer=null;resolve();},ms); });
  const task = (async () => {
    // Native ScreenCaptureKit doesn't depend on FFmpeg. Probe the fallback
    // only if the native bridge actually fails.
    const macCapture = h264 && !native.disabled && globalThis.process.platform === 'darwin' && existsSync(macBridge);
    const exe = ffmpegPath();
    let encoder = !macCapture && h264 && !native.disabled ? await chooseEncoder(exe, abort.signal) : null;
    if (stopped) return;
    const windows = globalThis.process.platform === 'win32';
    const dxgiCaps = windows && encoder && encoder !== 'libopenh264' && native.call
      ? await native.call('capabilities', {}, 1500).catch(() => null) : null;
    if (stopped) return;
    const caps = dxgiCaps || native.capabilities;
    const originalWidth = Math.round(caps.width || 1280), originalHeight = Math.round(caps.height || 720);
    const rate = Math.max(VIDEO_RATE.min, Math.min(VIDEO_RATE.max, options.bitrate || VIDEO_RATE.start));
    const baseFps = rate < 1000000 ? 20 : options.targetFps === 24 ? 24 : 30;
    const fps = options.targetFps === 60 && rate >= 3000000 ? 60 : baseFps;
    // 2560 needs both a viewer that asked for it and enough rate to stay sharp.
    const maxSide = rate < 1000000 ? 960 : rate < 2000000 ? 1280 : rate >= 16000000 && options.maxSide >= 2560 ? 2560 : 1920;
    const scale = Math.min(1, maxSide / Math.max(originalWidth, originalHeight));
    const width = Math.max(2, Math.floor(originalWidth * scale / 2) * 2), height = Math.max(2, Math.floor(originalHeight * scale / 2) * 2);
    if (macCapture) {
      for (let attempt = 0; !stopped; attempt++) {
        try {
          await runMacCapture(width, height, fps, control.bitrate ?? rate, abort.signal, emit, control);
          break;
        } catch (error) {
          if (stopped) return;
          if (attempt || !error.captureStarted) {
            options.log?.('原生画面采集不可用，切换兼容采集：' + error.message);
            break;
          }
          options.log?.('Mac 原生采集中断，正在重建采集：' + error.message);
        }
      }
      if (!stopped) encoder = await chooseEncoder(exe, abort.signal);
      if (stopped) return;
    }
    if (encoder && ['win32', 'darwin'].includes(globalThis.process.platform)) {
      // The rate buffer holds about four frames, so one large picture cannot
      // queue behind the link for longer than that. Above the legacy range the
      // key frame interval doubles: periodic key frames are the largest bursts.
      const settings = targetFps => ['-c:v', encoder, ...encoderArgs(encoder, rate), '-bf', '0', '-g', String(rate > VIDEO_RATE.legacy ? targetFps * 2 : targetFps), '-b:v', String(rate), '-maxrate', String(rate), '-bufsize', String(Math.max(100000, Math.round(rate * 4 / Math.max(24, targetFps)))), '-bsf:v', 'h264_metadata=aud=insert',
        ...(windows ? ['-f', 'flv', '-flvflags', 'no_duration_filesize'] : ['-f', 'h264']), '-flush_packets', '1', 'pipe:1'];
      const output = (data, key) => emit({ codec: 'h264', width, height, key, data, encoder });
      if (windows) {
        // FFmpeg's DXGI output index cannot be matched to our primary monitor
        // by dimensions alone. Keep GDI for multiple displays and portrait.
        if (dxgiCaps?.singleDisplay === true && originalWidth >= originalHeight) {
          const targetFps = fps;
          const sizeMatches = width === originalWidth && height === originalHeight;
          // NVENC can consume the Desktop Duplication texture directly. Other
          // encoders, and any scaling, use the broadly supported download path.
          const direct = sizeMatches && encoder === 'h264_nvenc';
          const scaleGraph = direct ? '' : `,hwdownload,format=bgra${sizeMatches ? '' : `,scale=${width}:${height}:flags=bilinear`},format=${encoder === 'h264_nvenc' ? 'yuv420p' : 'nv12'}`;
          const graph = `ddagrab=framerate=${targetFps}:video_size=${originalWidth}x${originalHeight}${scaleGraph}[screen]`;
          try {
            await runWindowsCapture(exe, ['-hide_banner', '-loglevel', 'error', '-filter_complex', graph, '-map', '[screen]', '-an', ...settings(targetFps)], abort.signal, output, 2500);
          } catch (error) { options.log?.('DXGI 采集不可用，回到 GDI H.264：' + error.message); }
          if (stopped) return;
        }
        const source = ['-f', 'gdigrab', '-framerate', String(baseFps), '-draw_mouse', '1', '-offset_x', '0', '-offset_y', '0', '-video_size', `${originalWidth}x${originalHeight}`, '-i', 'desktop'];
        await runWindowsCapture(exe, ['-hide_banner', '-loglevel', 'error', ...source, '-an', '-vf', `scale=${width}:${height}:flags=fast_bilinear,format=yuv420p`, ...settings(baseFps)], abort.signal, output);
        return;
      }
      // JPEG dimensions arrive in the first image. FFmpeg's default stream
      // analysis otherwise buffers about five seconds before encoding it.
      const source = ['-probesize', '32', '-analyzeduration', '0', '-f', 'image2pipe', '-framerate', String(fps), '-c:v', 'mjpeg', '-i', 'pipe:0'];
      const args = ['-hide_banner', '-loglevel', 'error', ...source, '-an', '-vf', `scale=${width}:${height}:flags=fast_bilinear,format=yuv420p`, ...settings(fps)];
      process = spawn(exe, args, { windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] });
      let error = ''; process.stderr.on('data', d => { error = (error + d).slice(-1200); }); process.stdin.on('error', () => {});
      const parser = new AnnexBParser(output);
      process.stdout.on('data', d => { try { parser.push(d); } catch (e) { failure(e); } }); process.on('error', failure); process.on('exit', () => { if (!stopped) failure(Error('H.264 编码不可用，正在降级：' + error.slice(-180))); });
      // ScreenCaptureKit retains the existing macOS screen permission identity.
      while (!stopped) { const start = Date.now(); const frame = await native.call('screen'); if (!stopped && process.stdin.writableLength < 256 * 1024) process.stdin.write(Buffer.from(frame.data, 'base64')); await pause(Math.max(1, 1000 / fps - (Date.now() - start))); }
    } else {
      const jpeg = rate <= 500000 ? {maxWidth:640,quality:.35} : rate < 1000000 ? {maxWidth:960,quality:.45} : rate < 2000000 ? {maxWidth:1280,quality:.55} : rate <= VIDEO_RATE.legacy ? {maxWidth:1440,quality:.65} : {maxWidth:1920,quality:.8};
      while (!stopped) { const start = Date.now(); const frame = await native.call('screen',jpeg), data = Buffer.from(frame.data, 'base64'); if (!stopped) emit({ codec: 'jpeg', width: frame.width, height: frame.height, data, key: true }); await pause(Math.max(1, Math.max(50, data.length * 8000 / rate) - (Date.now() - start))); }
    }
  })(); task.catch(e => { if (!stopped) failure(e); });
  return Object.assign(control, { close() { if (closing) return closing; stopped = true; abort.abort(); clearTimeout(timer); wake?.();wake=null;return closing=Promise.allSettled([task,stopVideoProcess(process)]); } });
}

export class VideoHost {
  constructor(service) { this.service = service; this.sessions = new Map(); this.stopping = new Set(); }
  async open(peer, options = {}) {
    const s = this.service; s.authorize(peer, 'screen'); this.closePeer(peer.remote.id);
    if (this.sessions.size >= 2) throw Error('屏幕串流会话已满');
    // werift carries frames over a pure JavaScript SCTP stack; keep it in the
    // range it was validated for. QUIC Datagram and TCP use the viewer's ceiling.
    const quicVideo = Number.isInteger(options.quic) && options.quic > 0 && peer.quicConn;
    const ceiling = !quicVideo && typeof options.rtc === 'string' ? VIDEO_RATE.legacy : rateCeiling(options.maxBitrate);
    const wide = ceiling > VIDEO_RATE.legacy;
    const id = randomUUID(), secret = randomBytes(32), session = { id, peer, expires: Date.now() + 10000, sockets: new Set(), adaptive: new AdaptiveVideo(startRate(ceiling), undefined, ceiling), cadence: new AdaptiveFrameRate(options.maxFps, undefined, wide ? 60 : 30), generation: 0 };
    this.sessions.set(id, session);
    const fail = () => this.close(id);
    const startSource=(send,queued)=>{
      let waitingKey=true,blockedAt=0,h264=options.h264===true;
      // TCP can still be full when congestion first triggers an IDR. Wait
      // for the old bytes to leave before asking VideoToolbox for recovery.
      const tcp = session.rtc ? null : session.active;
      let drainKeyAt = -Infinity;
      const recoverOnDrain = () => {
        if (!waitingKey || !session.source?.command || session.requestedKey || !this.sessions.has(id)) return;
        // Avoid repeatedly filling a slow socket with the same large IDR.
        const now = performance.now();
        if (now - drainKeyAt < 250) return;
        drainKeyAt = now;
        try { s.authorize(peer, 'screen'); session.updateSource(); } catch { fail(); }
      };
      tcp?.on('drain', recoverOnDrain);
      if(quicVideo)session.rtc.onSendDrop=()=>{
        if(!this.sessions.has(id))return;
        // A frame expired before native admission, so the receiver may see
        // consecutive sequence numbers even though an AVC reference is missing.
        waitingKey=true;
        const reduced=session.adaptive.congested(queued());
        if(reduced||Date.now()-session.keyAt>1000)session.updateSource();
      };
      const emit=frame=>{if(!this.sessions.has(id))return;try{
        if(frame.codec!=='ping' && !session.sourceReady){
          session.sourceReady=true;
          session.coldEncoder=frame.codec==='h264' && !session.source?.command;
          // Finish startup before applying the latest capture change. A stale
          // callback must never restart a replacement or a closed session.
          const generation=session.generation;
          if(restartPending || settingsChanged())queueMicrotask(()=>{
            if(generation!==session.generation || !this.sessions.has(id))return;
            if(restartPending)session.restart();
            else if(settingsChanged())session.updateSource(false);
          });
        }
        if(frame.key)session.requestedKey=false;
        s.authorize(peer,'screen');const backlog=queued(),budget=Math.max(32768,Math.min(wide?512*1024:128*1024,session.adaptive.rate/8*.2));
        if (backlog > budget) {
          if (frame.codec !== 'ping') waitingKey = true;
          blockedAt ||= Date.now();
          if (session.adaptive.congested(backlog)) {
            const generation = session.generation;
            queueMicrotask(() => {
              if (session.generation === generation) session.updateSource(!tcp || !session.source?.command);
            });
          }
          if (Date.now() - blockedAt > 5000) fail();
          return;
        }
        // A write below Node's high-water mark need not emit 'drain'.
        blockedAt = 0;
        if (waitingKey && frame.codec === 'h264' && !frame.key) {
          if (tcp && !backlog) recoverOnDrain();
          return;
        }
        session.lastSent=Date.now();if(send(frame)===false){waitingKey=true;if(session.adaptive.congested(Math.max(backlog,128*1024)))queueMicrotask(()=>session.updateSource());}else if(frame.codec!=='ping')waitingKey=false;
      }catch{fail();}};
      session.ping=()=>emit({codec:'ping',width:1,height:1,key:false,data:Buffer.alloc(0)});
      let restartPending=false;
      const settingsChanged=()=>session.sourceRate!==session.adaptive.rate || session.sourceFps!==session.cadence.fps;
      session.updateSource=(needKey=true)=>{
        // Startup already owes a keyframe. Coalesce rate/cadence changes, but
        // never treat repeated keyframe feedback as a new capture request.
        if(!this.sessions.has(id)||!session.sourceReady)return;
        // Preserve the encoder only within the same resolution, cadence and
        // H.264 profile. A second unanswered key request uses the cold path.
        const rate=session.adaptive.rate;
        const largeDisplay = options.maxSide === 2560 &&
          Math.max(s.native?.capabilities?.width || 0, s.native?.capabilities?.height || 0) > 1920;
        if(session.source?.command && (!needKey || !session.requestedKey) &&
           session.sourceFps===session.cadence.fps && sameCaptureRange(session.sourceRate,rate,largeDisplay)){
          const updated=rate===session.sourceRate || session.source.command(rate);
          if(updated && (!needKey || session.source.command(0))){
            session.sourceRate=rate;
            if(needKey){waitingKey=true;session.requestedKey=true;session.keyAt=Date.now();}
            return;
          }
        }
        session.restart();
      };
      session.restart=(force=false)=>{
        if(!this.sessions.has(id))return;
        if(!force && session.source && !session.sourceReady){restartPending=true;return;}
        restartPending=false;
        session.requestedKey=false;
        const generation=++session.generation;closeCodec(session.source,this.stopping);
        waitingKey=true;session.sourceReady=false;session.sourceRate=session.adaptive.rate;session.sourceFps=session.cadence.fps;session.keyAt=Date.now();
        session.pacer?.close();
        session.pacer=h264 && session.sourceFps===60 ? new FramePacer(emit) : null;
        session.source=(s.options.videoSource||captureVideo)(s.native,h264,frame=>{
          if(generation!==session.generation)return;
          if(session.pacer && frame.codec==='h264')session.pacer.push(frame);
          else emit(frame);
        },error=>{
          queueMicrotask(()=>{
            if(generation!==session.generation||!this.sessions.has(id))return;
            if(h264){h264=false;s.log?.('视频编码不可用，已切换兼容画面：'+(error?.message||'编码器已退出'));session.restart(true);}
            else fail();
          });
        },{bitrate:session.sourceRate, targetFps: session.sourceFps, maxSide: wide && options.maxSide === 2560 ? 2560 : 1920, log: s.log?.bind(s)});
      };session.restart();
    };
    session.timer = setInterval(() => { try { if (Date.now() > session.expires) throw Error(); s.authorize(peer, 'screen'); if (Date.now() - (session.lastSent || 0) > 1000) session.ping?.(); } catch { fail(); } }, 500);
    session.server = net.createServer(async socket => {
      if (session.sockets.size >= 2 || session.active) { socket.destroy(); return; }
      session.sockets.add(socket); socket.setNoDelay(true); socket.setTimeout(5000, () => socket.destroy()); socket.on('error', () => {});
      socket.on('close', () => { session.sockets.delete(socket); if (session.active === socket) fail(); });
      try {
        const key = await serverHandshake(socket, secret); s.authorize(peer, 'screen');
        if (!this.sessions.has(id) || session.active) throw Error();
        session.active = socket; socket.setTimeout(0); session.server.close();let sequence=0;
        startSource(frame=>{socket.write(packFrame(key,sequence++,frame));return true;},()=>socket.writableLength);
      } catch { socket.destroy(); }
    });
    session.server.on('error', fail);
    try { await new Promise((resolve, reject) => { session.server.once('error', reject); session.server.listen(0, s.options.host || '0.0.0.0', resolve); }); s.authorize(peer, 'screen'); if (!this.sessions.has(id)) throw Error('串流请求已结束');
      const info={protocol:1,id,port:session.server.address().port,key:secret.toString('hex')};
      if(quicVideo){
        session.rtc=s.quic.video(peer,options.quic);session.active=session.rtc;info.quic=options.quic;
        session.server.close();startSource(frame=>session.rtc.send(frame),()=>session.rtc.queued);
      }
      else if(typeof options.rtc==='string' && options.rtc.length<200000){session.rtc=new RtcVideo();info.rtc=await session.rtc.answer(options.rtc);session.rtc.ready().then(()=>{s.authorize(peer,'screen');if(!this.sessions.has(id))return;session.active=session.rtc;session.server.close();startSource(frame=>session.rtc.send(frame),()=>session.rtc.queued);}).catch(fail);}
      if (options.audio === 1 && options.audioRouting !== 1 && !s.native.disabled && audioAvailable()) {
        try {
          s.authorize(peer,'audio');
          const audio = await serveAudio(s.options.host || '0.0.0.0', () => {
            if (!this.sessions.has(id)) throw Error('会话已结束');
            s.authorize(peer, 'screen');s.authorize(peer,'audio');
          });
          if (!this.sessions.has(id)) audio.close();
          else { session.audio = audio; info.audio = audio.info; }
        } catch (error) { s.log?.('声音串流不可用：' + error.message); }
      }
      return info; }
    catch (e) { fail(); throw e; }
  }
  keep(peer, id, feedback) { this.service.authorize(peer, 'screen'); const session = this.sessions.get(id); if (!session || session.peer !== peer) throw Error('串流已结束'); session.expires = Date.now() + 10000;
    const queued = session.rtc?.queued || session.active?.writableLength || 0;
    session.bulkPressure = feedback?.rttMs > 120 || feedback?.delayMs > 75 || feedback?.stalledMs > 1500;
    const now=Date.now();
    const keyInterval=session.source?.command && !session.requestedKey ? 250 : 1000;
    const needKey=!!feedback?.needKey && now-(session.keyAt||0)>keyInterval;
    // A missing datagram can invalidate an entire GOP without increasing
    // measured transit time. Count repeated recovery requests as congestion.
    const repeatedLoss=needKey && session.rtc?.manager && now-session.lossAt<2500;
    if(needKey && session.sourceReady)session.lossAt=now;
    const changed = repeatedLoss ? session.adaptive.congested(queued)
      : feedback && session.adaptive.feedback(feedback, queued, session.coldEncoder);
    const cadenceChanged = feedback && session.cadence.feedback(feedback, session.adaptive.rate, queued);
    if(changed || cadenceChanged || session.sourceRate!==undefined&&(session.sourceRate!==session.adaptive.rate || session.sourceFps!==session.cadence.fps) || needKey)
      session.updateSource?.(needKey);
    return { bitrate: session.adaptive.rate }; }
  stop(peer, id) { if (this.sessions.get(id)?.peer === peer) this.close(id); return {}; }
  close(id) { const session = this.sessions.get(id); if (!session) return; this.sessions.delete(id); clearInterval(session.timer); session.pacer?.close(); closeCodec(session.source,this.stopping); session.audio?.close(); session.audioTunnel?.close(); session.rtc?.close(); session.tunnel?.close(); for (const socket of session.sockets) socket.destroy(); session.server?.close(); }
  closePeer(id) { for (const session of this.sessions.values()) if (session.peer.remote.id === id) this.close(session.id); }
  closeAll() { for (const id of this.sessions.keys()) this.close(id); return drainCodecs(this.stopping); }
}

// A single latest decoded frame per viewer. No frame history or unbounded UI queue.
export class VideoViewer {
  macRefreshRetry = new WeakMap();
  constructor(service) { this.service = service; this.sessions = new Map(); this.opening = new Map();this.rtcCooldown=new Map();this.stopping=new Set();this.tcpRetry=new WeakMap(); }
  async open(id, jpegOnly = false, surfaceName, audio = false) {
    if (this.opening.has(id)) throw Error('CONTROL_CONFLICT: 正在连接该设备的画面');
    // Reserve the outgoing direction before awaiting close or negotiation. Otherwise
    // two peers can both accept each other's incoming request while opening a view.
    const intent = this.service.beginOutgoing?.(id) || { id, cancelled: false }; this.opening.set(id, intent);
    const check = () => { if (intent.cancelled) throw Error('CONTROL_ENDED: 画面请求已取消'); this.service.checkOutgoing?.(intent); };
    let peer, info, session,rtc;
    try {
    await this.close(id, false); check(); peer = this.service.getPeer(id); const exe = ffmpegPath();
    // The ceiling follows what this machine can decode and present in real time.
    // Pictures above 1920 are only requested for a raw pixel surface: converting
    // them to JPEG for a compatibility window costs more than the detail gains.
    const cores = availableParallelism();
    const media = { audioRouting: 1, h264: !!exe && !jpegOnly, maxFps: cores >= 4 ? 60 : 30, maxBitrate: cores >= 8 ? VIDEO_RATE.max : cores >= 4 ? 20000000 : VIDEO_RATE.legacy, maxSide: cores >= 8 && typeof surfaceName === 'string' ? 2560 : 1920, ...(audio && audioAvailable() ? { audio: 1 } : {}) };
    // A large VideoToolbox IDR can span hundreds of datagrams. Prefer TCP
    // even if QUIC control is still negotiating when the window opens.
    const macVideo = peer.info?.platform === 'darwin';
    const reliableMac = macVideo && media.h264 && !peer.fastLink &&
      (peer.quicConn || !this.service.options?.noRtc && peer.info?.capabilities?.rtcVideo === 1) &&
      (this.tcpRetry.get(peer)||0)<Date.now() && (this.rtcCooldown.get(id)||0)<Date.now();
    if(!reliableMac&&!peer.fastLink&&peer.quicConn&&(this.rtcCooldown.get(id)||0)<Date.now()){try{const channel=randomBytes(4).readUInt32BE()||1;rtc=this.service.quic.video(peer,channel);info=await peer.request('videoOpen',{...media,quic:channel});check();if(info.quic!==channel)throw Error('QUIC 串流未协商');}catch{rtc?.close();rtc=null;this.rtcCooldown.set(id,Date.now()+30000);if(info)await peer.request('videoStop',{id:info.id},1500).catch(()=>{});check();}}
    const preferRtc=!reliableMac&&!rtc&&!this.service.options?.noRtc && !peer.fastLink && peer.info?.capabilities?.rtcVideo===1 && (this.rtcCooldown.get(id)||0)<Date.now();
    if(preferRtc){try{rtc=new RtcVideo();info=await peer.request('videoOpen',{...media,rtc:await rtc.offer()});check();if(!info.rtc)throw Error('对方未提供 RTC');await rtc.accept(info.rtc);await rtc.ready();check();}catch(error){rtc?.close();rtc=null;this.rtcCooldown.set(id,Date.now()+30000);if(info)await peer.request('videoStop',{id:info.id},1500).catch(()=>{});check();}}
    if(!rtc)info = await peer.request('videoOpen', media); check();
    session = { targetId:id,peer, info, abort: new AbortController(), until: Date.now() + 10000, frame: null, waiter: null, closed: false, delivered: new FrameRate(), feedback: new VideoFeedback(Date.now, () => performance.now()), surface: jpegOnly ? null : openVideoSurface(surfaceName) };
    this.sessions.set(id, session);
    if(rtc){
      session.rtc=rtc;session.connection=rtc;
      rtc.onNeedKey=()=>peer.request('videoKey',{id:info.id},1500).catch(()=>{});
    }else{
      session.route = await this.service.links?.videoEndpoint(peer, info);
      try {
        session.connection = await connectVideo(session.route?.host || peer.socket.remoteAddress, session.route?.info || info, session.abort.signal);
      } catch (error) {
        check();
        if(!reliableMac || session.closed)throw error;
        this.tcpRetry.set(peer,Date.now()+30000);
        throw Error('VIDEO_STALLED: 正在切换视频通道');
      }
    }
    check();
    if (this.sessions.get(id) !== session || session.closed) throw Error('CONTROL_ENDED: 画面请求已取消');
    if (media.audio) this.updateAudio(session, info);
    // ScreenCaptureKit's bridge refreshes even a perfectly static desktop
    // every ~560 ms. A transport ping cannot stand in for a decoded picture.
    // Other hosts (notably Android) can legitimately send only heartbeats.
    session.macVideo = macVideo;
    const resetDecoder = () => {
      session.decoderGeneration = null;
      session.frame = null; // invalidate the borrowed slot before unmapping
      closeCodec(session.decoder, this.stopping);
      session.decoder = null;
      session.undecodedSince = null;
      session.inFlight = 0;
    };
    const requestKey = () => {
      const now = performance.now();
      if (now - (session.decodeKeyAt ?? -Infinity) < 1000) return;
      session.decodeKeyAt = now;
      peer.request('videoKey', {id:info.id}, 1500).catch(()=>{});
    };
    session.timer = setInterval(async () => {
      if (this.sessions.get(id) !== session || session.closed) return;
      if (Date.now() > session.until) { await this.close(id); return; }
      const now = performance.now();
      const pictureAge = macVideo && session.pictureAt != null ? now - session.pictureAt : 0;
      if (pictureAge >= 4000) {
        this.fail(session, Error('VIDEO_STALLED: Mac 画面停止更新，正在重新连接')); return;
      }
      const needRefresh = pictureAge >= 1500 && !!session.meta;
      if (needRefresh && session.inFlight) resetDecoder();
      if (needRefresh && !session.rtc?.assembler.needKey) requestKey();
      if (session.keeping) return;
      if (session.undecodedSince != null && now - session.undecodedSince >= 5000 && now - session.lastH264At < 1500) {
        this.fail(session, Error('VIDEO_STALLED: 画面已中断，正在重新连接')); return;
      }
      const feedback = {...session.feedback.report(),needKey:!!session.rtc?.assembler.needKey};
      if (macVideo && session.meta) {
        // The bridge also re-encodes its last image every ~560 ms. If only
        // those refreshes arrive during sustained cursor motion, a keyframe
        // of the same cached image cannot restart ScreenCaptureKit.
        const moving = this.service.active === id && now - peer.inputScheduler?.lastMotionAt < 300;
        const refreshOnly = moving && feedback.frames > 0 && feedback.frames <= 2 &&
          feedback.delayMs < 100 && feedback.stalledMs < 1000;
        session.refreshWindows = refreshOnly ? (session.refreshWindows || 0) + 1 : 0;
        if (session.refreshWindows >= 3 && now >= (this.macRefreshRetry.get(peer) || 0)) {
          this.macRefreshRetry.set(peer, now + 30000);
          this.fail(session, Error('VIDEO_STALLED: Mac 画面未跟随鼠标更新，正在重新连接')); return;
        }
      }
      session.bulkPressure = feedback.delayMs > 75 || feedback.stalledMs > 1500;
      if (session.meta && session.rtc?.stalled?.(feedback.frames)) {
        this.fail(session, Error('VIDEO_STALLED: 画面连续丢帧，正在切换视频通道')); return;
      }
      session.keeping = true;
      const start = performance.now();
      try {
        const result = await peer.request('videoKeep', { id: info.id, feedback }, 3000);
        session.feedback.rtt = Math.round(performance.now() - start);
        session.bitrate = result.bitrate;
        session.missedKeep = false;
        if (media.audio) this.updateAudio(session, result);
      } catch (e) {
        // One late control reply fits within the host's 10 s lease when the
        // authenticated media socket is still delivering fresh pictures.
        if (e.code === 'QUIC_BUSY') return;
        if (macVideo && !peer.closed && !session.missedKeep && session.pictureAt > start &&
            /^(设备响应超时|QUIC 响应超时)$/.test(e.message)) session.missedKeep = true;
        else this.fail(session, e);
      } finally { session.keeping = false; }
    }, 1000);
    const publish = (data, frame, raw = false) => {
      if (session.closed) return;
      session.pictureAt = performance.now();
      session.undecodedSince = null;
      session.frame = { ...(raw ? { pixels: data } : { data: data.toString('base64') }), width: frame.width, height: frame.height, codec: frame.codec,transport:rtc?.manager?'quic':rtc?'webrtc':'tcp', bitrate: session.bitrate || 4000000 };
      if (session.waiter) { const waiter = session.waiter; const value = this.takeFrame(session); session.waiter = null; waiter.resolve(value); }
    };
    (async () => { try { while (!session.closed) {
      const frame = await session.connection.next();
      if (session.closed) break;
      session.feedback.receive(frame);
      if (frame.codec === 'ping') continue;
      if (frame.codec === 'jpeg') {
        if (session.decoder) resetDecoder();
        session.meta = null;
        publish(frame.data, frame);
      }
      else {
        const now = performance.now();
        // A slow decoder can buffer seconds of tiny desktop deltas without
        // reaching the pipe's byte limit. Give a cold FFmpeg process time to
        // drain its initial burst before discarding a whole reference chain.
        if (macVideo && session.inFlight >= 12 && session.decoderReady) session.backlogAt ??= now;
        else session.backlogAt = null;
        const behind = session.backlogAt != null && now - session.backlogAt >= 150;
        const late = !frame.key && session.feedback.delay >= 250 &&
          now - (session.resyncAt ?? -Infinity) > 2000;
        if (macVideo && session.decoder && session.pictureAt != null && (behind || late)) {
          session.resyncAt = now;
          resetDecoder();
          this.service.log?.('Mac 画面积压，正在同步最新关键帧');
        }
        if (macVideo && !session.decoder && !frame.key) { requestKey(); continue; }
        if (session.undecodedSince == null || now - session.lastH264At >= 1500) session.undecodedSince = now;
        session.lastH264At = now;
        if (!exe) throw Error('本机缺少视频解码组件');
        if (!session.decoder || session.meta.width !== frame.width || session.meta.height !== frame.height) {
          // Recreate on rotation: a fixed FFmpeg output graph may retain the old
          // size/aspect, letterbox the new picture or stop producing frames.
          session.frame = null; // a borrowed slot expires with the decoder
          closeCodec(session.decoder,this.stopping);
          const generation = Symbol('decoder'), meta = { width: frame.width, height: frame.height, codec: frame.codec };
          session.decoderGeneration = generation; session.meta = meta;
          session.inFlight = 0;
          session.decoderReady = false;
          session.backlogAt = null;
          const raw = session.surface ? {...meta, borrow:!session.legacyDecoder,
            hardware: !session.softwareDecoder && process.env.LANLINK_VIDEO_ENGINE==='gpu'} : null;
          session.decoder = createDecoder(exe, data => {
            if (session.decoderGeneration !== generation) return;
            session.decoderReady = true;
            session.inFlight = Math.max(0, session.inFlight - 1);
            if (session.inFlight < 12) session.backlogAt = null;
            publish(data, meta, !!raw);
          }, e => {
            if(session.decoderGeneration!==generation || session.closed)return;
            if(session.decoder?.native) {
              if(session.decoder.hardware)session.softwareDecoder=true;
              else session.legacyDecoder=true;
              resetDecoder();
              requestKey();
              return;
            }
            this.fail(session, raw ? Error('VIDEO_SURFACE_FAILED: ' + e.message) : e);
          }, raw);
        }
        if (session.decoder.push(frame) === false) requestKey();
        else session.inFlight++;
      }
    } } catch (e) { this.fail(session, e); } })();
    return { mode: 'stream', h264Only: !!info.h264Only || !!peer.info?.capabilities?.videoH264Only, audioStatus: session.audioStatus };
    } catch (e) {
      rtc?.close();if (session && this.sessions.get(id) === session) await this.close(id, false);
      else if (info && peer) await peer.request('videoStop', { id: info.id }, 1500).catch(() => {});
      throw e;
    } finally { if (this.opening.get(id) === intent) this.opening.delete(id); this.service.endOutgoing?.(intent); }
  }
  updateAudio(session, result) {
    if (session.closed || (!result.audio && !result.audioStatus)) return;
    session.audioStatus = result.audioStatus;
    const endpoint = result.audio;
    if (session.audioKey === endpoint?.key) return;
    session.audioController?.abort();
    session.audioKey = endpoint?.key;
    if (!endpoint) return;
    const controller = session.audioController = new AbortController();
    const peer = session.peer;
    void (async () => {
      let route;
      try {
        route = await this.service.links?.videoEndpoint(peer, endpoint, true);
        if (controller.signal.aborted) return;
        const lan = {host: peer.socket.remoteAddress, info: endpoint};
        await playAudio(route ? [route, lan] : [lan], controller.signal);
      } catch (error) {
        this.service.log?.('声音连接不可用：' + error.message);
      } finally { await route?.close(); }
    })();
  }
  fail(session, e) { if (session.closed) return; session.error = e; session.closed = true; if(e.message !== '串流已关闭' && !e.message.startsWith('VIDEO_SURFACE_FAILED:')){session.route?.failed?.();if(session.rtc)this.rtcCooldown.set(session.targetId,Date.now()+30000);}session.rtc?.close(); session.abort.abort(); session.audioController?.abort(); session.route?.close(); session.decoderStop=closeCodec(session.decoder,this.stopping); session.surface?.close(); session.frame = null; clearInterval(session.timer); session.waiter?.reject(e); session.waiter = null; }
  takeFrame(session) {
    const {pixels, ...frame} = session.frame;
    session.frame = null;
    if (pixels) {
      try { session.surface.write(pixels); }
      catch (error) { throw Error('VIDEO_SURFACE_FAILED: ' + error.message); }
      frame.surface = true;
    }
    session.lastFrame = frame;
    return {...frame, fps:session.delivered.tick(), audioStatus:session.audioStatus};
  }
  async next(id) {
    const session = this.sessions.get(id); if (!session) throw Error('串流未开始'); if (session.error) throw session.error; session.until = Date.now() + 10000;
    if (session.frame) return this.takeFrame(session);
    if (session.waiter) throw Error('重复的画面读取');
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        if (session.macVideo && session.lastFrame) {
          this.fail(session, Error('VIDEO_STALLED: Mac 画面停止更新，正在重新连接')); return;
        }
        session.waiter = null;
        if (session.lastFrame && !session.closed) resolve({ ...session.lastFrame, fps: 0, unchanged: true, audioStatus:session.audioStatus });
        else reject(Error(session.surface && session.decoder ? 'VIDEO_SURFACE_FAILED: 等待视频画面超时' : '等待视频画面超时'));
      }, 5000);
      session.waiter = { resolve: v => { clearTimeout(timer); resolve(v); }, reject: e => { clearTimeout(timer); reject(e); } };
    });
  }
  async close(id, cancelPending = true) { if (cancelPending && this.opening.has(id)) this.opening.get(id).cancelled = true; const session = this.sessions.get(id); if (!session) return; this.sessions.delete(id); this.fail(session, Error('串流已关闭')); await Promise.allSettled([session.decoderStop,session.peer.request('videoStop', { id: session.info.id }, 1500)]); }
  async closeAll() { for (const intent of this.opening.values()) intent.cancelled = true; await Promise.all([...this.sessions.keys()].map(id => this.close(id))); await drainCodecs(this.stopping); }
}
