package com.lanlink.app;

import android.app.*;
import android.graphics.Bitmap;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.ByteArrayOutputStream;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

final class VideoCodecProbe {
  private static void keepalivePressure() {
    AtomicInteger closes = new AtomicInteger();
    VideoTransport transport = new VideoTransport() {
      public void ready() {}
      public long queued() { return 0; }
      public boolean send(VideoWire.Frame frame) { return true; }
      public VideoWire.Frame next() { return null; }
      public boolean needsKey() { return false; }
      public void keyCallback(Runnable callback) {}
      public void close() { closes.incrementAndGet(); }
    };
    Exception busy = new java.io.IOException("QUIC_BUSY: local queue admission pressure");
    VideoPlayer.keepaliveFailed(busy, null, transport);
    VideoPlayer.keepaliveFailed(new java.util.concurrent.ExecutionException(busy), null, transport);
    if (closes.get() != 0) throw new AssertionError("Transient keepalive pressure must preserve video");
    VideoPlayer.keepaliveFailed(new java.util.concurrent.TimeoutException("QUIC response timeout"), null, transport);
    if (closes.get() != 1) throw new AssertionError("A failed keepalive must still disconnect video");
  }

  // Headless emulator probe, no app install, capture or paired device required.
  public static void main(String[] args) throws Exception {
    quicRecovery();
    System.out.println("PASS: QUIC reordering, cursor metadata, key recovery and cadence");
  }

  static void quicRecovery() throws Exception {
    windowsRecovery();
    QuicVideo alternating = new QuicVideo(null, 1, 4);
    for(int i=0;i<6;i++){
      if(alternating.stalled(60,60,false) || alternating.stalled(12,12,false))
        throw new AssertionError("Cadence change without loss should keep QUIC");
    }
    for(int i=0;i<3;i++){
      if(alternating.stalled(60,60,false))throw new AssertionError("Premature route change");
      alternating.keyAt=0;
      alternating.key();
      if(alternating.stalled(12,12,false)!=(i==2))
        throw new AssertionError("Alternating reference loss should recover over TCP");
    }
    QuicVideo ordered = new QuicVideo(null,1,17);
    for (int seq : new int[]{1,3,2,4}) {
      byte[] data=java.nio.ByteBuffer.allocate(25).put((byte)2).put((byte)(seq==1?1:0))
          .putShort((short)320).putShort((short)240).putShort((short)0x503).putLong(0)
          .putShort((short)20).putShort((short)65).putShort((short)1920).putShort((short)1080)
          .put((byte)seq).array();
      ordered.receive(Wire.obj("sequence",seq,"bytes",data));
    }
    if(ordered.reordered!=1 || ordered.frames.size()!=4 || ordered.needsKey())throw new AssertionError("reordering");
    for(int i=1;i<=4;i++) {
      VideoWire.Frame frame=ordered.next();
      if(!frame.hevc || frame.pointer==0 || frame.length!=1 || frame.data[frame.offset]!=i)
        throw new AssertionError("video extension or frame order");
    }
    ordered.close();
    QuicVideo startup = new QuicVideo(null, 1, 3);
    byte[] delta=java.nio.ByteBuffer.allocate(17).put((byte)2).put((byte)0)
        .putShort((short)320).putShort((short)240).array();
    startup.receive(Wire.obj("sequence",1,"data",QuicManager.encode(delta)));
    if(!startup.sawAvc || !startup.frames.isEmpty() || startup.stalled(0,0,startup.needsKey())
        || !startup.stalled(0,0,startup.needsKey()))throw new AssertionError("Lost initial IDR");
    QuicVideo stream = new QuicVideo(null, 1, 2);
    for(int i=0;i<5;i++) if(stream.stalled(0,0,false))
      throw new AssertionError("Static screen should not change route");
    for(int i=0;i<2;i++){
      // Only one IDR arrives in each interval. A missing delta invalidates
      // the rest of its reference chain, even when the next IDR arrives.
      byte[] packet=java.nio.ByteBuffer.allocate(17).put((byte)2).put((byte)1)
          .putShort((short)320).putShort((short)240).array();
      stream.receive(Wire.obj("sequence",i*3,"data",QuicManager.encode(packet)));
      if(!stream.next().key)throw new AssertionError("key missing");
      packet[1]=0;
      stream.receive(Wire.obj("sequence",i*3+2,"data",QuicManager.encode(packet)));
      if(stream.needsKey()||!stream.frames.isEmpty())throw new AssertionError("gap did not wait");
      stream.expireGap(i*3+2);
      if(!stream.needsKey()||!stream.frames.isEmpty())throw new AssertionError("gap accepted");
      if(stream.stalled(1,1,stream.needsKey())!=(i==1))throw new AssertionError("lost chain recovery");
    }
    if(stream.stalled(30,30,false)||stream.stalled(1,1,true))
      throw new AssertionError("healthy interval did not reset loss history");
    if(stream.stalled(1,1,false)||!stream.stalled(1,1,false))
      throw new AssertionError("sparse presentation recovery");
    stream.variableCadence=true;
    for(int i=0;i<8;i++) if(stream.stalled(2,2,false))
      throw new AssertionError("Idle Mac refresh changed route");
    if(stream.stalled(1,1,true)||!stream.stalled(1,1,true))
      throw new AssertionError("Mac loss did not recover");
  }

