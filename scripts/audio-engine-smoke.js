// Exercise the dynamic library from an actual packaged runtime without
// opening the user's microphone, speakers or system driver.
import { pathToFileURL } from 'node:url';
import path from 'node:path';
import { createHash } from 'node:crypto';
import assert from 'node:assert/strict';

const root=path.resolve(process.argv[2] || '.');
const {AudioEngine}=await import(pathToFileURL(path.join(root,'src/audio-engine.js')));
const hash=createHash('sha256');
const bus=new AudioEngine();
const output=bus.open(false,'out'), mic=bus.open(false,'mic');
const frames=6000;
let seed=47;
function sample() {
  seed=(Math.imul(seed,1664525)+1013904223)>>>0;
  return (seed>>>16)-32768;
}
try {
  const data=Buffer.alloc(3840), expected=Buffer.alloc(3840);
  for (let i=0;i<frames;i++) {
    for(let offset=0;offset<data.length;offset+=4) {
      const l=sample(),r=sample();
      data.writeInt16LE(l,offset);data.writeInt16LE(r,offset+2);
      const v=Math.trunc((l+r)/2);
      expected.writeInt16LE(v,offset);expected.writeInt16LE(v,offset+2);
    }
    const split=(i*389)%3840;
    output.push(data.subarray(0,split));output.push(data.subarray(split));
    mic.push(data);
    const stereo=output.take(), mono=mic.take();
    assert.deepEqual(stereo,data);
    assert.deepEqual(mono,expected);
    hash.update(stereo).update(mono);
  }
  assert.equal(mic.pending+output.pending,0);
  console.log('Packaged audio engine:',process.platform,process.arch,frames,'packets per lane',hash.digest('hex'));
} finally {
  output.close();
  mic.close();
}
