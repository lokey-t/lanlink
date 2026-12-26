package com.lanlink.app;

import android.graphics.*;
import android.media.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** Native MediaCodec Surface decoder, with JPEG and legacy-peer compatibility. */
final class VideoPlayer implements AutoCloseable {
  final AdaptiveVideo.Feedback feedback = new AdaptiveVideo.Feedback();
  volatile int bitrate = 4000000;
  Wire peer;
  final String peerId;
  boolean requireControl;
  final TextureView texture;
  final ImageView image;
  final TextView status;
  final Handler main = new Handler(Looper.getMainLooper());
  final AtomicBoolean painting = new AtomicBoolean();
  volatile boolean closed;
  volatile Surface surface;
  volatile VideoWire connection;
  volatile VideoTransport rtc;long rtcCooldown;
  private volatile StreamAudio.Player playerAudio;
  private String playerAudioKey;
  private volatile boolean audioPermissionNeeded;
  volatile int width, height;
  volatile long renderedFrames;
  volatile long submittedFrames, decodedFrames;
  MediaCodec decoder;
  private final Object codecLock = new Object();
  private final MediaCodec.BufferInfo outputInfo = new MediaCodec.BufferInfo();
  private Thread outputThread;
  private volatile long renderedPointer;
  private final android.util.LongSparseArray<Long> pointers = new android.util.LongSparseArray<>();
  private final Samples arrivalToCodec = new Samples(), decodeTime = new Samples();

  private static final class Samples {
    final long[] values = new long[256];
    int size;
    synchronized void add(long us) {
      if (size < values.length && us >= 0) values[size++] = us;
    }
    synchronized long p95() {
      if (size == 0) return 0;
      java.util.Arrays.sort(values,0,size);
      long result = values[(size*95-1)/100];
      size = 0;
      return result;
    }
  }
  int decoderWidth, decoderHeight;
  private boolean adaptiveAvc, disableAdaptiveAvc, decoderHevc;
  private volatile boolean tryHevc;
  private int displayHz;
  volatile long decoderStarts, adaptiveResizes, inputTimeouts;
  volatile boolean needKey = true;
  volatile boolean receivingH264;
  volatile String session;
  volatile String codecLabel="";
  long fpsAt,fpsFrames;
  final Runnable metrics=new Runnable(){public void run(){if(closed)return;long now=SystemClock.elapsedRealtime();if(fpsAt!=0&&!codecLabel.isEmpty())status.setText(codecLabel+" · "+Math.round((renderedFrames-fpsFrames)*1000f/Math.max(1,now-fpsAt))+" fps · "+String.format(java.util.Locale.ROOT,"%.1f Mbps",bitrate/1000000.0)+(audioPermissionNeeded?" · "+Language.t("请在被控设备授权共享系统声音"):""));fpsAt=now;fpsFrames=renderedFrames;main.postDelayed(this,1000);}};
  VideoViewport viewport;
  boolean legacyViewing;