  private static void windowsRecovery() {
    WindowsVideoRecovery sparse = new WindowsVideoRecovery(0,0,0);
    WindowsVideoRecovery decode = new WindowsVideoRecovery(0,0,0);
    WindowsVideoRecovery quiet = new WindowsVideoRecovery(0,0,0);
    for (int i=1; i<=6; i++) {
      int rare = (i+1)/2;
      WindowsVideoRecovery.Action expected = i==3 ? WindowsVideoRecovery.Action.KEY :
          i==6 ? WindowsVideoRecovery.Action.REOPEN : WindowsVideoRecovery.Action.NONE;
      if (sparse.poll(i*1000,rare,rare,rare) != expected)
        throw new AssertionError("Alternating 1/0 did not repair at "+i);
      if (decode.poll(i*1000,i*30,rare,rare) != (i==3 ? WindowsVideoRecovery.Action.DECODER : expected))
        throw new AssertionError("Sparse decoder output at "+i);
    }
    if (quiet.poll(1500,0,0,0) != WindowsVideoRecovery.Action.KEY ||
        quiet.poll(2500,25,24,23) != WindowsVideoRecovery.Action.NONE ||
        quiet.poll(5000,90,88,85) != WindowsVideoRecovery.Action.NONE)
      throw new AssertionError("Heartbeat recovery must cancel reopening after progress");
    AdaptiveVideo.Feedback feedback = new AdaptiveVideo.Feedback();
    VideoWire.Frame frame = new VideoWire.Frame(new byte[1],320,240,true,true);
    for (int i=1; i<=3600; i++) {
      frame.queuedAt = 1000L*i;
      frame.time = 1700000000000L + frame.queuedAt - i/20;
      feedback.receive(frame);
      if (feedback.report().optLong("delayMs") > 2) throw new AssertionError("Accumulating clock drift");
    }
  }

  // Use the real Wire -> QuicManager -> VideoPlayer path. The isolated peer
  // has no TCP connection, so a media fallback cannot accidentally pass.
  private static String soak(Instrumentation test, Activity activity, Bundle args,
                             TextureView view, ImageView image, TextView status) throws Exception {
    LinkService running = LinkService.instance;
    LinkService isolated = new LinkService();
    isolated.token = running.token;
    isolated.group = running.group;
    QuicManager manager = isolated.quic;
    Wire peer = new Wire(new Socket(),Wire.obj(),Wire.parseToken(isolated.token),AuxIsolationProbe.IDLE);
    peer.connected=true;
    peer.id=java.util.UUID.randomUUID().toString();
    peer.info=Wire.obj("platform","win32","capabilities",Wire.obj("quic",1));
    isolated.peers.put(peer.id,peer);
    VideoPlayer[] player = new VideoPlayer[1];
    try {
      manager.nativeEngine = new QuicNative(new java.io.File(activity.getCacheDir(),"recovery-probe"));
      manager.enabled = true;
      manager.nativeEngine.listener = manager.nativeListener;
      long conn = manager.nativeEngine.call("connect",Wire.obj("address","10.0.2.2:"+args.getString("videoPort"),
          "owner",java.util.UUID.randomUUID().toString(),"ticket",args.getString("videoKey"),
          "fingerprint",args.getString("fingerprint"),"timeout",5000)).getLong("conn");
      manager.bind(peer,conn);
      test.runOnMainSync(() -> {
        activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        player[0] = new VideoPlayer(peer,view,image,status);
        player[0].start();
      });
      VideoPlayer p = player[0];
      String last = null;
      int channels = 0, stalls = 0, longest = 0, lowAfterRepair = 0;
      long before = 0;
      int seconds = Integer.parseInt(args.getString("videoSeconds"));
      for (int i=1;i<=seconds;i++) {
        Thread.sleep(1000);
        String current = p.session;
        if (current!=null && !current.equals(last)) { last=current; channels++; }
        long frames = p.renderedFrames;
        long count = frames-before;
        before=frames;
        stalls = count<=1 ? stalls+1 : 0;
        longest = Math.max(stalls,longest);
        if (channels>=2 && count<=1) lowAfterRepair++;
        String failure = p.closed ? "player closed" : p.connection!=null ? "unexpected TCP" :
            peer.quicConn!=conn ? "QUIC connection changed" : stalls>12 ? "display stalled" : null;
        if (failure!=null)
          throw new AssertionError(failure+" at "+i+"s, displayed="+frames+" codec="+p.codecLabel+
              " stalls="+stalls+" starts="+p.decoderStarts+" inputTimeouts="+p.inputTimeouts+
              " submitted="+p.submittedFrames+" decoded="+p.decodedFrames+" channels="+channels);
        if (i%30==0 || count<=1)
          android.util.Log.i("LanLinkSoak","seconds="+i+" displayed="+frames+" fps="+count+" target="+p.bitrate+" channels="+channels);
      }
      if (channels < 2 || before < seconds*10L || stalls>0 || !(p.rtc instanceof QuicVideo))
        throw new AssertionError("Expected channel replacement and sustained playback, channels="+channels+" displayed="+before);
      return "PASS: "+seconds+"s, QUIC channels="+channels+", displayed="+before+
          ", longest <=1 fps run="+longest+"s, low after repair="+lowAfterRepair+
          ", starts="+p.decoderStarts+", inputTimeouts="+p.inputTimeouts+", final target="+p.bitrate;
    } finally {
      if (player[0]!=null) {
        player[0].close();
        for (int i=0;i<50 && player[0].session!=null;i++) Thread.sleep(20);
      }
      isolated.peers.remove(peer.id);
      manager.close();
      peer.close();
    }
  }

