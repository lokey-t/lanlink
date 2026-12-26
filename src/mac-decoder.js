import { performance } from 'node:perf_hooks';
import { RtcFrameQueue } from './rtc-video.js';

// A compressed surface cannot overwrite a delta like a decoded bitmap. Keep
// references in decode order. If the consumer falls behind, resume at an IDR.
export class MacDecodeFeed {
  constructor(requestKey, now = () => performance.now()) {
    this.requestKey = requestKey;
    this.chain = {needKey:true};
    this.queue = new RtcFrameQueue(this.chain, now);
    this.times = [];
  }
  get pending() { return this.queue.frames.length > 0; }
  reset() {
    this.chain.needKey = true;
    this.queue.clear();
  }
  push(frame) {
    if (frame.key) this.chain.needKey = false;
    if (!this.chain.needKey) this.queue.push(frame);
    if (this.chain.needKey) this.requestKey();
  }
  shift() {
    const frame = this.queue.shift();
    if (!frame && this.chain.needKey) this.requestKey();
    return frame;
  }
  decoded(us) {
    if (Number.isFinite(us) && us > 0 && us < 5e6 && this.times.length < 256) this.times.push(us);
  }
  report() {
    const samples = this.times.splice(0).sort((a,b)=>a-b);
    return samples.length ? {decoded:samples.length, decodeP95Us:samples[Math.ceil(samples.length*.95)-1]} : {};
  }
}
