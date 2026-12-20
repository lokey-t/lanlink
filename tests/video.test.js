import test from 'node:test';
import assert from 'node:assert/strict';
import net from 'node:net';
import { randomBytes, randomUUID } from 'node:crypto';
import { EventEmitter } from 'node:events';
import { packFrame, unpackFrame, connectVideo, serverHandshake } from '../src/video-wire.js';
import { AnnexBParser, JpegParser } from '../src/video-codec.js';
import { VideoHost, VideoViewer } from '../src/video.js';
import { AdaptiveFrameRate, AdaptiveVideo, VIDEO_RATE, rateCeiling, startRate } from '../src/adaptive-video.js';
import { encoderArgs } from '../src/video-codec.js';
const sleep = ms => new Promise(r => setTimeout(r, ms));
const fixture = { data: Buffer.from([255, 216, 1, 255, 217]), codec: 'jpeg', width: 640, height: 480, key: true, time: 100 };

test('adaptive frame rate upgrades a stable active stream, drops on congestion, and respects the receiver limit', () => {
  let time = 0;
  const fast = new AdaptiveFrameRate(60, () => time);
  const legacy = new AdaptiveFrameRate(30, () => time);
  const clean = {rttMs:12, delayMs:6, sampleAgeMs:15, stalledMs:15, frames:28};
  for (let i = 0; i < 8; i++, time += 1000) fast.feedback({...clean, frames:0}, 4_000_000);
  assert.equal(fast.fps, 30);
  for (let i = 0; i < 5; i++, time += 1000) {
    fast.feedback(clean, 4_000_000);
    legacy.feedback(clean, 4_000_000);
  }
  assert.equal(fast.fps, 60);
  assert.equal(legacy.fps, 30);
  fast.feedback({...clean, delayMs:95}, 3_000_000);
  assert.equal(fast.fps, 30);
  fast.feedback(clean, 1_000_000);
  assert.equal(fast.fps, 24);
});

test('a viewer ceiling opens the game range while peers without one keep the 8 Mbps range', () => {
  assert.equal(rateCeiling(undefined), VIDEO_RATE.legacy);
  assert.equal(rateCeiling(NaN), VIDEO_RATE.legacy);
  assert.equal(rateCeiling(1e12), VIDEO_RATE.max);
  assert.equal(rateCeiling(1), VIDEO_RATE.min);
  assert.equal(startRate(VIDEO_RATE.legacy), 4_000_000);
  assert.equal(startRate(2_000_000), 2_000_000);
  assert.equal(startRate(20_000_000), 12_000_000);
  let time = 0;
  const clean = {rttMs:8, delayMs:4, sampleAgeMs:10, stalledMs:10, frames:58};
  const legacy = new AdaptiveVideo(startRate(VIDEO_RATE.legacy), () => time);
  const wide = new AdaptiveVideo(startRate(20_000_000), () => time, 20_000_000);
  for (let i = 0; i < 12; i++, time += 1000) { legacy.feedback(clean); wide.feedback(clean); }
  // 12 -> 18 -> 20 Mbps in two encoder restarts; the legacy range still climbs 15% a step.
  assert.equal(wide.rate, 20_000_000);
  assert.equal(legacy.rate, 5_300_000);
  for (let i = 0; i < 400; i++, time += 1000) legacy.feedback(clean);
  assert.equal(legacy.rate, VIDEO_RATE.legacy);
  // A slow link is held to the validated range even when the viewer allows more.
  assert.equal(wide.feedback({...clean, rttMs:150}), true);
  assert.equal(wide.rate, 13_000_000);
  time += 2500; wide.feedback({...clean, rttMs:150});
  assert.equal(wide.rate, 8_500_000);
  time += 2500; wide.feedback({...clean, rttMs:150});
  assert.equal(wide.rate, 5_500_000);
  // A dropped frame lowers the rate even when few bytes were waiting.
  const dropped = new AdaptiveVideo(20_000_000, () => time, 20_000_000);
  assert.equal(dropped.congested(1024), true);
  assert.equal(dropped.rate, 13_000_000);
  assert.equal(new AdaptiveFrameRate(60, () => time, 60).fps, 60);
  assert.equal(new AdaptiveFrameRate(30, () => time, 60).fps, 30);
  assert.equal(new AdaptiveFrameRate(60, () => time).fps, 30);
});

