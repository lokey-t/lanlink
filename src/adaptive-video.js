import {performance} from 'node:perf_hooks';
// Peers that do not announce a ceiling keep the 8 Mbps range they were built
// for. A viewer that sends maxBitrate opts in to the low-latency game range.
export const VIDEO_RATE = Object.freeze({min: 500000, legacy: 8000000, max: 30000000, start: 4000000, fastStart: 12000000});
export const rateCeiling = value => Number.isFinite(value) ? Math.max(VIDEO_RATE.min, Math.min(VIDEO_RATE.max, Math.round(value))) : VIDEO_RATE.legacy;
export const startRate = ceiling => ceiling > VIDEO_RATE.legacy ? Math.min(ceiling, VIDEO_RATE.fastStart) : Math.min(ceiling, VIDEO_RATE.start);
const boundedRate = (rate, maximum = VIDEO_RATE.legacy) => Math.max(VIDEO_RATE.min, Math.min(maximum, Number.isFinite(rate) ? rate : VIDEO_RATE.start));
// delayMs is a one-second maximum. A single slow frame or control RPC
// need not interrupt a stream that is still delivering fresh pictures.
function transientPressure(report, queued, bitrate) {
  return bitrate >= 3_500_000 && report.frames >= 12 && report.sampleAgeMs < 150 &&
    report.stalledMs < 150 && !report.needKey && report.delayMs < 150 &&
    report.rttMs < 180 && queued < Math.min(128 * 1024, bitrate / 8 * .1);
}
// Fast reduction and slow recovery. A silent/stale receiver is never evidence
// that the link is healthy; queue limits scale with the current sending budget.
export class AdaptiveVideo {
  pressure = 0;
  constructor(rate = 4000000, now = () => performance.now(), maximum = VIDEO_RATE.legacy) { this.maximum = rateCeiling(maximum); this.rate = boundedRate(rate, this.maximum); this.now = now; this.changedAt = -Infinity; this.good = 0; this.baseRtt = Infinity; }
  // Bytes that may wait in the sender before the link counts as congested.
  backlog() { return Math.max(32768, this.rate / 8 * .2); }
  feedback(report = {}, queued = 0, coldEncoder = false) {
    const delay = Number(report.delayMs), rtt = Number(report.rttMs), stalled = Number(report.stalledMs || 0), age = Number(report.sampleAgeMs || 0);
    if (![delay, rtt, stalled, age, queued].every(n => Number.isFinite(n) && n >= 0) || delay > 60000 || rtt > 30000) return false;
    this.baseRtt = Math.min(this.baseRtt, rtt || Infinity);
    const rttBudget = rtt > 500 ? 1000000 : rtt > 250 ? 2000000 : rtt > 120 ? Math.min(this.maximum, VIDEO_RATE.legacy) : this.maximum;
    const bad = this.rate > rttBudget || queued > this.backlog() || delay > 100 || stalled > 1500 || report.needKey === true && age > 1000 || rtt > Math.max(180, this.baseRtt * 2.5);
    const now = this.now();
    this.pressure = bad ? this.pressure + 1 : 0;
    if (bad) {
      this.good = 0;
      if (this.rate <= rttBudget && this.pressure < 2 && transientPressure(report, queued, this.rate)) return false;
      if (now - this.changedAt < 2000) return false;
      return this.set(Math.round(this.rate * .65 / 100000) * 100000);
    }
    const fresh = age < 1500 && stalled < 1500 && (report.frames === undefined || report.frames > 0);
    if (fresh && delay < 40 && queued < 16384 && !report.needKey) this.good++; else this.good = 0;
    // FFmpeg needs a new process for every change. Wait for a longer clean
    // run and merge a small final step (e.g. 12 -> 18 -> 20 Mbps).
    const wide = this.maximum > VIDEO_RATE.legacy;
    const samples = wide ? coldEncoder ? 8 : 4 : 6;
    if (this.good >= samples && now - this.changedAt >= samples * 1000) {
      this.good = 0;
      const step = Math.round(this.rate * (wide ? 1.5 : 1.15) / 100000) * 100000;
      return this.set(wide && coldEncoder && step >= rttBudget * .9 ? rttBudget : Math.min(rttBudget, step));
    }
    return false;
  }
  // A dropped or blocked frame is congestion whatever the byte count was.
  congested(queued = 0) { return this.feedback({delayMs: 0, rttMs: 0, frames: 0}, Math.max(queued, this.backlog() + 1)); }
  set(rate) { rate = boundedRate(rate, this.maximum); if (rate === this.rate) return false; this.rate = rate; this.changedAt = this.now(); return true; }
}
export class VideoFeedback {
  constructor(now = Date.now, monotonic = now) { this.now = now; this.monotonic = monotonic; this.base = Infinity; this.delay = 0; this.peak = 0; this.rtt = 0; this.sampleAt = null; this.aliveAt = monotonic(); this.frames = 0; }
  receive(frame) {
    const now = this.monotonic(); this.aliveAt = now;
    if (frame.codec === 'ping') return;
    const transit = this.now() - frame.time; if (!Number.isFinite(transit)) return;
    if (this.base !== Infinity && Math.abs(transit - this.base) > 10000) { this.base = transit; this.peak = 0; }
    this.base = Math.min(this.base, transit); this.delay = Math.max(0, transit - this.base); this.peak = Math.max(this.peak, this.delay); this.sampleAt = now; this.frames++;
  }
  report() {
    const now = this.monotonic(), age = this.sampleAt === null ? now - this.aliveAt : now - this.sampleAt;
    const report = {delayMs: Math.round(this.frames ? this.peak : this.delay), rttMs: this.rtt, sampleAgeMs: Math.max(0, Math.round(age)), stalledMs: Math.max(0, Math.round(now - this.aliveAt)), frames: this.frames};
    this.peak = 0; this.frames = 0; return report;
  }
}

export class AdaptiveFrameRate {
  pressure = 0;
  constructor(maximum, now = () => performance.now(), initial = 30) {
    this.maximum = maximum === 60 ? 60 : 30;
    this.fps = initial === 60 ? this.maximum : 30;
    this.now = now;
    this.good = 0;
    this.changedAt = -Infinity;
  }
  feedback(report = {}, bitrate, queued = 0) {
    if (![report.rttMs, report.delayMs, report.sampleAgeMs, report.stalledMs, report.frames]
      .every(value => Number.isFinite(value) && value >= 0)) return false;
    const now = this.now();
    const poor = bitrate < 2_000_000 || this.fps === 60 && bitrate < 3_000_000 || report.rttMs > 120 || report.delayMs > 75 ||
      queued >= 64 * 1024 || report.stalledMs > 1500;
    const stable = report.frames >= 12 && report.sampleAgeMs < 1500 && report.rttMs > 0 &&
      report.rttMs <= 45 && report.delayMs <= 22 && queued < 16 * 1024 && !report.needKey;
    let next = this.fps;
    this.pressure = poor ? this.pressure + 1 : 0;
    if (poor) {
      this.good = 0;
      if (this.pressure < 2 && transientPressure(report, queued, bitrate)) return false;
      next = this.fps === 60 && bitrate >= 2_000_000 ? 30 : 24;
    } else {
      this.good = stable ? this.good + 1 : 0;
      if (this.good >= 5 && now - this.changedAt >= 6000)
        next = this.fps === 24 ? 30 : bitrate >= 3_500_000 ? this.maximum : this.fps;
    }
    if (next === this.fps) return false;
    this.fps = next;
    this.pressure = 0;
    this.good = 0;
    this.changedAt = now;
    return true;
  }
}
