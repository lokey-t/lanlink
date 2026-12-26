import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { once } from 'node:events';
import { AvcTagParser, AnnexBParser, stopVideoProcess, createDecoder, chooseEncoder } from '../src/video-codec.js';
import { openVideoSurface } from '../src/video-surface.js';
import { randomUUID } from 'node:crypto';
import { createRequire } from 'node:module';
import { existsSync } from 'node:fs';
import { mkdtemp, rm, writeFile, readFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { VideoHost, VideoViewer, captureVideo, syntheticRustCapture } from '../src/video.js';

test('owned codec workers stop even when SIGTERM is ignored; repeated close shares completion', { timeout: 5000 }, async t => {
  const child = spawn(process.execPath, ['-e', "process.on('SIGTERM',()=>{});process.stdin.resume();setInterval(()=>{},100);process.stdout.write('ready');"], { stdio: ['pipe', 'pipe', 'pipe'] });
  t.after(() => { if (child.exitCode === null && child.signalCode === null) child.kill('SIGKILL'); });
  await once(child.stdout, 'data');
  const first = stopVideoProcess(child), second = stopVideoProcess(child);
  assert.equal(first, second); await first;
  assert.equal(child.stdin.destroyed, true); assert.equal(child.stdout.destroyed, true);
  assert.ok(child.exitCode !== null || child.signalCode !== null);
  if (process.platform !== 'win32') assert.equal(child.signalCode, 'SIGKILL');
});

const ffmpeg = process.env.LANLINK_FFMPEG || path.resolve('.tools/video-macos-dist/bin/ffmpeg');
test('DXVA worker shares bounded D3D9 textures with a second device without a BGRA readback', {
  skip: process.platform!=='win32' || process.env.LANLINK_DIRECT_TEST!=='1', timeout:12000
},async t=>{
  const koffi=createRequire(import.meta.url)('koffi');
  const api=koffi.load(process.env.LANLINK_TEST_CORE || path.resolve('native/core/target/release/lanlink_core.dll'));
  const open=api.func('void *ll_surface_open(void *, void *, uint32_t, uint32_t)');
  const shared=api.func('void *ll_surface_shared(void *,uint32_t)');
  const close=api.func('void ll_surface_close(void *)');
  const hwnd=koffi.load('user32.dll').func('void *GetDesktopWindow()')();
  const pixels=Buffer.alloc(1920*1080*4);
  const adapter=open(hwnd,pixels,1920,1080);
  assert.ok(adapter);
  t.after(()=>close(adapter));
  const done=Promise.withResolvers(), held=[], seen=new Set();
  let received=0;
  const decoder=createDecoder(ffmpeg,frame=>{
    assert.ok(frame.texture && shared(adapter,frame.texture));
    assert.ok(!held.some(f=>f.texture===frame.texture));
    seen.add(frame.texture);
    held.push(frame);
    if(held.length>2)held.shift().release();
    if(++received===45)done.resolve();
  },done.reject,{width:1920,height:1080,direct:true,borrow:true});
  t.after(()=>decoder.close());
  assert.ok(decoder.direct);
  const source=syntheticRustCapture(1920,1080,frame=>decoder.push(frame),done.reject,
      {targetFps:60,bitrate:12_000_000});
  t.after(()=>source.close());
  await done.promise;
  assert.ok(seen.size>=3 && seen.size<=4);
  assert.ok(!pixels.some(x=>x));
});

test('Rust NVENC HEVC at 120 and 90 Hz reports encode timing and decodable IDRs', {
  skip: process.platform!=='win32' || process.env.LANLINK_NVENC_TEST!=='1' || !existsSync(ffmpeg), timeout:15000,
},async t=>{
  for(const fastHz of [120,90]){
    const frames=[], done=Promise.withResolvers();
    const worker=syntheticRustCapture(1920,1080,frame=>{
      frames.push(frame);
      if(frames.length===8)worker.skip(2);
      if(frames.length===18)worker.reconfigure(12_000_000,60,true);
      if(frames.length===40)done.resolve();
    },done.reject,{bitrate:12_000_000,targetFps:60,fastHz,hevc:true});
    t.after(()=>worker.close());
    await done.promise;
    await worker.close();
    assert.ok(frames.every(f=>f.hevc && f.captureFps===fastHz && f.timing.encodeUs>0));
    assert.ok(frames[0].key && frames.slice(18).some(f=>f.key));
    const result=spawnSync(ffmpeg,['-loglevel','error','-xerror','-f','hevc','-i','pipe:0','-f','framecrc','pipe:1'],
      {input:Buffer.concat(frames.map(f=>f.data)),windowsHide:true,timeout:3500});
    assert.equal(result.status,0,String(result.stderr));
    assert.equal(String(result.stdout).match(/^0,/gm)?.length,frames.length);
  }
});

test('Rust NVENC skips before encoding, resizes online and supplies decodable recovery IDRs', {
  skip: process.platform!=='win32' || process.env.LANLINK_NVENC_TEST!=='1', timeout:15000,
}, async t=>{
  const pictures=[], times=[], done=Promise.withResolvers();
  const worker=syntheticRustCapture(2560,1440,frame=>{
    pictures.push(frame);
    times.push(performance.now());
    switch (pictures.length) {
      case 12: worker.skip(3); break;
      case 24: worker.reconfigure(500_000,24,false); break;
      case 45: worker.reconfigure(20_000_000,60,false); break;
      case 60: worker.reconfigure(20_000_000,60,true); break;
      case 72: done.resolve(); break;
    }
  },done.reject,{maxSide:2560,bitrate:12_000_000,targetFps:60});
  t.after(()=>worker.close());
  await done.promise;
  await worker.close();
  const gap=Math.max(...times.slice(12,16).map((at,i)=>at-times[11+i]));
  assert.ok(gap>=45 && gap<300,`unexpected three-frame skip ${gap}ms`);
  assert.ok(times[44]-times[25]>800,'low bitrate must reduce capture cadence');
  assert.ok(times[71]-times[48]<600,'60 fps must recover');
  const changes=pictures.filter((p,i)=>p.width!==pictures[i-1]?.width);
  assert.deepEqual(changes.map(p=>[p.width,p.height,p.key]),
    [[1920,1080,true],[640,360,true],[2560,1440,true]]);
  assert.ok(pictures.slice(60,63).some(frame=>frame.key),'missing requested IDR');
  for(const [index,frame] of pictures.entries()) {
    if (!frame.key) continue;
    const end=pictures.findIndex((p,i)=>i>index && p.key);
    const gop=pictures.slice(index,end<0?undefined:end);
    const decoded=spawnSync(ffmpeg,['-loglevel','error','-xerror','-f','h264','-i','pipe:0','-f','framecrc','pipe:1'],
      {input:Buffer.concat(gop.map(p=>p.data)),windowsHide:true,timeout:4000});
    assert.equal(decoded.status,0,String(decoded.stderr));
    assert.ok(String(decoded.stdout).includes(`${frame.width}x${frame.height}`));
    assert.equal(String(decoded.stdout).split('\n').filter(line=>/^0,/.test(line)).length,gop.length);
  }
});

test('length-delimited AVC emits every picture without waiting for the next AUD', {
  skip: !existsSync(ffmpeg), timeout: 5000,
}, t => {
  const encoded = spawnSync(ffmpeg, ['-loglevel','error','-f','lavfi','-i','testsrc2=size=320x240:rate=30',
    '-frames:v','6','-c:v','libopenh264','-bf','0','-g','3','-bsf:v','h264_metadata=aud=insert',
    '-f','flv','-flvflags','no_duration_filesize','pipe:1']);
  if (String(encoded.stderr).includes('Unknown encoder')) return t.skip('libopenh264 unavailable');
  assert.equal(encoded.status, 0, String(encoded.stderr));
  const frames = [], parser = new AvcTagParser((data,key) => frames.push({data,key}));
  const bytes = encoded.stdout;
  for (let at=0; at<bytes.length; at+=137) parser.push(bytes.subarray(at,at+137));
  assert.equal(frames.length, 6);
  assert.ok(frames[0].key && frames[3].key);
  for (const first of [0,3]) {
    const decoded = spawnSync(ffmpeg,['-loglevel','error','-xerror','-f','h264','-i','pipe:0','-f','framecrc','pipe:1'],
      {input:Buffer.concat(frames.slice(first).map(frame=>frame.data))});
    assert.equal(decoded.status,0,String(decoded.stderr));
    assert.equal(decoded.stdout.toString().match(/^0,/gm)?.length,6-first);
  }
});

test('one complete H.264 image decodes while the media connection stays idle', {
  skip: !existsSync(ffmpeg), timeout: 5000,
}, async t => {
  const encoded = spawnSync(ffmpeg, ['-hide_banner', '-loglevel', 'error', '-f', 'lavfi',
    '-i', 'color=c=red:size=320x240:rate=30', '-frames:v', '4', '-c:v', 'libopenh264',
    '-bf', '0', '-bsf:v', 'h264_metadata=aud=insert', '-f', 'h264', 'pipe:1'], { timeout: 2000 });
  if (String(encoded.stderr).includes('Unknown encoder')) { t.skip('libopenh264 unavailable'); return; }
  assert.equal(encoded.status, 0, String(encoded.stderr));
  const frames = [];
  new AnnexBParser((data, key) => frames.push({data, key})).push(encoded.stdout);
  assert.ok(frames[0]?.key);
  for (const raw of [undefined, {width:320, height:240}]) {
    let decoder, timer;
    try {
      const pixels = await new Promise((resolve, reject) => {
        timer = setTimeout(() => reject(Error('last H.264 image waited for another network packet')), 1000);
        decoder = createDecoder(ffmpeg, resolve, reject, raw);
        decoder.push(frames[0]);
      });
      if (raw) {
        assert.equal(pixels.length, 320 * 240 * 4);
        assert.ok(pixels[2] > 230 && pixels[0] < 16, 'actual red decoded pixels');
      } else assert.ok(pixels.subarray(0, 2).equals(Buffer.from([255, 216])));
    } finally { clearTimeout(timer); await decoder?.close(); }
  }
});

test('Windows video surface passes real decoded H.264 pixels without JPEG conversion', {
  skip: process.platform !== 'win32' || !existsSync(ffmpeg), timeout: 10000,
}, async t => {
  const require = createRequire(import.meta.url), koffi = require('koffi');
  const kernel = koffi.load('kernel32.dll');
  const create = kernel.func('void *CreateFileMappingW(intptr_t file, void *security, uint32_t protection, uint32_t high, uint32_t low, str16 name)');
  const map = kernel.func('void *MapViewOfFile(void *handle, uint32_t access, uint32_t high, uint32_t low, size_t size)');
  const unmap = kernel.func('int UnmapViewOfFile(void *address)');
  const close = kernel.func('int CloseHandle(void *handle)');
  const size = 4096 * 2048 * 4;
  const name = 'Local\\LanLinkVideo-' + randomUUID().replaceAll('-', '');
  const handle = create(-1, null, 4, 0, size, name);
  assert.ok(handle);
  t.after(() => close(handle));
  const read = map(handle, 4, 0, 0, size);
  assert.ok(read);
  t.after(() => unmap(read));
  const surface = openVideoSurface(name);
  assert.ok(surface);
  t.after(() => surface.close());
  const result = spawnSync(ffmpeg, ['-hide_banner', '-loglevel', 'error', '-f', 'lavfi',
    '-i', 'color=c=red:size=320x240:rate=30', '-frames:v', '12', '-c:v', 'libopenh264',
    '-bsf:v', 'h264_metadata=aud=insert', '-f', 'h264', 'pipe:1'], { timeout: 5000 });
  if (String(result.stderr).includes('Unknown encoder')) { t.skip('libopenh264 unavailable'); return; }
  assert.equal(result.status, 0, String(result.stderr));
  const width = 160, height = 120;
  let decoder;
  t.after(() => decoder?.close());
  const pixels = await new Promise((resolve, reject) => {
    decoder = createDecoder(ffmpeg, resolve, reject, { width, height });
    new AnnexBParser((data, key) => decoder.push({data, key})).push(result.stdout);
  });
  assert.equal(pixels.length, width * height * 4);
  surface.write(pixels);
  const [blue, green, red, alpha] = new Uint8Array(koffi.view(read, 4));
  assert.ok(blue < 16 && green < 16 && red > 230 && alpha === 255);
});

test('actual idle FFmpeg decoder closes its input and exits without leaving a worker', { skip: !existsSync(ffmpeg), timeout: 5000 }, async () => {
  const decoder = createDecoder(ffmpeg, () => assert.fail('closed decoder must not publish'), () => {});
  const first = decoder.close(); assert.equal(decoder.close(), first); await first;
  assert.equal(decoder.push({ key: true, data: Buffer.from([0, 0, 1, 9]) }), false);
});

test('macOS JPEG capture produces its first H.264 image without FFmpeg stream-analysis buffering', { skip: process.platform !== 'darwin' || !existsSync(ffmpeg), timeout: 10000 }, async t => {
  if (!await chooseEncoder(ffmpeg, new AbortController().signal)) { t.skip('native H.264 encoder unavailable'); return; }
  const jpeg = spawnSync(ffmpeg, ['-hide_banner', '-loglevel', 'error', '-f', 'lavfi', '-i', 'color=size=1440x900:color=blue', '-frames:v', '1', '-c:v', 'mjpeg', '-f', 'image2pipe', 'pipe:1'], { timeout: 5000 });
  assert.equal(jpeg.status, 0, String(jpeg.stderr));
  const previous = process.env.LANLINK_FFMPEG; process.env.LANLINK_FFMPEG = ffmpeg;
  let source, timer;
  t.after(async () => {
    clearTimeout(timer); await source?.close();
    if (previous === undefined) delete process.env.LANLINK_FFMPEG; else process.env.LANLINK_FFMPEG = previous;
  });
  const native = { capabilities: { width: 1440, height: 900 }, call: async () => ({ data: jpeg.stdout.toString('base64'), width: 1440, height: 900 }) };
  const frame = await new Promise((resolve, reject) => {
    timer = setTimeout(() => reject(Error('first H.264 image was still buffered after two seconds')), 2000);
    source = captureVideo(native, true, resolve, reject);
  });
  clearTimeout(timer); assert.equal(frame.codec, 'h264'); assert.equal(frame.key, true);
});

test('service shutdown drains active and retired codecs before its parent exits immediately', { timeout: 15000 }, async t => {
  const dir = await mkdtemp(path.join(os.tmpdir(), 'lanlink-codec-exit-'));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const probePath = path.join(dir, 'probe.cjs'), probePids = path.join(dir, 'probe-pids');
  const testProbe = process.platform !== 'win32';
  if (testProbe) await writeFile(probePath, `#!${process.execPath}\nrequire('node:fs').writeFileSync(${JSON.stringify(probePids)}, String(process.pid));process.on('SIGTERM',()=>{});setInterval(()=>{},100);`, { mode: 0o700 });
  const code = `
    import { spawn } from 'node:child_process';
    import { once } from 'node:events';
    import { Service } from ${JSON.stringify(new URL('../src/service.js', import.meta.url).href)};
    import { NativeBridge } from ${JSON.stringify(new URL('../src/native.js', import.meta.url).href)};
    import { loadConfig } from ${JSON.stringify(new URL('../src/identity.js', import.meta.url).href)};
    import { stopVideoProcess } from ${JSON.stringify(new URL('../src/video-codec.js', import.meta.url).href)};
    import { captureVideo } from ${JSON.stringify(new URL('../src/video.js', import.meta.url).href)};
    import { readFile } from 'node:fs/promises';
    const service = new Service(await loadConfig(process.argv[1]), process.argv[1], new NativeBridge({ disabled: true }));
    const pids = [], report = () => process.stdout.write(JSON.stringify(pids) + '\\n');
    const workers = await Promise.all(Array.from({ length: 4 }, async () => {
      const child = spawn(process.execPath, ['-e', "process.on('SIGTERM',()=>{});process.stdin.resume();setInterval(()=>{},100);process.stdout.write('ready');"], { stdio: ['pipe', 'pipe', 'pipe'] });
      pids.push(child.pid); report();
      await once(child.stdout, 'data');
      return child;
    }));
    if (${testProbe}) {
      const source = captureVideo({ capabilities: {} }, true, () => {}, () => {});
      service.videoHost.sessions.set('probing', { source, sockets: new Set() });
      for (let attempt = 0; attempt < 500; attempt++) {
        try { const pid = Number(await readFile(${JSON.stringify(probePids)}, 'utf8')); if (Number.isInteger(pid) && pid > 0) { pids.push(pid); report(); break; } }
        catch {}
        await new Promise(resolve => setTimeout(resolve, 10));
      }
      if (pids.length !== 5) throw Error('probe did not start');
    }
    const codec = child => ({ close: () => stopVideoProcess(child) });
    service.videoHost.sessions.set('active', { source: codec(workers[0]), sockets: new Set() });
    service.videoHost.sessions.set('retired', { source: codec(workers[1]), sockets: new Set() });
    service.videoHost.close('retired');
    const viewer = child => ({ decoder: codec(child), peer: { request: async () => ({}) }, info: { id: 'stream' }, abort: new AbortController() });
    service.videoViewer.sessions.set('active', viewer(workers[2]));
    const retired = viewer(workers[3]);
    service.videoViewer.fail(retired, Error('decoder failed before shutdown'));
    await service.close();
    process.exit(0);
  `;
  const parent = spawn(process.execPath, ['--input-type=module', '-e', code, dir], { stdio: ['ignore', 'pipe', 'pipe'], env: { ...process.env, ...(testProbe ? { LANLINK_FFMPEG: probePath } : {}) } });
  let pids = [], output = '', pendingOutput = '', errors = '';
  // Publish every owned PID before waiting for readiness, so a failed startup
  // cannot hide already-running workers from the outer test's cleanup.
  parent.stdout.on('data', data => {
    output += data; pendingOutput += data;
    for (let end; (end = pendingOutput.indexOf('\n')) >= 0;) {
      const reported = JSON.parse(pendingOutput.slice(0, end)); pendingOutput = pendingOutput.slice(end + 1);
      pids = [...new Set([...pids, ...reported.filter(pid => Number.isInteger(pid) && pid > 0)])];
    }
  });
  parent.stderr.on('data', data => { errors += data; });
  t.after(() => { parent.kill('SIGKILL'); for (const pid of pids) try { process.kill(pid, 'SIGKILL'); } catch {} });
  const [exitCode, signal] = await once(parent, 'close');
  assert.equal(exitCode, 0, `${signal || ''} ${errors}`);
  assert.equal(pids.length, testProbe ? 5 : 4, output);
  for (const pid of pids) assert.throws(() => process.kill(pid, 0), { code: 'ESRCH' }, `codec ${pid} outlived the service parent`);
});

test('shared encoder probe stops only after every capture cancels and a later stream can retry', { skip: process.platform === 'win32', timeout: 10000 }, async t => {
  const dir = await mkdtemp(path.join(os.tmpdir(), 'lanlink-probe-cancel-')), exe = path.join(dir, 'probe.cjs'), pidFile = path.join(dir, 'pids');
  const pids = [];
  t.after(async () => { for (const pid of pids) try { process.kill(pid, 'SIGKILL'); } catch {} await rm(dir, { recursive: true, force: true }); });
  await writeFile(exe, `#!${process.execPath}\nprocess.on('SIGTERM',()=>{});require('node:fs').appendFileSync(${JSON.stringify(pidFile)},process.pid+'\\n');setInterval(()=>{},100);`, { mode: 0o700 });
  const waitPid = async count => {
    for (let attempt = 0; attempt < 500; attempt++) {
      try { const found = (await readFile(pidFile, 'utf8')).trim().split('\n').map(Number); if (found.length >= count) { pids.splice(0, pids.length, ...found); return found.at(-1); } } catch {}
      await new Promise(resolve => setTimeout(resolve, 10));
    }
    assert.fail('probe did not start');
  };
  const first = new AbortController(), second = new AbortController();
  const a = chooseEncoder(exe, first.signal), b = chooseEncoder(exe, second.signal);
  const pid = await waitPid(1);
  first.abort(); process.kill(pid, 0);
  second.abort(); assert.deepEqual(await Promise.all([a, b]), [null, null]);
  assert.throws(() => process.kill(pid, 0), { code: 'ESRCH' });
  const third = new AbortController(), c = chooseEncoder(exe, third.signal);
  const nextPid = await waitPid(2);
  third.abort(); assert.equal(await c, null);
  assert.throws(() => process.kill(nextPid, 0), { code: 'ESRCH' });
  assert.equal((await readFile(pidFile, 'utf8')).trim().split('\n').length, 2, 'cancelled probes must not try another encoder');
});

test('capture close also drains the native screen request already in flight', async () => {
  let finishFrame, emitted = false, closed = false;
  const source = captureVideo({ capabilities: {}, call: () => new Promise(resolve => { finishFrame = resolve; }) }, false, () => { emitted = true; }, () => {});
  const closing = source.close(); assert.equal(source.close(), closing);
  closing.then(() => { closed = true; });
  await new Promise(resolve => setImmediate(resolve)); assert.equal(closed, false);
  finishFrame({ data: '', width: 1, height: 1 }); await closing;
  assert.equal(emitted, false); assert.equal(closed, true);
});

test('Mac video tries reliable media, then reuses QUIC control if media cannot connect', {
  skip: !existsSync(ffmpeg)
}, async t => {
  const opens=[];
  const peer={info:{platform:'darwin',capabilities:{rtcVideo:1}},socket:{remoteAddress:'127.0.0.1'},quicConn:7,
    async request(method,args){
      if(method!=='videoOpen')return {};
      opens.push(args);
      return {id:'test',protocol:1,port:0,quic:args.quic};
    }};
  const rtc={next:()=>new Promise(()=>{}),close(){}};
  const viewer=new VideoViewer({getPeer:()=>peer,quic:{video:()=>rtc}});
  t.after(()=>viewer.closeAll());
  await assert.rejects(viewer.open('mac'), /VIDEO_STALLED/);
  assert.equal(opens[0].quic,undefined);
  assert.equal(opens[0].rtc,undefined);
  assert.equal(viewer.sessions.size,0);
  await viewer.open('mac');
  assert.ok(opens[1].quic);
  assert.equal(viewer.sessions.get('mac').connection,rtc);
  assert.equal(peer.quicConn,7);
});

test('Mac video recovers a ping-only freeze on TCP, then times out only the picture when recovery fails', {
  skip: !existsSync(ffmpeg), timeout: 16000,
}, async t => {
  const encode = color => spawnSync(ffmpeg, ['-loglevel','error','-f','lavfi','-i',
    'color=c='+color+':size=320x240','-frames:v','1','-c:v','libopenh264','-f','h264','pipe:1']);
  const red = encode('red'), blue = encode('blue');
  if (String(red.stderr).includes('Unknown encoder')) return t.skip('libopenh264 unavailable');
  for (const result of [red,blue]) assert.equal(result.status, 0, String(result.stderr));
  const peer = {remote:{id:'win'}};
  let emit, opens = 0, keys = 0, keeps = 0, answer = true;
  const host = new VideoHost({native:{},authorize(){},options:{host:'127.0.0.1',
    videoSource:(_native,_h264,send) => { emit = send; return {close(){}, command:()=>true}; }}});
  const picture = data => emit({codec:'h264',width:320,height:240,key:true,data});
  const control = {info:{platform:'darwin',capabilities:{rtcVideo:1}},socket:{remoteAddress:'127.0.0.1'},
    async request(method,a) {
      if (method === 'videoOpen') {
        assert.equal(a.rtc,undefined,'a Mac without QUIC must also try TCP first');
        opens++;
        return host.open(peer,a);
      }
      if (method === 'videoKeep') { keeps++; return host.keep(peer,a.id,a.feedback); }
      if (method === 'videoKey') {
        keys++;
        if (answer) picture(blue.stdout);
        return {};
      }
      assert.equal(method,'videoStop');
      return host.stop(peer,a.id);
    }};
  const viewer = new VideoViewer({getPeer:()=>control});
  t.after(async()=>{await viewer.closeAll(); await host.closeAll();});
  await viewer.open('mac');
  const session = viewer.sessions.get('mac');
  picture(red.stdout);
  const first = await viewer.next('mac');
  assert.equal(first.transport,'tcp');
  const recovered = await viewer.next('mac');
  assert.equal(keys,1);
  assert.notEqual(first.data,recovered.data);
  assert.equal(opens,1);
  assert.equal(session.closed,false);
  answer = false;
  await assert.rejects(viewer.next('mac'), /^Error: VIDEO_STALLED:/);
  assert.ok(keeps >= 4);
  assert.equal(session.closed,true);
  assert.equal(session.waiter,null);
  await viewer.open('mac');
  picture(blue.stdout);
  assert.equal((await viewer.next('mac')).data,recovered.data);
  assert.equal(opens,2);
  const replacement = viewer.sessions.get('mac');
  const decoder = replacement.decoder;
  const delta = {width:320,height:240,codec:'h264',key:false,data:Buffer.from([0,0,1,1,0])};
  answer = true;
  const previousKeys = keys;
  emit({...delta,time:Date.now()-600});
  assert.equal((await viewer.next('mac')).data,recovered.data);
  assert.equal(keys,previousKeys+1);
  assert.notEqual(replacement.decoder,decoder,'discard late deltas before they reach FFmpeg');
  // Simulate a decoder accepting many tiny cursor updates without producing
  // pixels. The byte limit will never catch this stall.
  const slowDecoder = replacement.decoder;
  slowDecoder.push = () => true;
  replacement.decodeKeyAt = -Infinity;
  for (let i=0;i<13;i++) emit(delta);
  for (let i=0;i<100 && replacement.backlogAt == null;i++) await new Promise(r=>setTimeout(r,5));
  assert.ok(replacement.backlogAt != null);
  assert.equal(replacement.decoder,slowDecoder,'a short startup burst must not cause a reset');
  await new Promise(r=>setTimeout(r,170));
  emit(delta);
  assert.equal((await viewer.next('mac')).data,recovered.data);
  assert.notEqual(replacement.decoder,slowDecoder);
  assert.equal(keys,previousKeys+2);
  assert.equal(opens,2);
});

test('a frame already in flight when the viewer closes cannot restart decoding', async () => {
  let arrive;
  const rtc = { next: () => new Promise(resolve => { arrive = resolve; }), close() {} };
  const peer = { quicConn: 1, request: async (method, args) => method === 'videoOpen' ? { id: 'stream', quic: args.quic } : {} };
  const viewer = new VideoViewer({ getPeer: () => peer, quic: { video: () => rtc } });
  await viewer.open('peer');
  const session = viewer.sessions.get('peer');
  let received = 0;
  session.feedback.receive = () => { received++; };
  await viewer.closeAll();
  arrive({ codec: 'h264', width: 640, height: 480, key: true, data: Buffer.alloc(0) });
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(received, 0);
  assert.equal(session.decoder, undefined);
});
