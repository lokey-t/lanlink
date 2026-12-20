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
  MediaCodec decoder;
  private final Object codecLock = new Object();
  private Thread outputThread;
  int decoderWidth, decoderHeight;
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
            renderedFrames++;
          }
        });
    // A view restored/reparented before the player is attached may already own its texture.
    if (texture.isAvailable()) surface = new Surface(texture.getSurfaceTexture());
  }

  void start() {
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
          catch (RuntimeException failure) { stopDecoder(); }
        }
        try { Thread.sleep(4); } catch (InterruptedException stopped) { return; }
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
    synchronized (codecLock) { renderLocked(frame); }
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
      Bitmap bitmap = BitmapFactory.decodeByteArray(frame.data, 0, frame.data.length);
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
    if (decoder != null && (decoderWidth != width || decoderHeight != height)) stopDecoder();
    if (decoder == null) {
      if (!frame.key) return;
      MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
      format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, VideoWire.MAX);
      if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
      format.setInteger(MediaFormat.KEY_PRIORITY, 0);
      decoder = MediaCodec.createDecoderByType("video/avc");
      decoder.configure(format, target, null, 0);
      decoder.start();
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
    if (needKey && !frame.key) return;
    drainOutput();
    // A short Surface stall can fill the output queue. Drain while waiting
    // instead of resetting the decoder (and losing its references) after 10 ms.
    int index;
    long deadline=SystemClock.elapsedRealtime()+35;
    while((index=decoder.dequeueInputBuffer(2000))<0){
      drainOutput();
      if(SystemClock.elapsedRealtime()>=deadline)break;
    }
    if (index < 0) {
      stopDecoder();
      return;
    }
    ByteBuffer input = decoder.getInputBuffer(index);
    if (input == null || input.capacity() < frame.data.length) throw new IOException("视频帧超出解码器容量");
    input.clear();
    input.put(frame.data);
    decoder.queueInputBuffer(index, 0, frame.data.length, System.nanoTime() / 1000, 0);
    needKey = false;
    drainOutput();
  }

  void drainOutput() {
    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    int latest = -1;
    for (; ; ) {
      int output = decoder.dequeueOutputBuffer(info, 0);
      if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
      if (output < 0) break;
      if (latest >= 0) decoder.releaseOutputBuffer(latest, false);
      latest = output;
    }
    if (latest >= 0) decoder.releaseOutputBuffer(latest, true);
  }

  void stopDecoder() {
    synchronized (codecLock) { stopDecoderLocked(); }
  }

  private void stopDecoderLocked() {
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

  private static boolean supportsFastAvc() {
    try {
      MediaFormat format = MediaFormat.createVideoFormat("video/avc", 1920, 1080);
      format.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
      MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
      String name = list.findDecoderForFormat(format);
      if (name == null) return false;
      for (MediaCodecInfo info : list.getCodecInfos()) {
        if (info.getName().equals(name)) return info.isHardwareAccelerated();
      }
    } catch (RuntimeException ignored) {}
    return false;
  }

  void run() {
    boolean jpegOnly = false, legacy = false, h264Only = false;
    boolean fastAvc = supportsFastAvc();
    try {
      while (!closed) {
        final AtomicBoolean startupTimedOut = new AtomicBoolean();
        final AtomicBoolean switchToTcp = new AtomicBoolean();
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
            if(peer.fastPath==null&&peer.quicConn!=0&&System.currentTimeMillis()>rtcCooldown){
              try{long channel=new java.security.SecureRandom().nextInt()&0xffffffffL;if(channel==0)channel=1;rtc=LinkService.instance.quic.video(peer,channel);info=peer.request("videoOpen",new JSONObject(media.toString()).put("quic",channel));session=info.getString("id");if(info.optLong("quic")!=channel)throw new IOException("QUIC 串流协商失败");rtc.ready();}
              catch(Exception unavailable){if(rtc!=null)rtc.close();rtc=null;rtcCooldown=System.currentTimeMillis()+30000;if(session!=null){try{peer.request("videoStop",Wire.obj("id",session));}catch(Exception ignored){}session=null;}}
            }
            if(rtc==null && peer.fastPath==null && peer.info.optJSONObject("capabilities")!=null && peer.info.optJSONObject("capabilities").optInt("rtcVideo")==1 && System.currentTimeMillis()>rtcCooldown){
              try{RtcVideo stream=new RtcVideo(LinkService.instance);rtc=stream;info=peer.request("videoOpen",new JSONObject(media.toString()).put("rtc",stream.offer()));session=info.getString("id");stream.accept(info.getString("rtc"));rtc.ready();if(closed)throw new IOException("CONTROL_ENDED: 画面请求已取消");}
              catch(Exception unavailable){if(rtc!=null)rtc.close();rtc=null;rtcCooldown=System.currentTimeMillis()+30000;if(session!=null){try{peer.request("videoStop",Wire.obj("id",session));}catch(Exception ignored){}session=null;}if(closed)throw unavailable;}
            }
            if(rtc==null)info = peer.request("videoOpen", media);
            h264Only = info.optBoolean("h264Only");
            session = info.getString("id");
            if(rtc!=null) {
              final Wire videoPeer = peer;
              final String videoSession = session;
              final VideoTransport transport = rtc;
              transport.keyCallback(() -> {
                LinkService currentService = LinkService.instance;
                if (currentService != null) currentService.jobs.execute(() -> {
                  if (closed || rtc != transport) return;
                  try { videoPeer.request("videoKey", Wire.obj("id", videoSession)); }
                  catch (Exception ignored) {}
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
          final java.util.concurrent.ScheduledExecutorService keeper=java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
          final String keepSession=session;final Wire keepPeer=peer;final VideoWire keepConnection=connection;final VideoTransport keepRtc=rtc;
          final long connectedAt=SystemClock.elapsedRealtime(), initialFrames=renderedFrames;
          final java.util.concurrent.atomic.AtomicLong presentedAtPoll = new java.util.concurrent.atomic.AtomicLong(initialFrames);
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
              QuicVideo quic = keepRtc instanceof QuicVideo ? (QuicVideo)keepRtc : null;
              if(quic!=null && quic.sawAvc && surface!=null &&
                  quic.stalled(count,report.optInt("frames"),waiting || quic.needsKey())){
                // Keep control on QUIC. Reopen only the media stream on the
                // authenticated TCP path, without falling back to screenshots.
                switchToTcp.set(true);
                keepRtc.close();
                return;
              }
              long sent=SystemClock.elapsedRealtime();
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
            codecLabel=frame.h264?(rtc instanceof QuicVideo?"H.264 · QUIC":rtc!=null?"H.264 · WebRTC":"H.264 · TCP"):legacy?"截图兼容模式":"兼容串流";
            if (frame.h264 && surface != null) {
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
          if(switchToTcp.get()){
            rtcCooldown=System.currentTimeMillis()+30000;
            continue; // finally closes the old session; no reconnect backoff.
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
