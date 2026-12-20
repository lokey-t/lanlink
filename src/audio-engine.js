import { createRequire } from 'node:module';
import { existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { PCM_PACKET_BYTES } from './video-wire.js';

const name = process.platform === 'win32' ? 'lanlink_audio.dll'
  : process.platform === 'darwin' ? 'liblanlink_audio.dylib' : 'liblanlink_audio.so';
const paths = ['../runtime/', '../native/audio-engine/target/release/']
  .map(dir => fileURLToPath(new URL(dir + name, import.meta.url)));
let api;

function binding() {
  if (api) return api;
  const path = paths.find(file => existsSync(file));
  if (!path) throw Error('缺少 LanLink 音频引擎');
  const lib = createRequire(import.meta.url)('koffi').load(path);
  if (lib.func('uint32_t ll_audio_abi()')() !== (65536 | PCM_PACKET_BYTES))
    throw Error('LanLink 音频引擎版本不匹配');
  api = {
    lib,
    open: lib.func('void *ll_audio_open(uint32_t, uint32_t, uint32_t)'),
    push: lib.func('int ll_audio_push(void *, const uint8_t *, uint32_t)'),
    playout: lib.func('int ll_audio_playout(void *, uint8_t *, uint32_t)'),
    pop: lib.func('int ll_audio_pop(void *, uint8_t *, uint32_t)'),
    reference: lib.func('int ll_audio_reference(void *, const uint8_t *, uint32_t)'),
    close: lib.func('void ll_audio_close(void *)'),
  };
  return api;
}

export function engineAvailable() {
  try { return !!binding(); } catch { return false; }
}

// One bus per local service. A speaker reference can only attenuate a locally
// captured mic, and is discarded when the player stops or the route changes.
export class AudioEngine {
  #sources = new Set();
  #outputs = new Set();

  open(capture, kind, rate = 48000, channels = 2) {
    if (!['mic','out'].includes(kind) || !Number.isInteger(rate) || rate < 8000 || rate > 48000 ||
        ![1,2].includes(channels)) throw Error('音频格式无效');
    const ffi = binding(), source = capture && kind === 'mic', speaker = !capture && kind === 'out';
    const handle = ffi.open(kind === 'out' ? 0 : source ? 1 : 2, rate, channels);
    if (!handle) throw Error('音频引擎初始化失败');
    const reset = () => {
      for (const mic of this.#sources) ffi.reference(mic, null, 0);
    };
    if (source) this.#sources.add(handle);
    if (speaker) { this.#outputs.add(handle); reset(); }
    let closed = false, pending = 0;
    return {
      get pending() { return pending; },
      push(data) {
        if (closed || !Buffer.isBuffer(data) || data.length > 1048576) throw Error('无效的音频输入');
        if (!data.length) return;
        pending = ffi.push(handle, data, data.length);
        if (pending < 0) throw Error('音频处理失败');
      },
      take(smooth=false) {
        if (!pending || closed) return null;
        const packet = Buffer.allocUnsafe(PCM_PACKET_BYTES);
        if ((speaker && smooth ? ffi.playout : ffi.pop)(handle, packet, packet.length) !== 1) throw Error('音频输出失败');
        pending--;
        return packet;
      },
      played: packet => {
        if (closed || !speaker || this.#outputs.size !== 1) return;
        if (!Buffer.isBuffer(packet) || packet.length !== PCM_PACKET_BYTES) throw Error('音频参考帧无效');
        for (const mic of this.#sources) ffi.reference(mic, packet, packet.length);
      },
      close: () => {
        if (closed) return;
        closed = true;
        pending = 0;
        this.#sources.delete(handle);
        if (this.#outputs.delete(handle)) reset();
        ffi.close(handle);
      },
    };
  }
}
