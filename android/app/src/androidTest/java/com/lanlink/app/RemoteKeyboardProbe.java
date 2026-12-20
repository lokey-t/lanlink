package com.lanlink.app;

import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import java.lang.reflect.Method;
import org.json.JSONObject;

/**
 * Run with app_process on the disposable API 35 AVD, Settings search open at (420,145).
 * On "touch now" send emulator events "event mouse 420 145 0 1" then "... 0 0".
 * adb shell input tap is injected above evdev and intentionally does not count.
 */
public final class RemoteKeyboardProbe {
  private static Method handle;

  private static void send(JSONObject message) throws Exception {
    handle.invoke(null, message);
  }

  private static void input(JSONObject args) throws Exception {
    send(Wire.obj("method", "input", "pointer", false, "remoteKeyboard", true,
        "width", 1080, "height", 2340, "args", args));
  }

  private static void key(String code, boolean down) throws Exception {
    input(Wire.obj("kind", "key", "code", code, "down", down));
  }

  private static void tap() throws Exception {
    for (boolean down : new boolean[]{true, false})
      input(Wire.obj("kind", "button", "button", 0, "down", down));
  }

  private static void keyboard(boolean expected) {
    long until = SystemClock.uptimeMillis() + 3000;
    do {
      boolean attached = false;
      for (int id : InputDevice.getDeviceIds()) {
        InputDevice d = InputDevice.getDevice(id);
        if (d == null) continue;
        if (d.getName().equals("LanLink Virtual Mouse")) throw new AssertionError("Unexpected pointer");
        if (d.getName().equals("LanLink Virtual Keyboard")) {
          if (!d.isExternal() || d.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC)
            throw new AssertionError("Not a physical keyboard");
          attached = true;
        }
      }
      if (attached == expected) return;
      SystemClock.sleep(20);
    } while (SystemClock.uptimeMillis() < until);
    throw new AssertionError("Expected keyboard attached=" + expected);
  }

  private static void checkIme(String label, boolean expected) throws Exception {
    SystemClock.sleep(600);
    Process dump = new ProcessBuilder("dumpsys", "input_method").start();
    boolean window = false, input = false, foundWindow = false, foundInput = false;
    try (java.io.BufferedReader lines = new java.io.BufferedReader(
        new java.io.InputStreamReader(dump.getInputStream()))) {
      for (String s; (s = lines.readLine()) != null; ) {
        if (s.contains("mWindowVisible=")) {
          foundWindow = true;
          window = s.contains("mWindowVisible=true");
        }
        if (s.contains("mIsInputViewShown=")) {
          foundInput = true;
          input = s.contains("mIsInputViewShown=true");
        }
      }
    }
    dump.waitFor();
    System.out.println(label + " IME window=" + window + " input=" + input);
    if (!foundWindow || !foundInput || (window && input) != expected)
      throw new AssertionError(label + " expected touch keyboard=" + expected);
  }

  public static void main(String[] args) throws Exception {
    if (!android.os.Build.HARDWARE.matches("ranchu|goldfish"))
      throw new IllegalStateException("Emulator only");
    Looper.prepare();
    Method init = ShellAgent.class.getDeclaredMethod("initializeInput");
    init.setAccessible(true);
    init.invoke(null);
    handle = ShellAgent.class.getDeclaredMethod("handle", JSONObject.class);
    handle.setAccessible(true);
    try {
      JSONObject move = Wire.obj("kind", "move", "x", 420.0/1079, "y", 145.0/2339);
      input(move);
      keyboard(false);
      long start = SystemClock.uptimeMillis();
      tap();
      System.out.println("click ms=" + (SystemClock.uptimeMillis() - start));
      keyboard(true);
      checkIme("remote tap", false);
      key("KeyA", true);
      key("KeyA", false);
      checkIme("remote", false);
      // Both consumers share one physical touch reader. Restoring the display
      // independently must leave keyboard takeover armed.
      RemotePanel panel = new RemotePanel();
      try {
        panel.toggle();
        panel.restore();
        keyboard(true);
        panel.toggle();
        if (!panel.dark()) throw new AssertionError("Expected local curtain");
        key("ShiftLeft", true);
        // Schedule another dismissal immediately before the physical touch.
        tap();
        System.out.println("touch now");
        keyboard(false);
        key("ShiftLeft", true);
        key("ShiftLeft", false);
        send(Wire.obj("method", "heartbeat"));
        input(move);
        checkIme("local", true);
        if (panel.dark()) throw new AssertionError("Touch did not restore the display");
      } finally {
        panel.restore();
      }
      keyboard(false);
      key("KeyB", true);
      key("KeyB", false);
      keyboard(true);
      checkIme("remote again", false);
      send(Wire.obj("method", "release"));
      keyboard(false);
      // An immediate release must also cancel a registration in flight.
      tap();
      send(Wire.obj("method", "release"));
      SystemClock.sleep(600);
      keyboard(false);
      // Exercise paste-only activation, loss of the monitor and the fallback.
      send(Wire.obj("method", "paste", "remoteKeyboard", true));
      keyboard(true);
      java.lang.reflect.Field worker = LocalTouchMonitor.class.getDeclaredField("worker");
      worker.setAccessible(true);
      synchronized (LocalTouchMonitor.class) {
        ((Process) worker.get(null)).destroy();
      }
      keyboard(false);
      key("ShiftLeft", true);
      key("ShiftLeft", false);
      SystemClock.sleep(600);
      keyboard(false);
      System.out.println("PASS");
    } finally {
      send(Wire.obj("method", "release"));
    }
  }
}
