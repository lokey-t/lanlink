package com.lanlink.app;

import java.util.Map;

/** Local operating-system policy. Never grants a peer access to a resource. */
final class KeepAlivePolicy {
  static boolean enableAfterInjection(boolean hasDecision, boolean stopped) {
    return !hasDecision && !stopped;
  }

  static boolean restart(boolean enabled, boolean recovery, boolean stopped) {
    return enabled && recovery && !stopped;
  }

  static boolean bootAllowed(boolean enabled, boolean boot, boolean stopped, boolean userExit) {
    return enabled && boot && !stopped && !userExit;
  }

  static boolean previousShutdown(int observedBoot, int currentBoot) {
    return currentBoot>0 && observedBoot==currentBoot-1;
  }

  static boolean bootVerified(boolean requested, int observedBoot, int currentBoot) {
    return requested && currentBoot >= 0 && observedBoot == currentBoot;
  }

  static String status(String platform, Map<String,?> checks) {
    if (PermissionPolicy.desktop(platform)) return "保活已完成";
    if (!"android".equals(platform) || checks == null) return "保活状态未知";
    if (PermissionPolicy.keepAliveReady(checks)) return "保活正常";
    return Boolean.FALSE.equals(checks.get("enabled")) ? "保活未开启" : "保活待完善";
  }
}
