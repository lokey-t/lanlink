package com.lanlink.app;

import android.media.*;
import android.os.Bundle;
import android.view.Surface;
import java.nio.ByteBuffer;

final class VideoEncoder implements VideoSource {
  interface Output {
    // Borrowed for this callback. Queues must retain and release their own reference.
    void frame(VideoWire.Frame frame);

    void failed();
  }

  final MediaCodec codec;
  final boolean software;
  final Surface surface;
  final Thread worker;
  volatile boolean closed;
  volatile long syncAt;

  VideoEncoder(int width, int height, Output output) throws Exception {
    this(width, height, 30, 4_000_000, output);
  }

  static VideoEncoder start(int width, int height, int fps, int bitrate, Output output) throws Exception {
    try { return new VideoEncoder(width, height, fps, bitrate, output); }
    catch (Exception error) {
      if (fps != 60) throw error;
      return new VideoEncoder(width, height, 30, bitrate, output);
    }
  }

  private VideoEncoder(int width, int height, int requestedFps, int bitrate, Output output) throws Exception {
    MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
    format.setInteger(
        MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
    format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
    format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
    format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
    format.setInteger(MediaFormat.KEY_PRIORITY, 0);
    format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L);
    MediaCodec created = MediaCodec.createEncoderByType("video/avc");
    Surface input = null;
    try {
      int fps = requestedFps;
      MediaCodecInfo info = created.getCodecInfo();
      software = !info.isHardwareAccelerated();
      if (fps == 60 && (software || !info.getCapabilitiesForType("video/avc")
          .getVideoCapabilities().areSizeAndRateSupported(width, height, fps))) fps = 30;
      format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
      format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps);
      created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
      input = created.createInputSurface();
      created.start();
    } catch (Exception error) {
      if (input != null) input.release();
      created.release();
      throw error;
    }
    codec = created;
    surface = input;
    worker =
        new Thread(
            () -> {
              try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY); }
              catch (SecurityException ignored) { /* Some devices restrict priority changes. */ }
              MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
              VideoWire.Pool pool = new VideoWire.Pool();
              byte[] config = new byte[0];
              try {
                while (!closed) {
                  // Returns as soon as output is ready. Avoid 100 idle wakeups/s.
                  int index = codec.dequeueOutputBuffer(info, 50000);
                  if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat actual = codec.getOutputFormat();
                    config =
                        VideoWire.join(
                            copy(actual.getByteBuffer("csd-0")),
                            copy(actual.getByteBuffer("csd-1")));
                  } else if (index >= 0) {
                    VideoWire.Frame frame = null;
                    try {
                      try {
                        if (info.size == 0) continue;
                        ByteBuffer buffer = codec.getOutputBuffer(index);
                        if (buffer == null) throw new IllegalStateException("Missing codec output");
                        buffer.position(info.offset);
                        buffer.limit(info.offset + info.size);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                          config = copy(buffer);
                          continue;
                        }
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        int prefix = key ? config.length : 0;
                        frame = pool.acquire(prefix + info.size, width, height, key);
                        if (prefix != 0) System.arraycopy(config, 0, frame.data, 0, prefix);
                        buffer.get(frame.data, prefix, info.size);
                      } finally {
                        codec.releaseOutputBuffer(index, false);
                      }
                      output.frame(frame);
                    } finally {
                      if (frame != null) frame.release();
                    }
                  }
                }
              } catch (Exception error) {
                if (!closed) {
                  android.util.Log.w("LanLinkVideo", "Encoder interrupted", error);
                  output.failed();
                }
              } finally {
                try {
                  codec.stop();
                } catch (Exception ignored) {
                }
                codec.release();
              }
            },
            "lanlink-video-encoder");
    worker.start();
  }

  static byte[] copy(ByteBuffer source) {
    if (source == null) return new byte[0];
    ByteBuffer b = source.duplicate();
    byte[] data = new byte[b.remaining()];
    b.get(data);
    return data;
  }

  public void setBitrate(int rate) {
    if (closed) return;
    try {
      Bundle b = new Bundle();
      b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, rate);
      codec.setParameters(b);
    } catch (Exception ignored) {
    }
  }

  public synchronized void requestKey() {
    long now = android.os.SystemClock.elapsedRealtime();
    if (closed || syncAt != 0 && now - syncAt < 150) return;
    syncAt = now;
    try {
      Bundle b = new Bundle();
      b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
      codec.setParameters(b);
    } catch (Exception ignored) {
    }
  }

  public void close() {
    closed = true;
    surface.release();
  }
}
