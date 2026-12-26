package com.lanlink.app;

import android.opengl.*;
import android.os.Debug;
import android.os.SystemClock;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.zip.CRC32;

/** Standalone Android probe. Feed generated pixels to MediaCodec and verify encrypted TCP loopback. */
public final class VideoSoak {
  private static long stat(String name) {
    return Long.parseLong(Debug.getRuntimeStat("art.gc." + name));
  }

  public static void main(String[] args) throws Exception {
    try { run(args); }
    catch (Throwable failure) {
      failure.printStackTrace(System.out);
      System.exit(1);
    }
  }

  private static void run(String[] args) throws Exception {
    int seconds = Integer.parseInt(args[0]);
    if (seconds < 5 || seconds > 7200) throw new IllegalArgumentException("5..7200 seconds");
    AtomicReference<Throwable> error = new AtomicReference<>();
    AtomicInteger sent = new AtomicInteger(), received = new AtomicInteger(), keys = new AtomicInteger();
    long[] delays = new long[seconds * 70 + 256];
    CRC32 tx = new CRC32(), rx = new CRC32();
    AtomicLong bytes = new AtomicLong();
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
         VideoWire writer = new VideoWire(new Socket("127.0.0.1", server.getLocalPort()));
         VideoWire reader = new VideoWire(server.accept())) {
      writer.key = reader.key = VideoWire.random();
      Thread receiver = new Thread(() -> {
        try {
          for (;;) {
            VideoWire.Frame f = reader.next();
            if (f.heartbeat) return;
            if (!f.h264 || f.width != 1280 || f.height != 720 || f.length == 0)
              throw new AssertionError("invalid picture");
            delays[received.getAndIncrement()] = (System.nanoTime() - f.time) / 1000;
            rx.update(f.data, f.offset, f.length);
          }
        } catch (Throwable e) { error.set(e); writer.close(); }
      });
      receiver.start();
      VideoEncoder encoder = VideoEncoder.start(1280, 720, 30, 4_000_000, new VideoEncoder.Output() {
        public void failed() { error.compareAndSet(null, new AssertionError("encoder failed")); }
        public void frame(VideoWire.Frame f) {
          try {
            if (f.key) keys.incrementAndGet();
            tx.update(f.data, f.offset, f.length);
            bytes.addAndGet(f.length);
            f.time = System.nanoTime();
            writer.send(f);
            sent.incrementAndGet();
          } catch (Exception e) { error.set(e); }
        }
      });
      System.out.println("codec=" + encoder.codec.getName() + " software=" + encoder.software);
      EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
      EGLContext context = EGL14.EGL_NO_CONTEXT;
      EGLSurface surface = EGL14.EGL_NO_SURFACE;
      long allocated = stat("bytes-allocated"), gc = stat("gc-count");
      long cpu = android.os.Process.getElapsedCpuTime();
      try {
        int[] version = new int[2], count = new int[1];
        EGLConfig[] configs = new EGLConfig[1];
        int[] attrs = { EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, 0x3142, 1, EGL14.EGL_NONE };
        if (!EGL14.eglInitialize(display, version, 0, version, 1) ||
            !EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) || count[0] == 0)
          throw new AssertionError("EGL config");
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        surface = EGL14.eglCreateWindowSurface(display, configs[0], encoder.surface,
            new int[]{EGL14.EGL_NONE}, 0);
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) throw new AssertionError("EGL");
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
        long start = System.nanoTime();
        for (int i = 0; i < seconds * 30 && error.get() == null; i++) {
          long wait = start + i * 1_000_000_000L / 30 - System.nanoTime();
          if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
          if (i % 300 == 0) encoder.requestKey();
          if (i % 900 == 450) encoder.setBitrate(2_000_000);
          if (i % 900 == 0) encoder.setBitrate(4_000_000);
          for (int j = 0; j < 48; j++) {
            GLES20.glScissor((i * 7 + j * 53) % 1280, (j * 107 + i * 3) % 720, 160, 92);
            GLES20.glClearColor((i + j) % 11 / 10f, j % 5 / 4f, (j * i) % 17 / 16f, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
          }
          EGLExt.eglPresentationTimeANDROID(display, surface, System.nanoTime());
          if (!EGL14.eglSwapBuffers(display, surface)) throw new AssertionError("swap");
          if (i % 900 == 899) System.out.println("seconds=" + (i+1)/30 + " received=" + received
              + " heap=" + (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory())
              + " native=" + Debug.getNativeHeapAllocatedSize() + " bytes=" + bytes
              + " allocated=" + (stat("bytes-allocated")-allocated) + " gc=" + (stat("gc-count")-gc)
              + " cpuMs=" + (android.os.Process.getElapsedCpuTime()-cpu));
        }
        SystemClock.sleep(100);
      } finally {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
        EGL14.eglTerminate(display);
        encoder.close();
        encoder.worker.join(3000);
      }
      if (encoder.worker.isAlive()) throw new AssertionError("encoder shutdown");
      VideoWire.Frame end = new VideoWire.Frame(new byte[0], 1, 1, false, false);
      end.heartbeat = true;
      writer.send(end);
      receiver.join(5000);
      if (error.get() != null) throw new AssertionError(error.get());
      int n = received.get();
      if (receiver.isAlive() || n < seconds * 20 || sent.get() != n || keys.get() < 1 ||
          tx.getValue() != rx.getValue()) throw new AssertionError("roundtrip " + sent + "/" + n
              + " keys=" + keys + " checksums=" + tx.getValue() + "/" + rx.getValue());
      Arrays.sort(delays, 0, n);
      System.out.println("PASS frames=" + n + " keys=" + keys + " payload=" + bytes
          + " p50us=" + delays[n/2] + " p95us=" + delays[n*95/100] + " p99us=" + delays[n*99/100]
          + " allocated=" + (stat("bytes-allocated")-allocated) + " gc=" + (stat("gc-count")-gc)
          + " cpuMs=" + (android.os.Process.getElapsedCpuTime()-cpu));
    }
  }
}
