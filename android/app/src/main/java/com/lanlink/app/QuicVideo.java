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
  volatile boolean closed,needKey=true;long last=-1,queueAt,keyAt;int queueBytes;
  volatile Runnable onNeedKey;
  // Sample on the existing one-second keepalive. A valid IDR can clear needKey
  // before a poll even if every intervening delta frame was lost.
  private int recoveryRequests, keyFrames, slowWindows, sparseWindows;
  private int lossHistory, healthyFrames, healthyAge;
  boolean variableCadence;
  volatile boolean sawAvc;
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
  public long queued(){return queued;}
  public boolean needsKey(){return needKey;}
  public void keyCallback(Runnable callback){onNeedKey=callback;}
  void key(){long now=System.currentTimeMillis();if(now-keyAt>500){keyAt=now;recoveryRequests++;Runnable callback=onNeedKey;if(callback!=null)callback.run();}}
  synchronized void receive(JSONObject event){try{if(closed)return;byte[] bytes=event.opt("bytes") instanceof byte[]?(byte[])event.opt("bytes"):QuicManager.decode(event);long seq=event.getLong("sequence");if(seq<=last||bytes.length<16)return;
    if(last>=0&&seq!=last+1){sequenceGap=true;needKey=true;}
    last=seq;ByteBuffer b=ByteBuffer.wrap(bytes);int codec=b.get()&255;boolean key=b.get()!=0;int width=b.getShort()&65535,height=b.getShort()&65535;b.getShort();long time=b.getLong();if(codec<1||codec>3||width<1||height<1||width>4096||height>4096||(long)width*height>8388608)return;
    if(codec!=3)sawAvc=codec==2;
    if(codec==2&&needKey&&!key){key();return;}VideoWire.Frame frame=new VideoWire.Frame(Arrays.copyOfRange(bytes,16,bytes.length),width,height,codec==2,key);frame.time=time;frame.heartbeat=codec==3;
    if(frame.heartbeat&&!frames.isEmpty())return;if(!frame.heartbeat&&(!frame.h264||frame.key)){frames.clear();queueBytes=0;}
    long now=android.os.SystemClock.elapsedRealtime();if(frames.remainingCapacity()==0||queueBytes+frame.data.length>4*1024*1024||!frames.isEmpty()&&now-queueAt>150){frames.clear();queueBytes=0;needKey=true;if(frame.h264&&!frame.key){key();return;}}
    if(codec==2&&key)keyFrames++;
    if(codec!=3)needKey=false;frame.queuedAt=now;if(frames.isEmpty())queueAt=now;frames.offer(frame);queueBytes+=frame.data.length;
  }catch(Exception ignored){needKey=true;key();}}
  public boolean send(VideoWire.Frame frame)throws Exception{if(closed||queued>128*1024||inflight.get()>=4)return false;byte[] bytes=ByteBuffer.allocate(16+frame.data.length).put((byte)(frame.heartbeat?3:frame.h264?2:1)).put((byte)(frame.key?1:0)).putShort((short)frame.width).putShort((short)frame.height).putShort((short)0).putLong(frame.time).put(frame.data).array();inflight.incrementAndGet();queued+=bytes.length;manager.nativeEngine.sendVideo(conn,channel,bytes).whenComplete((result,error)->{inflight.decrementAndGet();if(error!=null){needKey=true;key();}else queued=result.optLong("queued");});return true;}
  public VideoWire.Frame next()throws Exception{long until=android.os.SystemClock.elapsedRealtime()+5000;while(!closed&&android.os.SystemClock.elapsedRealtime()<until){VideoWire.Frame frame=frames.poll(100,TimeUnit.MILLISECONDS);if(frame==null)continue;synchronized(this){queueBytes=Math.max(0,queueBytes-frame.data.length);queueAt=frames.isEmpty()?0:frames.peek().queuedAt;if(frame.h264&&android.os.SystemClock.elapsedRealtime()-frame.queuedAt>150){frames.clear();queueBytes=0;needKey=true;key();continue;}}return frame;}throw new IOException("QUIC 等待画面超时");}
  public synchronized void close(){if(closed)return;closed=true;frames.clear();manager.videos.remove(conn+":"+channel,this);}
}
