import { spawn } from 'node:child_process';
import { decoderSlots, textureSlots } from './video-slots.js';
import { existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { performance } from 'node:perf_hooks';
const root = fileURLToPath(new URL('../', import.meta.url));
const stopping = new WeakMap();
const accessUnitEnd = Buffer.from([0, 0, 0, 1, 9, 240]);
// FFmpeg can stay blocked on pipe input after SIGTERM. Close owned pipes first,
// then bound its shutdown so repeated stream changes cannot leak codec workers.
export function stopVideoProcess(child) {
  if (!child) return Promise.resolve();
  if (stopping.has(child)) return stopping.get(child);
  const done = new Promise(resolve => {
    let timer;
    const finished = () => { clearTimeout(timer); resolve(); };
    child.once('close', finished);
    child.stdin?.destroy(); child.stdout?.destroy(); child.stderr?.destroy();
    if (child.exitCode !== null || child.signalCode !== null || !child.pid) { finished(); return; }
    child.kill('SIGTERM');
    timer = setTimeout(() => {
      if (child.exitCode === null && child.signalCode === null) child.kill('SIGKILL');
    }, 750); timer.unref();
  });
  stopping.set(child, done); return done;
}
export function ffmpegPath() {
  // Only local administrator/user-selected executables; never accept a remote path or arguments.
  const candidates = [process.env.LANLINK_FFMPEG, path.join(root, 'runtime', process.platform === 'win32' ? 'ffmpeg.exe' : 'ffmpeg'), ...(process.platform === 'darwin' ? [path.join(root, 'runtime/video/bin/ffmpeg')] : [])];
  return candidates.find(p => p && path.isAbsolute(p) && existsSync(p));
}
export class JpegParser {
  constructor(emit) { this.emit = emit; this.buffer = Buffer.alloc(0); }
  push(data) {
    this.buffer = Buffer.concat([this.buffer, data]);
    if (this.buffer.length > 4 * 1024 * 1024) throw Error('JPEG 缓冲溢出');
    for (;;) { const end = this.buffer.indexOf(Buffer.from([255, 217])); if (end < 0) return; const frame = this.buffer.subarray(0, end + 2); this.buffer = this.buffer.subarray(end + 2); if (frame[0] !== 255 || frame[1] !== 216) throw Error('JPEG 数据无效'); this.emit(frame); }
  }
}
// Raw Annex B needs the following AUD to delimit a picture. For Windows
// capture use FFmpeg's length-delimited FLV output locally, then restore
// Annex B for the existing network protocol as soon as the tag is complete.
export class AvcTagParser {
  constructor(emit) {
    this.emit = emit;
    this.buffer = Buffer.alloc(0);
    this.header = true;
  }
  push(chunk) {
    this.buffer = this.buffer.length ? Buffer.concat([this.buffer, chunk]) : chunk;
    if (this.header) {
      if (this.buffer.length < 13) return;
      if (this.buffer.toString('ascii', 0, 3) !== 'FLV' || this.buffer.readUInt32BE(5) !== 9)
        throw Error('Invalid FLV capture header');
      this.buffer = this.buffer.subarray(13);
      this.header = false;
    }
    while (this.buffer.length >= 11) {
      const size = this.buffer.readUIntBE(1, 3);
      if (size > 4 * 1024 * 1024) throw Error('Oversized AVC tag');
      if (this.buffer.length < size + 15) return;
      if (this.buffer.readUInt32BE(11 + size) !== 11 + size) throw Error('Invalid FLV tag size');
      if (this.buffer[0] === 9) this.video(this.buffer.subarray(11, 11 + size));
      this.buffer = this.buffer.subarray(15 + size);
    }
  }
  video(tag) {
    if (tag.length < 5 || (tag[0] & 15) !== 7) throw Error('Expected AVC capture');
    const data = tag.subarray(5);
    if (tag[1] === 0) {
      if (data.length < 7 || data[0] !== 1 || (data[4] & 3) !== 3) throw Error('Invalid AVC configuration');
      const headers = [];
      let offset = 5;
      for (const mask of [31, 255]) {
        const count = data[offset++] & mask;
        if (!count) throw Error('Missing AVC parameter set');
        for (let i = 0; i < count; i++) {
          const length = data.readUInt16BE(offset);
          offset += 2;
          if (!length || offset + length > data.length) throw Error('Invalid AVC parameter set');
          headers.push(Buffer.from([0,0,0,1]), data.subarray(offset, offset + length));
          offset += length;
        }
      }
      this.headers = Buffer.concat(headers);
      return;
    }
    if (tag[1] === 2) return;
    if (tag[1] !== 1 || !this.headers || !data.length) throw Error('Missing AVC configuration');
    let key = false, prefix = 0;
    for (let offset = 0; offset < data.length;) {
      const length = data.readUInt32BE(offset);
      if (!length || offset + 4 + length > data.length) throw Error('Invalid AVC unit');
      const type = data[offset + 4] & 31;
      if (type === 5) key = true;
      if (type === 9 && !offset) prefix = 4 + length;
      data.writeUInt32BE(1, offset);
      offset += 4 + length;
    }
    this.emit(key ? Buffer.concat([data.subarray(0, prefix), this.headers, data.subarray(prefix)]) : data, key);
  }
}

// FFmpeg inserts AUD before every access unit; retain SPS/PPS with its following IDR.
export class AnnexBParser {
  constructor(emit) { this.emit = emit; this.buffer = Buffer.alloc(0); }
  push(data) {
    this.buffer = Buffer.concat([this.buffer, data]); if (this.buffer.length > 4 * 1024 * 1024) throw Error('H.264 缓冲溢出');
    let starts = [];
    for (let i = 0; i + 4 < this.buffer.length; i++) if (this.buffer[i] === 0 && this.buffer[i + 1] === 0) {
      let n = this.buffer[i + 2] === 1 ? i + 3 : this.buffer[i + 2] === 0 && this.buffer[i + 3] === 1 ? i + 4 : -1;
      if (n >= 0) { if ((this.buffer[n] & 31) === 9) starts.push(i); i = n; }
    }
    while (starts.length > 1) { const offset = starts[1], frame = this.buffer.subarray(0, offset); this.emit(frame, hasIdr(frame)); this.buffer = this.buffer.subarray(offset); starts = starts.slice(1).map(i => i - offset); }
  }
}
export function hasIdr(data) { for (let i = 2; i + 1 < data.length; i++) if (data[i] === 1 && data[i - 1] === 0 && data[i - 2] === 0 && (data[i + 1] & 31) === 5) return true; return false; }
// Every profile keeps zero frames of encoder delay. Above the legacy 8 Mbps
// range there is enough rate for High profile and one step of extra quality.
// The rate control mode stays the encoder default: constant bitrate pads a
// still desktop with filler up to the full target.
export const encoderArgs = (name, rate = 0) => {
  const wide = rate > 8000000;
  return name === 'h264_nvenc' ? ['-preset', wide ? 'p3' : 'p1', '-tune', 'ull', '-zerolatency', '1', '-rc-lookahead', '0', '-delay', '0', ...(wide ? ['-profile:v', 'high'] : [])]
    : name === 'h264_qsv' ? ['-preset', 'veryfast', '-look_ahead', '0', '-async_depth', '1', ...(wide ? ['-profile:v', 'high'] : [])]
    : name === 'h264_amf' ? ['-usage', 'ultralowlatency', '-quality', wide ? 'balanced' : 'speed', ...(wide ? ['-profile:v', 'high'] : [])]
    : name === 'h264_videotoolbox' ? ['-realtime', '1', '-allow_sw', '1', ...(wide ? ['-profile:v', 'high'] : [])] : [];
};
const probeCache = new Map();
async function probe(exe, encoder, signal) {
  return new Promise(resolve => {
    if (signal.aborted) { resolve(false); return; }
    const p = spawn(exe, ['-hide_banner', '-loglevel', 'error', '-f', 'lavfi', '-i', 'color=size=320x240:rate=30', '-frames:v', '2', '-pix_fmt', 'yuv420p', '-c:v', encoder, ...encoderArgs(encoder), '-f', 'null', '-'], { windowsHide: true, stdio: 'ignore' });
    const finish = result => { clearTimeout(timer); signal.removeEventListener('abort', cancel); resolve(result); };
    const cancel = () => { stopVideoProcess(p).then(() => finish(false)); };
    const timer = setTimeout(cancel, 2000);
    signal.addEventListener('abort', cancel, { once: true });
    p.on('error', () => finish(false)); p.on('close', code => finish(!signal.aborted && code === 0));
  });
}
export async function chooseEncoder(exe, signal) {
  if (!exe || signal?.aborted) return null;
  let entry = probeCache.get(exe);
  if (!entry) {
    entry = { controller: new AbortController(), consumers: new Set(), settled: false };
    const pending = entry;
    entry.promise = (async () => {
      for (const encoder of process.platform === 'darwin' ? ['h264_videotoolbox', 'libopenh264'] : ['h264_nvenc', 'h264_qsv', 'h264_amf', 'h264_mf', 'libopenh264']) {
        if (pending.controller.signal.aborted) return null;
        if (await probe(exe, encoder, pending.controller.signal)) return encoder;
      }
      return null;
    })().finally(() => { pending.settled = true; });
    probeCache.set(exe, entry);
  }
  // Share a probe across viewers, but stop it when every interested capture has
  // closed. A cancelled probe must not cache "unavailable" for the next stream.
  const consumer = {}; entry.consumers.add(consumer);
  const release = () => {
    entry.consumers.delete(consumer);
    if (!entry.settled && !entry.consumers.size) {
      if (probeCache.get(exe) === entry) probeCache.delete(exe);
      entry.controller.abort();
    }
  };
  signal?.addEventListener('abort', release, { once: true });
  try { const result = await entry.promise; return signal?.aborted ? null : result; }
  finally { signal?.removeEventListener('abort', release); release(); }
}
class RawFrameParser {
  constructor(size, emit) { this.size = size; this.emit = emit; this.offset = 0; }
  push(data) {
    while (data.length) {
      this.buffer ??= Buffer.allocUnsafe(this.size);
      const count = Math.min(data.length, this.size - this.offset);
      data.copy(this.buffer, this.offset, 0, count);
      data = data.subarray(count);
      this.offset += count;
      if (this.offset !== this.size) continue;
      const frame = this.buffer;
      this.buffer = null;
      this.offset = 0;
      this.emit(frame);
    }
  }
}
function directDecoder(raw,onFrame,onError){
  let stopped=false, diagnostic='', ready=false, needKey=true;
  const slots=textureSlots(frame=>{
    ready=true;
    clearTimeout(timer);
    onFrame(frame);
  });
  if(!slots)return;
  const child=spawn(slots.exe,['--direct',slots.id,String(raw.width),String(raw.height)],
    {windowsHide:true,stdio:['pipe','pipe','pipe']});
  let timer;
  const fail=error=>{if(!stopped){stopped=true;clearTimeout(timer);slots.close();onError(error);}};
  child.on('error',fail);
  child.on('close',code=>fail(Error('DXVA '+code+' '+diagnostic)));
  child.stderr.on('data',data=>{diagnostic=(diagnostic+data).slice(-512);});
  child.stdin.on('error',()=>{}); // Diagnostic arrives with the worker close event.
  child.stdout.on('data',data=>{try{slots.push(data);}catch(error){fail(error);}});
  return {native:true,hardware:true,direct:true,pid:child.pid,
    push(frame){
      if(stopped || !child.stdin.writable || needKey && !frame.key)return false;
      if(child.stdin.writableLength>2*1024*1024){fail(Error('DXVA backlog'));return false;}
      needKey=false;
      if(!ready && !timer)timer=setTimeout(()=>fail(Error('DXVA startup timeout')),1200);
      const size=Buffer.allocUnsafe(4);
      size.writeUInt32LE(frame.data.length);
      child.stdin.write(Buffer.concat([size,frame.data]));
      return true;
    },
    close(){stopped=true;clearTimeout(timer);slots.close();return stopVideoProcess(child);}
  };
}

export function createDecoder(exe, onFrame, onError, raw) {
  if (raw && (!Number.isInteger(raw.width) || !Number.isInteger(raw.height) ||
      raw.width < 1 || raw.height < 1 || raw.width > 4096 || raw.height > 4096 ||
      raw.width * raw.height > 4096 * 2048)) throw Error('VIDEO_SURFACE_FAILED: 视频尺寸超出显示缓冲');
  if(raw?.direct && raw.borrow){
    const direct=directDecoder(raw,onFrame,onError);
    if(direct)return direct;
  }
  const output = raw
    ? ['-vf', `scale=${raw.width}:${raw.height}:flags=fast_bilinear`, '-pix_fmt', 'bgra', '-c:v', 'rawvideo', '-threads:v', '1', '-f', 'rawvideo']
    : ['-c:v', 'mjpeg', '-threads:v', '1', '-q:v', '3', '-f', 'image2pipe'];
  // Frame threading retains reference frames before output. One decode thread
  // with slice threading presents immediately, including a static final frame.
  const size = raw && raw.width * raw.height * 4;
  const slots = raw?.borrow ? decoderSlots(size,onFrame) : null;
  const args = ['-hide_banner', '-loglevel', 'error', '-flags', 'low_delay', '-probesize', '32', '-analyzeduration', '0', '-threads', '1', '-thread_type', 'slice', '-f', 'h264', '-i', 'pipe:0', '-an', ...output, '-fps_mode', 'passthrough', '-flush_packets', '1', 'pipe:1'];
  const hardware = !!slots && raw.hardware === true;
  if(hardware){
    args.splice(args.indexOf('-i'),0,'-hwaccel','d3d11va');
    // Normalize NV12 before scaling so software and GPU use the same matrix.
    const filter=args.indexOf('-vf')+1;
    args[filter]='format=yuv420p,'+args[filter];
  }
  let p;
  try {
    p = spawn(slots ? slots.exe : exe, slots ? [slots.id, String(size), exe, ...args] : args,
      { windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] });
  } catch(e) { slots?.close(); throw e; }
  let diagnostic = '';
  p.stderr.setEncoding('utf8').on('data', chunk => { diagnostic = (diagnostic + chunk).slice(-1024); });
  let stopped = false, needKey = true, blockedAt = 0, warming = hardware;
  p.stdin.on('drain', () => { blockedAt = 0; });
  const parser = slots || (raw ? new RawFrameParser(size, onFrame) : new JpegParser(onFrame));
  p.stdout.on('data', d => { if (!stopped) try {
    parser.push(d);
    if (slots?.started) warming = false;
  } catch (e) { onError(e); } });
  p.stdin.on('error', () => {});
  p.on('error', e => { if (!stopped) onError(e); });
  // Wait for stdout/stderr to drain. Keep the diagnostic out of the UI message.
  p.on('close', (code, signal) => {
    if (!stopped && p.pid) onError(Error('视频解码器已退出', {
      cause: Error(`FFmpeg ${signal ?? code}: ${diagnostic.trim()}`)
    }));
  });
  return { native: !!slots, hardware, pid:p.pid, get codecPid(){return slots ? slots.pid : p.pid;},
    push(frame) { if (stopped || p.stdin.destroyed || !p.stdin.writable) return false; // A byte limit alone would reject the first key frames of a high-rate stream
    // while the decoder is still starting. Input is stale once it has stayed
    // undrained for 200 ms (500 ms for GPU initialization) or exceeds 2 MiB.
    if (p.stdin.writableLength > 2 * 1024 * 1024 || blockedAt && performance.now() - blockedAt > (warming ? 500 : 200) && p.stdin.writableLength > 256 * 1024) { needKey = true; return false; } if (needKey && !frame.key) return false; needKey = false;
    // The authenticated channel already delimits access units. Preserve that
    // boundary in FFmpeg's byte stream so its parser need not await another image.
    if (!p.stdin.write(Buffer.concat([frame.data, accessUnitEnd]))) blockedAt ||= performance.now(); return true;
  }, close() { stopped = true; if(slots)slots.close();else parser.buffer = Buffer.alloc(0); return stopVideoProcess(p); } };
}
