package com.lanlink.app;

import java.util.ArrayDeque;

/** One sender per viewer. The producer lends a frame, and poll transfers our
 * retained reference to the sender. Never resume a broken chain on a delta. */
final class VideoFrameQueue implements AutoCloseable {
  private final ArrayDeque<VideoWire.Frame> frames = new ArrayDeque<>(8);
  private boolean closed, needKey = true;
  private int bytes;

  // A false result requests a sync frame outside the queue lock.
  synchronized boolean offer(VideoWire.Frame frame) {
    if (closed) return true;
    VideoWire.Frame oldest = frames.peek();
    if (frame.key || frames.size() == 8 || bytes + frame.length > VideoWire.MAX ||
        oldest != null && System.currentTimeMillis() - oldest.time > 150) {
      reset();
    }
    if (needKey && !frame.key) return false;
    frames.add(frame.retain());
    bytes += frame.length;
    needKey = false;
    notifyAll();
    return true;
  }

  synchronized VideoWire.Frame poll() throws InterruptedException {
    if (frames.isEmpty() && !closed) wait(100);
    VideoWire.Frame frame = frames.poll();
    if (frame != null) bytes -= frame.length;
    return frame;
  }

  synchronized void reset() {
    needKey = true;
    while (!frames.isEmpty()) frames.remove().release();
    bytes = 0;
  }

  public synchronized void close() {
    closed = true;
    reset();
    notifyAll();
  }
}
