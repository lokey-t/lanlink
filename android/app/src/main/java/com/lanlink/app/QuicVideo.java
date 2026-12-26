package com.lanlink.app;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/** Native DATAGRAM fragmentation with a bounded decoder reference chain. */
final class QuicVideo implements VideoTransport {
  final QuicManager manager;final long conn,channel;
  final ArrayBlockingQueue<VideoWire.Frame> frames=new ArrayBlockingQueue<>(8);
  final AtomicInteger inflight=new AtomicInteger();volatile long queued;
  boolean parity;
  private volatile long drainedAt = -1000;
  volatile boolean closed,needKey=true;long last=-1,queueAt,keyAt;int queueBytes;
  volatile Runnable onNeedKey;
  // Sample on the existing one-second keepalive. A valid IDR can clear needKey
  // before a poll even if every intervening delta frame was lost.
  private int recoveryRequests, keyFrames, slowWindows, sparseWindows;
  private int lossHistory, healthyFrames, healthyAge;
  boolean variableCadence;
  volatile boolean sawAvc;
  volatile long acceptedAvc;
  private boolean sequenceGap;
  synchronized boolean stalled(long presented, int received, boolean decoderWaiting){
    // ScreenCaptureKit repeats an idle screen at about 2 fps. Only a
    // broken reference chain is evidence of trouble on that source.
    boolean recovering = sequenceGap || recoveryRequests > 0 || decoderWaiting ||
        !variableCadence && keyFrames > 0 && keyFrames == received;
    boolean sparse = presented < 6 && received < 6;
    // A new IDR can make every other second look healthy. Compare against
    // recent delivery on this session, and require actual reference loss.
    // Slow rendering alone cannot be fixed by switching transports.
    if (variableCadence || ++healthyAge > 5) {
      healthyFrames = lossHistory = 0;
    }
    if (!variableCadence && !recovering && received >= 24) {
      healthyFrames = received;
      healthyAge = 0;
    }
    boolean dip = (sequenceGap || recoveryRequests > 0) && received * 2 < healthyFrames &&
        presented * 2 < healthyFrames;
    lossHistory = ((lossHistory << 1) | (dip ? 1 : 0)) & 31;
    recoveryRequests = keyFrames = 0;
    sequenceGap = false;
    slowWindows = recovering && sparse ? slowWindows + 1 : 0;
    // Some senders stop deltas locally after a drop. No sequence gap reaches
    // us in that case. Do not count heartbeat-only periods on a static desktop.
    sparseWindows = !variableCadence && sparse && received > 0 ? sparseWindows + 1 : 0;
    return slowWindows >= 2 || sparseWindows >= 3 || Integer.bitCount(lossHistory) >= 3;
  }
  QuicVideo(QuicManager manager,long conn,long channel){this.manager=manager;this.conn=conn;this.channel=channel;}
  public void ready()throws Exception{if(closed)throw new IOException("QUIC 串流已关闭");}
  void observeQueue(long bytes) {
    queued = Math.max(0, bytes);
    if (bytes == 0) drainedAt = android.os.SystemClock.elapsedRealtime();
  }
  public long queued(){
    // A short burst in the native queue is normal while a picture is split.
    long bytes=queued;
    return bytes < 64*1024 && android.os.SystemClock.elapsedRealtime()-drainedAt<150 ? 0 : bytes;
  }
  void sendFailed() {
    if (!closed && onNeedKey != null) onNeedKey.run();
  }
  public boolean needsKey(){return needKey;}
  public void keyCallback(Runnable callback){onNeedKey=callback;}
  void key(){long now=System.currentTimeMillis();if(now-keyAt>500){keyAt=now;recoveryRequests++;Runnable callback=onNeedKey;if(callback!=null)callback.run();}}
  private ByteBuffer held;
  private long heldSeq, heldAt;
  private ScheduledFuture<?> gapTimer;
  volatile long reordered, gapTimeouts;
  private void cancelGap() {
    if (gapTimer != null) gapTimer.cancel(false);
    gapTimer=null;
    held=null;
  }
  synchronized void expireGap(long seq) {
    if (closed || held==null || heldSeq!=seq) return;
    last=heldSeq;
    cancelGap();
    gapTimeouts++;
    sequenceGap=needKey=true;
    key();
  }
  synchronized void receive(JSONObject event) {
    try {
      if (closed) return;
      byte[] bytes=event.opt("bytes") instanceof byte[]?(byte[])event.opt("bytes"):QuicManager.decode(event);
      receive(event.getLong("sequence"), bytes, 0, bytes.length);
    } catch(Exception ignored){cancelGap();needKey=true;key();}
  }
  synchronized void receive(long seq, byte[] batch, int offset, int length) {
    try {
      if(closed || seq<=last || length<16 || length>VideoWire.MAX || held!=null && seq==heldSeq)return;
      if (offset < 0 || offset > batch.length - length) return;
      // waitMedia hands off a new immutable batch. A small picture should
      // never pin a large unrelated event in the reorder or decoder queue.
      ByteBuffer bytes = batch.length > 2 * length + 256
          ? ByteBuffer.wrap(Arrays.copyOfRange(batch, offset, offset + length))
          : ByteBuffer.wrap(batch, offset, length);
      int start = bytes.position();
      int codec = bytes.get(start), key = bytes.get(start + 1);
      int w=bytes.getShort(start+2)&65535, h=bytes.getShort(start+4)&65535;
      if(codec<1 || codec>3 || w<1 || h<1 || w>4096 || h>4096 || (long)w*h>8388608)return;
      long at=android.os.SystemClock.elapsedRealtime();
      if(codec==3 && bytes.get(start+6)==2){deliver(bytes,at);return;}
      if(held!=null) {
        if(seq==last+1) {
          ByteBuffer next=held;
          cancelGap();
          accept(seq,bytes,at);
          accept(heldSeq,next,heldAt);
          reordered++;
          return;
        }
        if(key==1 || codec==1)cancelGap();
        else expireGap(heldSeq);
      }
      if(last>=0 && !needKey && seq==last+2 && codec==2 && key==0) {
        held=bytes;
        heldSeq=seq;
        heldAt=at;
        if(manager!=null)gapTimer=manager.clock.schedule(()->expireGap(seq),4,TimeUnit.MILLISECONDS);
        return;
      }
      accept(seq,bytes,at);
    } catch(Exception ignored){cancelGap();needKey=true;key();}
  }
  private void accept(long seq,ByteBuffer bytes,long at) {
    if(last>=0&&seq!=last+1){sequenceGap=true;needKey=true;}
    last=seq;
    deliver(bytes,at);
  }
  private void deliver(ByteBuffer b,long at) {
    int codec=b.get()&255;
    boolean key=b.get()!=0;
    int width=b.getShort()&65535,height=b.getShort()&65535;
    int flags=b.getShort()&65535;
    long time=b.getLong();
    long pointer=0;
    if(codec==2 && (flags&256)!=0) {
      if(b.remaining()<=8){needKey=true;key();return;}
      pointer=b.getLong();
      int sw=(int)(pointer>>>16)&65535,sh=(int)pointer&65535;
      if(sw<2||sh<2||(pointer>>>48)>=sw||((pointer>>>32)&65535)>=sh)pointer=0;
    }
    if(codec!=3)sawAvc=codec==2;
    if(codec==2&&needKey&&!key){key();return;}
    VideoWire.Frame frame = new VideoWire.Frame(b.array(), b.position(), b.remaining(),
        width, height, codec == 2, key);
    frame.hevc=codec==2 && (flags&1024)!=0;
    frame.pointer=pointer;
    frame.time=time;
    frame.heartbeat=codec==3;
    if(frame.heartbeat&&!frames.isEmpty())return;if(!frame.heartbeat&&(!frame.h264||frame.key)){frames.clear();queueBytes=0;}
    long now=android.os.SystemClock.elapsedRealtime();if(frames.remainingCapacity()==0||queueBytes+frame.length>4*1024*1024||!frames.isEmpty()&&now-queueAt>150){frames.clear();queueBytes=0;needKey=true;if(frame.h264&&!frame.key){key();return;}}
    if(codec==2){acceptedAvc++;if(key)keyFrames++;}
    if(codec!=3)needKey=false;frame.queuedAt=at;if(frames.isEmpty())queueAt=at;frames.offer(frame);queueBytes+=frame.length;
  }
  public boolean send(VideoWire.Frame frame)throws Exception{
    if(closed || queued>128*1024 || inflight.get()>=4)return false;
    int size = 16 + frame.length;
    ByteBuffer packet = ByteBuffer.allocate(size);
    frame.putHeader(packet, parity && frame.h264 ? 1 : 0);
    byte[] bytes = packet.put(frame.data, frame.offset, frame.length).array();
    // Capture the size only. JNI has copied the array by the time sendVideo returns.
    inflight.incrementAndGet();
    manager.nativeEngine.sendVideo(conn,channel,bytes).whenComplete((result,error)->{
      inflight.decrementAndGet();
      if(error!=null)sendFailed();
      // The admission receipt includes this entire picture before the first
      // fragment was sent. Only earlier pictures are evidence of backlog.
      else observeQueue(result.optLong("queued") - size);
    });
    return true;
  }
  public VideoWire.Frame next() throws Exception {
    long until = android.os.SystemClock.elapsedRealtime()+5000;
    while (!closed && android.os.SystemClock.elapsedRealtime()<until) {
      VideoWire.Frame frame=frames.poll(100,TimeUnit.MILLISECONDS);
      if (frame==null) continue;
      synchronized (this) {
        queueBytes=Math.max(0,queueBytes-frame.length);
        queueAt=frames.isEmpty()?0:frames.peek().queuedAt;
        if (frame.h264 && android.os.SystemClock.elapsedRealtime()-frame.queuedAt>150) {
          frames.clear();
          queueBytes=0;
          needKey=true;
          key();
          continue;
        }
      }
      return frame;
    }
    if (closed) throw new IOException("QUIC 串流已关闭");
    throw new java.net.SocketTimeoutException("QUIC 等待画面超时");
  }
  public synchronized void close(){if(closed)return;closed=true;cancelGap();frames.clear();if(manager!=null)manager.videos.remove(conn+":"+channel,this);}
}