test('hardware encoders keep zero delay and use High profile only above the legacy range', () => {
  for (const name of ['h264_nvenc', 'h264_qsv', 'h264_amf', 'h264_videotoolbox']) {
    assert.equal(encoderArgs(name).includes('high'), false, name);
    assert.equal(encoderArgs(name, 8_000_000).includes('high'), false, name);
    assert.equal(encoderArgs(name, 12_000_000).includes('high'), true, name);
  }
  const nvenc = encoderArgs('h264_nvenc', 20_000_000).join(' ');
  assert.match(nvenc, /-tune ull/); assert.match(nvenc, /-zerolatency 1/); assert.match(nvenc, /-rc-lookahead 0/); assert.match(nvenc, /-delay 0/);
  assert.deepEqual(encoderArgs('libopenh264', 20_000_000), []);
});

test('binary media preserves frames, rejects tampering/replay/oversize and invalid dimensions', () => {
  const key = randomBytes(32), packet = packFrame(key, 0, fixture);
  assert.deepEqual(unpackFrame(key, 0, packet.subarray(4)), fixture);
  assert.throws(() => unpackFrame(key, 1, packet.subarray(4)), /序号/);
  const changed = Buffer.from(packet); changed[35] ^= 1; assert.throws(() => unpackFrame(key, 0, changed.subarray(4)));
  assert.throws(() => packFrame(key, 1, { ...fixture, width: 99999 }), /无效/);
  assert.throws(() => unpackFrame(key, 0, Buffer.alloc(4 * 1024 * 1024 + 1)), /长度/);
  const audio = { ...fixture, codec: 'pcm', width: 1, height: 1, data: Buffer.alloc(3840, 42) };
  assert.deepEqual(unpackFrame(key, 3, packFrame(key, 3, audio).subarray(4)), audio);
  assert.throws(() => packFrame(key, 3, { ...audio, data: audio.data.subarray(1) }), /媒体帧无效/);
});

test('media channel authenticates both ends and handles fragmented binary frames', async t => {
  const secret = randomBytes(32); let serverSocket;
  const server = net.createServer(async socket => {
    serverSocket = socket; socket.on('error', () => {});
    const key = await serverHandshake(socket, secret), bytes = packFrame(key, 0, fixture);
    for (let i = 0; i < bytes.length; i += 3) socket.write(bytes.subarray(i, i + 3));
  });
  await new Promise(r => server.listen(0, '127.0.0.1', r));
  t.after(() => { serverSocket?.destroy(); server.close(); });
  const client = await connectVideo('127.0.0.1', { protocol: 1, port: server.address().port, key: secret.toString('hex') }); t.after(() => client.socket.destroy());
  assert.deepEqual(await client.next(), fixture);
});

test('viewer preserves an H.264-only negotiation across reconnects', async t => {
  const f = fakeHost(); f.allow();
  const control = { socket: { remoteAddress: '127.0.0.1' }, request: async (method, a) => {
    if(method==='videoOpen') return { ...await f.host.open(f.peer,a), h264Only:true };
    return method==='videoKeep' ? f.host.keep(f.peer,a.id) : f.host.stop(f.peer,a.id);
  }};
  const viewer = new VideoViewer({ getPeer:()=>control });
  t.after(async()=>{ await viewer.closeAll();f.host.closeAll(); });
  for(let i=0;i<2;i++) {
    assert.equal((await viewer.open('root-phone')).h264Only,true);
    await viewer.close('root-phone');
  }
});

test('wrong media session key cannot obtain a video frame', async t => {
  const server = net.createServer(async socket => { socket.on('error', () => {}); try { await serverHandshake(socket, randomBytes(32)); assert.fail('must not authenticate'); } catch { socket.destroy(); } });
  await new Promise(r => server.listen(0, '127.0.0.1', r)); t.after(() => server.close());
  await assert.rejects(connectVideo('127.0.0.1', { protocol: 1, port: server.address().port, key: randomBytes(32).toString('hex') }));
});

test('H.264 parser keeps SPS/PPS and IDR together across arbitrary chunk boundaries', () => {
  const frames = [], parser = new AnnexBParser((data, key) => frames.push({ data, key }));
  const first = Buffer.from([0,0,0,1,9,240,0,0,0,1,7,99,0,0,1,8,99,0,0,1,5,23]);
  const second = Buffer.from([0,0,0,1,9,240,0,0,1,1,24]);
  const bytes = Buffer.concat([first, second, second]);
  for (const byte of bytes) parser.push(Buffer.from([byte]));
  assert.equal(frames.length, 2); assert.deepEqual(frames[0], { data: first, key: true }); assert.deepEqual(frames[1], { data: second, key: false });
  const jpeg = []; const jp = new JpegParser(b => jpeg.push(b)); for (const byte of Buffer.concat([fixture.data, fixture.data])) jp.push(Buffer.from([byte])); assert.equal(jpeg.length, 2);
});

