package com.lanlink.app;

import android.os.Looper;
import java.lang.reflect.Method;
import org.json.JSONObject;

/** Run via app_process only on the disposable emulator, never on an attached phone. */
public final class RemoteToolsProbe {
  private static void displayState()throws Exception{
    // The logical screen stays interactive for remote input. Inspect the physical device state.
    Process check=new ProcessBuilder("dumpsys","display").start();
    try(java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(check.getInputStream()))){
      for(String line;(line=reader.readLine())!=null;){
        String field=line.trim();
        if(field.startsWith("DisplayDeviceInfo{")||field.startsWith("mState=")||field.startsWith("mCommittedState=")||field.startsWith("mScreenState=")){
          System.out.println(field.replaceAll(".*state (ON|OFF).*","Device state $1"));
        }
      }
    }
    check.waitFor();
  }

  public static void main(String[] args)throws Exception{
    if(!android.os.Build.HARDWARE.matches("ranchu|goldfish"))throw new IllegalStateException("emulator only");
    Looper.prepare();
    if(args.length==1 && ("curtain".equals(args[0])||"delayed".equals(args[0]))){
      RemotePanel panel=new RemotePanel();
      try{
        if("delayed".equals(args[0])){
          panel.arm();Thread.sleep(4500);
          if(panel.dark())throw new AssertionError("early");
          Thread.sleep(1100);
        } else panel.toggle();
        if(!panel.dark())throw new AssertionError("not dark");
        System.out.println("dark="+panel.dark());
        for(int i=0;i<100 && panel.dark();i++)Thread.sleep(100);
        if(panel.dark())throw new AssertionError("local touch did not restore");
        System.out.println("after touch dark="+panel.dark());
      }finally{panel.restore();}
      return;
    }
    if(args.length==1 && "game".equals(args[0])){
      System.out.println("gameActive="+ShellAgent.foregroundGame());
      return;
    }
    if(args.length==1 && ("auto".equals(args[0])||"touch".equals(args[0]))){
      RemotePanel panel=new RemotePanel();
      try{
        panel.arm();Thread.sleep(2000);panel.arm();Thread.sleep(2300);
        System.out.println("before deadline");displayState();
        Thread.sleep(1200);System.out.println("after deadline");displayState();
        if("touch".equals(args[0])){
          System.out.println("touch now");
          Thread.sleep(2400);
          System.out.println("after touch");displayState();
        }
        panel.cancelAutomatic();Thread.sleep(450);System.out.println("restore");displayState();
        panel.arm();Thread.sleep(500);panel.cancelAutomatic();Thread.sleep(5000);
        System.out.println("cancelled");displayState();
        panel.arm();Thread.sleep(5500);System.out.println("rearmed");displayState();
      }finally{panel.restore();}
      return;
    }
    Method init=ShellAgent.class.getDeclaredMethod("initializeInput");
    init.setAccessible(true);init.invoke(null);
    Method handle=ShellAgent.class.getDeclaredMethod("handle",JSONObject.class);
    handle.setAccessible(true);
    try{
      if(args.length==1 && "repeat".equals(args[0])){
        java.lang.reflect.Field field=ShellAgent.class.getDeclaredField("panel");
        field.setAccessible(true);
        RemotePanel panel=(RemotePanel)field.get(null);
        JSONObject click=new JSONObject().put("method","input").put("pointer",false).put("autoPanel",true);
        JSONObject button=new JSONObject().put("kind","button").put("button",0);
        java.lang.reflect.Field listener=RemotePanel.class.getDeclaredField("listener");
        listener.setAccessible(true);
        for(int cycle=1;cycle<=3;cycle++){
          if(!panel.supported())throw new AssertionError("disabled before cycle "+cycle);
          if(cycle==3){
            handle.invoke(null,new JSONObject().put("method","input").put("pointer",false).put("autoPanel",true)
                .put("args",new JSONObject().put("kind","navigation").put("action","home")));
          }else{
            for(boolean down:new boolean[]{true,false})handle.invoke(null,click.put("autoPanel",down).put("args",button.put("down",down)));
          }
          for(int i=0;i<70&&!panel.dark();i++)Thread.sleep(100);
          if(!panel.dark())throw new AssertionError("did not darken on cycle "+cycle);
          System.out.println("touch "+cycle);
          for(int i=0;i<100&&panel.dark();i++)Thread.sleep(100);
          if(panel.dark())throw new AssertionError("did not restore on cycle "+cycle);
          System.out.println("restored "+cycle);
          if(cycle==2){
            panel.arm();
            Process worker=null;
            for(int i=0;i<50 && worker==null;i++){
              Thread.sleep(20);
              synchronized(panel){worker=(Process)listener.get(panel);}
            }
            if(worker==null)throw new AssertionError("listener missing");
            worker.destroy();
            for(int i=0;i<50;i++){
              Thread.sleep(20);
              synchronized(panel){if(listener.get(panel)==null)break;}
            }
            synchronized(panel){if(listener.get(panel)!=null)throw new AssertionError("listener not detached");}
            System.out.println("listener interrupted");
          }
        }
        return;
      }
      if(args.length==1 && "session".equals(args[0])){
        java.lang.reflect.Field field=ShellAgent.class.getDeclaredField("panel");
        field.setAccessible(true);
        RemotePanel panel=(RemotePanel)field.get(null);
        JSONObject click=new JSONObject().put("method","input").put("pointer",false).put("autoPanel",true);
        JSONObject button=new JSONObject().put("kind","button").put("button",0);
        for(boolean down:new boolean[]{true,false})handle.invoke(null,click.put("args",button.put("down",down)));
        Thread.sleep(2500);
        handle.invoke(null,new JSONObject().put("method","heartbeat"));
        if(panel.dark())throw new AssertionError("early blackout");
        Thread.sleep(2800);
        if(!panel.dark())throw new AssertionError("auto blackout missing");
        System.out.println("auto dark");
        handle.invoke(null,new JSONObject().put("method","input").put("pointer",false)
            .put("args",new JSONObject().put("kind","navigation").put("action","home")));
        Thread.sleep(2600);
        if(!panel.dark())throw new AssertionError("remote input restored screen");
        JSONObject tool=new JSONObject().put("method","phone-tool");
        handle.invoke(null,tool.put("operation","restore-auto"));
        if(panel.dark())throw new AssertionError("keep bright did not restore");
        panel.arm();panel.cancelAutomatic();Thread.sleep(5200);
        if(panel.dark())throw new AssertionError("pending timer survived cancellation");
        handle.invoke(null,tool.put("operation","panel"));
        if(!panel.dark())throw new AssertionError("manual dark missing");
        handle.invoke(null,new JSONObject().put("method","release"));
        if(panel.dark())throw new AssertionError("release did not restore");
        System.out.println("session passed");
        return;
      }
      for(String operation:new String[]{"volume-up","volume-down","panel","panel","lock"}){
        try{
          handle.invoke(null,new JSONObject().put("method","phone-tool").put("operation",operation));
          System.out.println(operation+" OK");
        }catch(java.lang.reflect.InvocationTargetException e){
          e.getCause().printStackTrace();
          throw e;
        }
        Thread.sleep(450);
        if("panel".equals(operation))displayState();
      }
    }finally{handle.invoke(null,new JSONObject().put("method","release"));}
  }
}
