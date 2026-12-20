package com.lanlink.app;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;

/** Only restore the visible connected-device service. Never resume a capture or control lease. */
public final class KeepAliveBootReceiver extends BroadcastReceiver {
  private boolean userExit(Context context, long since) {
    if (Build.VERSION.SDK_INT < 30) return false;
    ActivityManager manager = context.getSystemService(ActivityManager.class);
    if (manager == null) return true;
    for (ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(context.getPackageName(), 0, 32)) {
      if (!context.getPackageName().equals(exit.getProcessName()) || exit.getTimestamp() < since) continue;
      return "user-stop".equals(BackgroundRecoveryPolicy.reason(exit.getReason(), false, false));
    }
    return false;
  }

  @Override public void onReceive(Context context, Intent intent) {
    if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
    SharedPreferences prefs = context.getSharedPreferences("identity", Context.MODE_PRIVATE);
    if (!prefs.getBoolean(KeepAlive.ENABLED, false) || LinkService.instance != null) return;
    try {
      int boot=Settings.Global.getInt(context.getContentResolver(),Settings.Global.BOOT_COUNT,-1);
      if (!KeepAlivePolicy.previousShutdown(prefs.getInt(KeepAlive.SHUTDOWN_BOOT,-1),boot)) return;
      if (!KeepAlivePolicy.bootAllowed(true, prefs.getBoolean(KeepAlive.BOOT, true),
          prefs.getBoolean(KeepAlive.STOPPED, false), userExit(context, prefs.getLong(KeepAlive.OPENED, 0)))) return;
      context.startForegroundService(new Intent(context, LinkService.class).setAction(Intent.ACTION_BOOT_COMPLETED));
    } catch (RuntimeException restricted) {
      // Some manufacturers restrict startup. Leave verification pending and do not retry.
      prefs.edit().remove(KeepAlive.VERIFIED).apply();
    }
  }
}
