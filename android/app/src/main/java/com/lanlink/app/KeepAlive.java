package com.lanlink.app;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;
import static com.lanlink.app.Wire.obj;

final class KeepAlive {
  static final String ENABLED="keep_alive", BOOT="keep_alive_boot", RECOVERY="keep_alive_recovery";
  static final String STOPPED="keep_alive_stopped", VERIFIED="keep_alive_verified_boot", OPENED="keep_alive_opened";
  static final String SHUTDOWN_BOOT="keep_alive_shutdown_boot";
  static final String OPEN="com.lanlink.app.OPEN", REFRESH="com.lanlink.app.REFRESH_BACKGROUND";
  private final LinkService service;
  private final SharedPreferences prefs;
  private volatile boolean sticky;
  private boolean started;

  // Android's task manager sends no stop callback. A missing exit record after
  // reboot is ambiguous, so require positive evidence from a running service.
  private final BroadcastReceiver shutdown=new BroadcastReceiver() {
    @Override public void onReceive(Context context,Intent intent) {
      if (!Intent.ACTION_SHUTDOWN.equals(intent.getAction())
          || intent.getBooleanExtra(Intent.EXTRA_SHUTDOWN_USERSPACE_ONLY,false)) return;
      if (started && KeepAlivePolicy.bootAllowed(choice(ENABLED),choice(BOOT),stopped(),false))
        prefs.edit().putInt(SHUTDOWN_BOOT,bootCount()).commit();
    }
  };

  KeepAlive(LinkService service, SharedPreferences prefs) {
    this.service=service;
    this.prefs=prefs;
    IntentFilter filter=new IntentFilter(Intent.ACTION_SHUTDOWN);
    if(Build.VERSION.SDK_INT>=33) service.registerReceiver(shutdown,filter,Context.RECEIVER_NOT_EXPORTED);
    else service.registerReceiver(shutdown,filter);
  }

  void close() { service.unregisterReceiver(shutdown); }

  boolean choice(String key) { return prefs.getBoolean(key,!ENABLED.equals(key)); }
  boolean stopped() { return prefs.getBoolean(STOPPED,false); }
  boolean recovery() { return KeepAlivePolicy.restart(choice(ENABLED),choice(RECOVERY),stopped()); }

  void stop() {
    sticky=false;
    prefs.edit().putBoolean(STOPPED,true).remove(VERIFIED).remove(SHUTDOWN_BOOT).commit();
  }

  private int bootCount() {
    try { return Settings.Global.getInt(service.getContentResolver(),Settings.Global.BOOT_COUNT,-1); }
    catch (RuntimeException unavailable) { return -1; }
  }

  // onStartCommand and all changes to local choices run on the main thread.
  int start(String action) {
    if (OPEN.equals(action))
      prefs.edit().putBoolean(STOPPED,false).putLong(OPENED,System.currentTimeMillis()).apply();
    if (!started && Intent.ACTION_BOOT_COMPLETED.equals(action)
        && KeepAlivePolicy.bootAllowed(choice(ENABLED),choice(BOOT),stopped(),false))
      prefs.edit().putInt(VERIFIED,bootCount()).remove(SHUTDOWN_BOOT).apply();
    started=true;
    sticky=recovery();
    return sticky ? LinkService.START_STICKY : LinkService.START_NOT_STICKY;
  }

  void injected() {
    if (KeepAlivePolicy.enableAfterInjection(prefs.contains(ENABLED),stopped())) change(ENABLED,true);
  }

  void change(String key, boolean value) {
    if (!ENABLED.equals(key) && !BOOT.equals(key) && !RECOVERY.equals(key)) throw new IllegalArgumentException();
    SharedPreferences.Editor change=prefs.edit().putBoolean(key,value);
    if (!value && !RECOVERY.equals(key)) change.remove(VERIFIED).remove(SHUTDOWN_BOOT);
    change.apply();
    // Android remembers the return value of the last start, including notification actions.
    if (started && !stopped() && sticky!=recovery()) {
      try { service.startService(new Intent(service,LinkService.class).setAction(REFRESH)); }
      catch (IllegalStateException | SecurityException denied) {
        service.status="请重新打开应用以更新后台运行设置";
      }
    }
  }

  private boolean notificationVisible() {
    NotificationManager manager=service.getSystemService(NotificationManager.class);
    if (manager==null || !manager.areNotificationsEnabled()) return false;
    NotificationChannel channel=manager.getNotificationChannel("lanlink");
    if (channel==null || channel.getImportance()==NotificationManager.IMPORTANCE_NONE) return false;
    for (StatusBarNotification item:manager.getActiveNotifications())
      if (item.getId()==1 && "lanlink".equals(item.getNotification().getChannelId())) return true;
    return false;
  }

  Map<String,Boolean> checks(boolean connected) {
    Map<String,Boolean> result=new LinkedHashMap<>();
    result.put("enabled",choice(ENABLED) && !stopped());
    result.put("recovery",sticky && recovery());
    result.put("boot",KeepAlivePolicy.bootVerified(choice(BOOT),prefs.getInt(VERIFIED,-1),bootCount()));
    result.put("channel",connected);
    try {
      result.put("foreground",(service.getForegroundServiceType() & ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)!=0);
      result.put("notification",notificationVisible());
      JSONObject policy=BackgroundRecovery.readPolicy(service);
      result.put("battery",Boolean.TRUE.equals(policy.opt("batteryExempt")));
      result.put("background",Boolean.FALSE.equals(policy.opt("backgroundRestricted")));
    } catch (RuntimeException unavailable) { /* Missing evidence never counts as ready. */ }
    return result;
  }

  Map<String,Boolean> localChecks() {
    return checks(service.shell!=null && service.shell.ready() && service.shell.lastInputError==null &&
        (service.rootActive() || service.nonRootAuthorized()));
  }

  JSONObject report(boolean connected) {
    Map<String,Boolean> checks=checks(connected);
    return obj("version",1,"required",true,"checks",new JSONObject(checks),
        "ready",PermissionPolicy.keepAliveReady(checks));
  }

  static String peerStatus(String platform,JSONObject report) {
    JSONObject state=report!=null && Integer.valueOf(1).equals(report.opt("version"))?report.optJSONObject("keepAlive"):null;
    JSONObject checks=state!=null && Integer.valueOf(1).equals(state.opt("version"))?state.optJSONObject("checks"):null;
    if (checks==null) return KeepAlivePolicy.status(platform,null);
    Map<String,Object> values=new LinkedHashMap<>();
    for (String key:PermissionPolicy.KEEP_ALIVE) values.put(key,checks.opt(key));
    return KeepAlivePolicy.status(platform,values);
  }
}
