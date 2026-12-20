import test from 'node:test';
import assert from 'node:assert/strict';
import {LinkManager} from '../src/links.js';
import {Service} from '../src/service.js';
import {MotionSender} from '../src/quic-motion.js';
import {QuicManager} from '../src/quic.js';
import {InputQueue} from '../src/input-queue.js';

const tick = () => new Promise(resolve => setImmediate(resolve));
const move = dx => ({kind:'move', x:.5, y:.5, dx, dy:0});

test('raw samples wake a due move without waiting for a coarse OS timer', async () => {
  let now=0;
  const sent=[];
  const q=new InputQueue(async (_,a)=>sent.push(a.dx), {now:()=>now,motionInterval:1000});
  await q.request('input',move(1));
  await tick();
  const work=[q.request('input',move(2))];
  now=999;work.push(q.request('input',move(3)));
  await tick();
  assert.deepEqual(sent,[1]);
  now=1000;work.push(q.request('input',move(4)));
  await tick();
  assert.deepEqual(sent,[1,7]); // The first queued sample expired while the timer was pending.
  await Promise.all(work);
});

function phone(orderedPointer = 1) {
  const sent = [], replies = [];
  const stream = name => ({
    request(method, args) {
      sent.push([name, method, args.kind, args.dx]);
      return new Promise(resolve => replies.push(resolve));
    },
  });
  const peer = {...stream('tcp'), info:{platform:'android', capabilities:{orderedPointer}}};
  new LinkManager({}).wrap(peer);
  let now = 0;
  peer.inputScheduler.now = peer.inputScheduler.pacing.now = () => now;
  const send = (dx, ms=5) => { now += ms; return peer.request('input', move(dx)); };
  return {peer, stream, send, sent, replies};
}

for (const usb of [false,true]) test('phone motion pipelines three updates, then coalesces and drains before a click on ' + (usb?'USB':'TCP'), async () => {
  const {peer, stream, send, sent, replies} = phone();
  if (usb) peer.fastLink = {peer:stream('usb')};
  const work = [send(1), send(2), send(3), send(4), send(5), peer.request('input',{kind:'button',down:true})];
  assert.deepEqual(sent.map(s=>s[3]), [1,2,3]);
  replies.shift()({}); await tick();
  assert.deepEqual(sent.map(s=>s[3]), [1,2,3,9]);
  replies.shift()({}); replies.shift()({}); await tick();
  assert.equal(sent.length, 4);
  replies.shift()({}); await tick();
  assert.equal(sent.at(-1)[2], 'button');
  assert.ok(sent.every(s=>s[0] === (usb?'usb':'tcp')));
  replies.shift()({}); await Promise.all(work);
});

test('a new route waits for pending phone movement and discards stale distance before a reversal', async () => {
  const {peer, stream, send, sent, replies} = phone();
  const work = [send(1), send(2)];
  peer.fastLink = {peer:stream('usb')};
  work.push(send(100),send(-5,50),peer.request('release'));
  replies.shift()({}); await tick();
  assert.equal(sent.length,2);
  replies.shift()({}); await tick();
  assert.deepEqual(sent[2],['usb','input','move',-5]);
  replies.shift()({}); await tick();
  assert.equal(sent[3][1],'release');
  replies.shift()({}); await Promise.all(work);
});

test('losing a USB route resets held input once for all unacknowledged moves',async()=>{
  const failures=[], calls=[];
  const peer={remote:{id:'phone'},info:{platform:'android',capabilities:{orderedPointer:1}},
    off(){},async request(method){calls.push(method);return {};}};
  const links=new LinkManager({peers:new Map([['phone',peer]]),group:{excluded:()=>false},emit(){}});
  const usb={primary:peer,peer:{
    request(){return new Promise((resolve,reject)=>failures.push(reject));},
    close(){this.closed=true;},
  }};
  links.links.add(usb);
  links.activate(peer,usb);
  let now=0;
  peer.inputScheduler.now=()=>now;
  const jobs=[1,2,3].map(i=>{
    now+=5;
    return assert.rejects(peer.request('input',move(i)),/设备响应超时/);
  });
  assert.equal(failures.length,3);
  for (const reject of failures) reject(Error('设备响应超时'));
  await Promise.all(jobs);
  assert.deepEqual(calls,['inputReset']);
});

test('legacy phones preserve one outstanding request, and positioning cannot merge with raw movement', async () => {
  const {peer, send, sent, replies} = phone(0);
  const work = [send(3), send(4)];
  assert.equal(sent.length,1);
  work.push(peer.request('input',{kind:'move',x:0,y:.5}),send(8));
  replies.shift()({}); await tick();
  assert.equal(sent[1][3],4);
  replies.shift()({}); await tick();
  assert.equal(sent[2][3],undefined);
  peer.inputScheduler.now = () => 25;
  replies.shift()({}); await tick();
  assert.equal(sent[3][3],8);
  replies.shift()({}); await Promise.all(work);
});

test('phone QUIC acquisition advertises the same short history the sender actually uses', async () => {
  let now=0, request;
  const p={remote:{id:'phone'},info:{platform:'android'},quicConn:1,quicTx:new MotionSender(()=>now)};
  const manager=new QuicManager({peers:new Map([['phone',p]]),group:{excluded:()=>false}});
  manager.enabled=true;
  manager.native={async call(_,args){
    request=JSON.parse(Buffer.from(args.data,'base64'));
    return {data:Buffer.from('{"result":{}}').toString('base64')};
  }};
  await manager.rpc(p,'acquire',{pointer:true,pointerEntry:{x:.015,y:.5}});
  assert.equal(request.args.__motionHistoryMs,32);
  p.quicTx.move(move(500));now+=40;
  const latest=p.quicTx.move(move(-4));
  assert.equal(latest.dx,496);
  assert.equal(latest.recentDx,-4);
  await manager.rpc(p,'release');
  assert.equal(p.quicTx.historyMs,120);
});

test('an Android capture spike is bounded on both axes before edge detection, with games unaffected', async () => {
  const calls=[], peer={info:{platform:'android',capabilities:{width:800,height:1600}},async request(_,args){calls.push(args);}};
  const s={active:'phone',activeSession:{transport:'network'},position:{x:.5,y:.5},getPeer:()=>peer};
  const emit=(dx,dy)=>Service.prototype.nativeEvent.call(s,{type:'input',kind:'move',dx,dy});
  await emit(3000,-4000);
  assert.deepEqual(calls[0],{kind:'move',dx:60,dy:-80,x:.575,y:.45});
  await emit(NaN,100);
  assert.equal(calls.length,1);
  s.activeSession.game=true;
  await emit(-4000,20);
  assert.equal(calls[1].dx,-4000);
});