function fakeHost() {
  const peer = { remote: { id: randomUUID() } }; let allowed = false, emit, closed = 0;
  const service = { native: {}, options: { host: '127.0.0.1', videoSource: (_n, _h, callback) => { emit = callback; return { close() { closed++; } }; } }, authorize(p) { if (p !== peer || !allowed) throw Error('CONSENT_PENDING'); } };
  const host = new VideoHost(service);
  return { host, peer, service, allow() { allowed = true; }, deny() { allowed = false; }, emit(f = fixture) { emit(f); }, get closed() { return closed; } };
}

test('video host requires approval, rejects foreign keep/stop, and closes on revocation', async t => {
  const f = fakeHost(); t.after(() => f.host.closeAll());
  await assert.rejects(f.host.open(f.peer), /CONSENT/); assert.equal(f.host.sessions.size, 0);
  f.allow(); const info = await f.host.open(f.peer); const client = await connectVideo('127.0.0.1', info); t.after(() => client.socket.destroy());
  await sleep(10); f.emit(); assert.deepEqual(await client.next(), fixture);
  assert.throws(() => f.host.keep({ remote: f.peer.remote }, info.id)); f.host.stop({}, info.id); assert.equal(f.host.sessions.size, 1);
  f.deny(); f.emit(); await sleep(10); assert.equal(f.host.sessions.size, 0); assert.equal(f.closed, 1);
});

test('viewer consumes latest frame without a history queue and stopping releases capture', async t => {
  const f = fakeHost(); f.allow(); const control = new EventEmitter(); control.socket = { remoteAddress: '127.0.0.1' };
  control.request = (method, a) => Promise.resolve(method === 'videoOpen' ? f.host.open(f.peer, { h264: false }) : method === 'videoKeep' ? f.host.keep(f.peer, a.id) : f.host.stop(f.peer, a.id));
  const viewer = new VideoViewer({ getPeer: () => control }); t.after(async () => { await viewer.closeAll(); f.host.closeAll(); });
  await viewer.open('target', true); await sleep(10);
  for (let i = 0; i < 20; i++) f.emit({ ...fixture, data: Buffer.from('frame-' + i) });
  await sleep(50); const latest = await viewer.next('target'); assert.equal(Buffer.from(latest.data, 'base64').toString(), 'frame-19');
  const pending = viewer.next('target'); const rejection = assert.rejects(pending, /关闭/); await viewer.close('target'); await rejection; assert.equal(f.closed, 1); assert.equal(f.host.sessions.size, 0);
});

test('media lease expiry stops capture and stale negotiation cannot remain open', async t => {
  const f = fakeHost(); f.allow(); t.after(() => f.host.closeAll()); const info = await f.host.open(f.peer);
  f.host.sessions.get(info.id).expires = 0; await sleep(550); assert.equal(f.host.sessions.size, 0);
});

test('local command pressure skips one video renewal, while a real renewal failure closes the viewer',async t=>{
  const f=fakeHost();f.allow();let busy=true,renewals=0;
  const control={socket:{remoteAddress:'127.0.0.1'},request:async(method,a)=>{
    if(method==='videoOpen')return f.host.open(f.peer,{h264:false});
    if(method==='videoKeep'){renewals++;throw busy?Object.assign(Error('busy'),{code:'QUIC_BUSY'}):Error('connection lost');}
    return f.host.stop(f.peer,a.id);
  }};
  const viewer=new VideoViewer({getPeer:()=>control});
  t.after(async()=>{await viewer.closeAll();await f.host.closeAll();});
  await viewer.open('target',true);await sleep(1100);
  assert.ok(renewals>=1);assert.equal(viewer.sessions.get('target')?.closed,false);
  f.emit();assert.equal((await viewer.next('target')).width,fixture.width);
  busy=false;await sleep(1100);assert.ok(!viewer.sessions.has('target')||viewer.sessions.get('target').closed);
});

