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
import {MacDecodeFeed} from './mac-decoder.js';
import {openVideoSurface} from './video-surface.js';
import {audioAvailable, playAudio, serveAudio} from './stream-audio.js';
const macBridge = fileURLToPath(new URL('../native/macos/LanLinkBridge', import.meta.url));
// Leave room for timer jitter on the one-second Mac picture watchdog.
const MAC_KEY_RETRY_MS = 900;
const winWorkers = ['../runtime/', '../native/core/target/release/']
  .map(dir => fileURLToPath(new URL(dir+'lanlink-capture.exe', import.meta.url)));

// The Swift bridge sends a length, key flag and Annex B payload. Read each
// fragmented IDR into one buffer. Neither a partial write nor a delta before
// the first key can establish that the encoder is producing usable pictures.
async function readNativeFrames(pipe, signal, emit, dimensions = false) {
  const reader = new BinaryReader(pipe);
  let started = false;
  let timer = setTimeout(() => pipe.destroy(Error('等待原生画面超时')), 3000);
  try {
    while (!signal.aborted) {
      const size = (await reader.read(4)).readUInt32BE();
      if (size < 2 || size >= 4 * 1024 * 1024) throw Error('原生画面帧长度无效');
      const packet = await reader.read(size);
      if (signal.aborted) return;
      const extended = dimensions && (packet[0] & 128) !== 0;
      const mac = dimensions === 'mac';
      const key = extended ? !!(packet[0] & 1) : packet[0] === 1;
      if (!started) {
        if (!key) continue;
        started = true;
        clearTimeout(timer);
        timer = setTimeout(() => pipe.destroy(Error('原生画面停止输出')), 2000);
      } else timer.refresh();
      if (dimensions && (!mac || extended)) {
        if (extended ? size < (mac ? 19 : 18) || (packet[0] & (mac ? 112 : 120)) : size < 6 || packet[0] > 1) throw Error('原生编码帧头无效');
        const width = packet.readUInt16BE(1), height = packet.readUInt16BE(3);
        if (![width,height].every(n => n >= 2 && n <= 2560 && n % 2 === 0)) throw Error('原生编码尺寸无效');
        const timing = extended ? {presentUs:packet.readUInt32BE(5), encodeUs:packet.readUInt32BE(9)} : undefined;
        const cursor = extended && (packet[0] & 2) ? {x:packet.readUInt16BE(13), y:packet.readUInt16BE(15)} : null;
        if (mac) {
          if (cursor && (cursor.x >= width || cursor.y >= height)) throw Error('光标位置无效');
          timing.cached = !!(packet[0] & 8);
          timing.fps = packet[17];
        }
        emit(packet.subarray(mac ? 18 : extended ? 17 : 5), key, width, height, timing, cursor, !!(packet[0] & 4));
      } else emit(packet.subarray(1), key);
    }
  } catch (error) {
    if (!signal.aborted) throw Object.assign(error, {captureStarted:started});
  } finally { clearTimeout(timer); }
}
export {readNativeFrames as readMacFrames};

