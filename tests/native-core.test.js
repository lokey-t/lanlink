import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash,createCipheriv,randomBytes} from 'node:crypto';
import {nativeCore} from '../src/native-core.js';
import {BinaryReader} from '../src/video-wire.js';
import {MotionSender} from '../src/quic-motion.js';
import {BULK_CHUNK,packBulk,unpackBulk} from '../src/bulk.js';

test('bulk records preserve every byte of the legacy authenticated format with a reused slab',()=>{
  const key=randomBytes(32),slot=Buffer.alloc(BULK_CHUNK+52);
  let seq=0;
  for(const length of [BULK_CHUNK,0,1,17,1921,BULK_CHUNK-1]){
    const data=randomBytes(length);
    const nonce=Buffer.alloc(12);
    nonce.writeBigUInt64BE(BigInt(seq),4);
    const cipher=createCipheriv('aes-256-gcm',key,nonce);
    cipher.setAAD(Buffer.from('lanlink-bulk-v1:'+seq));
    const plain=Buffer.concat([createHash('sha256').update(data).digest(),data]);
    const body=Buffer.concat([cipher.update(plain),cipher.final(),cipher.getAuthTag()]);
    const record=packBulk(key,seq,data,slot);
    assert.equal(record.readUInt32BE(),body.length);
    assert.deepEqual(record.subarray(4),body);
    assert.deepEqual(unpackBulk(key,seq,body),data);
    body[body.length-1]^=1;
    assert.throws(()=>unpackBulk(key,seq,body));
    seq++;
  }
});

test('fragmented binary reads keep spill bytes and never expose stale scratch bytes',async()=>{
  const data=randomBytes(4097);
  const reader=new BinaryReader({async *[Symbol.asyncIterator](){
    for(let i=0;i<data.length;i+=3)yield data.subarray(i,i+3);
  }});
  const scratch=Buffer.alloc(4096,255);
  for(const n of [-1,1.5,4097])await assert.rejects(reader.read(n,scratch));
  assert.deepEqual(await reader.read(0),Buffer.alloc(0));
  assert.deepEqual(await reader.read(4),data.subarray(0,4));
  assert.deepEqual(await reader.read(4089,scratch),data.subarray(4,4093));
  assert.deepEqual(await reader.read(4),data.subarray(4093));
  await assert.rejects(reader.read(1));
});

test('native motion includes 120 ms boundary, expires old bursts and isolates senders',{skip:!nativeCore()},()=>{
  let time=1000;
  const sender=new MotionSender(()=>time),other=new MotionSender(()=>time);
  assert.ok(sender.core);
  const sample={kind:'relative',dx:.25,dy:-.5};
  for(let i=0;i<4000;i++){
    time=1000+Math.floor(i/8);
    const m=sender.move(sample);
    const count=Math.min(i+1,120*8+i%8+1);
    assert.equal(m.recentDx,count*sample.dx);
    assert.equal(m.recentDy,count*sample.dy);
  }
  assert.equal(other.move(sample).recentDx,.25);
  assert.ok(sender.window);
  assert.equal(other.window,null);
  time+=121;
  assert.equal(sender.move(sample).recentDx,.25);
  sender.reset();
  assert.equal(sender.move(sample).recentDx,.25);
  assert.equal(sender.barrier().seq,1);
});
