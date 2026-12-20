package com.lanlink.app;

import java.io.IOException;
import org.json.JSONObject;

/** Converts desktop pixel deltas to relative counts for one Android system mouse. */
final class PhonePointer {
  private final boolean curved;
  private long lastMove = -1;

  PhonePointer(int sdk) { curved = sdk >= 35; }

  void reset() { lastMove = -1; }

  // The default Android 15 mouse curve already moves about two pixels for
  // one slow REL count. Earlier releases start at one. Leave system settings
  // alone, including any speed preference applied to physical mice.
  static double baseGain(int sdk) { return sdk >= 35 ? 2 : 1; }

  static boolean raw(JSONObject a) {
    return "move".equals(a.optString("kind")) && a.has("dx") && a.has("dy");
  }

  void adjust(JSONObject a, long now) throws Exception {
    double dx = a.getDouble("dx"), dy = a.getDouble("dy");
    double distance = Math.hypot(dx, dy);
    if (!Double.isFinite(distance)) throw new IOException("无效鼠标位移");
    if (distance == 0) return;

    // Estimate speed over the delivery interval, never the time since a
    // long idle. Bound a stalled packet as one update, without replaying
    // the excess on later frames. Apply one factor to both axes.
    long elapsed = lastMove < 0 ? 80 : now - lastMove;
    lastMove = now;
    boolean starting = elapsed >= 80;
    double ms = starting ? 8 : Math.max(4, Math.min(24, elapsed));
    double step = Math.min(distance, 8 * ms);
    double speed = starting ? 0 : step / ms;
    double gain = curved ? 2 + Math.min(1.8, Math.max(0, speed - 2.5) * .34)
                         : 1 + Math.min(2, Math.max(0, speed - .5) * .4);
    double scale = step / distance / gain;
    // VirtualHid accumulates fractional counts, including reversals.
    a.put("dx", dx * scale).put("dy", dy * scale);
  }
}
