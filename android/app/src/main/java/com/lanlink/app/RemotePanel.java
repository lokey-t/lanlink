package com.lanlink.app;

import android.view.SurfaceControl;
import java.io.*;

// A local color layer leaves display power, the digitizer and video capture running.
// It has no input channel. Never fall back to powering down the physical display.
final class RemotePanel implements LocalTouchMonitor.Listener {
  private final RemoteScreenDim brightness = new RemoteScreenDim();
  private SurfaceControl mask;
  private Process listener;
  private boolean dark;
  private long retryAfter;

  private void createMask() throws Exception {
    SurfaceControl.Builder builder = new SurfaceControl.Builder().setName("LanLink local curtain");
    builder.getClass().getMethod("setColorLayer").invoke(builder);
    SurfaceControl layer = builder.build();
    try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
      tx.getClass().getMethod("setSkipScreenshot", SurfaceControl.class, boolean.class)
          .invoke(tx, layer, true);
      tx.getClass().getMethod("setColor", SurfaceControl.class, float[].class)
          .invoke(tx, layer, new float[]{0,0,0});
      tx.setLayer(layer, Integer.MAX_VALUE).setVisibility(layer,false).apply();
      mask = layer;
    } finally {
      if (mask == null) layer.release();
    }
  }

  synchronized boolean supported() {
    if (android.os.SystemClock.uptimeMillis() < retryAfter) return false;
    try {
      if (!LocalTouchMonitor.supported()) throw new IOException();
      if (mask == null) createMask();
      return true;
    } catch (Exception | LinkageError error) {
      retryAfter = android.os.SystemClock.uptimeMillis() + 30000;
      return false;
    }
  }

  synchronized boolean dark() { return dark; }

  private boolean automatic;
  private long generation;

  synchronized void arm(){
    if(dark||automatic)return;
    if(android.os.SystemClock.uptimeMillis()<retryAfter)return;
    automatic=true;
    long ticket=++generation;
    long deadline=android.os.SystemClock.uptimeMillis()+5000;
    Thread pending=new Thread(()->{
      try{
        synchronized(this){
          if(ticket!=generation)return;
          monitorTouch();
          while(ticket==generation){
            long remaining=deadline-android.os.SystemClock.uptimeMillis();
            if(remaining<=0)break;
            wait(remaining);
          }
          if(ticket==generation)turnOff();
        }
      }catch(Exception|LinkageError error){
        synchronized(this){if(ticket==generation)restore();}
      }
    },"lanlink-panel-delay");
    pending.setDaemon(true);
    pending.start();
  }

  synchronized void cancelAutomatic(){if(automatic)restore();}

  synchronized void toggle() throws IOException {
    if(dark){restore();return;}
    cancelAutomatic();
    try {
      monitorTouch();
      turnOff();
    }catch(Exception|LinkageError error){
      restore();
      throw new IOException("当前手机不支持关闭屏幕亮度",error);
    }
  }

  private void monitorTouch() throws Exception {
      if(!supported())throw new IOException("No local touch monitor");
      listener=LocalTouchMonitor.start(this);
  }

  private void turnOff() throws Exception {
      if(listener==null||!listener.isAlive())throw new IOException();
      try(SurfaceControl.Transaction tx=new SurfaceControl.Transaction()){
        tx.setVisibility(mask,true).apply();
        dark=true;
        brightness.blackout();
      }
  }

  @Override public synchronized void onMonitorStopped(Process source, boolean touched) {
    if (listener != source) return;
    if (touched) finishCycle();
    else restore();
  }

  private void finishCycle(){
    brightness.close();
    generation++;
    automatic=false;
    notifyAll();
    LocalTouchMonitor.stop(this,listener);
    listener=null;
    if(dark && mask!=null){
      try(SurfaceControl.Transaction tx=new SurfaceControl.Transaction()){
        tx.setVisibility(mask,false).apply();
      }catch(RuntimeException error){
        mask.release();mask=null;
      }
    }
    dark=false;
  }

  synchronized void restore(){
    finishCycle();
    if(mask!=null){mask.release();mask=null;}
  }
}
