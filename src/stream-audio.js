import net from 'node:net';
import { spawn } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { connectVideo, packFrame, PCM_PACKET_BYTES, serverHandshake } from './video-wire.js';
import { stopVideoProcess } from './video-codec.js';
import { AudioEngine, engineAvailable } from './audio-engine.js';

const helper = fileURLToPath(new URL('../native/windows/audio.ps1', import.meta.url));
const macBridge = fileURLToPath(new URL('../native/macos/LanLinkBridge', import.meta.url));
export const audioAvailable = () => (process.platform === 'win32' ? existsSync(helper)
  : process.platform === 'darwin' && existsSync(macBridge)) && engineAvailable();
export function probeVirtualInput() {
  return new Promise(resolve => {
    const p = process.platform==='darwin'
      ? spawn(macBridge,['--audio-probe'],{stdio:'ignore'})
      : spawn('powershell.exe',['-NoProfile','-NonInteractive','-ExecutionPolicy','Bypass','-File',helper,'-Probe'],{stdio:'ignore',windowsHide:true});
    const timeout=setTimeout(()=>p.kill(),6000);
    const finish=ok=>{clearTimeout(timeout);resolve(ok);};
    p.once('error',()=>finish(false));p.once('exit',code=>finish(code===0));
  });
}
function audioProcess(capture, kind = 'out') {
  const stdio = capture ? ['ignore', 'pipe', 'ignore'] : ['pipe', 'pipe', 'ignore'];
  if (process.platform === 'darwin') return spawn(macBridge, [kind === 'mic' ? (capture ? '--audio-mic' : '--audio-virtual') : (capture ? '--audio-capture' : '--audio-play')], { stdio });
  const child = spawn('powershell.exe', ['-NoProfile', '-NonInteractive', '-Mta', '-ExecutionPolicy', 'Bypass',
    '-File', helper, ...(capture ? ['-Capture'] : []), ...(kind === 'mic' ? ['-Microphone'] : [])],
    { windowsHide: true, stdio });
  child.waitForRender = !capture && kind==='out';
  return child;
}

// A separate helper owns the original hardware setting. It restores on pipe
// EOF even if the UI or service crashes. Never kill it with the media worker.
function muteProcess() {
  const options={windowsHide:true,stdio:['pipe','pipe','ignore']};
  return process.platform==='darwin'
    ? spawn(macBridge,['--audio-mute'],options)
    : spawn('powershell.exe',['-NoProfile','-NonInteractive','-Mta','-ExecutionPolicy','Bypass','-File',helper,'-MuteWhileConnected'],options);
}

export class SpeakerMute {
  constructor(changed, open=muteProcess) {
    this.changed=changed;
    this.open=open;
  }
  set(wanted) {
    if(this.wanted===wanted)return;
    this.wanted=wanted;
    this.failed=false;
    if(!wanted) {
      clearInterval(this.watch);
      if(this.child){this.releasing=true;this.child.stdin.end();}
      return;
    }
    if(this.child)return; // wait for the previous helper to restore its endpoint
    const child=this.child=this.open();
    child.on('error',()=>{});
    child.stdin.on('error',()=>{});
    child.stdout.on('data',data=>{
      if(child!==this.child || !this.wanted || child.stdin.writableEnded)return;
      if(data[0]===1)child.stdin.write(Buffer.of(1));
      if(data[0]===2){
        this.muted=true;
        this.watch=setInterval(()=>child.stdin.write(Buffer.of(1)),500);
        this.changed();
      }
      if(data[0]===3)this.releasing=true; // device changed
    });
    child.once('close',()=>{
      this.child=null;
      this.muted=false;
      clearInterval(this.watch);
      const restart=this.releasing;
      this.releasing=false;
      if(this.wanted && restart) {
        this.wanted=false;
        this.set(true);
      } else this.failed=this.wanted;
      this.changed();
    });
  }
}

export async function serveAudio(host, authorize, kind = "out", open = audioProcess, engine = new AudioEngine(), changed = ()=>{}) {
  const secret = randomBytes(32), sockets = new Set();
  let active, streaming=false, closed = false, permissionDenied = false;
  const server = net.createServer(async socket => {
    if (closed || permissionDenied || sockets.size >= 2 || active) { socket.destroy(); return; }
    sockets.add(socket);
    socket.setNoDelay(true);
    socket.setTimeout(5000, () => socket.destroy());
    socket.on('error', () => {});
    let capture, heartbeat, stream;
    socket.once('close', () => {
      sockets.delete(socket);
      if (active === socket) {
        active = null;
        streaming = false;
        changed();
      }
      clearInterval(heartbeat);
      stream?.close();
      void stopVideoProcess(capture);
    });
    try {
      const key = await serverHandshake(socket, secret);
      authorize();
      if (closed || active || socket.destroyed) { socket.destroy(); return; }
      active = socket;
      socket.setTimeout(0);
      let sequence = 0;
      stream = engine.open(true, kind);
      const send = (codec, data) => {
        if (socket.destroyed || socket.writableLength >= PCM_PACKET_BYTES * 10) return;
        socket.write(packFrame(key, sequence++, { codec, data, width: 1, height: 1 }));
        if(codec==='pcm' && !streaming){streaming=true;changed();}
      };
      heartbeat = setInterval(() => {
        try { authorize(); send('ping', Buffer.alloc(0)); } catch { socket.destroy(); }
      }, 1000);
      capture = open(true,kind);
      capture.once('error', () => socket.destroy());
      capture.once('exit', code => {
        // A macOS permission refusal is not a transient transport failure.
        if (code === 77 && !closed && active === socket) {
          permissionDenied = true;
          changed('permission-denied');
        }
        socket.destroy();
      });
      capture.stdout.on('data', chunk => {
        try {
          authorize();
          if (socket.destroyed || closed) return;
          // One pipe read can contain a whole OS scheduling burst. Drain each
          // packet before it can evict an earlier packet in the Rust queue.
          for(let i=0;i<chunk.length;i+=PCM_PACKET_BYTES){
            stream.push(chunk.subarray(i,i+PCM_PACKET_BYTES));
            while (stream.pending) send('pcm', stream.take());
          }
        } catch { socket.destroy(); }
      });
    } catch { socket.destroy(); }
  });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, host, resolve);
  });
  return {
    get streaming(){return streaming && !closed;},
    info: { protocol: 1, port: server.address().port, key: secret.toString('hex') },
    close() {
      closed = true;
      for (const socket of sockets) socket.destroy();
      server.close();
    },
  };
}

