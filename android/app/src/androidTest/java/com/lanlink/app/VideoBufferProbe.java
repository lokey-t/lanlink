package com.lanlink.app;

import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.FutureTask;

/** Headless regression checks for borrowed frames, packet boundaries and slow viewers. */
public final class VideoBufferProbe {
  private static void check(boolean ok, String message) {
    if (!ok) throw new AssertionError(message);
  }

  private static void ownership() throws Exception {
    VideoWire.Pool pool = new VideoWire.Pool();
    VideoFrameQueue fast = new VideoFrameQueue(), slow = new VideoFrameQueue();
    VideoWire.Frame first = pool.acquire(999, 320, 240, true);
    first.data[0] = 42;
    check(fast.offer(first) && slow.offer(first), "fan-out");
    first.release();
    VideoWire.Frame sending = fast.poll();
    slow.close();
    VideoWire.Frame other = pool.acquire(990, 320, 240, false);
    check(other.data != sending.data && sending.data[0] == 42, "overwrote in-flight frame");
    sending.release();
    VideoWire.Frame reused = pool.acquire(888, 320, 240, true);
    check(reused.data == first.data && reused.length == 888, "pool reuse");
    other.release();
    fast.offer(reused);
    reused.release();
    for (int i = 0; i < 8; i++) {
      VideoWire.Frame delta = pool.acquire(900, 320, 240, false);
      check(fast.offer(delta) == (i < 7), "queue overflow");
      delta.release();
    }
    VideoWire.Frame stale = pool.acquire(800, 320, 240, true);
    stale.time -= 500;
    check(fast.offer(stale), "key after overflow");
    stale.release();
    VideoWire.Frame delta = pool.acquire(700, 320, 240, false);
    check(!fast.offer(delta), "expired reference");
    delta.release();
    fast.close();
    check(fast.poll() == null, "closed queue");
    try {
      stale.retain();
      throw new AssertionError("expired key retained");
    } catch (IllegalStateException expected) { }
  }

  private static void rtc(int rounds) throws Exception {
    RtcVideo.Assembler assembler = new RtcVideo.Assembler();
    ByteBuffer packet = ByteBuffer.allocateDirect(RtcVideo.PART + 16);
    int[] sizes = {0, 1, 11983, 11984, 11985, 23984, 23985, 66003, 262139};
    byte[] source = new byte[262200];
    for (int id = 0; id < rounds; id++) {
      int length = sizes[id % sizes.length];
      Arrays.fill(source, (byte) 0x55);
      Arrays.fill(source, 9, 9 + length, (byte) id);
      VideoWire.Frame input = new VideoWire.Frame(source, 9, length, 1280, 720, true, true);
      int count = (16 + length + RtcVideo.PART - 1) / RtcVideo.PART;
      for (int i = count - 1; i >= 0; i--) {
        RtcVideo.fragment(packet, input, id, i);
        VideoWire.Frame result = assembler.push(packet);
        if (i > 0) {
          check(result == null, "incomplete picture");
          packet.rewind();
          check(assembler.push(packet) == null, "duplicate");
        } else {
          check(result != null && result.length == length && result.key && result.h264
              && result.time == input.time && result.width == 1280 && result.height == 720, "RTC header");
          for (int j = 0; j < length; j++)
            if (result.data[result.offset + j] != (byte) id) throw new AssertionError("RTC bytes");
        }
      }
    }
    packet.clear();
    packet.limit(15);
    try {
      assembler.push(packet);
      throw new AssertionError("truncated packet");
    } catch (IOException expected) { }
  }

  private static void batches() throws Exception {
    QuicVideo stream = new QuicVideo(null, 1, 3);
    byte[] batch = new byte[120];
    for (int i = 0; i < 3; i++) {
      int start = i * 40 + 9;
      ByteBuffer packet = ByteBuffer.wrap(batch, start, 17);
      new VideoWire.Frame(new byte[0], 100, 60, true, i == 0).putHeader(packet, 0);
      packet.put((byte) i);
    }
    for (int i : new int[]{0, 2, 1}) stream.receive(i, batch, i * 40 + 9, 17);
    for (int i = 0; i < 3; i++) {
      VideoWire.Frame f = stream.next();
      check(f.data == batch && f.length == 1 && f.data[f.offset] == i, "QUIC batch slice");
    }
    byte[] large = Arrays.copyOf(batch, 65000);
    stream.receive(3, large, 49, 17);
    VideoWire.Frame f = stream.next();
    check(f.data != large && f.length == 1 && f.data[f.offset] == 1, "retained unrelated QUIC payload");
    stream.close();
  }

  private static void tcp() throws Exception {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
         VideoWire writer = new VideoWire(new Socket("127.0.0.1", server.getLocalPort()));
         VideoWire reader = new VideoWire(server.accept())) {
      writer.key = reader.key = VideoWire.random();
      int[] sizes = {1, 16000, 12, 524289, 3, VideoWire.MAX - 64, 0, VideoWire.PCM_PACKET_BYTES};
      FutureTask<Void> task = new FutureTask<>(() -> {
        for (int n : sizes) {
          byte[] bytes = new byte[n + 30];
          Arrays.fill(bytes, 7, n + 7, (byte) n);
          VideoWire.Frame frame = new VideoWire.Frame(bytes, 7, n, 100, 50, n > 0, true);
          frame.heartbeat = n == 0;
          frame.audio = n == VideoWire.PCM_PACKET_BYTES;
          writer.send(frame);
        }
        return null;
      });
      new Thread(task).start();
      VideoWire.Frame first = null;
      for (int n : sizes) {
        boolean audio = n == VideoWire.PCM_PACKET_BYTES;
        VideoWire.Frame f = reader.next(audio);
        check(f.length == n && f.heartbeat == (n == 0) && f.audio == audio, "TCP length");
        if (audio) check(f.offset == 0 && f.data.length == n, "PCM layout");
        for (int i = 0; i < n; i++)
          if (f.data[f.offset + i] != (byte) n) throw new AssertionError("TCP data");
        if (first == null) first = f;
      }
      task.get();
      check(first.data[first.offset] == 1, "socket scratch overwritten");
    }
  }

  static String loopback(android.content.Context context) throws Exception {
    try (RtcVideo a = new RtcVideo(context); RtcVideo b = new RtcVideo(context)) {
      a.accept(b.answer(a.offer()));
      a.ready();
      b.ready();
      VideoWire.Pool pool = new VideoWire.Pool();
      for (int i = 0; i < 600; i++) {
        int length = (i * 1337) % 36000 + 1;
        VideoWire.Frame f = pool.acquire(length, 640, 480, i % 30 == 0);
        try {
          Arrays.fill(f.data, 0, length, (byte) i);
          check(a.send(f), "WebRTC admission");
        } finally { f.release(); }
        VideoWire.Frame result = b.next();
        check(result.length == length && result.key == (i % 30 == 0), "WebRTC length");
        for (int j = 0; j < length; j++)
          if (result.data[result.offset + j] != (byte) i) throw new AssertionError("WebRTC payload");
      }
    }
    return "PASS 600 WebRTC pictures over two Android data channels";
  }

  public static void main(String[] args) throws Exception {
    int rounds = args.length == 0 ? 100 : Integer.parseInt(args[0]);
    SharedVideoSourceProbe.run();
    ownership();
    tcp();
    batches();
    VideoCodecProbe.quicRecovery();
    rtc(rounds);
    System.out.println("PASS ownership, TCP, QUIC recovery, RTC fragments=" + rounds + " pictures");
  }
}
