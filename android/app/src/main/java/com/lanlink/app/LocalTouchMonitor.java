package com.lanlink.app;

import java.io.*;
import java.util.HashSet;
import java.util.Set;

/** One physical touchscreen reader for the helper. Injected window taps never enter evdev. */
final class LocalTouchMonitor {
  interface Listener {
    void onMonitorStopped(Process source, boolean touched);
  }

  private static final Set<Listener> listeners = new HashSet<>();
  private static String path;
  private static Process worker;

  static synchronized boolean supported() throws Exception {
    if (path == null) path = RemoteScreenDim.touchscreen();
    return path != null;
  }

  static synchronized Process start(Listener listener) throws Exception {
    if (worker == null) {
      if (!supported()) throw new IOException("No local touchscreen");
      Process source = new ProcessBuilder("/system/bin/getevent", "-l", path)
          .redirectError(new File("/dev/null")).start();
      worker = source;
      Thread thread = new Thread(() -> watch(source), "lanlink-local-touch");
      thread.setDaemon(true);
      thread.start();
    }
    listeners.add(listener);
    return worker;
  }

  static synchronized void stop(Listener listener, Process source) {
    if (source != null && source == worker && listeners.remove(listener) && listeners.isEmpty()) {
      worker = null;
      source.destroy();
    }
  }

  private static void watch(Process source) {
    boolean touched = false;
    try (BufferedReader reader = new BufferedReader(new InputStreamReader(source.getInputStream()))) {
      for (String line; (line = reader.readLine()) != null; ) {
        if (RemoteScreenDim.isTouch(line)) {
          touched = true;
          break;
        }
      }
    } catch (IOException ignored) {
    } finally {
      source.destroy();
    }
    Listener[] pending;
    synchronized (LocalTouchMonitor.class) {
      if (worker != source) return;
      worker = null;
      if (!touched) path = null;
      pending = listeners.toArray(new Listener[0]);
      listeners.clear();
    }
    // Each consumer checks the source against its own current session. Never
    // hold the monitor lock while restoring the display or removing a keyboard.
    for (Listener listener : pending) listener.onMonitorStopped(source, touched);
  }
}