test('static video sends authenticated keepalive without resetting the image or requiring new captures', async t => {
  const f = fakeHost(); f.allow(); t.after(() => f.host.closeAll());
  const info = await f.host.open(f.peer); const client = await connectVideo('127.0.0.1', info); t.after(() => client.socket.destroy());
  const frame = await client.next(); assert.equal(frame.codec, 'ping'); assert.equal(frame.data.length, 0);
  f.emit(); assert.deepEqual(await client.next(), fixture);
});

test('keyframe feedback cannot cancel startup before the encoder produces its first image', async t => {
  const f = fakeHost(), sources = []; f.allow();
  f.service.options.videoSource = (_native, h264, emit, fail, options) => {
    const source = { h264, emit, fail, bitrate: options.bitrate, close() {} }; sources.push(source); return source;
  };
  t.after(() => f.host.closeAll());
  const info = await f.host.open(f.peer, { h264: true }), client = await connectVideo('127.0.0.1', info);
  t.after(() => client.socket.destroy()); await sleep(10);
  const session = f.host.sessions.get(info.id);
  for (let i = 0; i < 6; i++) { session.keyAt = 0; f.host.keep(f.peer, info.id, { needKey: true }); }
  assert.equal(sources.length, 1, 'receiver requests before first frame must not starve startup');
  sources[0].emit({ ...fixture, codec: 'h264' }); await client.next();
  assert.equal(sources.length, 1, 'startup keyframe satisfies repeated feedback');
  session.keyAt = 0; f.host.keep(f.peer, info.id, { needKey: true });
  assert.equal(sources.length, 2, 'a running encoder can still supply a recovery keyframe');
  session.adaptive.set(500000); f.host.keep(f.peer, info.id, { needKey: true });
  assert.equal(sources.length, 2, 'bitrate changes also wait for startup');
  sources[1].emit({ ...fixture, codec: 'h264' }); await client.next();
  assert.equal(sources.length, 3); assert.equal(sources[2].bitrate, 500000);
});

test('rapid capture changes coalesce after first image and never revive a closed session', async t => {
  const f = fakeHost(), sources = [], started = Promise.withResolvers();
  let width = 320;
  f.allow();
  f.service.options.videoSource = (_native, _h264, emit) => {
    const source = { width, emit, close() { this.closed = true; } };
    sources.push(source);
    started.resolve();
    return source;
  };
  t.after(() => f.host.closeAll());
  const info = await f.host.open(f.peer), client = await connectVideo('127.0.0.1', info);
  t.after(() => client.socket.destroy());
  await started.promise;
  const session = f.host.sessions.get(info.id);
  for (width of [480, 640, 720]) session.restart();
  session.ping();
  assert.equal((await client.next()).codec, 'ping');
  assert.equal(sources.length, 1);
  sources[0].emit({ ...fixture, width: 320 });
  await client.next();
  assert.deepEqual(sources.map(s => s.width), [320, 720]);
  assert.equal(sources[0].closed, true);
  sources[0].emit({ ...fixture, width: 320 });
  sources[1].emit({ ...fixture, width: 720 });
  assert.equal((await client.next()).width, 720);
  session.restart();
  session.restart();
  sources[2].emit(fixture);
  f.host.stop(f.peer, info.id);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(sources.length, 3);
  assert.ok(sources.every(source => source.closed));
});

test('failed H.264 capture switches to JPEG on the same authenticated media connection', async t => {
  const f = fakeHost(), sources = []; f.allow();
  f.service.options.videoSource = (_native, h264, emit, fail) => {
    const source = { h264, emit, fail, closed: false, close() { this.closed = true; } }; sources.push(source); return source;
  };
  t.after(() => f.host.closeAll());
  const info = await f.host.open(f.peer, { h264: true }), client = await connectVideo('127.0.0.1', info);
  t.after(() => client.socket.destroy()); await sleep(10);
  sources[0].fail(Error('encoder unavailable')); sources[0].fail(Error('encoder exited'));
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(sources.map(source => source.h264), [true, false]);
  assert.equal(sources[0].closed, true); assert.equal(f.host.sessions.has(info.id), true);
  sources[0].emit({ ...fixture, data: Buffer.from('stale encoder output') });
  sources[1].emit(fixture); assert.deepEqual(await client.next(), fixture);
  sources[1].fail(Error('screen permission lost')); await new Promise(resolve => setImmediate(resolve));
  assert.equal(f.host.sessions.has(info.id), false); assert.equal(sources[1].closed, true);
});