  VideoPlayer(Wire peer, TextureView texture, ImageView image, TextView status) {
    this.peer = peer;
    peerId = peer.id;
    this.texture = texture;
    this.image = image;
    this.status = status;
    texture.setSurfaceTextureListener(
        new TextureView.SurfaceTextureListener() {
          public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) {
            surface = new Surface(t);
          }

          public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) {
            fit();
          }

          public boolean onSurfaceTextureDestroyed(SurfaceTexture t) {
            close();
            return true;
          }

          public void onSurfaceTextureUpdated(SurfaceTexture t) {
            if (!closed && viewport != null) {
              LinkService service = LinkService.instance;
              viewport.displayPointer(service != null && peerId.equals(service.active) ? renderedPointer : 0);
            }
            renderedFrames++;
          }
        });
    // A view restored/reparented before the player is attached may already own its texture.
    if (texture.isAvailable()) surface = new Surface(texture.getSurfaceTexture());
  }

  void start() {
    Display display = texture.getDisplay();
    displayHz = display == null ? 60 : Math.round(display.getRefreshRate());
    main.post(metrics);
    new Thread(this::run, "lanlink-video-player").start();
  }

  private void startOutput() {
    if (outputThread != null || closed) return;
    // Codec output can arrive after queueInputBuffer returns. Drain independently
    // of the network so the final image never waits for another frame/heartbeat.
    outputThread = new Thread(() -> {
      while (!closed) {
        synchronized (codecLock) {
          try { if (decoder != null) drainOutput(); }
          catch (RuntimeException failure) {
            if (adaptiveAvc) disableAdaptiveAvc = true;
            stopDecoder();
          }
          try {
            // No pending PTS means there is nothing to drain. The next
            // submission wakes us immediately, even on a static desktop.
            if (!closed) codecLock.wait(pointers.size() == 0 ? 250 : 4);
          } catch (InterruptedException stopped) { return; }
        }
      }
    }, "lanlink-video-output");
    outputThread.start();
  }

  void fit() {
    if (viewport != null) {
      viewport.fit(width, height);
      return;
    }
    int w = texture.getWidth(), h = texture.getHeight();
    if (width < 1 || height < 1 || w < 1 || h < 1) return;
    float scale = Math.min((float) w / width, (float) h / height);
    Matrix matrix = new Matrix();
    matrix.setScale(width * scale / w, height * scale / h, w / 2f, h / 2f);
    texture.setTransform(matrix);
  }

  void render(VideoWire.Frame frame) throws Exception {
    synchronized (codecLock) {
      try {
        renderLocked(frame);
      } catch (MediaCodec.CodecException failure) {
        if (!adaptiveAvc || !frame.key || frame.heartbeat) throw failure;
        // A device can advertise adaptive playback but reject a new SPS.
        // Retry the same independent frame with a fixed-size decoder.
        disableAdaptiveAvc = true;
        stopDecoderLocked();
        renderLocked(frame);
      }
    }
  }

  private void startDecoder(Surface target, boolean tryAdaptive) throws IOException {
    String mime = decoderHevc ? "video/hevc" : "video/avc";
    MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
    format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, VideoWire.MAX);
    if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
    format.setInteger(MediaFormat.KEY_PRIORITY, 0);
    decoder = MediaCodec.createDecoderByType(mime);
    try {
      if (tryAdaptive) {
        MediaCodecInfo.CodecCapabilities caps = decoder.getCodecInfo().getCapabilitiesForType(mime);
        if (caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_AdaptivePlayback)
            && caps.getVideoCapabilities().isSizeSupported(1920,1080)) {
          format.setInteger(MediaFormat.KEY_MAX_WIDTH,1920);
          format.setInteger(MediaFormat.KEY_MAX_HEIGHT,1080);
          adaptiveAvc = true;
        }
      }
      decoder.configure(format, target, null, 0);
      decoder.start();
      decoderStarts++;
    } catch (RuntimeException failure) {
      stopDecoderLocked();
      if (!tryAdaptive) throw failure;
      disableAdaptiveAvc = true;
      startDecoder(target,false);
    }
  }

  private void renderLocked(VideoWire.Frame frame) throws Exception {
    if (frame.heartbeat) {
      // Static desktops can stop producing image frames while the final codec output is pending.
      if (decoder != null) drainOutput();
      return;
    }
    width = frame.width;
    height = frame.height;
    if (!frame.h264) {
      receivingH264 = false;
      stopDecoder();
      needKey = false;
      if (!painting.compareAndSet(false, true)) return;
      Bitmap bitmap = BitmapFactory.decodeByteArray(frame.data, frame.offset, frame.length);
      main.post(
          () -> {
            try {
              if (!closed && bitmap != null) {
                image.setVisibility(View.VISIBLE);
                image.setImageBitmap(bitmap);
                fit();
                renderedFrames++;
              } else if (bitmap != null) bitmap.recycle();
            } finally {
              painting.set(false);
            }
          });
      return;
    }
    receivingH264 = true;
    Surface target = surface;
    if (target == null) return;
    if (frame.hevc && !tryHevc) throw new IOException("未协商的 HEVC 画面");
    if (frame.hevc != decoderHevc) {
      if (!frame.key) { needKey = true; return; }
      stopDecoderLocked();
      decoderHevc = frame.hevc;
    }
    if (decoder != null && (decoderWidth != width || decoderHeight != height)) {
      // The Windows encoder includes SPS/PPS and IDR in a single access unit.
      // Avoid stopping input long enough for the 150 ms QUIC queue to expire.
      if (adaptiveAvc && frame.key && width <= 1920 && height <= 1080) {
        decoderWidth = width;
        decoderHeight = height;
        adaptiveResizes++;
        main.post(() -> { if (!closed) fit(); });
      } else stopDecoderLocked();
    }
    if (decoder == null) {
      if (!frame.key) return;
      startDecoder(target, !disableAdaptiveAvc && rtc instanceof QuicVideo &&
          "win32".equals(peer.info.optString("platform")) && width <= 1920 && height <= 1080);
      startOutput();
      decoderWidth = width;
      decoderHeight = height;
      needKey = true;
      main.post(
          () -> {
            if (!closed) {
              image.setVisibility(View.INVISIBLE);
              fit();
            }
          });
    }
    drainOutput();
    if (needKey && !frame.key) return;
    // A short Surface stall can fill the output queue. Drain while waiting
    // instead of resetting the decoder (and losing its references) after 10 ms.
    int index;
    long deadline=SystemClock.elapsedRealtime()+35;
    while((index=decoder.dequeueInputBuffer(2000))<0){
      drainOutput();
      if(SystemClock.elapsedRealtime()>=deadline)break;
    }
    if (index < 0) {
      inputTimeouts++;
      VideoTransport transport = rtc;
      if (adaptiveAvc && transport instanceof QuicVideo) {
        // A short Surface backlog lost this reference. Stopping MediaCodec
        // here can block the player and its output lock for seconds. Resume
        // on an independent access unit. The Windows watchdog still rebuilds
        // the decoder if input arrives but output does not recover.
        needKey = true;
        Runnable request = ((QuicVideo)transport).onNeedKey;
        if (request != null) request.run();
      } else stopDecoderLocked();
      return;
    }
    ByteBuffer input = decoder.getInputBuffer(index);
    if (input == null || input.capacity() < frame.length) throw new IOException("视频帧超出解码器容量");
    input.clear();
    input.put(frame.data, frame.offset, frame.length);
    long pts = System.nanoTime()/1000;
    if (frame.queuedAt > 0) arrivalToCodec.add((SystemClock.elapsedRealtime()-frame.queuedAt)*1000);
    if (pointers.size() >= 32) pointers.removeAt(0);
    pointers.put(pts,frame.pointer);
    decoder.queueInputBuffer(index, 0, frame.length, pts, 0);
    submittedFrames++;
    needKey = false;
    drainOutput();
    if (pointers.size() != 0) codecLock.notifyAll();
  }

  void drainOutput() {
    MediaCodec.BufferInfo info = outputInfo;
    int latest = -1;
    long pointer = 0;
    for (; ; ) {
      int output = decoder.dequeueOutputBuffer(info, 0);
      if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
      if (output < 0) break;
      if (latest >= 0) decoder.releaseOutputBuffer(latest, false);
      latest = output;
      long pts = info.presentationTimeUs;
      int position = pointers.indexOfKey(pts);
      pointer = position < 0 ? 0 : pointers.valueAt(position);
      if (position >= 0) {
        decodeTime.add(System.nanoTime()/1000-pts);
        pointers.removeAt(position);
      }
    }
    if (latest >= 0) {
      renderedPointer = pointer;
      decoder.releaseOutputBuffer(latest, true);
      decodedFrames++;
    }
  }

  void stopDecoder() {
    synchronized (codecLock) { stopDecoderLocked(); }
  }

  private void stopDecoderLocked() {
    pointers.clear();
    renderedPointer = 0;
    if (viewport != null) main.post(() -> { if (renderedPointer == 0) viewport.displayPointer(0); });
    adaptiveAvc = false;
    if (decoder == null) return;
    try {
      decoder.stop();
    } catch (Exception ignored) {
    }
    decoder.release();
    decoder = null;
    needKey = true;
  }

  boolean needsKeyFrame(VideoTransport transport) {
    // Waiting for the first image is normal encoder startup; JPEG never needs an IDR.
    return receivingH264 && (needKey || transport != null && transport.needsKey());
  }

  static void keepaliveFailed(Throwable error, VideoWire connection, VideoTransport transport) {
    // Local QUIC admission pressure is transient; the next scheduled keepalive can retry.
    if (QuicNative.isBusy(error)) return;
    if (connection != null) connection.close();
    if (transport != null) transport.close();
  }

  private static boolean supportsFastAvc() { return hardwareDecoder("video/avc",60); }
  private static boolean hardwareDecoder(String mime,int fps) {
    try {
      MediaFormat format = MediaFormat.createVideoFormat(mime, 1920, 1080);
      format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
      MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
      String name = list.findDecoderForFormat(format);
      if (name == null) return false;
      for (MediaCodecInfo info : list.getCodecInfos()) {
        if (info.getName().equals(name)) return info.isHardwareAccelerated() &&
            info.getCapabilitiesForType(mime).getVideoCapabilities().areSizeAndRateSupported(1920,1080,fps);
      }
    } catch (RuntimeException ignored) {}
    return false;
  }

  void run() {
    boolean jpegOnly = false, legacy = false, h264Only = false;
    boolean fastAvc = supportsFastAvc();
    boolean advanced = true;
    int failedRepairs = 0;
    long lastRepair = 0;
    boolean retryQuic = false;
    try {
      while (!closed) {
        if (retryQuic && failedRepairs > 2) {
          Thread.sleep(1500);
          if (closed) break;
        }
        final AtomicBoolean startupTimedOut = new AtomicBoolean();
        final AtomicBoolean reopenVideo = new AtomicBoolean();
        final AtomicBoolean resetDecoder = new AtomicBoolean();
        final AtomicBoolean requestingKey = new AtomicBoolean();
        final java.util.concurrent.atomic.AtomicLong keyAt = new java.util.concurrent.atomic.AtomicLong(-1000);
        try {
          LinkService service = LinkService.instance;
          if (requireControl) {
            if (service == null || !peerId.equals(service.active)) {
              Thread.sleep(500);
              continue;
            }
            peer = service.peer(peerId);
            service.beginViewing(peerId);
          }
          if (!legacy && connection == null && rtc==null) {
            JSONObject info=null;
            boolean recoveringVideo = System.currentTimeMillis() < rtcCooldown;
            int maxFps = !jpegOnly && fastAvc && !recoveringVideo ? 60 : 30;
            // A hardware decoder that reaches 60 fps also takes the wider bitrate range.
            JSONObject media = Wire.obj("h264", !jpegOnly, "audio", 1, "audioRouting", 1, "maxFps", maxFps, "maxBitrate", maxFps == 60 ? 20_000_000 : AdaptiveVideo.LEGACY_RATE);
            if (retryQuic) media.put("resumeBitrate", Math.min(bitrate, AdaptiveVideo.LEGACY_RATE));
            if(peer.fastPath==null&&peer.quicConn!=0&&System.currentTimeMillis()>rtcCooldown){
              try {
                long channel = new java.security.SecureRandom().nextInt() & 0xffffffffL;
                if (channel == 0) channel = 1;
                rtc = peer.quic.video(peer,channel);
                JSONObject offer = new JSONObject(media.toString()).put("quic",channel);
                boolean macHost = "darwin".equals(peer.info.optString("platform"));
                if ((macHost || "win32".equals(peer.info.optString("platform"))) && !jpegOnly) {
                  if (macHost) offer.put("macFrames",1);
                  else offer.put("adaptiveIdle",1);
                  tryHevc = advanced && fastAvc && !recoveringVideo && hardwareDecoder("video/hevc",60);
                  if (tryHevc) offer.put("hevc",1);
                  if (advanced && maxFps==60) {
                    for (int hz : new int[]{120,90}) {
                      if (displayHz>=hz && hardwareDecoder("video/avc",hz) &&
                          (!tryHevc || hardwareDecoder("video/hevc",hz))) {
                        offer.put("fastHz",hz);
                        break;
                      }
                    }
                  }
                  if (viewport != null && requireControl) offer.put("localCursor",1);
                  if (peer.quic.info != null && peer.quic.info.optInt("videoRepair")==1) offer.put("videoRepair",1);
                }
                info = peer.request("videoOpen",offer);
                session = info.getString("id");
                if (info.optLong("quic") != channel) throw new IOException("QUIC 串流协商失败");
                rtc.ready();
              } catch (Exception unavailable) {
                if (rtc != null) rtc.close();
                rtc = null;
                if (retryQuic) throw unavailable;
                rtcCooldown = System.currentTimeMillis()+30000;
                if (session != null) {
                  try { peer.request("videoStop", Wire.obj("id",session)); } catch (Exception ignored) {}
                  session = null;
                }
              }
            }
            if(rtc==null && peer.fastPath==null && peer.info.optJSONObject("capabilities")!=null && peer.info.optJSONObject("capabilities").optInt("rtcVideo")==1 && System.currentTimeMillis()>rtcCooldown){
              try{RtcVideo stream=new RtcVideo(LinkService.instance);rtc=stream;info=peer.request("videoOpen",new JSONObject(media.toString()).put("rtc",stream.offer()));session=info.getString("id");stream.accept(info.getString("rtc"));rtc.ready();if(closed)throw new IOException("CONTROL_ENDED: 画面请求已取消");}
              catch(Exception unavailable){if(rtc!=null)rtc.close();rtc=null;rtcCooldown=System.currentTimeMillis()+30000;if(session!=null){try{peer.request("videoStop",Wire.obj("id",session));}catch(Exception ignored){}session=null;}if(closed)throw unavailable;}
            }
            if(rtc==null)info = peer.request("videoOpen", media);
            h264Only = info.optBoolean("h264Only");
            session = info.getString("id");
            retryQuic = false;
            if(rtc!=null) {
              final Wire videoPeer = peer;
              final String videoSession = session;
              final VideoTransport transport = rtc;
              transport.keyCallback(() -> {
                LinkService currentService = LinkService.instance;
                if (currentService != null) currentService.jobs.execute(() -> {
                  if (closed || rtc != transport || !requestingKey.compareAndSet(false,true)) return;
                  long now = SystemClock.elapsedRealtime();
                  if (now - keyAt.get() < 750) { requestingKey.set(false); return; }
                  keyAt.set(now);
                  try { videoPeer.request("videoKey", Wire.obj("id", videoSession)); }
                  catch (Exception ignored) {}
                  finally { requestingKey.set(false); }
                });
              });
            }
            if (closed) break;
            int usbPort = info.optInt("usbPort");
            if (rtc == null) {
            if (usbPort > 0 && usbPort <= 65535) {
              JSONObject route = new JSONObject(info.toString()).put("port", usbPort);
              try { connection = VideoWire.connect("127.0.0.1", route); }
              catch (Exception unavailable) {
                connection = VideoWire.connect(peer.socket.getInetAddress().getHostAddress(), info);
              }
            } else connection = VideoWire.connect(peer.socket.getInetAddress().getHostAddress(), info);
            }
            updateAudio(peer, session, info);
          }
          feedback.reset();
          final String keepSession=session;final Wire keepPeer=peer;final VideoWire keepConnection=connection;final VideoTransport keepRtc=rtc;
          final long connectedAt=SystemClock.elapsedRealtime(), initialFrames=renderedFrames;
          final QuicVideo quic = keepRtc instanceof QuicVideo ? (QuicVideo)keepRtc : null;
          final boolean windows = quic != null && "win32".equals(keepPeer.info.optString("platform"));
          final java.util.concurrent.ScheduledExecutorService keeper=java.util.concurrent.Executors.newScheduledThreadPool(windows ? 2 : 1);
          if (windows) {
            WindowsVideoRecovery recovery = new WindowsVideoRecovery(connectedAt,decodedFrames,initialFrames);
            keeper.scheduleWithFixedDelay(() -> {
              if (closed || quic.closed || rtc != quic || !keepSession.equals(session) ||
                  !quic.sawAvc || surface == null) return;
              switch (recovery.poll(SystemClock.elapsedRealtime(),quic.acceptedAvc,decodedFrames,renderedFrames)) {
                case DECODER:
                  // The player thread owns input, so the watchdog never
                  // blocks on MediaCodec while checking presentation.
                  resetDecoder.set(true);
                  break;
                case KEY:
                  if (quic.onNeedKey != null) quic.onNeedKey.run();
                  break;
                case REOPEN:
                  reopenVideo.set(true);
                  quic.close();
                  break;
                default: break;
              }
            },500,500,java.util.concurrent.TimeUnit.MILLISECONDS);
          }
          final java.util.concurrent.atomic.AtomicLong presentedAtPoll = new java.util.concurrent.atomic.AtomicLong(initialFrames);
          final java.util.concurrent.atomic.AtomicLong submittedAtPoll = new java.util.concurrent.atomic.AtomicLong(submittedFrames);
          final java.util.concurrent.atomic.AtomicLong decodedAtPoll = new java.util.concurrent.atomic.AtomicLong(decodedFrames);
          final boolean allowJpegFallback=!jpegOnly&&!h264Only;
          keeper.scheduleWithFixedDelay(()->{
            if(closed||keepSession==null||!keepSession.equals(session))return;
            if(allowJpegFallback&&renderedFrames==initialFrames&&SystemClock.elapsedRealtime()-connectedAt>=8000){startupTimedOut.set(true);if(keepConnection!=null)keepConnection.close();if(keepRtc!=null)keepRtc.close();return;}
            try {
              JSONObject report=feedback.report();
              boolean waiting=needsKeyFrame(keepRtc);
              long presented=renderedFrames;
              long count=presented-presentedAtPoll.getAndSet(presented);
              // A lost first IDR means no frame has reached render() yet.
              // Distinguish rejected AVC deltas from a quiet encoder startup.
              if (windows) {
                long inputs = submittedFrames, outputs = decodedFrames;
                report.put("presented",count)
                    .put("submitted",inputs-submittedAtPoll.getAndSet(inputs))
                    .put("decoded",outputs-decodedAtPoll.getAndSet(outputs))
                    .put("decoderStarts",decoderStarts).put("adaptiveResizes",adaptiveResizes)
                    .put("acceptedAvc",quic.acceptedAvc).put("inputTimeouts",inputTimeouts)
                    .put("arrivalToCodecP95Us",arrivalToCodec.p95()).put("decodeP95Us",decodeTime.p95())
                    .put("reordered",quic.reordered).put("gapTimeouts",quic.gapTimeouts);
              }
              int received = report.optInt("frames");
              if(quic!=null && quic.sawAvc && surface!=null &&
                  quic.stalled(count,received,waiting || quic.needsKey()) &&
                  (!windows || received >= 6 && count >= 6)){
                // Preserve recovery for alternating sequence gaps at moderate
                // FPS. The independent monitor handles sparse Windows output.
                reopenVideo.set(true);
                keepRtc.close();
                return;
              }
              long sent=SystemClock.elapsedRealtime();
              if (windows && (requestingKey.get() || sent-keyAt.get()<750)) {
                report.put("recovering",true);
                waiting=false;
              }
              JSONObject result=keepPeer.request("videoKeep",Wire.obj("id",keepSession,"feedback",report.put("needKey",waiting)));
              if(keepSession.equals(session)){
                feedback.rtt=SystemClock.elapsedRealtime()-sent;
                bitrate=result.optInt("bitrate",4000000);
                if(service!=null)service.updateViewerBulkRate(peerId,bitrate,feedback.rtt,report);
                updateAudio(keepPeer,keepSession,result);
              }
            }
            catch(Exception error){keepaliveFailed(error,keepConnection,keepRtc);}
          },1,1,java.util.concurrent.TimeUnit.SECONDS);
          try {
          long lastH264At = 0, undecodedSince = 0, lastPresented = renderedFrames;
          while (!closed) {
            VideoWire.Frame frame;
            if (legacy) {
              legacyViewing = true;
              JSONObject f = peer.request("screen", Wire.obj());
              frame =
                  new VideoWire.Frame(
                      Base64.getDecoder().decode(f.getString("data")),
                      f.getInt("width"),
                      f.getInt("height"),
                      false,
                      true);
            } else {
              frame =rtc!=null?rtc.next():connection.next();
              feedback.receive(frame);
            }
            if (frame.heartbeat) {
              render(frame);
              continue;
            }
            codecLabel=frame.h264?(rtc instanceof QuicVideo?(frame.hevc?"HEVC · QUIC":"H.264 · QUIC"):rtc!=null?"H.264 · WebRTC":"H.264 · TCP"):legacy?"截图兼容模式":"兼容串流";
            if (frame.h264 && windows && resetDecoder.getAndSet(false)) {
              synchronized (codecLock) {
                if (adaptiveAvc) disableAdaptiveAvc = true;
                stopDecoderLocked();
              }
              if (!frame.key && quic.onNeedKey != null) quic.onNeedKey.run();
            }
            if (frame.h264 && surface != null && !windows) {
              long now = SystemClock.elapsedRealtime(), presented = renderedFrames;
              if (presented != lastPresented || now - lastH264At >= 1500) undecodedSince = now;
              lastPresented = presented;
              lastH264At = now;
              if (now - undecodedSince >= 5000) throw new IOException("画面已中断，正在重新连接");
            } else {
              lastH264At = 0;
            }
            render(frame);
            if (legacy) Thread.sleep(50);
          }
          } finally {keeper.shutdownNow();}
        } catch (Exception error) {
          // Permission and ownership errors must stop playback, including during a codec change.
          String failureMessage=error.getMessage();
          if (failureMessage!=null && (failureMessage.startsWith("CONSENT_DENIED:") ||
              failureMessage.startsWith("CONTROL_ENDED:") || failureMessage.startsWith("CONTROL_CONFLICT:"))) {
            final String message=failureMessage.substring(failureMessage.indexOf(':')+1).trim();
            main.post(()->status.setText(message));
            closed=true;
            break;
          }
          if (advanced && tryHevc && rtc instanceof QuicVideo &&
              (decoderHevc || startupTimedOut.get()) &&
              (error instanceof MediaCodec.CodecException || error instanceof IOException ||
               startupTimedOut.get() || reopenVideo.get())) {
            advanced=false;
            tryHevc=false;
            retryQuic=true;
            continue;
          }
          if(reopenVideo.get() || rtc instanceof QuicVideo && peer.quicConn != 0 &&
              "win32".equals(peer.info.optString("platform")) && error instanceof java.net.SocketTimeoutException){
            // Change only the media channel. The existing control lease and
            // negotiated QUIC connection remain in place.
            long now = SystemClock.elapsedRealtime();
            failedRepairs = now-lastRepair > 30000 ? 1 : failedRepairs+1;
            lastRepair = now;
            retryQuic = true;
            if (failedRepairs <= 2) continue;
            main.post(() -> {if (!closed) status.setText(Language.t("画面已中断，正在重新连接"));});
            continue;
          }
          boolean retryStandardAvc = fastAvc
              && (startupTimedOut.get() || error instanceof MediaCodec.CodecException);
          if (retryStandardAvc) fastAvc = false;
          else if(rtc!=null)rtcCooldown=System.currentTimeMillis()+30000;
          String reason = startupTimedOut.get() ? "画面解码超时，正在切换兼容串流" : error.getMessage() == null ? "串流连接暂不可用" : error.getMessage();
          main.post(
              () -> {
                if (!closed)
                  status.setText(
                      reason
                          .replace("CONSENT_PENDING: ", "")
                          .replace("CONSENT_DENIED: ", "")
                          .replace("PERMISSION_REQUIRED: ", "")
                          .replace("CONTROL_CONFLICT: ", ""));
              });
          if (reason.startsWith("CONTROL_ENDED:")
              || reason.startsWith("CONTROL_CONFLICT:")
              || reason.startsWith("CONSENT_DENIED:")) {
            closed = true;
            break;
          }
          if (reason.startsWith("VIDEO_H264_REQUIRED:") || reason.contains("Root 投屏需要 H.264")) {
            h264Only = true;
            jpegOnly = false;
            legacy = false;
          } else if (!retryStandardAvc && !h264Only && reason.contains("不支持")) legacy = true;
          else if (!retryStandardAvc && !h264Only
              && (error instanceof MediaCodec.CodecException || reason.contains("解码")))
            jpegOnly = true;
        } finally {
          disconnect();
        }
        if (!closed) Thread.sleep(1500);
      }
    } catch (InterruptedException ignored) {
    } finally {
      disconnect();
      if (surface != null) surface.release();
    }
  }

  private synchronized void updateAudio(Wire source, String id, JSONObject result) {
    if (closed || id == null || !id.equals(session)) return;
    JSONObject audio = result.optJSONObject("audio");
    if (audio == null && !result.has("audioStatus")) return;
    audioPermissionNeeded = "permission-required".equals(result.optString("audioStatus"));
    String key = audio == null ? null : audio.optString("key");
    if (java.util.Objects.equals(key, playerAudioKey)) return;
    if (playerAudio != null) playerAudio.close();
    playerAudioKey = key;
    playerAudio = audio == null ? null : new StreamAudio.Player(source.socket.getInetAddress().getHostAddress(), audio);
  }

  void disconnect() {
    String videoId;
    synchronized (this) {
      videoId = session;
      session = null;
      if (playerAudio != null) playerAudio.close();
      playerAudio = null;
      playerAudioKey = null;
      audioPermissionNeeded = false;
    }
    codecLabel="";
    receivingH264=false;
    VideoTransport rtcOld=rtc;rtc=null;if(rtcOld!=null)rtcOld.close();
    VideoWire old = connection;
    connection = null;
    if (old != null) old.close();
    stopDecoder();
    if (legacyViewing) {
      legacyViewing = false;
      try {
        peer.request("screenStop", Wire.obj());
      } catch (Exception ignored) {
      }
    }
    if (videoId != null) {
      try {
        peer.request("videoStop", Wire.obj("id", videoId));
      } catch (Exception ignored) {
      }
    }
  }

  public void close() {
    closed = true;
    if (outputThread != null) outputThread.interrupt();
    main.removeCallbacks(metrics);
    if(rtc!=null)rtc.close();
    VideoWire old = connection;
    if (old != null) old.close();
  }
}
