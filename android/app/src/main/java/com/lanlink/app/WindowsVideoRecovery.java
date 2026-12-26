package com.lanlink.app;

/** Progress of one fixed-cadence Windows AVC channel, sampled independently
 * of videoKeep and the decoder thread. Heartbeats never advance the counters. */
final class WindowsVideoRecovery {
  enum Action { NONE, KEY, DECODER, REOPEN }
  private long windowAt, received, decoded, displayed;
  private long lastPacketAt, previousReceived, repairAt = -1;

  WindowsVideoRecovery(long now, long initialDecoded, long initialDisplayed) {
    lastPacketAt = windowAt = now;
    decoded = initialDecoded;
    displayed = initialDisplayed;
  }

  Action poll(long now, long frames, long outputs, long renders) {
    if (frames != previousReceived) lastPacketAt = now;
    previousReceived = frames;
    long elapsed = now - windowAt;
    long input = frames - received, output = outputs - decoded, shown = renders - displayed;
    // A lone IDR is not a recovery. Require sustained presentation before
    // clearing the repair deadline, including when pictures are sporadic.
    if (elapsed >= 1000 && shown * 1000 >= 6 * elapsed && input * 1000 >= 6 * elapsed) {
      repairAt = -1;
      reset(now, frames, outputs, renders);
      return Action.NONE;
    }
    if (repairAt >= 0) {
      return now - repairAt >= 3000 ? Action.REOPEN : Action.NONE;
    }
    boolean silent = now - lastPacketAt >= 1500;
    if (!silent && elapsed < 3000) return Action.NONE;
    reset(now, frames, outputs, renders);
    if (!silent && shown * 1000 > 3 * elapsed) return Action.NONE;
    repairAt = now;
    // A working decoder with a stalled TextureView should not cause an
    // encoder restart. Give the UI a chance to drain before reopening.
    if (input * 1000 >= 6 * elapsed) {
      return output * 1000 < 4 * elapsed ? Action.DECODER : Action.NONE;
    }
    return Action.KEY;
  }

  private void reset(long now, long frames, long outputs, long renders) {
    windowAt = now;
    received = frames;
    decoded = outputs;
    displayed = renders;
  }
}
