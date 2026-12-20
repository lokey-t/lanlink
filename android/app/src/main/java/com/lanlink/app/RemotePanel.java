package com.lanlink.app;

import android.view.SurfaceControl;
import java.io.*;

// A local color layer leaves display power, the digitizer and video capture running.
// It has no input channel. Never fall back to powering down the physical display.
final class RemotePanel {
  private final RemoteScreenDim brightness = new RemoteScreenDim();
  private SurfaceControl mask;
  private Process listener;
  private String touchPath;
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
      if (touchPath == null) touchPath = RemoteScreenDim.touchscreen();
      if (touchPath == null) throw new IOException();
      if (mask == null) createMask();
      return true;
    } catch (Exception | LinkageError error) {
      touchPath = null;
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
        synchronized(this){if(ticket==generation)monitorFailed();}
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
      monitorFailed();
      throw new IOException("当前手机不支持关闭屏幕亮度",error);
    }
  }

  private void monitorTouch() throws Exception {
      if(!supported())throw new IOException("No local touch monitor");
      Process worker=new ProcessBuilder("/system/bin/getevent","-l",touchPath).redirectError(new File("/dev/null")).start();
      listener=worker;
      Thread monitor=new Thread(()->watch(worker),"lanlink-panel-touch");
      monitor.setDaemon(true);monitor.start();
  }

  private void turnOff() throws Exception {
      if(listener==null||!listener.isAlive())throw new IOException();
      try(SurfaceControl.Transaction tx=new SurfaceControl.Transaction()){
        tx.setVisibility(mask,true).apply();
        dark=true;
        brightness.blackout();
      }
  }

  private void watch(Process worker){
    try(BufferedReader reader=new BufferedReader(new InputStreamReader(worker.getInputStream()))){
      for(String line;(line=reader.readLine())!=null;){
        if(!RemoteScreenDim.isTouch(line))continue;
        // Handle a real touch before closing the pipe. Some devices terminate
        // getevent immediately on close, even though the touch was valid.
        synchronized(this){if(listener==worker)finishCycle();}
        return;
      }
    }catch(IOException ignored){
    }finally{
      synchronized(this){if(listener==worker)monitorFailed();}
      worker.destroy();
    }
  }

  private void monitorFailed(){
    touchPath=null;
    restore();
  }

  private void finishCycle(){
    brightness.close();
    generation++;
    automatic=false;
    notifyAll();
    Process previous=listener;
    listener=null;
    if(previous!=null)previous.destroy();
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
