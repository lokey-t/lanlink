package com.lanlink.app;

import android.app.*;
import android.content.*;
import android.widget.Switch;
import java.lang.reflect.Method;
import java.util.*;
import org.json.JSONObject;

/** Disposable emulator only. No system battery settings or injection privileges are granted. */
final class KeepAliveProbe {
  static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }

  static String run(Instrumentation test,Activity activity,LinkService service)throws Exception {
    SharedPreferences prefs=service.getSharedPreferences("identity",0);
    String[] keys={KeepAlive.ENABLED,KeepAlive.LEGACY_BOOT,KeepAlive.RECOVERY,KeepAlive.SHUTDOWN_BOOT,KeepAlive.STOPPED};
    Map<String,?> saved=prefs.getAll();
    KeepAlive k=service.keepAlive;
    try(LoopbackDesktop desktop=new LoopbackDesktop(service)){
      desktop.attach();
      SharedPreferences.Editor reset=prefs.edit();
      for(String key:keys)reset.remove(key);
      reset.putBoolean(KeepAlive.LEGACY_BOOT,false).commit();
      check(!k.choice(KeepAlive.ENABLED),"disabled before authentication");
      service.onHelperAuthenticated();test.waitForIdleSync();
      check(!k.choice(KeepAlive.ENABLED),"no activation from missing channel");
      test.runOnMainSync(k::injected);
      for(int i=0;i<50&&!k.localChecks().get("recovery");i++)Thread.sleep(50);
      Map<String,Boolean> checks=k.localChecks();
      check(checks.get("recovery") && checks.get("foreground"),"sticky connected-device foreground service "+checks);
      check(!checks.containsKey("boot") && !checks.get("channel"),"no boot check or false connection claim");
      JSONObject report=service.handle(desktop.peer,"permission-status",Wire.obj());
      check(!report.getJSONObject("keepAlive").getJSONObject("checks").has("boot"),"no boot check in report");
      check(!report.getJSONObject("permissions").has("keepAlive"),"not a peer switch");
      check(KeepAlive.peerStatus("android",report).equals("保活待完善"),"incomplete status");
      check(KeepAlive.peerStatus("darwin",null).equals("保活已完成"),"Mac exempt");
      check(KeepAlive.peerStatus("win32",null).equals("保活已完成"),"Windows exempt");
      Method show=MainActivity.class.getDeclaredMethod("showBackgroundGuide",JSONObject.class);
      show.setAccessible(true);
      test.runOnMainSync(()->{try{show.invoke(activity,(Object)null);}catch(Exception e){throw new RuntimeException(e);}});
      test.waitForIdleSync();
      Dialog dialog=(Dialog)AdbPermissionProbe.field(activity,"backgroundGuide");
      check(dialog!=null && dialog.isShowing(),"guide visible");
      Map<?,?> toggles=(Map<?,?>)AdbPermissionProbe.field(activity,"keepAliveSwitches");
      Switch master=(Switch)toggles.get(KeepAlive.ENABLED);
      Switch recovery=(Switch)toggles.get(KeepAlive.RECOVERY);
      check(toggles.size()==2&&master.isChecked()&&recovery.isChecked(),"only master and recovery controls");
      test.runOnMainSync(()->{
        recovery.performClick(); master.performClick(); k.injected();
        check(!k.choice(KeepAlive.ENABLED)&&!recovery.isEnabled(),"manual refusal preserved");
        master.performClick();
        check(!k.choice(KeepAlive.LEGACY_BOOT)&&!k.recovery(),"legacy opt-out and recovery choice preserved");
        recovery.performClick();
        check(k.start("stop-control")==Service.START_STICKY,"stop-control keeps service");
        check(k.start("stage-reject")==Service.START_STICKY,"notification action keeps service");
        k.stop();
        check(!k.recovery()&&k.start(null)==Service.START_NOT_STICKY,"explicit stop wins");
        dialog.dismiss();
      });
      return "PASS: background status, foreground service, sticky restart, guide switches, opt-out and desktop exemptions";
    } finally {
      SharedPreferences.Editor restore=prefs.edit();
      for(String key:keys){
        Object value=saved.get(key);
        if(value==null)restore.remove(key);
        else if(value instanceof Boolean)restore.putBoolean(key,(Boolean)value);
        else restore.putInt(key,(Integer)value);
      }
      restore.commit();
    }
  }
}
