// Separate authenticated binary media channel. Secrets travel only over the paired control channel.
import net from 'node:net';
import { randomBytes, createHmac, createCipheriv, createDecipheriv, timingSafeEqual } from 'node:crypto';
export const MAX_VIDEO = 4 * 1024 * 1024;
export const PCM_PACKET_BYTES = 3840;
export const hmac = (key, ...parts) => createHmac('sha256', key).update(Buffer.concat(parts.map(p => Buffer.isBuffer(p) ? p : Buffer.from(p)))).digest();
export class BinaryReader {
  constructor(socket) { this.iterator = socket[Symbol.asyncIterator](); this.buffer = Buffer.alloc(0); }
  async read(n, scratch) {
    if (!Number.isInteger(n) || n < 0 || n > MAX_VIDEO + 64 || scratch && scratch.length<n) throw Error('视频数据过大');
    let offset=0, out;
    while(offset<n){
      if(!this.buffer.length){
        const v=await this.iterator.next();
        if(v.done)throw Error('串流连接已结束');
        this.buffer=v.value;
      }
      const count=Math.min(n-offset,this.buffer.length);
      if(count===n)out=this.buffer.subarray(0,n);
      else {
        out??=scratch?scratch.subarray(0,n):Buffer.allocUnsafe(n);
        this.buffer.copy(out,offset,0,count);
      }
      this.buffer=this.buffer.subarray(count);
      offset+=count;
    }
    return out??Buffer.alloc(0);
  }
}
function nonce(seq) { const b = Buffer.alloc(12); b.writeBigUInt64BE(BigInt(seq), 4); return b; }
function seqBytes(seq) { const b = Buffer.alloc(8); b.writeBigUInt64BE(BigInt(seq)); return b; }
export function packFrame(key, seq, frame) {
  if (!Buffer.isBuffer(frame.data) || frame.data.length > MAX_VIDEO - 64 || !['jpeg', 'h264', 'ping', 'pcm'].includes(frame.codec) || frame.codec === 'pcm' && frame.data.length !== PCM_PACKET_BYTES || frame.width < 1 || frame.height < 1 || frame.width > 4096 || frame.height > 4096 || frame.width * frame.height > 8388608) throw Error('媒体帧无效');
  const header = Buffer.alloc(14); header[0] = frame.codec === 'pcm' ? 4 : frame.codec === 'ping' ? 3 : frame.codec === 'h264' ? 2 : 1; header[1] = frame.key ? 1 : 0; header.writeUInt16BE(frame.width, 2); header.writeUInt16BE(frame.height, 4); header.writeBigUInt64BE(BigInt(Math.floor(frame.time ?? Date.now())), 6);
  // Extension flags are emitted only to viewers that negotiated macFrames.
  let data = frame.data;
  if (frame.codec === 'h264' && frame.macFrames) {
    header[1] |= 16 | (frame.cached ? 8 : 0) | (frame.hevc ? 4 : 0);
    if (frame.cursor) {
      header[1] |= 2;
      const pos = Buffer.alloc(4);
      pos.writeUInt16BE(frame.cursor.x);
      pos.writeUInt16BE(frame.cursor.y, 2);
      data = Buffer.concat([pos,data]);
    }
  }
  const sequence = seqBytes(seq), c = createCipheriv('aes-256-gcm', key, nonce(seq)); c.setAAD(Buffer.concat([Buffer.from('lanlink-video-v1'), sequence]));
  const body = Buffer.concat([sequence, c.update(Buffer.concat([header, data])), c.final(), c.getAuthTag()]);
  const size = Buffer.alloc(4); size.writeUInt32BE(body.length); return Buffer.concat([size, body]);
}
export function unpackFrame(key, seq, body) {
  if (body.length < 38 || body.length > MAX_VIDEO || body.readBigUInt64BE() !== BigInt(seq)) throw Error('视频帧序号或长度无效');
  const c = createDecipheriv('aes-256-gcm', key, nonce(seq)); c.setAAD(Buffer.concat([Buffer.from('lanlink-video-v1'), body.subarray(0, 8)])); c.setAuthTag(body.subarray(-16));
  const plain = Buffer.concat([c.update(body.subarray(8, -16)), c.final()]);
  const frame = { codec: plain[0] === 4 ? 'pcm' : plain[0] === 3 ? 'ping' : plain[0] === 2 ? 'h264' : plain[0] === 1 ? 'jpeg' : '', key: plain[1] === 1, width: plain.readUInt16BE(2), height: plain.readUInt16BE(4), time: Number(plain.readBigUInt64BE(6)), data: plain.subarray(14) };
  if (!frame.codec || frame.codec === 'pcm' && frame.data.length !== PCM_PACKET_BYTES || frame.width < 1 || frame.height < 1 || frame.width > 4096 || frame.height > 4096 || frame.width * frame.height > 8388608) throw Error('媒体尺寸无效');
  if (frame.codec === 'h264' && (plain[1] & 16)) {
    frame.key = !!(plain[1] & 1);
    frame.macFrames = true;
    frame.cached = !!(plain[1] & 8);
    frame.hevc = !!(plain[1] & 4);
    if (plain[1] & 2) {
      if (frame.data.length <= 4) throw Error('Mac 光标数据不完整');
      const x = frame.data.readUInt16BE(0), y = frame.data.readUInt16BE(2);
      if (x >= frame.width || y >= frame.height) throw Error('Mac 光标位置无效');
      frame.cursor = {x,y,sw:frame.width,sh:frame.height};
      frame.data = frame.data.subarray(4);
    }
  }
  return frame;
}
export async function serverHandshake(socket, secret, retainReader=false) {
  const reader = new BinaryReader(socket), sn = randomBytes(32); socket.write(sn);
  const reply = await reader.read(64), cn = reply.subarray(0, 32);
  if (!timingSafeEqual(reply.subarray(32), hmac(secret, 'auth', sn, cn))) throw Error('串流身份验证失败');
  socket.write(hmac(secret, 'ack', sn, cn));const key=hmac(secret, 'media', sn, cn);return retainReader?{key,reader}:key;
}
export async function connectVideo(host, info, signal, audioOnly = false) {
  if (info.protocol !== 1 || !Number.isInteger(info.port) || info.port < 1 || info.port > 65535 || typeof info.key !== 'string' || !/^[a-f0-9]{64}$/.test(info.key)) throw Error('串流协商无效');
  const socket = net.connect({ host, port: info.port }); socket.setNoDelay(true); socket.setTimeout(6000, () => socket.destroy()); socket.on('error', () => {});
  const abort = () => socket.destroy(); signal?.addEventListener('abort', abort, { once: true }); if (signal?.aborted) abort();
  socket.once('close', () => signal?.removeEventListener('abort', abort));
  try {
    const reader = new BinaryReader(socket), secret = Buffer.from(info.key, 'hex'), sn = await reader.read(32), cn = randomBytes(32);
    socket.write(Buffer.concat([cn, hmac(secret, 'auth', sn, cn)]));
    if (!timingSafeEqual(await reader.read(32), hmac(secret, 'ack', sn, cn))) throw Error('串流身份验证失败');
    const key = hmac(secret, 'media', sn, cn); let seq = 0;
    return { socket, async next() {
      const size = (await reader.read(4)).readUInt32BE();
      if (audioOnly && size > PCM_PACKET_BYTES + 38) throw Error('声音封包过大');
      const frame = unpackFrame(key, seq++, await reader.read(size));
      if (audioOnly ? frame.codec !== 'pcm' && frame.codec !== 'ping' : frame.codec === 'pcm') throw Error('媒体频道类型无效');
      return frame;
    } };
  } catch (e) { socket.destroy(); throw e; }
}