// A local-only worker. The test entry point cannot select a desktop source.
async function runRustCapture(exe, synthetic, sw, sh, options, signal, emit, control) {
  const scale = Math.min(1, (options.maxSide === 2560 ? 2560 : 1920) / Math.max(sw,sh));
  const size = [sw,sh].map(n => Math.max(2, Math.floor(n * scale / 2) * 2));
  const cadence = (rate, fps) => rate < 1e6 ? 20 :
    fps === 60 && rate >= 12e6 && [90,120].includes(options.fastHz) ? options.fastHz :
    fps === 60 && rate >= 3e6 ? 60 : fps === 24 ? 24 : 30;
  let rate = options.bitrate || VIDEO_RATE.start, requestedFps = options.targetFps;
  let fps = cadence(rate, requestedFps);
  const child = spawn(exe, [synthetic ? '--synthetic' : '--desktop', ...[sw,sh,...size,rate,fps].map(String)],
    {windowsHide:true, stdio:['pipe','pipe','pipe'], env:{...process.env, LANLINK_CAPTURE_TIMING:'1',
      LANLINK_CAPTURE_HEVC: options.hevc ? '1' : undefined,
      LANLINK_CAPTURE_POINTER: options.localCursor ? '1' : undefined,
      LANLINK_CAPTURE_IDLE: options.adaptiveIdle ? '1' : undefined}});
  let detail = '';
  child.stderr.on('data', chunk => { detail = (detail + chunk).slice(-400); });
  child.on('error', error => child.stdout.destroy(error));
  child.stdin.on('error', error => child.stdout.destroy(error));
  const cancel = () => { void stopVideoProcess(child); };
  signal.addEventListener('abort', cancel, {once:true});
  control.reconfigure = (bitrate, targetFps, key, skip = 0) => {
    if (signal.aborted || !child.stdin.writable || child.stdin.writableNeedDrain) return false;
    rate = bitrate;
    requestedFps = targetFps;
    fps = cadence(rate, requestedFps);
    const data = Buffer.alloc(8);
    data.writeUInt32BE(rate);
    data[4] = fps;
    data[5] = key ? 1 : 0;
    data[6] = skip;
    child.stdin.write(data);
    return true;
  };
  control.skip = count => control.reconfigure(rate, requestedFps, false, count);
  try {
    await readNativeFrames(child.stdout, signal, (data,key,width,height,timing,cursor,hevc) =>
      emit({codec:'h264', width, height, key, data, encoder:'rust-nvenc', timing, hevc, captureFps:fps,
        cursor:options.localCursor && cursor ? {...cursor,sw,sh} : null}), true);
  } catch (error) {
    throw Object.assign(Error(detail.trim() || error.message), {nativeCapture:true});
  } finally {
    delete control.reconfigure;
    delete control.skip;
    signal.removeEventListener('abort', cancel);
    await stopVideoProcess(child);
  }
}

export function syntheticRustCapture(width, height, emit, failure, options) {
  const abort = new AbortController(), control = {};
  const exe = process.env.LANLINK_TEST_CAPTURE || winWorkers.find(existsSync);
  if (!exe) throw Error('Build lanlink-capture.exe first');
  const done = runRustCapture(exe,true,width,height,options,abort.signal,emit,control)
    .catch(error => { if (!abort.signal.aborted) failure(error); });
  control.close = () => { abort.abort(); return done; };
  return control;
}

// The original bridge ignores unrecognized words. Enable extensions only
// after receiving its first versioned frame, never on an old bridge.
export function macCaptureCommands(write, fps, fastHz) {
  return {
    changeMac(rate, requested, key) {
      const target = macCadence(rate, requested, fastHz);
      const words = [rate];
      if (fps !== target) words.push(0x80000000 + target);
      if (key) words.push(0);
      if (!write(words)) return false;
      fps = target;
      return true;
    },
    skip(count) { return write([0x81000000 + Math.min(3, Math.max(1, Math.trunc(count)))]); }
  };
}

function macCadence(rate, fps, fastHz) {
  if (rate < 1e6) return 20;
  if (fps === 60 && rate >= 12e6 && [90,120].includes(fastHz)) return fastHz;
  return fps === 60 && rate >= 3e6 ? 60 : fps === 24 ? 24 : 30;
}

