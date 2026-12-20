import test from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { PassThrough } from 'node:stream';
import { setTimeout as delay } from 'node:timers/promises';
import { AudioEngine, engineAvailable } from '../src/audio-engine.js';
import { playAudio, serveAudio, SpeakerMute } from '../src/stream-audio.js';
import { PCM_PACKET_BYTES as bytes } from '../src/video-wire.js';

function packet(left, right) {
  const data = Buffer.alloc(bytes);
  for(let i=0;i<960;i++) {
    data.writeInt16LE(left(i),i*4);
    data.writeInt16LE(right(i),i*4+2);
  }
  return data;
}
const sample = packet(i=>i*2, i=>i*6);
const mono = packet(i=>i*4, i=>i*4);

test('native engine separates stereo playback, microphone sink and per-connection buffers',()=>{
  assert.ok(engineAvailable());
  const bus = new AudioEngine();
  const output = bus.open(false,'out'), mic = bus.open(false,'mic');
  output.push(sample.subarray(0,1103));
  mic.push(sample);
  assert.equal(output.take(),null);
  assert.deepEqual(mic.take(),mono);
  output.push(sample.subarray(1103));
  assert.deepEqual(output.take(),sample);
  mic.push(sample); mic.close(); mic.close();
  assert.equal(mic.take(),null);
  assert.throws(()=>mic.push(sample));
  output.close();
  assert.throws(()=>bus.open(true,'invalid'));
  assert.throws(()=>bus.open(true,'mic',0,0));
});

test('speaker reference attenuates only the same service and expires on route change',()=>{
  const bus = new AudioEngine();
  const player = bus.open(false,'out'), mic = bus.open(true,'mic');
  const other = new AudioEngine().open(true,'mic');
  const sine = i=>Math.round(Math.sin(i*0.03)*15000);
  const tone = packet(sine,sine);
  player.played(tone);
  mic.push(tone); other.push(tone);
  assert.ok(Math.abs(mic.take().readInt16LE(400*4))<1250);
  assert.deepEqual(other.take(),tone);
  player.close();
  mic.push(tone);
  assert.deepEqual(mic.take(),tone);
  mic.close(); other.close();
});

test('fragmented mono crosses the Rust ABI at 44.1 kHz with no packet drift',()=>{
  const source = new AudioEngine().open(true,'mic',44100,1);
  for(let i=0;i<500;i++) {
    const p = Buffer.alloc(1764,55);
    source.push(p.subarray(0,i));source.push(p.subarray(i));
    assert.equal(source.pending,1);
    assert.deepEqual(source.take(),Buffer.alloc(bytes,55));
  }
  source.close();
});

test('speaker mute waits for native readiness and serializes rapid switches and restoration',()=>{
  const helpers=[];
  const lease=new SpeakerMute(()=>{},()=>{
    const child=Object.assign(new EventEmitter(),{stdin:new PassThrough(),stdout:new PassThrough()});
    helpers.push(child);
    return child;
  });
  lease.set(true);
  const a=helpers[0];
  assert.equal(a.stdin.read(),null);
  a.stdout.write(Buffer.of(1));
  assert.deepEqual(a.stdin.read(),Buffer.of(1));
  a.stdout.write(Buffer.of(2));
  assert.equal(lease.muted,true);
  lease.set(false);
  lease.set(true);
  assert.equal(helpers.length,1);
  assert.equal(a.stdin.writableEnded,true);
  a.emit('close');
  assert.equal(helpers.length,2);
  const b=helpers[1];
  b.stdout.write(Buffer.of(3));
  b.emit('close');
  assert.equal(helpers.length,3);
  lease.set(false);
  helpers[2].stdout.write(Buffer.of(1));
  assert.equal(helpers[2].stdin.read(),null);
  helpers[2].emit('close');
  assert.equal(lease.muted,false);
  lease.set(true);
  helpers[3].emit('close');
  assert.equal(lease.failed,true);
  assert.equal(helpers.length,4);
});