  static String run(Instrumentation test, Activity activity, Bundle args) throws Exception {
    quicRecovery();
    RemotePointerProbe.run();
    keepalivePressure();
    VideoPlayer[] player = new VideoPlayer[1];
    TextureView[] view = new TextureView[1];
    ImageView[] image = new ImageView[1];
    TextView[] status = new TextView[1];
    test.runOnMainSync(
        () -> {
          FrameLayout box = new FrameLayout(activity);
          view[0] = new TextureView(activity);
          image[0] = new ImageView(activity);
          status[0] = new TextView(activity);
          box.addView(view[0], new FrameLayout.LayoutParams(640, 480));
          box.addView(image[0], new FrameLayout.LayoutParams(640, 480));
          activity.setContentView(box);
        });
    long end = System.currentTimeMillis() + 5000;
    while (!view[0].isAvailable() && System.currentTimeMillis() < end) Thread.sleep(30);
    if (args.containsKey("videoSeconds")) return soak(test,activity,args,view[0],image[0],status[0]);
    test.runOnMainSync(() -> {
      Wire peer = new Wire(new Socket(), Wire.obj(), new byte[32], null);
      player[0] = new VideoPlayer(peer, view[0], image[0], status[0]);
    });
    if (player[0].surface == null) throw new AssertionError("Texture surface unavailable");
    if (player[0].needsKeyFrame(null)) throw new AssertionError("Encoder startup must not request IDR");
    JSONObject info =
        Wire.obj(
            "protocol",
            1,
            "port",
            Integer.parseInt(args.getString("videoPort")),
            "key",
            args.getString("videoKey"));
    AtomicInteger rendered = new AtomicInteger();
    long start = System.currentTimeMillis();
    java.util.List<Long> latencies = new java.util.concurrent.CopyOnWriteArrayList<>();
    boolean quic = args.containsKey("fingerprint");
    try (QuicNative engine = quic ? new QuicNative(new java.io.File(activity.getCacheDir(),"video-probe")) : null;
         VideoWire connection = quic ? null : VideoWire.connect("10.0.2.2", info)) {
      QuicVideo stream = new QuicVideo(null, 1, 1);
      if (quic) {
        engine.ready.get(3, java.util.concurrent.TimeUnit.SECONDS);
        engine.listener = new QuicNative.Listener() {
          public void event(JSONObject event) {
            if ("video".equals(event.optString("event"))) stream.receive(event);
          }
          public void motion(long conn, byte[] bytes) {}
        };
        engine.call("connect", Wire.obj("address","10.0.2.2:"+info.getInt("port"),
            "owner",java.util.UUID.randomUUID().toString(),"ticket",args.getString("videoKey"),
            "fingerprint",args.getString("fingerprint"),"timeout",5000));
      }
      Bitmap jpeg = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888);
      jpeg.eraseColor(android.graphics.Color.MAGENTA);
      ByteArrayOutputStream jpegBytes = new ByteArrayOutputStream();
      jpeg.compress(Bitmap.CompressFormat.JPEG, 80, jpegBytes);
      jpeg.recycle();
      player[0].render(new VideoWire.Frame(jpegBytes.toByteArray(), 320, 240, false, true));
      if (player[0].needKey || player[0].needsKeyFrame(null))
        throw new AssertionError("JPEG compatibility stream must not request IDR");
      VideoWire.Frame firstKey = null;
      boolean hd = args.containsKey("videoHd");
      long firstAt = 0;
      long deadline = SystemClock.elapsedRealtime()+15000;
      for (int i = 0; i < 100; i++) {
        if(SystemClock.elapsedRealtime()>deadline)throw new AssertionError("Video timed out at frame "+i);
        VideoWire.Frame frame = quic ? stream.next() : connection.next();
        if (frame.heartbeat) {
          i--;
          continue;
        }
        if (!frame.h264 || frame.width != (hd ? 1280 : 320) || frame.height != (hd ? 720 : 240))
          throw new AssertionError("Unexpected fixture frame");
        if(i==0)firstAt=SystemClock.elapsedRealtime();
        if (firstKey == null && frame.key) firstKey = frame;
        player[0].render(frame);
        if (i == 0)
          player[0].decoder.setOnFrameRenderedListener(
              (codec, pts, time) -> {
                rendered.incrementAndGet();
                latencies.add((System.nanoTime() / 1000 - pts) / 1000);
              },
              new Handler(Looper.getMainLooper()));
      }
      long inputMs = SystemClock.elapsedRealtime()-firstAt;
      Thread.sleep(200);
      Bitmap[] bitmap = new Bitmap[1];
      test.runOnMainSync(() -> bitmap[0] = view[0].getBitmap(320, 240));
      if (player[0].renderedFrames < 45 || bitmap[0] == null)
        throw new AssertionError(
            "Not enough displayed frames: "
                + player[0].renderedFrames
                + ", decoder callbacks="
                + rendered.get());
      int first = bitmap[0].getPixel(20, 20), other = bitmap[0].getPixel(200, 120);
      bitmap[0].recycle();
      if (first == other) throw new AssertionError("Synthetic picture was not rendered");
      java.util.ArrayList<Long> samples = new java.util.ArrayList<>(latencies);
      java.util.Collections.sort(samples);
      String result =
          "PASS: Node to Android " + (quic ? "QUIC" : "AES-GCM") + " stream, H.264 MediaCodec decoder, "
              + player[0].renderedFrames
              + " displayed frames in "
              + (System.currentTimeMillis() - start)
              + " ms; synthetic picture verified; 99 frame intervals in " + inputMs + " ms"
              + (samples.isEmpty() ? "" : "; codec input to render callback p50/p95 ms "
                  + samples.get(samples.size()/2) + "/" + samples.get(samples.size()*95/100));
      if (connection != null) connection.close();
      if (engine != null) engine.close();
      String roundtrip = result
          + "; Android Surface encoder/decoder roundtrip displayed "
          + VideoEncoderProbe.run(player[0])
          + " frames";
      if (firstKey == null) throw new AssertionError("Missing fixture IDR");
      player[0].stopDecoder();
      test.waitForIdleSync();
      long before = player[0].renderedFrames;
      player[0].render(firstKey);
      // No second packet (including a heartbeat) may be needed to present this IDR.
      end = System.currentTimeMillis() + 1000;
      while (player[0].renderedFrames == before && System.currentTimeMillis() < end) Thread.sleep(5);
      if (player[0].renderedFrames == before)
        throw new AssertionError("A single H264 frame must display while the network is idle");
      VideoWire.Frame heartbeat = new VideoWire.Frame(new byte[0], 1, 1, false, false);
      heartbeat.heartbeat = true;
      end = System.currentTimeMillis() + 2000;
      while (player[0].renderedFrames == before && System.currentTimeMillis() < end) {
        Thread.sleep(50);
        player[0].render(heartbeat);
      }
      if (player[0].renderedFrames == before)
        throw new AssertionError("A static H264 frame must display with only heartbeats afterward");
      if (player[0].width != firstKey.width || player[0].height != firstKey.height || !player[0].receivingH264)
        throw new AssertionError("Heartbeat must preserve video dimensions and codec");
      player[0].render(new VideoWire.Frame(jpegBytes.toByteArray(), 320, 240, false, true));
      if (player[0].decoder != null || player[0].needsKeyFrame(null))
        throw new AssertionError("H264 to JPEG fallback must release codec and stop IDR requests");
      return roundtrip + "; pre-existing Surface, JPEG fallback, idle-network single-frame presentation and transient keepalive pressure verified";
    } finally {
      player[0].close();
      player[0].stopDecoder();
      if (player[0].surface != null) player[0].surface.release();
    }
  }
}
