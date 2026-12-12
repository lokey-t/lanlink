import test from 'node:test';
import assert from 'node:assert/strict';
import { chmod, mkdtemp, open, readFile, rm, truncate } from 'node:fs/promises';
import { randomBytes } from 'node:crypto';
import os from 'node:os';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { openVideoSurface } from '../src/video-surface.js';
import { AnnexBParser, createDecoder, ffmpegPath } from '../src/video-codec.js';

const surfaceBytes = 4096 * 2048 * 4;

test('a surface name that is not issued by the local window is never mapped', () => {
  assert.equal(openVideoSurface(undefined), null);
  assert.equal(openVideoSurface('LanLinkVideo-' + 'a'.repeat(32)), null);
  assert.equal(openVideoSurface('relative/LanLinkVideo-' + 'a'.repeat(32) + '.surface'), null);
  assert.equal(openVideoSurface(path.join(os.tmpdir(), 'LanLinkVideo-' + 'a'.repeat(32) + '.surface')), null);
});

test('macOS video surface maps only a private file of the fixed size and writes pixels through', { skip: process.platform !== 'darwin' }, async t => {
  const directory = await mkdtemp(path.join(os.tmpdir(), 'lanlink-surface-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const file = path.join(directory, 'LanLinkVideo-' + randomBytes(16).toString('hex') + '.surface');
  const handle = await open(file, 'wx', 0o600);
  await handle.truncate(surfaceBytes);
  await handle.close();
  const surface = openVideoSurface(file);
  assert(surface, 'the window surface must map');
  const pixels = randomBytes(1920 * 1080 * 4);
  surface.write(pixels);
  assert.throws(() => surface.write(Buffer.alloc(surfaceBytes + 1)));
  // The window reads the same pages through its own mapping of this file.
  assert((await readFile(file)).subarray(0, pixels.length).equals(pixels));
  surface.close();
  assert.equal(openVideoSurface(path.join(directory, 'other.surface')), null);
  await chmod(file, 0o644);
  assert.equal(openVideoSurface(file), null, 'a file other accounts can open is refused');
  await chmod(file, 0o600);
  await truncate(file, 4096);
  assert.equal(openVideoSurface(file), null, 'a file of another size is refused');
});

test('macOS video runtime decodes H.264 to raw pixels that reach the window surface', {
  skip: process.platform !== 'darwin' || !ffmpegPath(), timeout: 15000,
}, async t => {
  const ffmpeg = ffmpegPath();
  const directory = await mkdtemp(path.join(os.tmpdir(), 'lanlink-surface-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const file = path.join(directory, 'LanLinkVideo-' + randomBytes(16).toString('hex') + '.surface');
  const handle = await open(file, 'wx', 0o600);
  await handle.truncate(surfaceBytes);
  await handle.close();
  const surface = openVideoSurface(file);
  assert(surface);
  t.after(() => surface.close());
  const result = spawnSync(ffmpeg, ['-hide_banner', '-loglevel', 'error', '-f', 'lavfi',
    '-i', 'color=c=red:size=320x240:rate=30', '-frames:v', '12', '-pix_fmt', 'yuv420p', '-c:v', 'h264_videotoolbox',
    '-realtime', '1', '-allow_sw', '1', '-bf', '0', '-bsf:v', 'h264_metadata=aud=insert', '-f', 'h264', 'pipe:1'], { timeout: 10000 });
  assert.equal(result.status, 0, String(result.stderr));
  const width = 320, height = 240;
  let decoder;
  t.after(() => decoder?.close());
  const pixels = await new Promise((resolve, reject) => {
    decoder = createDecoder(ffmpeg, resolve, reject, { width, height });
    new AnnexBParser((data, key) => decoder.push({ data, key })).push(result.stdout);
  });
  assert.equal(pixels.length, width * height * 4);
  surface.write(pixels);
  const [blue, green, red] = (await readFile(file)).subarray(0, 4);
  assert.ok(blue < 40 && green < 40 && red > 200, 'actual red decoded pixels: ' + [blue, green, red]);
});
