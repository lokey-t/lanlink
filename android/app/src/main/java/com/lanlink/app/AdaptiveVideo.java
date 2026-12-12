package com.lanlink.app;

import android.os.SystemClock;
import org.json.JSONObject;

final class AdaptiveVideo {
  // Viewers that do not send maxBitrate keep the 8 Mbps range they were built for.
  static final int MIN_RATE = 500_000, LEGACY_RATE = 8_000_000, MAX_RATE = 30_000_000, FAST_START = 12_000_000;
  volatile int rate = 4_000_000;
  volatile int maximum = LEGACY_RATE;
  int good;
  long changedAt = -6000;
  double baseRtt = Double.POSITIVE_INFINITY;
  final java.util.function.LongSupplier clock;
  int fps = 30;
  private int cadenceGood;
  private long cadenceChanged = -6000;
  AdaptiveVideo() { this(SystemClock::elapsedRealtime); }
  AdaptiveVideo(java.util.function.LongSupplier clock) { this.clock = clock; }

  static int ceiling(long requested) {
    return requested > 0 ? (int) Math.max(MIN_RATE, Math.min(MAX_RATE, requested)) : LEGACY_RATE;
  }
  boolean wide() { return maximum > LEGACY_RATE; }
  /** Applies the viewer's ceiling before the first frame is encoded. */
  synchronized void configure(int ceiling, int maxFps) {
    maximum = Math.max(MIN_RATE, Math.min(MAX_RATE, ceiling));
    rate = Math.min(maximum, wide() ? FAST_START : 4_000_000);
    fps = wide() && maxFps == 60 ? 60 : 30;
  }
  /** Bytes that may wait in the sender before the link counts as congested. */
  long backlog() { return (long) Math.max(32768, rate / 8 * .2); }

  synchronized boolean feedback(JSONObject report, long queued) {
    if (report == null) return false;
    double delay = report.optDouble("delayMs", -1), rtt = report.optDouble("rttMs", -1), stalled = report.optDouble("stalledMs", 0), age = report.optDouble("sampleAgeMs", 0);
    if (!Double.isFinite(delay) || delay < 0 || delay > 60000 || !Double.isFinite(rtt) || rtt < 0 || rtt > 30000 || !Double.isFinite(stalled) || stalled < 0 || !Double.isFinite(age) || age < 0 || queued < 0) return false;
    if (rtt > 0) baseRtt = Math.min(baseRtt, rtt);
    long now = clock.getAsLong();
    int next = rate, rttBudget = rtt > 500 ? 1000000 : rtt > 250 ? 2000000 : rtt > 120 ? Math.min(maximum, LEGACY_RATE) : maximum;
    if (rate > rttBudget || queued > backlog() || delay > 100 || stalled > 1500 || report.optBoolean("needKey") && age > 1000 || rtt > Math.max(180, baseRtt * 2.5)) {
      good = 0;
      if (now - changedAt < 2000) return false;
      next = Math.max(500000, (int) Math.round(rate * .65 / 100000) * 100000);
    } else {
      boolean fresh = age < 1500 && stalled < 1500 && (!report.has("frames") || report.optInt("frames") > 0);
      good = fresh && delay < 40 && queued < 16384 && !report.optBoolean("needKey") ? good + 1 : 0;
      boolean wide = wide();
      if (good >= (wide ? 4 : 6) && now - changedAt >= (wide ? 4000 : 6000)) { good = 0; next = Math.min(rttBudget, (int) Math.round(rate * (wide ? 1.5 : 1.15) / 100000) * 100000); }
    }
    if (next == rate) return false;
    rate = next; changedAt = now; return true;
  }

  /** A dropped or blocked frame is congestion whatever the byte count was. */
  boolean congested(long queued) { return feedback(Wire.obj("delayMs", 0, "rttMs", 0, "frames", 0), Math.max(queued, backlog() + 1)); }

  synchronized boolean updateFrameRate(JSONObject report, long queued, int maximum) {
    if (report == null) return false;
    double rtt = report.optDouble("rttMs", -1), delay = report.optDouble("delayMs", -1),
        stale = report.optDouble("sampleAgeMs", -1), stalled = report.optDouble("stalledMs", -1);
    int frames = report.optInt("frames", -1);
    if (!Double.isFinite(rtt) || !Double.isFinite(delay) || !Double.isFinite(stale) ||
        !Double.isFinite(stalled) || Math.min(Math.min(rtt, delay), Math.min(stale, stalled)) < 0 ||
        frames < 0) return false;
    long now = clock.getAsLong();
    boolean poor = rate < 2_000_000 || rtt > 120 || delay > 75 || queued >= 64 * 1024 || stalled > 1500;
    int next = fps;
    if (poor) {
      next = fps == 60 && rate >= 2_000_000 ? 30 : 24;
      cadenceGood = 0;
    } else {
      boolean stable = frames >= 12 && stale < 1500 && rtt > 0 && rtt <= 45 && delay <= 22 &&
          queued < 16 * 1024 && !report.optBoolean("needKey");
      cadenceGood = stable ? cadenceGood + 1 : 0;
      if (cadenceGood >= 5 && now - cadenceChanged >= 6000)
        next = fps == 24 ? 30 : rate >= 3_500_000 ? maximum : fps;
    }
    if (fps == next) return false;
    fps = next;
    cadenceGood = 0;
    cadenceChanged = now;
    return true;
  }

  static final class Feedback {
    long base = Long.MAX_VALUE, delay, peak, sampleAt = -1, aliveAt = SystemClock.elapsedRealtime();
    int frames;
    volatile long rtt;
    synchronized void reset() { base = Long.MAX_VALUE; delay = peak = rtt = 0; sampleAt = -1; aliveAt = SystemClock.elapsedRealtime(); frames = 0; }
    synchronized void receive(VideoWire.Frame frame) {
      long now = SystemClock.elapsedRealtime(); aliveAt = now;
      if (frame.heartbeat) return;
      long transit = System.currentTimeMillis() - frame.time;
      if (base != Long.MAX_VALUE && Math.abs(transit - base) > 10000) { base = transit; peak = 0; }
      base = Math.min(base, transit); delay = Math.max(0, transit - base); peak = Math.max(peak, delay); sampleAt = now; frames++;
    }
    synchronized JSONObject report() {
      long now = SystemClock.elapsedRealtime();
      JSONObject report = Wire.obj("delayMs", frames > 0 ? peak : delay, "rttMs", rtt, "sampleAgeMs", Math.max(0, now - (sampleAt < 0 ? aliveAt : sampleAt)), "stalledMs", Math.max(0, now - aliveAt), "frames", frames);
      peak = 0; frames = 0; return report;
    }
  }
}
