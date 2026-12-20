import {performance} from 'node:perf_hooks';
// Count consumer updates in a recent window, never the lifetime average.
export class FrameRate {
  constructor(now=()=>performance.now()){this.now=now;this.samples=[];}
  tick(){this.samples.push(this.now());return this.read();}
  read(){const now=this.now();while(this.samples.length&&this.samples[0]<=now-1000)this.samples.shift();return this.samples.length;}
}

// Pipe reads can deliver two 60 Hz pictures together. Leave a little
// scheduling slack and never hold more than one dependent picture.
export class FramePacer {
  constructor(emit, now = () => performance.now()) {
    this.emit = emit;
    this.now = now;
    this.last = -Infinity;
  }
  push(frame) {
    if (this.closed) return;
    if (this.pending) {
      clearTimeout(this.timer);
      // A new IDR supersedes the waiting delta. Otherwise the decoder
      // still needs that reference, so drain it before scheduling another.
      if (!frame.key) this.flush();
      if (this.closed) return;
    }
    this.pending = frame;
    const wait = Math.floor(15 - (this.now() - this.last));
    if (frame.key || wait <= 0) this.flush();
    else this.timer = setTimeout(() => this.flush(), wait);
  }
  flush() {
    const frame = this.pending;
    this.pending = null;
    this.last = this.now();
    this.emit(frame);
  }
  close() {
    this.closed = true;
    clearTimeout(this.timer);
    this.pending = null;
  }
}
