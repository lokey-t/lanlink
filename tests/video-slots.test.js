import test from 'node:test';
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {randomBytes} from 'node:crypto';
import {setTimeout as delay} from 'node:timers/promises';
import {createRequire} from 'node:module';
import {existsSync} from 'node:fs';
import {AvcTagParser,ffmpegPath,chooseEncoder,encoderArgs} from '../src/video-codec.js';
import {VideoViewer} from '../src/video.js';

const exe=ffmpegPath();
const skip=process.platform!=='win32'||!exe||process.env.LANLINK_VIDEO_ENGINE==='legacy'||
  !existsSync(new URL('../native/core/target/release/lanlink-video.exe',import.meta.url));
test('Windows viewer isolates rotated slots, recovers from a helper exit and stops the pending reader',{skip,timeout:25000},async t=>{
  const encoder=await chooseEncoder(exe);
  if(!encoder)return t.skip('no H264 encoder');
  function picture(width,height,color){
    const result=spawnSync(exe,['-v','error','-f','lavfi','-i','color='+color+':size='+width+'x'+height,
      '-frames:v','1','-an','-c:v',encoder,...encoderArgs(encoder),'-bf','0','-bsf:v','h264_metadata=aud=insert',
      '-f','flv','-flvflags','no_duration_filesize','pipe:1'],{windowsHide:true});
    assert.equal(result.status,0,result.stderr.toString());
    let frame;
    new AvcTagParser((data,key)=>frame={width,height,data,key,codec:'h264',time:Date.now()}).push(result.stdout);
    assert.ok(frame?.key);
    return frame;
  }
  const a=picture(320,240,'red'),b=picture(240,320,'blue');
  const koffi=createRequire(import.meta.url)('koffi'),kernel=koffi.load('kernel32.dll');
  const create=kernel.func('void *CreateFileMappingW(intptr_t,void *,uint32_t,uint32_t,uint32_t,str16)');
  const map=kernel.func('void *MapViewOfFile(void *,uint32_t,uint32_t,uint32_t,size_t)');
  const unmap=kernel.func('int UnmapViewOfFile(void *)');
  const close=kernel.func('int CloseHandle(void *)');
  const name='Local\\LanLinkVideo-'+randomBytes(16).toString('hex');
  const handle=create(-1,null,4,0,33554432,name);
  const view=map(handle,4,0,0,4);
  assert.ok(view);
  let resolve,reject,keys=0;
  const rtc={manager:{},assembler:{},next(){return new Promise((r,j)=>{resolve=r;reject=j;});},
    close(){reject?.(Error('closed'));}};
  const peer={quicConn:1,async request(method,args){
    if(method==='videoOpen')return {id:'session',quic:args.quic};
    if(method==='videoKey')keys++;
    return {};
  }};
  const viewer=new VideoViewer({getPeer:()=>peer,quic:{video:()=>rtc}});
  t.after(async()=>{await viewer.closeAll();unmap(view);close(handle);});
  await viewer.open('device',false,name);
  const s=viewer.sessions.get('device');
  for(const frame of [a,a,b,a]){
    resolve(frame);
    const out=await viewer.next('device');
    assert.equal(out.width,frame.width);
    assert.ok(out.surface);
    assert.ok(s.decoder.native);
    const pixel=koffi.decode(view,'uint8_t',4);
    assert.ok(pixel[frame===a?2:0]>220);
  }
  // Terminate only the test's own worker. The viewer must renegotiate an
  // IDR on the same connection without retaining the unmapped borrowed slot.
  const old=s.decoder;
  process.kill(old.pid);
  for(let i=0;i<200 && !keys;i++)await delay(10);
  assert.ok(keys);
  assert.equal(s.frame,null);
  resolve(b);
  assert.equal((await viewer.next('device')).width,240);
  assert.equal(s.decoder.native,old.hardware);
  const pending=assert.rejects(viewer.next('device'),/关闭/);
  await viewer.closeAll();
  await pending;
  assert.equal(viewer.stopping.size,0);
});
