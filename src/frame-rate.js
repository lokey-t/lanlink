import {performance} from 'node:perf_hooks';
// Count consumer updates in a recent window, never the lifetime average.
export class FrameRate {
  constructor(now=()=>performance.now()){this.now=now;this.samples=[];}
  tick(){this.samples.push(this.now());return this.read();}
  read(){const now=this.now();while(this.samples.length&&this.samples[0]<=now-1000)this.samples.shift();return this.samples.length;}
}

// FFmpeg can deliver several pictures in the first pipe read after a
// bitrate change. Drain a bounded burst in order, progressively reducing
// the spacing to catch up. Never discard a reference before another IDR.
export class FramePacer {
  constructor(emit, now = () => performance.now(), capacity = 1) {
    this.emit = emit;
    this.now = now;
    this.capacity = capacity;
    this.pending = [];
    this.bytes = 0;
    this.last = -Infinity;
  }
  push(frame) {
    if (this.closed) return;
    clearTimeout(this.timer);
    if (frame.key) {
      this.pending.length = 0;
      this.bytes = 0;
    }
    const size = frame.data?.length || 0;
    while (this.pending.length && (this.pending.length >= this.capacity || this.bytes + size > 1024 * 1024)) {
      this.flush();
      if (this.closed) return;
    }
    this.pending.push(frame);
    this.bytes += size;
    this.schedule();
  }
  schedule() {
    while (!this.closed && this.pending.length) {
      const spacing = Math.max(7, 15 - (this.pending.length - 1) * 2);
      const wait = Math.floor(spacing - (this.now() - this.last));
      if (!this.pending[0].key && wait > 0) {
        this.timer = setTimeout(() => this.schedule(), wait);
        return;
      }
      this.flush();
    }
  }
  flush() {
    const frame = this.pending.shift();
    this.bytes -= frame.data?.length || 0;
    this.last = this.now();
    this.emit(frame);
  }
  close() {
    this.closed = true;
    clearTimeout(this.timer);
    this.pending.length = 0;
    this.bytes = 0;
  }
}