// Speaker playout primes five 20 ms packets and promptly feeds two to the device. Pace delivery so
// slow device initialization cannot accumulate seconds of voice in an OS pipe.
function playout(stream, player, signal, status, stop, waitForDevice, speaker) {
  // Two packets for device startup, two for network jitter, one lookahead
  // for the Rust ramp. A single late arrival must not trigger a fade.
  const prefill=5, maxWait=100;
  let priming=speaker, first=0, lastSignal=-Infinity;
  let ready = !waitForDevice, closed = false, writing = false, due = 0, timer, timeout, latest = 0;
  const pump = () => {
    if (closed || signal.aborted || !ready || writing || timer || !stream.pending) return;
    const now = performance.now();
    if (priming) {
      if (stream.pending < prefill && now - first < maxWait) {
        timer=setTimeout(()=>{timer=null;pump();},maxWait+1-(now-first));
        return;
      }
      due = now - 20;
      priming = false;
    }
    if (now - latest > (speaker ? 240 : 100)) {
      while (stream.pending) stream.take();
      priming=speaker;
      return;
    }
    if (due > now + 1) {
      timer = setTimeout(() => { timer = null; pump(); }, due - now);
      return;
    }
    try {
      const packet = stream.take(speaker);
      due = Math.max(now - (speaker ? 20 : 5), due) + 20;
      if(speaker && !stream.pending)priming=true;
      writing = true;
      const rendered = error => {
        if (closed || signal.aborted) return;
        if (error) return stop();
        writing = false;
        stream.played(packet);
        // A running device can be fed all-zero PCM by a phone. Keep the
        // session alive across pauses, but distinguish silence from sound.
        if (speaker) {
          for(let i=0;i<packet.length;i+=2) {
            if(Math.abs(packet.readInt16LE(i))>4){lastSignal=performance.now();break;}
          }
        }
        status(true, speaker && performance.now()-lastSignal>1500);
        pump();
      };
      if (player.waitForRender) {
        // One packet in flight. A hung Windows endpoint must not leave the
        // phone reporting a live transfer while seconds accumulate in stdin.
        timeout=setTimeout(stop,2000);
        player.stdout.once('data',ack=>{
          clearTimeout(timeout);
          if(ack[0]!==2)return stop();
          rendered();
        });
        player.stdin.write(packet);
      } else player.stdin.write(packet,rendered);
    } catch { stop(); }
  };
  if (waitForDevice) {
    timeout = setTimeout(stop, 6000);
    player.stdout.once('data', data => {
      if (closed || data[0] !== 1) return stop();
      clearTimeout(timeout);
      ready = true;
      if(speaker)while(stream.pending>prefill)stream.take();
      pump();
    });
  }
  const close = () => {
    if (closed) return;
    closed = true;
    clearTimeout(timer);
    clearTimeout(timeout);
    signal.removeEventListener('abort', close);
    stream.close();
    void stopVideoProcess(player);
  };
  signal.addEventListener('abort', close, {once:true});
  return {
    push(data) {
      if (closed) return;
      const now = performance.now();
      if (now - latest > (speaker ? 240 : 100)) {
        while(stream.pending)stream.take();
        priming=speaker;
      }
      if(!stream.pending)first=now;
      latest = now;
      stream.push(data);
      if(priming && stream.pending>=prefill){clearTimeout(timer);timer=null;}
      pump();
    },
    close
  };
}

export async function playAudio(routes, signal, kind = "out", status = ()=>{}, open = audioProcess, engine = new AudioEngine()) {
  let attempt = 0;
  while (!signal.aborted) {
    let connection, player, output;
    try {
      const route = routes[attempt++ % routes.length];
      connection = await connectVideo(route.host, route.info, signal, true);
      if (signal.aborted) break;
      player = open(false,kind);
      const stop = () => connection.socket.destroy();
      player.once('error', stop);
      player.once('exit', stop);
      player.stdin.on('error', stop);
      output = playout(engine.open(false,kind),player,signal,status,stop,open === audioProcess || player.waitForAudioReady,kind==='out');
      while (!signal.aborted) {
        const frame = await connection.next();
        if (signal.aborted) break;
        if (frame.codec === 'ping') continue;
        if (frame.codec !== 'pcm') break;
        output.push(frame.data);
      }
    } catch { /* The video session can continue while audio reconnects. */ }
    finally {
      output?.close();
      status(false);connection?.socket.destroy();
      await stopVideoProcess(player);
    }
    try { await delay(1500, undefined, { signal }); } catch { break; }
  }
}
