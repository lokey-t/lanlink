package com.lanlink.app;

import java.io.IOException;
import java.util.*;
import org.json.*;

/** Permissions for authenticated group members, independent from Android system permissions. */
final class DeviceConsent {
  static final String[] KEYS = PermissionPolicy.LEGACY;

  static final class Request {
    final String id, requestId, name;
    final long expires;
    final Set<String> keys;

    Request(String id, String name, long now, Set<String> keys) {
      this.keys = Collections.unmodifiableSet(new LinkedHashSet<>(keys));
      this.id = id;
      this.name = name;
      requestId = UUID.randomUUID().toString();
      expires = now + 120000;
    }
  }

  private JSONObject grants;
  private final LinkedHashMap<String, Request> pending = new LinkedHashMap<>();
  private final Map<String, Long> denied = new HashMap<>();

  DeviceConsent(String saved) {
    try {
      grants = new JSONObject(saved);
    } catch (Exception e) {
      grants = new JSONObject();
    }
  }

  synchronized boolean allowed(String id, String key) {
    if (!Arrays.asList(PermissionPolicy.ALL).contains(key)) return false;
    JSONObject g = grants.optJSONObject(id);
    if (g != null && g.has(key)) return Boolean.TRUE.equals(g.opt(key));
    if ("microphone".equals(key)) return false;
    return !grants.has(id) || g != null && !Arrays.asList(KEYS).contains(key);
  }

  synchronized boolean recorded(String id, String key) {
    JSONObject g = grants.optJSONObject(id);
    return g != null && g.has(key);
  }

  // Import only booleans belonging to this group. An explicit device decision always wins.
  synchronized String migrate(JSONObject routes) throws IOException {
    ArrayList<String> fields = new ArrayList<>();
    for (Iterator<String> it = routes.keys(); it.hasNext();) fields.add(it.next());
    for (String field : fields) {
      int split = field.indexOf('.');
      if (split < 1 || !(routes.opt(field) instanceof Boolean)) continue;
      String kind = field.substring(0, split), id = field.substring(split + 1);
      if (!Arrays.asList("manage","listen","microphone").contains(kind) || id.isEmpty()) continue;
      // Preserve old incoming denials separately from outgoing audio permissions.
      if (kind.equals("listen")) {
        if (!recorded(id,"playback")) savePlaybackHistory(id,"playback",routes.optBoolean(field));
      } else {
        String key = kind.equals("manage") ? "audio" : "microphone";
        if (!recorded(id,key)) setPermission(id,key,routes.optBoolean(field));
      }
      routes.remove(field);
    }
    try {
      for (Iterator<String> it=grants.keys();it.hasNext();) {
        JSONObject g = grants.optJSONObject(it.next());
        if (g == null) continue;
        boolean revoked = true;
        for (String key : KEYS) revoked &= Boolean.FALSE.equals(g.opt(key));
        if (revoked) for (String key : PermissionPolicy.ALL) if (!g.has(key)) g.put(key,false);
      }
    } catch (JSONException e) { throw new IOException(e); }
    return grants.toString();
  }

  synchronized boolean playbackBlocked(String id, boolean globalBlock) {
    JSONObject g = grants.optJSONObject(id);
    if (g == null) return globalBlock;
    return !g.optBoolean("legacyPlaybackRestored") && (globalBlock || Boolean.FALSE.equals(g.opt("playback")));
  }

  private void savePlaybackHistory(String id, String key, boolean value) throws IOException {
    try {
      JSONObject g = grants.optJSONObject(id);
      if (g == null) {
        g = new JSONObject();
        for (String entry : KEYS) g.put(entry,allowed(id,entry));
      }
      grants.put(id,g.put(key,value));
    } catch (JSONException e) { throw new IOException(e); }
  }

  synchronized String restorePlayback(String id) throws IOException {
    savePlaybackHistory(id,"legacyPlaybackRestored",true);
    return grants.toString();
  }

  synchronized boolean hasGrant(String id) {
    return grants.has(id);
  }
  synchronized boolean rejected(String id) {peek();return denied.containsKey(id);}
  synchronized boolean pending(String id) {peek();return pending.containsKey(id);}
  synchronized void request(String id, String name) throws IOException {
    request(id,name,new LinkedHashSet<>(Arrays.asList(KEYS)));
  }
  synchronized void request(String id, String name, Set<String> keys) throws IOException {
    if (keys.isEmpty() || !Arrays.asList(KEYS).containsAll(keys)) throw new IOException("请选择有效的权限");
    peek();
    if (pending.containsKey(id)) return;
    if (denied.containsKey(id)) throw new IOException("CONSENT_DENIED: 手机暂未同意，请稍后再试");
    if (pending.size() >= 8) throw new IOException("待确认请求过多");
    pending.put(id, new Request(id, name, System.currentTimeMillis(),keys));
  }

  synchronized Request peek() {
    long now = System.currentTimeMillis();
    pending
        .values()
        .removeIf(
            r -> {
              if (now >= r.expires) {
                denied.put(r.id, now + 30000);
                return true;
              }
              return false;
            });
    denied.values().removeIf(until -> now >= until);
    return pending.isEmpty() ? null : pending.values().iterator().next();
  }

  synchronized void require(String id, String name, String key) throws IOException {
    peek();
    if (!allowed(id, key)) throw new IOException("CONSENT_DENIED: 此设备未获准使用" + PermissionPolicy.label(key) + "");
  }

  synchronized String decide(String id, String requestId, boolean accept, JSONObject permissions)
      throws IOException {
    peek();
    Request r = pending.get(id);
    if (r == null || !r.requestId.equals(requestId)) throw new IOException("请求已结束，请让对方重新发起");
    if (accept) {
      JSONObject g = grants.optJSONObject(id);
      if (g == null) g = new JSONObject();
      try {
        for (String key : r.keys) g.put(key, permissions.optBoolean(key));
        grants.put(id, g);
      } catch (JSONException e) {
        throw new IOException(e);
      }
    } else denied.put(id, System.currentTimeMillis() + 120000);
    pending.remove(id);
    return grants.toString();
  }

  synchronized void disconnect(String id) {
    pending.remove(id);
  }

  synchronized String setPermission(String id, String key, boolean enabled) throws IOException {
    if (!Arrays.asList(PermissionPolicy.ALL).contains(key)) throw new IOException("未知权限");
    try {
      JSONObject grant = grants.optJSONObject(id);
      if (grant == null) {
        grant = new JSONObject();
        for (String entry : KEYS) grant.put(entry, true);
      }
      grant.put(key, enabled);
      grants.put(id, grant);
      pending.remove(id);
      denied.remove(id);
      return grants.toString();
    } catch (JSONException error) {
      throw new IOException(error);
    }
  }

  synchronized String revoke(String id) {
    // Removing an override would restore group defaults. Persist the explicit denial.
    JSONObject grant = grants.optJSONObject(id);
    if (grant == null) grant = new JSONObject();
    try {
      for (String key : PermissionPolicy.ALL) grant.put(key, false);
      grants.put(id, grant);
    } catch (JSONException error) { throw new IllegalStateException(error); }
    pending.remove(id);
    denied.remove(id);
    return grants.toString();
  }

  synchronized void reset() {
    grants = new JSONObject();
    pending.clear();
    denied.clear();
  }
}