test('eight speaker packets in one pipe read survive a burst and fade only at silence',async t=>{
  const ctrl=new AbortController();
  const capture=Object.assign(new EventEmitter(),{stdout:new PassThrough()});
  const player=Object.assign(new EventEmitter(),{stdin:new PassThrough(),stdout:new PassThrough(),waitForAudioReady:true});
  const received=[];
  player.stdin.on('data',chunk=>received.push(chunk));
  const host=await serveAudio('127.0.0.1',()=>{},'out',()=>capture);
  const playing=playAudio([{host:'127.0.0.1',info:host.info}],ctrl.signal,'out',()=>{},()=>player);
  t.after(async()=>{ctrl.abort();host.close();await playing;});
  for(let i=0;i<200&&!player.stdout.listenerCount('data');i++)await delay(10);
  player.stdout.write(Buffer.of(1));
  await delay(10);
  const wave=Array.from({length:8},(_,n)=>packet(()=>14000+n,()=>-18000-n));
  capture.stdout.write(Buffer.concat(wave));
  for(let i=0;i<200&&received.length<8;i++)await delay(10);
  assert.equal(received.length,8);
  for(let i=0;i<8;i++)assert.deepEqual(received[i].subarray(576,3264),wave[i].subarray(576,3264));
  for(let i=1;i<7;i++)assert.deepEqual(received[i],wave[i]);
  assert.equal(received[0].readInt32LE(0),0);
  assert.equal(received[7].readInt32LE(bytes-4),0);
});

test('Windows speaker waits for render confirmation, distinguishes silence and bounds the pipe',async t=>{
  const ctrl=new AbortController(), reports=[], writes=[];
  const capture=Object.assign(new EventEmitter(),{stdout:new PassThrough()});
  const player=Object.assign(new EventEmitter(),{stdin:new PassThrough(),stdout:new PassThrough(),waitForAudioReady:true,waitForRender:true});
  player.stdin.on('data',chunk=>writes.push(chunk));
  const host=await serveAudio('127.0.0.1',()=>{},'out',()=>capture);
  const playing=playAudio([{host:'127.0.0.1',info:host.info}],ctrl.signal,'out',(...args)=>reports.push(args),()=>player);
  t.after(async()=>{ctrl.abort();host.close();await playing;});
  const until=async check=>{
    for(let i=0;i<200;i++){if(check())return;await delay(10);}
    assert.fail('timed out: '+check);
  };
  await until(()=>player.stdout.listenerCount('data') && capture.stdout.listenerCount('data'));
  player.stdout.write(Buffer.of(1));
  capture.stdout.write(Buffer.concat([Buffer.alloc(bytes),sample,sample,sample,sample]));
  await until(()=>writes.length===1);
  await delay(55);
  assert.equal(writes.length,1);
  assert.deepEqual(reports,[]);
  player.stdout.write(Buffer.of(2));
  await until(()=>writes.length===2);
  assert.deepEqual(reports,[[true,true]]);
  player.stdout.write(Buffer.of(2));
  assert.deepEqual(reports[1],[true,false]);
  ctrl.abort();
  player.stdout.write(Buffer.of(2));
  assert.equal(reports.length,2);
});

test('device handshake discards expired voice, then abort cuts off queued audio',async t=>{
  const ctrl = new AbortController();
  const capture = Object.assign(new EventEmitter(), {stdout:new PassThrough()});
  const output = Object.assign(new EventEmitter(), {
    stdin:new PassThrough(), stdout:new PassThrough(), waitForAudioReady:true
  });
  const received=[];
  output.stdin.on('data', data=>received.push(data));
  const host=await serveAudio('127.0.0.1',()=>{},'mic',()=>capture);
  const playing=playAudio([{host:'127.0.0.1',info:host.info}],ctrl.signal,'mic',()=>{},()=>output);
  t.after(async()=>{ctrl.abort();host.close();await playing;});
  const until=async check=>{
    for(let i=0;i<200;i++){if(check())return;await delay(10);}
    assert.fail('timed out: '+check);
  };
  await until(()=>output.stdout.listenerCount('data') && capture.stdout.listenerCount('data'));
  capture.stdout.write(Buffer.alloc(bytes,77));
  await delay(220);
  assert.equal(received.length,0);
  output.stdout.write(Buffer.of(1));
  await delay(40);
  assert.equal(received.length,0);
  capture.stdout.write(sample);
  await until(()=>received.length===1);
  assert.deepEqual(received[0],mono);
  capture.stdout.write(Buffer.concat([sample,sample,sample]));
  ctrl.abort();
  await playing;
  assert.equal(received.length,1);
  assert.ok(output.stdin.destroyed);
});
