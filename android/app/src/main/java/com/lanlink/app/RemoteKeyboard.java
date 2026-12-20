package com.lanlink.app;

import android.os.SystemClock;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.*;

/** Keyboard-only HID for a remote desktop window. The phone keeps its own IME. */
final class RemoteKeyboard implements LocalTouchMonitor.Listener {
  private VirtualHid device;
  private Process listener;
  private boolean ready;
  private long retryAfter;
  private long modifierChanged;
  private final Set<Integer> pressed = new HashSet<>();
  private final Set<Integer> cancelled = new HashSet<>();
  private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
    Thread thread = new Thread(r, "lanlink-keyboard");
    thread.setDaemon(true);
    return thread;
  });
  private ScheduledFuture<?> pendingHide;

  // Dispatch taps and drags without waiting for Android to enumerate a new HID.
  private void start() {
    if (device != null && device.alive() && listener.isAlive()) return;
    if (device != null) detach(true);
    if (SystemClock.uptimeMillis() < retryAfter) return;
    try {
      // Never suppress the touch keyboard unless we can detect local takeover.
      listener = LocalTouchMonitor.start(this);
      device = VirtualHid.startKeyboard();
      if (device == null || !listener.isAlive()) {
        detach(true);
        return;
      }
      VirtualHid opening = device;
      timer.execute(() -> {
        boolean registered = opening.awaitRegistration(false);
        synchronized (this) {
          if (opening != device) return;
          if (!registered || !listener.isAlive()) detach(true);
          else {
            ready = true;
            notifyAll();
          }
        }
      });
    } catch (Exception | LinkageError unavailable) {
      detach(true);
    }
  }

  synchronized int modifiers() {
    return ShellAgent.modifiers(pressed);
  }

  synchronized void beforeTap() {
    start();
    // Key reports go through uinput, while touch goes directly to InputManager.
    // Let a just-sent modifier reach the editor before the selection gesture starts.
    long remaining = modifierChanged + 20 - SystemClock.uptimeMillis();
    if (remaining > 0) SystemClock.sleep(remaining);
  }

  synchronized void activate() throws InterruptedException {
    boolean wasReady = ready;
    start();
    long until = SystemClock.uptimeMillis() + 1800;
    while (device != null && !ready) {
      long remaining = until - SystemClock.uptimeMillis();
      if (remaining <= 0) {
        detach(true);
        return;
      }
      wait(remaining);
    }
    if (ready && (!wasReady || pendingHide != null)) {
      cancelHide();
      hideSoftInput();
    }
  }

  // An already visible IME can stay open after connecting hardware. Dismiss its
  // window only, without changing the setting, switching IMEs or sending Back.
  private void hideSoftInput() {
    if (listener == null || !listener.isAlive()) return;
    try {
      Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
          .invoke(null, "input_method");
      Object ime = Class.forName("com.android.internal.view.IInputMethodManager$Stub")
          .getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
      Class.forName("com.android.internal.view.IInputMethodManager")
          .getMethod("hideSoftInputFromServerForTest").invoke(ime);
    } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
      // Older builds and some OEMs support only the standard hardware behavior.
    }
  }

  private void cancelHide() {
    if (pendingHide != null) pendingHide.cancel(false);
    pendingHide = null;
  }

  synchronized void afterTap() {
    if (device == null) return;
    cancelHide();
    VirtualHid tapped = device;
    // Let the target app finish processing ACTION_UP and requesting its IME.
    pendingHide = timer.schedule(() -> {
      synchronized (this) {
        if (device != tapped) return;
        pendingHide = null;
        if (ready) hideSoftInput();
      }
    }, 150, TimeUnit.MILLISECONDS);
  }

  synchronized boolean key(int code, boolean down, boolean canActivate) throws Exception {
    // A finger can take over in the middle of a chord. Ignore auto-repeat and
    // the eventual key-up from that chord, even after another remote click.
    if (cancelled.contains(code)) {
      if (!down) cancelled.remove(code);
      return true;
    }
    if (!canActivate && !pressed.contains(code)) return false;
    if (down && !pressed.contains(code)) activate();
    if (!ready || !down && !pressed.contains(code)) return false;
    try {
      if (!device.key(code, down)) return false;
      boolean changed = down ? pressed.add(code) : pressed.remove(code);
      if (changed && android.view.KeyEvent.isModifierKey(code))
        modifierChanged = SystemClock.uptimeMillis();
      return true;
    } catch (IOException failed) {
      detach(true);
      throw failed; // A write may already have succeeded. Do not replay it.
    }
  }

  @Override public synchronized void onMonitorStopped(Process source, boolean touched) {
    if (source == listener) detach(!touched);
  }

  private void detach(boolean failed) {
    cancelHide();
    modifierChanged = 0;
    ready = false;
    notifyAll();
    LocalTouchMonitor.stop(this, listener);
    listener = null;
    if (device != null) {
      for (int code : pressed) {
        try { device.key(code, false); } catch (Exception ignored) {}
      }
      cancelled.addAll(pressed);
      pressed.clear();
      device.close();
      device = null;
    }
    if (failed) retryAfter = SystemClock.uptimeMillis() + 4000;
  }

  synchronized void release() {
    detach(false);
    cancelled.clear();
    retryAfter = 0;
  }
}
