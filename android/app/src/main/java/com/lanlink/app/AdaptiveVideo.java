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
  private int cadenceGood, cadenceVotes, cadenceSamples, cadencePressure;
  private boolean software;
  private long lastSample = -6000;
  private long lastIncrease = -6000, retryAt;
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
  // Projection starts at 30 fps. A software codec cannot honor a subsequent
  // 60 fps request, so keep the controller in sync with the source.
  synchronized void softwareSource() {
    software = true;
    fps = Math.min(fps, 30);
    rate = Math.min(rate, LEGACY_RATE);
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
      if (now - lastIncrease < 5000) retryAt = now + 20000;
      next = Math.max(500000, (int) Math.round(rate * .65 / 100000) * 100000);
    } else {
      boolean fresh = age < 1500 && stalled < 1500 && (!report.has("frames") || report.optInt("frames") >= 12)
          && !report.optBoolean("recovering");
      // A busy software encoder may have little network delay but already
      // be missing its frame budget. Avoid a rate probe during that dip.
      boolean keepingUp = !software || report.optInt("frames", fps) >= fps * 4 / 5;
      good = fresh && keepingUp && delay < 40 && queued < 16384 && !report.optBoolean("needKey") ? good + 1 : 0;
      boolean wide = wide();
      if (good >= (wide ? 4 : 6) && now >= retryAt && now - changedAt >= (wide ? 4000 : 6000)) {
        good = 0;
        next = Math.min(rttBudget, (int) Math.round(rate * (wide ? 1.5 : 1.15) / 100000) * 100000);
        // Leave room for a 2x scene-change burst in the 128 KiB queue.
        // Restore cadence before probing a higher rate with fewer pictures.
        int delivered = Math.min(fps, report.optInt("frames", fps));
        if (wide && next > delivered * 8L * 64 * 1024) return false;
        if (next > rate) lastIncrease = now;
      }
    }
    if (next == rate) return false;
    rate = next; changedAt = now; return true;
  }

  /** A dropped or blocked frame is congestion whatever the byte count was. */
  boolean congested(long queued) { return feedback(Wire.obj("delayMs", 0, "rttMs", 0, "frames", 0), Math.max(queued, backlog() + 1)); }

  private void resetVotes() {
    cadenceVotes = cadenceSamples = cadenceGood = 0;
  }

  synchronized boolean updateFrameRate(JSONObject report, long queued, int maximum) {
    if (report == null) return false;
    double rtt = report.optDouble("rttMs", -1), delay = report.optDouble("delayMs", -1),
        stale = report.optDouble("sampleAgeMs", -1), stalled = report.optDouble("stalledMs", -1);
    int frames = report.optInt("frames", -1);
    if (!Double.isFinite(rtt) || !Double.isFinite(delay) || !Double.isFinite(stale) ||
        !Double.isFinite(stalled) || Math.min(Math.min(rtt, delay), Math.min(stale, stalled)) < 0 ||
        frames < 0) return false;
    long now = clock.getAsLong();
    if (now - lastSample > 2500) {
      resetVotes();
      cadencePressure = 0;
    }
    lastSample = now;
    boolean active = frames >= 12 && stale < 150 && stalled < 150 &&
        !report.optBoolean("needKey") && !report.optBoolean("recovering");
    boolean poor = rate < 2_000_000 || rtt > 120 || delay > 75 || queued >= 64 * 1024 || stalled > 1500;
    int next = fps;
    if (poor) {
      resetVotes();
      // delayMs is a peak. Require a second bad interval before rebuilding
      // MediaCodec for an isolated spike with fresh pictures still arriving.
      cadencePressure++;
      // Allow bitrate adaptation to handle isolated software scheduling stalls
      // before spending CPU on a codec switch. Keep hard congestion immediate.
      if (software && cadencePressure < 3 && frames >= 12 && stale < 150 && stalled < 150 &&
          rate >= 3_500_000 && rtt <= 60 && delay < 200 && queued < 32768) return false;
      if (cadencePressure < 2 && active && rate >= 3_500_000 && delay < 150 &&
          rtt < 180 && queued < Math.min(128 * 1024, rate / 80)) return false;
      next = fps == 60 && rate >= 2_000_000 ? 30 : 24;
    } else {
      cadencePressure = 0;
      if (!active || rtt <= 0 || rtt > 60 || queued >= 32 * 1024) {
        resetVotes();
        return false;
      }
      boolean stable = rtt <= 45 && delay < 40 && queued < 16 * 1024 &&
          (!software || frames >= fps * 4 / 5);
      // A busy software codec can deliver a full 24 fps over a jittery link
      // while the one-second delay peak stays just above 40 ms. Count these
      // intervals only towards the longer vote, never the fast path or bitrate.
      boolean fullCadence = software && fps == 24 && rate >= 3_500_000 &&
          frames >= 22 && rtt <= 55 && delay < 60 && queued < 16 * 1024 &&
          stale < 100 && stalled < 100;
      boolean healthy = stable || fullCadence;
      cadenceGood = stable ? cadenceGood + 1 : 0;
      cadenceVotes = ((cadenceVotes << 1) | (healthy ? 1 : 0)) & 255;
      cadenceSamples = Math.min(8, cadenceSamples + 1);
      boolean recovered = healthy && cadenceSamples == 8 && Integer.bitCount(cadenceVotes) >= 6;
      if ((cadenceGood >= 5 || recovered) && now - cadenceChanged >= 6000)
        next = fps == 24 ? 30 : rate >= 3_500_000 ? maximum : fps;
    }
    if (fps == next) return false;
    fps = next;
    resetVotes();
    cadenceChanged = now;
    return true;
  }

  static final class Feedback {
    // Keep one minimum per second. A lifetime minimum turns normal clock
    // drift between the two devices into permanent network congestion.
    final long[] minima = new long[10];
    long second = -1, base = Long.MAX_VALUE, delay, peak, sampleAt = -1, aliveAt = SystemClock.elapsedRealtime();
    int frames;
    long bytes;
    volatile long rtt;
    synchronized void reset() { second = -1; base = Long.MAX_VALUE; delay = peak = rtt = bytes = 0; sampleAt = -1; aliveAt = SystemClock.elapsedRealtime(); frames = 0; }
    synchronized void receive(VideoWire.Frame frame) {
      long now = frame.queuedAt > 0 ? frame.queuedAt : SystemClock.elapsedRealtime();
      aliveAt = now;
      if (frame.heartbeat) return;
      bytes += frame.length;
      long transit = now - frame.time;
      long bucket = now / 1000;
      if (second < 0 || bucket < second || bucket - second >= minima.length ||
          Math.abs(transit - base) > 10000) {
        java.util.Arrays.fill(minima, Long.MAX_VALUE);
        second = bucket;
        base = transit;
        peak = 0;
      } else if (bucket != second) {
        while (second < bucket) minima[(int)(++second % minima.length)] = Long.MAX_VALUE;
        base = transit;
        for (long value : minima) base = Math.min(base, value);
      }
      int slot = (int)(second % minima.length);
      minima[slot] = Math.min(minima[slot], transit);
      base = Math.min(base, transit); delay = Math.max(0, transit - base); peak = Math.max(peak, delay); sampleAt = now; frames++;
    }
    synchronized JSONObject report() {
      long now = SystemClock.elapsedRealtime();
      JSONObject report = Wire.obj("delayMs", frames > 0 ? peak : delay, "rttMs", rtt, "sampleAgeMs", Math.max(0, now - (sampleAt < 0 ? aliveAt : sampleAt)), "stalledMs", Math.max(0, now - aliveAt), "frames", frames, "bytes", bytes);
      peak = bytes = 0; frames = 0; return report;
    }
  }
}
