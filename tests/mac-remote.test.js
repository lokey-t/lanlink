import test from 'node:test';
import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { promisify } from 'node:util';
import { mkdtemp, writeFile, readFile, rm } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';

const desktopSources = ['LanLink', 'SharedLayout', 'Localization', 'SingleInstance', 'Remote',
  'AdbGuide', 'Staging', 'ConnectionQuality', 'AudioSharing'].map(name => `desktop/macos/${name}.swift`);

test('macOS viewer releases RPC timers, keeps control on video stalls and maps the viewport', { skip: process.platform !== 'darwin', timeout: 125000 }, async t => {
  const root = await mkdtemp(path.join(os.tmpdir(), 'lanlink-viewport-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const probe = path.join(root, 'viewport');
  const run = promisify(execFile);
  await run('xcrun', ['swiftc', '-swift-version', '5', '-D', 'LANLINK_MODEL_TEST',
    '-framework', 'AppKit', '-framework', 'SwiftUI', '-framework', 'ServiceManagement',
    ...desktopSources, 'tests/MacViewportProbe.swift', '-o', probe], { timeout: 110000 });
  assert.match((await run(probe, [], { timeout: 10000 })).stdout, /MAC_VIEWPORT_OK/);
});

const soakSeconds = Number(process.env.LANLINK_MAC_SOAK_SECONDS ?? 0);
const paced = Number.isSafeInteger(soakSeconds) && soakSeconds >= 4 && soakSeconds <= 86400;
const videoTimeout = 25000 + (paced ? soakSeconds * 1500 : 0);

test('macOS synthetic VT to Metal with AVC/HEVC preserves frame colors through IDRs', {
  skip:process.platform!=='darwin' || process.env.LANLINK_MAC_VIDEO_TESTS!=='1', timeout:155000 + videoTimeout
},async t=>{
  assert.ok(soakSeconds === 0 || paced, 'LANLINK_MAC_SOAK_SECONDS must be 0 or 4–86400');
  const root=await mkdtemp(path.join(os.tmpdir(),'lanlink-video-'));
  t.after(()=>rm(root,{recursive:true,force:true}));
  const probe=path.join(root,'metal');
  const run=promisify(execFile);
  await run('xcrun',['swiftc','-swift-version','5',...(soakSeconds ? ['-O'] : []),'-D','LANLINK_MODEL_TEST',
    '-framework','AppKit','-framework','SwiftUI','-framework','ServiceManagement',
    ...desktopSources,'native/macos/StreamVideo.swift','tests/MacVideoProbe.swift','-o',probe],{timeout:150000});
  const {stdout}=await run(probe,[],{
    timeout:videoTimeout, env:{...process.env,LANLINK_MAC_SOAK_SECONDS:String(soakSeconds)}
  });
  if (soakSeconds) t.diagnostic(stdout.trim());
  assert.equal(stdout.match(/PASS VT -> Metal/g)?.length,4);
});

// Requires an interactive macOS WindowServer. Keep ordinary headless/CI runs free
// of AppKit windows; opt in when checking the native UI on a logged-in Mac.
test('macOS remote windows stay open together and each releases only its own session', { skip: process.platform !== 'darwin' || process.env.LANLINK_MAC_UI_TESTS !== '1', timeout: 120000 }, async t => {
  const root = await mkdtemp(path.join(os.tmpdir(), 'lanlink-remote-probe-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const executable = path.join(root, 'probe'), fixture = path.join(root, 'host.mjs'), log = path.join(root, 'requests.jsonl');
  await writeFile(fixture, `import { createInterface } from 'node:readline';
import { appendFileSync, closeSync, openSync, writeSync } from 'node:fs';
let active = null; const surfaces = new Map();
// Two by two red pixels in the window's BGRA layout.
const pixels = Buffer.from([0, 0, 255, 255, 0, 0, 255, 255, 0, 0, 255, 255, 0, 0, 255, 255]);
function present(id) { const file = openSync(surfaces.get(id), 'r+'); try { writeSync(file, pixels, 0, pixels.length, 0); } finally { closeSync(file); } return {surface:true,width:2,height:2,codec:'h264',fps:60}; }
createInterface({ input: process.stdin }).on('line', line => {
  const request = JSON.parse(line); appendFileSync(process.argv[2], JSON.stringify(request) + '\\n');
  const delay = request.method === 'control' && request.args.id === 'A' ? 250 : ['input', 'paste'].includes(request.method) ? 180 : request.method === 'stream-next' ? 20 : 1;
  setTimeout(() => {
    if (request.method === 'control') active = request.args.id;
    if (request.method === 'stream-open' && request.args.surface) surfaces.set(request.args.id, request.args.surface);
    if (request.method === 'release' && (!request.args.id || active === request.args.id)) active = null;
    const result = request.method === 'state' ? { active, peers: [], capabilities: { simulated: true } } : request.method === 'stream-next' && surfaces.has(request.args.id) ? present(request.args.id) : request.method === 'stream-next' ? {data:'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=',codec:'h264',fps:30} : {};
    const error = ['input', 'paste'].includes(request.method) ? 'CONTROL_ENDED: previous device disconnected' : undefined;
    process.stdout.write(JSON.stringify({ id: request.id, result, error }) + '\\n');
  }, delay);
}).on('close', () => process.exit(0));
`);
  async function run(command, args) {
    const child = spawn(command, args); let output = '';
    child.stdout.on('data', b => output += b); child.stderr.on('data', b => output += b);
    t.after(() => { if (child.exitCode === null && child.signalCode === null) child.kill('SIGKILL'); });
    const code = await new Promise((resolve, reject) => { child.once('exit', resolve); child.once('error', reject); });
    assert.equal(code, 0, output); return output;
  }
  await run('xcrun', ['swiftc', '-swift-version', '5', '-D', 'LANLINK_MODEL_TEST', '-module-cache-path', path.join(root, 'module-cache'), '-framework', 'AppKit', '-framework', 'SwiftUI', '-framework', 'ServiceManagement', ...desktopSources, 'tests/MacRemoteProbe.swift', '-o', executable]);
  assert.match(await run(executable, [process.execPath, fixture, log]), /MAC_REMOTE_PROBE_OK/);
  const requests = (await readFile(log, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
  const indexOf = (method, id) => requests.findIndex(request => request.method === method && request.args.id === id);
  const lastIndexOf = (method, id) => requests.findLastIndex(request => request.method === method && request.args.id === id);
  assert(indexOf('control', 'A') >= 0 && indexOf('control', 'A') < indexOf('control', 'C'), 'both windows acquire control in the order they were selected');
  assert(indexOf('stream-open', 'A') >= 0 && indexOf('stream-open', 'C') >= 0, 'every open window has its own stream');
  const surfaceNames = requests.filter(request => request.method === 'stream-open').map(request => request.args.surface);
  assert(surfaceNames.every(name => /\/LanLinkVideo-[a-f0-9]{32}\.surface$/.test(name)) && new Set(surfaceNames).size === surfaceNames.length, 'every window offers its own pixel surface');
  assert(lastIndexOf('stream-next', 'A') > indexOf('control', 'C'), 'the first window keeps streaming after another window takes control');
  assert(indexOf('release', 'A') === -1 || indexOf('release', 'A') > indexOf('control', 'C'), 'opening another device does not end the first session');
  assert(indexOf('stream-close', 'C') >= 0, 'an ended session closes its own stream');
  for (const id of ['A', 'B', 'D']) assert(indexOf('stream-close', id) > indexOf('stream-close', 'C'), 'other windows stay open until they are closed: ' + id);
  assert(requests.filter(request => ['release', 'stream-close'].includes(request.method)).every(request => request.args.id), 'remote window cleanup always targets its own device');
});