async function runMacCapture(width, height, fps, bitrate, signal, emit, control, options) {
  if (signal.aborted) return;
  fps = macCadence(bitrate, fps, options.fastHz);
  const child = spawn(macBridge, ['--video-capture', ...[width,height,fps,bitrate].map(String)],
    {stdio:['pipe','pipe','ignore'],env:{...process.env,LANLINK_MAC_PIPE:'2',
      LANLINK_MAC_HEVC:options.hevc?'1':'0', LANLINK_MAC_POINTER:options.localCursor?'1':'0'}});
  // Keep the capture session and its last image alive across key requests.
  // Zero means IDR. A nonzero command changes only the average bitrate.
  child.stdin.on('error', () => { delete control.command; });
  const write = words => {
    if (signal.aborted || !child.stdin.writable || child.stdin.writableNeedDrain) return false;
    const data = Buffer.alloc(4 * words.length);
    words.forEach((value,i) => data.writeUInt32BE(value,i*4));
    child.stdin.write(data);
    if (words[0] > 0 && words[0] <= VIDEO_RATE.max) control.bitrate = words[0];
    return true;
  };
  control.command = value => write([value]);
  const cancel = () => { void stopVideoProcess(child); };
  signal.addEventListener('abort', cancel, {once:true});
  child.on('error', error => child.stdout.destroy(error));
  try {
    await readNativeFrames(child.stdout, signal, (data,key,w,h,timing,cursor,hevc) => {
      if (timing && !control.changeMac) {
        const commands = macCaptureCommands(write, fps, options.fastHz);
        control.changeMac = (rate, target, key) => {
          if (!commands.changeMac(rate,target,key)) return false;
          control.targetFps = target;
          return true;
        };
        control.skip = commands.skip;
      }
      emit({codec:'h264', width:w??width, height:h??height, key, data, encoder:'videotoolbox',
        timing, captureFps:timing?.fps, hevc, cursor:cursor && {...cursor,sw:w,sh:h}});
    }, 'mac');
  } finally {
    delete control.changeMac;
    delete control.skip;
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
      if (startupMs) timer = setTimeout(() => finish(Error(started ? '停止输出画面' : '等待首个关键帧超时')), startupMs);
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

function sameCaptureRange(a,b,largeDisplay,liveFps=false) {
  return (liveFps ? [1000000,2000000] : [1000000,2000000,3000000]).every(limit=>(a<limit)===(b<limit)) &&
    (!largeDisplay || (a<16000000)===(b<16000000)) &&
    (liveFps || (a>VIDEO_RATE.legacy)===(b>VIDEO_RATE.legacy));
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
    const windows = globalThis.process.platform === 'win32';
    const canEncode = h264 && !native.disabled;
    const dxgiCaps = windows && canEncode && native.call
      ? await native.call('capabilities', {}, 1500).catch(() => null) : null;
    if (stopped) return;
    const caps = dxgiCaps || native.capabilities;
    const originalWidth = Math.round(caps.width || 1280), originalHeight = Math.round(caps.height || 720);
    const worker = options.rustCapture && dxgiCaps?.singleDisplay === true && originalWidth >= originalHeight &&
      globalThis.process.env.LANLINK_VIDEO_RUST !== '0' && winWorkers.find(existsSync);
    if (worker) {
      await runRustCapture(worker,false,originalWidth,originalHeight,options,abort.signal,emit,control);
      return;
    }
    let encoder = !macCapture && canEncode ? await chooseEncoder(exe, abort.signal) : null;
    if (stopped) return;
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
          await runMacCapture(width, height, control.targetFps ?? options.targetFps ?? fps,
            control.bitrate ?? rate, abort.signal, emit, control, options);
          break;
        } catch (error) {
          if (stopped) return;
          if (options.hevc || options.fastHz) throw Object.assign(error, {nativeCapture:true});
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
        if (encoder !== 'libopenh264' && dxgiCaps?.singleDisplay === true && originalWidth >= originalHeight) {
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
        const gdiArgs = ['-hide_banner', '-loglevel', 'error', ...source, '-an', '-vf', `scale=${width}:${height}:flags=fast_bilinear,format=yuv420p`, ...settings(baseFps)];
        for (let attempt = 0; !stopped; attempt++) {
          try {
            await runWindowsCapture(exe, gdiArgs, abort.signal, output, 3500);
            break;
          } catch (error) {
            if (attempt || stopped) throw error;
            options.log?.('GDI 采集中断，正在重建采集：' + error.message);
          }
        }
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

// Per-channel diagnostics stay local and contain counters only. Keep the
// sender's admission decisions separate from decoder and display progress.
class ChannelStats {
  times = new Map();
  observe(name, us) {
    if (!Number.isFinite(us) || us < 0) return;
    if (!this.times.has(name)) this.times.set(name, []);
    const values = this.times.get(name);
    if (values.length < 256) values.push(us);
  }
  history = [];
  interval = this.begin();
  begin() {
    return {encoded:0, keys:0, admitted:0, rejected:0, blocked:0, waiting:0, requests:0, skipRequested:0,
      drops:{expiredNative:0, expiredLocal:0, congestedNative:0, busy:0, nativeError:0, fullLocal:0}};
  }
  record(session, feedback, backlog) {
    if (feedback?.needKey) this.interval.requests++;
    if (!Number.isFinite(feedback?.frames)) return;
    const sample = this.interval;
    for (const [name, values] of this.times) {
      values.sort((a,b)=>a-b);
      for (const p of [50,95,99]) sample[name+'P'+p+'Us'] = values[Math.ceil(values.length*p/100)-1];
    }
    this.times.clear();
    Object.assign(sample,{at:performance.now(),generation:session.generation,
      target:session.sourceRate, fps:session.sourceFps, backlog,
      pacedBytes:session.rtc?.pacedBytes||0, oldestMs:session.rtc?.oldestMs||0});
    for (const field of ['frames','bytes','submitted','decoded','presented','delayMs','rttMs',
      'decoderStarts','adaptiveResizes','acceptedAvc','inputTimeouts','arrivalToCodecP95Us','decodeP95Us','reordered','gapTimeouts']) {
      if (Number.isFinite(feedback[field])) sample[field] = feedback[field];
    }
    this.history.push(sample);
    if (this.history.length > 120) this.history.shift();
    this.interval = this.begin();
  }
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
    // A replacement channel can resume below the negotiated ceiling. Keep
    // the ceiling so recovery can probe upward without another videoOpen.
    session.stats = new ChannelStats();
    const macFrames = process.platform === 'darwin' && options.macFrames === 1 && options.h264 === true &&
      (quicVideo || typeof options.rtc !== 'string');
    const pointerAllowed = () => {
      if (options.localCursor !== 1 || !macFrames || s.owner?.id !== peer.remote.id ||
          s.owner.until <= Date.now()) return false;
      try { s.authorize(peer,'input'); return true; } catch { return false; }
    };
    if (quicVideo || macFrames) {
      // Experimental modes only on explicit opt-in and viewer hardware capability.
      session.hevc = process.env.LANLINK_VIDEO_HEVC==='1' && options.hevc===1;
      session.fastHz = process.env.LANLINK_VIDEO_HIGH_FPS==='1' && [90,120].includes(options.fastHz) ? options.fastHz : 0;
    }
    if (quicVideo && Number.isSafeInteger(options.resumeBitrate) && options.resumeBitrate >= VIDEO_RATE.min) {
      session.adaptive.set(Math.min(session.adaptive.rate,options.resumeBitrate));
      session.cadence.fps = session.adaptive.rate < 2_000_000 ? 24 : 30;
    }
    this.sessions.set(id, session);
    const fail = () => this.close(id);
    const startSource=(send,queued)=>{
      let waitingKey=true,blockedAt=0,h264=options.h264===true;
      let lostAt = null;
      const lostPicture = () => {
        waitingKey = true;
        if (quicVideo) lostAt ??= performance.now();
      };
      // Wait for old bytes to leave before requesting an expensive IDR.
      const tcp = session.rtc ? null : session.active;
      let drainKeyAt = -Infinity;
      const recoverOnDrain = () => {
        if (!waitingKey || !(session.source?.command || session.source?.reconfigure) || session.requestedKey || !this.sessions.has(id)) return;
        // Avoid repeatedly filling a slow socket with the same large IDR.
        const now = performance.now();
        if (now - drainKeyAt < 250) return;
        drainKeyAt = now;
        try { s.authorize(peer, 'screen'); session.updateSource(); } catch { fail(); }
      };
      tcp?.on('drain', recoverOnDrain);
      const skipCapture = count => {
        if (this.sessions.has(id) && !session.requestedKey && session.source?.skip?.(count))
          session.stats.interval.skipRequested += count;
      };
      if (quicVideo) session.rtc.onVideoPressure = (count=1) => skipCapture(count);
      const repairNative = () => {
        if (!queued()) recoverOnDrain();
        // A pending key request or a full queue must not delay a reduction.
        if (settingsChanged()) session.updateSource(false);
      };
      if(quicVideo)session.rtc.onSendDrop=(reason='nativeError')=>{
        if(!this.sessions.has(id))return;
        session.stats.interval.rejected++;
        session.stats.interval.drops[reason]++;
        // A frame expired before native admission, so the receiver may see
        // consecutive sequence numbers even though an AVC reference is missing.
        lostPicture();
        const reduced=session.adaptive.congested(queued());
        if(session.source?.reconfigure) repairNative();
        else if(reduced||Date.now()-session.keyAt>1000)session.updateSource();
      };
      const emit=frame=>{if(!this.sessions.has(id))return;try{
        if(frame.codec!=='ping' && !session.sourceReady){
          session.sourceReady=true;
          session.coldEncoder=frame.codec==='h264' && !session.source?.command && !session.source?.reconfigure;
          // Finish startup before applying the latest capture change. A stale
          // callback must never restart a replacement or a closed session.
          const generation=session.generation;
          if(restartPending || settingsChanged())queueMicrotask(()=>{
            if(generation!==session.generation || !this.sessions.has(id))return;
            if(restartPending)session.restart();
            else if(settingsChanged())session.updateSource(false);
          });
        }
        s.authorize(peer,'screen');
        if(frame.key)session.requestedKey=false;
        if (macFrames && frame.encoder === 'videotoolbox' && frame.timing) {
          if (session.separatePointer && !pointerAllowed()) {
            // Do not emit coordinates after the control lease ends. Re-embed the pointer.
            session.restart(true);
            return;
          }
          frame.macFrames=true;
          frame.cached=frame.timing.cached;
        }
        const backlog=queued(),budget=Math.max(32768,Math.min(wide?512*1024:128*1024,session.adaptive.rate/8*.2));
        if (quicVideo && !backlog) session.drainedAt = performance.now();
        // Shed work before encoding the next reference. A skip is bounded in
        // the worker and cannot starve a requested or periodic IDR.
        if ((quicVideo || session.source?.changeMac) && frame.codec==='h264' && backlog > budget / 2)
          skipCapture(backlog > budget ? 3 : 1);
        if (backlog > budget) {
          if (frame.codec !== 'ping') session.stats.interval.blocked++;
          if (frame.codec !== 'ping') lostPicture();
          blockedAt ||= Date.now();
          if (session.adaptive.congested(backlog)) {
            const generation = session.generation;
            queueMicrotask(() => {
              if (session.generation === generation) session.updateSource(!session.source?.reconfigure && (!tcp || !session.source?.command));
            });
          }
          if (Date.now() - blockedAt > 5000) fail();
          return;
        }
        // A write below Node's high-water mark need not emit 'drain'.
        blockedAt = 0;
        if (waitingKey && frame.codec === 'h264' && !frame.key) {
          session.stats.interval.waiting++;
          if ((tcp || session.source?.reconfigure) && !backlog) recoverOnDrain();
          // Local admission failures can leave no gap on the wire. Give
          // the periodic IDR a chance, then repair even at minimum bitrate.
          if (lostAt != null && !backlog && performance.now() - lostAt >= 250 &&
              Date.now() - session.keyAt > 1000 && session.sourceReady) {
            lostAt = null;
            const generation = session.generation;
            queueMicrotask(() => {
              if (generation === session.generation && waitingKey && !queued()) session.updateSource();
            });
          }
          return;
        }
        if (send(frame) === false) {
          if (quicVideo && frame.codec !== 'ping') {
            session.stats.interval.rejected++;
            session.stats.interval.drops.fullLocal++;
          }
          if (frame.codec !== 'ping') lostPicture();
          if (session.adaptive.congested(Math.max(backlog,128*1024)) || session.source?.reconfigure) {
            const generation=session.generation;
            queueMicrotask(()=>{
              if (generation!==session.generation || !this.sessions.has(id)) return;
              if (session.source?.reconfigure) repairNative();
              else session.updateSource();
            });
          }
        } else {
          session.lastSent = Date.now();
          if (frame.codec !== 'ping') session.stats.interval.admitted++;
          if (frame.codec !== 'ping') { waitingKey = false; lostAt = null; }
        }
      }catch{fail();}};
      session.ping=()=>emit({codec:'ping',width:1,height:1,key:false,data:Buffer.alloc(0)});
      let restartPending=false;
      const settingsChanged=()=>session.sourceRate!==session.adaptive.rate || session.sourceFps!==session.cadence.fps;
      session.updateSource=(needKey=true)=>{
        // Startup already owes a keyframe. Coalesce rate/cadence changes, but
        // never treat repeated keyframe feedback as a new capture request.
        if(!this.sessions.has(id)||!session.sourceReady)return;
        const rate=session.adaptive.rate;
        if(session.source?.reconfigure) {
          if(session.source.reconfigure(rate,session.cadence.fps,needKey)) {
            session.sourceRate=rate;
            session.sourceFps=session.cadence.fps;
            if(needKey){waitingKey=true;session.requestedKey=true;session.keyAt=Date.now();}
            return;
          }
          session.noNative=true;
        }
        // Keep the capture and VT sessions while the dimensions and profile match.
        const largeDisplay = options.maxSide === 2560 &&
          Math.max(s.native?.capabilities?.width || 0, s.native?.capabilities?.height || 0) > 1920;
        if (session.source?.changeMac && sameCaptureRange(session.sourceRate,rate,largeDisplay,true)) {
          // A successful pipe write is not an encoder acknowledgement. If VT
          // drops that submission, the next watchdog request must force an IDR.
          const key = needKey && (!session.requestedKey || Date.now() - session.keyAt >= MAC_KEY_RETRY_MS);
          if (!key && !settingsChanged()) return;
          if (session.source.changeMac(rate,session.cadence.fps,key)) {
            session.sourceRate=rate;
            session.sourceFps=session.cadence.fps;
            if(key){waitingKey=true;session.requestedKey=true;session.keyAt=Date.now();}
            return;
          }
        }
        if(session.source?.command && !session.source.changeMac && (!needKey || !session.requestedKey) &&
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
        lostAt = null;
        session.requestedKey=false;
        const generation=++session.generation;closeCodec(session.source,this.stopping);
        waitingKey=true;session.sourceReady=false;session.sourceRate=session.adaptive.rate;session.sourceFps=session.cadence.fps;session.keyAt=Date.now();
        session.pacer?.close();
        const paceBurst = quicVideo && process.platform === 'win32' && wide;
        session.pacer=h264 && (paceBurst || session.sourceFps===60)
          ? new FramePacer(emit, undefined, paceBurst ? 10 : 1) : null;
        session.separatePointer = !!pointerAllowed();
        session.source=(s.options.videoSource||captureVideo)(s.native,h264,frame=>{
          if(generation!==session.generation)return;
          const stats = session.stats, sample = stats.interval;
          sample.encoded++;
          if (frame.timing?.cached) sample.cached = (sample.cached || 0) + 1;
          if (frame.captureFps) sample.captureFps=frame.captureFps;
          if (frame.hevc) sample.hevc=true;
          if (frame.timing?.presentUs) stats.observe('presentToCapture',frame.timing.presentUs);
          stats.observe('encode',frame.timing?.encodeUs);
          if (frame.key) sample.keys++;
          if(session.pacer && frame.codec==='h264' && !session.source?.reconfigure && !session.source?.changeMac)session.pacer.push(frame);
          else emit(frame);
        },error=>{
          queueMicrotask(()=>{
            if(generation!==session.generation||!this.sessions.has(id))return;
            if(h264 && error?.nativeCapture && !session.noNative) {
              if(!session.basicAvc && (session.hevc || session.fastHz)) {
                session.basicAvc=true;
                session.restart(true);
                return;
              }
              session.noNative=true;
              s.log?.('Rust NVENC 不可用，切换 FFmpeg：'+error.message);
              session.restart(true);
            }
            else if(h264){h264=false;s.log?.('视频编码不可用，已切换兼容画面：'+(error?.message||'编码器已退出'));session.restart(true);}
            else fail();
          });
        },{bitrate:session.sourceRate, targetFps: session.sourceFps, rustCapture:!!quicVideo && !session.noNative,
          hevc:session.hevc && !session.basicAvc,
          fastHz:session.basicAvc ? 0 : session.fastHz,
          localCursor:process.platform==='darwin' ? session.separatePointer : !!quicVideo && options.localCursor === 1,
          adaptiveIdle:!!quicVideo && options.adaptiveIdle === 1,
          maxSide: wide && options.maxSide === 2560 ? 2560 : 1920, log: s.log?.bind(s)});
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
        session.rtc.onTiming=(name,us)=>session.stats.observe(name,us);
        session.rtc.repair = options.videoRepair === 1 && s.quic.info?.videoRepair === 1;
        session.rtc.allowRepair=()=>{
          if (this.sessions.get(id)!==session || Date.now()>session.expires || peer.quicConn!==session.rtc.conn) return false;
          try { s.authorize(peer,'screen'); }
          catch { fail(); return false; }
          session.stats.interval.repairRequests=(session.stats.interval.repairRequests||0)+1;
          return true;
        };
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
    const backlog = session.rtc?.queued || session.active?.writableLength || 0;
    session.stats.record(session,feedback,backlog);
    if (process.env.LANLINK_VIDEO_STATS==='1' && Number.isFinite(feedback?.frames))
      this.service.log?.('Video metrics '+JSON.stringify(session.stats.history.at(-1)));
    // A single packet burst sampled at keepalive time is not persistent
    // backlog if the same QUIC queue drained in the last few frame periods.
    const queued = performance.now() - session.drainedAt < 150 &&
      backlog < Math.min(65536,session.adaptive.backlog()) ? 0 : backlog;
    session.bulkPressure = feedback?.rttMs > 120 || feedback?.delayMs > 75 || feedback?.stalledMs > 1500;
    const now=Date.now();
    const keyInterval=(session.source?.command || session.source?.reconfigure) && !session.requestedKey ? 250 :
      session.source?.changeMac ? MAC_KEY_RETRY_MS : 1000;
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
  async open(id, jpegOnly = false, surfaceName, audio = false, viewer = {}) {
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
    const direct = process.platform === 'darwin' && viewer.metal && media.h264 && typeof surfaceName === 'string';
    if (direct && (macVideo || peer.info?.platform==='win32')) {
      if (viewer.hevc) media.hevc=1;
      if (media.maxFps===60 && [90,120].includes(viewer.hz)) media.fastHz=viewer.hz;
    }
    // Request parity only for Android QUIC senders when the loaded receiver
    // library can repair a missing fragment. Keep TCP and RTC offers unchanged.
    const repair = peer.info?.platform === 'android' && this.service.quic?.info?.videoParity === 1;
    if (macVideo && media.h264) {
      media.macFrames=1;
      if (viewer.localCursor && this.service.active===id && typeof surfaceName==='string')
        media.localCursor=1;
    }
    const macRepair = macVideo && media.h264 && this.service.quic?.info?.videoRepair===1;
    const tryMacQuic = macRepair && peer.quicConn && process.env.LANLINK_MAC_QUIC==='1';
    const reliableMac = macVideo && !tryMacQuic && media.h264 && !peer.fastLink &&
      (peer.quicConn || !this.service.options?.noRtc && peer.info?.capabilities?.rtcVideo === 1) &&
      (this.tcpRetry.get(peer)||0)<Date.now() && (this.rtcCooldown.get(id)||0)<Date.now();
    if (!reliableMac && !peer.fastLink && peer.quicConn && (this.rtcCooldown.get(id) || 0) < Date.now()) {
      try {
        const channel = randomBytes(4).readUInt32BE() || 1;
        rtc = this.service.quic.video(peer, channel);
        info = await peer.request('videoOpen', {
          ...media, quic: channel, ...(repair && media.h264 ? { videoParity: 1 } : {}),
          ...(macRepair ? {videoRepair:1} : {})
        });
        check();
        if (info.quic !== channel) throw Error('QUIC 串流未协商');
      } catch {
        rtc?.close();
        rtc = null;
        this.rtcCooldown.set(id, Date.now() + 30000);
        if (info) await peer.request('videoStop', { id:info.id }, 1500).catch(() => {});
        check();
      }
    }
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
      if (now - (session.decodeKeyAt ?? -Infinity) < (macVideo ? MAC_KEY_RETRY_MS : 1000)) return;
      session.decodeKeyAt = now;
      peer.request('videoKey', {id:info.id}, 1500).catch(()=>{});
    };
    if (direct && session.surface) session.feed = new MacDecodeFeed(requestKey);
    if (direct && !session.surface) throw Error('VIDEO_SURFACE_FAILED: 无法打开视频缓冲区');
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
      if (needRefresh && session.feed) session.feed.reset();
      if (needRefresh && !session.rtc?.assembler.needKey) requestKey();
      if (session.keeping) return;
      if (session.undecodedSince != null && now - session.undecodedSince >= 5000 && now - session.lastH264At < 1500) {
        this.fail(session, Error('VIDEO_STALLED: 画面已中断，正在重新连接')); return;
      }
      const feedback = {...session.feedback.report(),...session.feed?.report(),needKey:!!session.rtc?.assembler.needKey};
      if (peer.info?.platform === 'android' && session.rtc?.lostReference) feedback.recovering = true;
      if (macVideo && session.meta) {
        // The bridge also re-encodes its last image every ~560 ms. If only
        // those refreshes arrive during sustained cursor motion, a keyframe
        // of the same cached image cannot restart ScreenCaptureKit.
        const moving = this.service.active === id && now - peer.inputScheduler?.lastMotionAt < 300;
        const refreshOnly = !session.separatedPointer && moving && feedback.frames > 0 &&
          (session.hasCaptureFlags ? !session.freshCaptures : feedback.frames <= 2) &&
          feedback.delayMs < 100 && feedback.stalledMs < 1000;
        session.freshCaptures = 0;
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
      session.frame?.pixels?.release?.();
      session.frame = { ...(raw ? { pixels: data } : { data: data.toString('base64') }), width: frame.width, height: frame.height, codec: frame.codec,transport:rtc?.manager?'quic':rtc?'webrtc':'tcp', bitrate: session.bitrate || 4000000 };
      if (session.waiter) { const waiter = session.waiter; const value = this.takeFrame(session); session.waiter = null; waiter.resolve(value); }
    };
    (async () => { try { while (!session.closed) {
      const frame = await session.connection.next();
      if (session.closed) break;
      session.feedback.receive(frame);
      if (macVideo && frame.codec==='h264') {
        session.hasCaptureFlags = !!frame.macFrames;
        session.separatedPointer = !!frame.cursor;
        session.pointer = frame.cursor;
        if (!frame.cached) session.freshCaptures=(session.freshCaptures||0)+1;
      }
      if (frame.codec === 'ping') continue;
      if (frame.codec === 'jpeg') {
        session.pointer=null;
        session.separatedPointer=false;
        session.feed?.reset();
        if (session.decoder) resetDecoder();
        session.meta = null;
        publish(frame.data, frame);
      }
      else {
        if (frame.hevc && (!session.feed || !media.hevc)) throw Error('VIDEO_SURFACE_FAILED: 未协商 HEVC');
        if (session.feed) {
          session.frame = null;
          session.feed.push(frame);
          if (session.waiter) {
            const next = this.takeCompressed(session);
            if (next) {
              const waiter = session.waiter;
              session.waiter = null;
              waiter.resolve(next);
            }
          }
          continue;
        }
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
            direct: !session.softwareDecoder && process.env.LANLINK_VIDEO_ENGINE==='direct',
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
    if (pixels?.texture) {
      frame.texture=pixels.texture;
      frame.surface=true;
      // One displayed frame, one in transit, one latest and a free producer slot.
      session.previousTexture?.release();
      session.previousTexture=session.currentTexture;
      session.currentTexture=pixels;
    } else if (pixels) {
      try { session.surface.write(pixels); }
      catch (error) { throw Error('VIDEO_SURFACE_FAILED: ' + error.message); }
      frame.surface = true;
    }
    if (frame.codec==='h264') this.attachPointer(session,frame);
    session.lastFrame = frame;
    return {...frame, fps:session.delivered.tick(), audioStatus:session.audioStatus};
  }
  attachPointer(session, frame) {
    if (!session.macVideo || !session.pointer || this.service.active!==session.targetId) return;
    const {x,y,sw,sh}=session.pointer;
    if (sw<2 || sh<2) return;
    frame.cursorX=x/(sw-1);
    frame.cursorY=y/(sh-1);
  }
  takeCompressed(session) {
    const frame = session.feed.shift();
    if (!frame) return;
    try { session.surface.write(frame.data); }
    catch (e) { throw Error('VIDEO_SURFACE_FAILED: ' + e.message); }
    session.meta = {width:frame.width,height:frame.height};
    const result = {surface:true, encoded:frame.data.length, codec:frame.hevc?'hevc':'h264',
      key:frame.key, ...session.meta, bitrate:session.bitrate || VIDEO_RATE.start,
      fps:session.delivered.tick(), audioStatus:session.audioStatus};
    this.attachPointer(session,result);
    session.lastFrame = result;
    return result;
  }
  async next(id, decodeUs) {
    const session = this.sessions.get(id); if (!session) throw Error('串流未开始'); if (session.error) throw session.error; session.until = Date.now() + 10000;
    if (session.feed) {
      if (decodeUs > 0 && session.lastFrame?.encoded) {
        session.feed.decoded(decodeUs);
        session.pictureAt=performance.now();
      }
      if (session.feed.pending) {
        const next=this.takeCompressed(session);
        if (next) return next;
      }
    }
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
