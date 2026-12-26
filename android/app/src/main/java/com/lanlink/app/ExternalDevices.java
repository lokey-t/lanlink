package com.lanlink.app;

import static com.lanlink.app.Wire.obj;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;
import org.json.*;

/**
 * Devices without LanLink that are paired with one group computer's Bluetooth keyboard and mouse.
 * The computer holding the Bluetooth link is the authority for its devices; the phone lists them,
 * asks the master to pair new ones and reaches them by asking that computer to relay input.
 */
final class ExternalDevices {
  private static final Pattern ID = Pattern.compile("^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$");
  private final LinkService service;
  ExternalDevices(LinkService service) { this.service = service; }
  private SharedPreferences prefs() { return service.getSharedPreferences("identity", 0); }
  private String group() { return service.group == null ? "" : service.group.data.optString("id"); }
  private JSONObject saved() { try { return new JSONObject(prefs().getString("external_devices", "{}")); } catch (JSONException e) { return new JSONObject(); } }
  private static String label(String value) {
    String name = value == null ? "" : value.replaceAll("[\\p{Cntrl}]", " ").trim();
    return name.length() > 80 ? name.substring(0, 80) : name;
  }
  private static String canonical(JSONObject value) {
    TreeMap<String, String> sorted = new TreeMap<>();
    for (Iterator<String> it = value.keys(); it.hasNext();) { String key = it.next(); sorted.put(key, String.valueOf(value.opt(key))); }
    return sorted.toString();
  }

  /** id -> {name, platform, external, host, hostName, hostOnline, connected}. */
  synchronized JSONObject list() {
    JSONObject result = new JSONObject();
    if (service.group == null || service.group.isDissolved()) return result;
    JSONObject saved = saved(), members = service.authorizationDevices(); String group = group();
    for (Iterator<String> it = saved.keys(); it.hasNext();) {
      String id = it.next(); JSONObject device = saved.optJSONObject(id);
      if (device == null || !group.equals(device.optString("group"))) continue;
      String host = device.optString("host"); JSONObject computer = members.optJSONObject(host);
      if (computer == null) continue;
      Wire peer = service.peers.get(host); boolean hostOnline = peer != null && peer.connected;
      try {
        result.put(id, obj("name", device.optString("name"), "platform", "bluetooth", "external", true, "host", host,
            "hostName", computer.optString("name", "设备"), "hostOnline", hostOnline,
            "lastOnline", device.optLong("lastOnline"), "connected", hostOnline && peer.externalConnected.contains(id)));
      } catch (JSONException ignored) {}
    }
    return result;
  }
  static String status(JSONObject device) {
    String host = device.optString("hostName");
    if (device.optBoolean("connected")) return Language.t("蓝牙已连接 · ") + host;
    return device.optBoolean("hostOnline") ? Language.t("蓝牙未连接 · ") + host : host + Language.t(" 不在线");
  }

  synchronized void disconnected(Wire peer) {
    if (peer.externalConnected.isEmpty()) return;
    JSONObject saved = saved();
    for (String id : peer.externalConnected) {
      JSONObject d = saved.optJSONObject(id);
      if (d != null && peer.id.equals(d.optString("host"))) try { d.put("lastOnline", peer.lastSeen); } catch (JSONException ignored) {}
    }
    prefs().edit().putString("external_devices", saved.toString()).apply();
  }

  void receive(Wire peer, JSONArray devices) {
    if (devices == null || devices.length() > 64 || service.group == null || service.peers.get(peer.id) != peer) return;
    boolean changed;
    synchronized (this) {
      String group = group(); JSONObject saved = saved(), next = new JSONObject(), hints = new JSONObject(), members = service.authorizationDevices();
      Set<String> connected = new HashSet<>();
      try {
        for (int i = 0; i < devices.length(); i++) {
          JSONObject device = devices.optJSONObject(i); if (device == null) continue;
          String id = device.optString("id"), name = label(device.optString("name"));
          if (!ID.matcher(id).matches() || name.isEmpty() || next.has(id)) continue;
          JSONObject known = saved.optJSONObject(id);
          if (known != null && !group.equals(known.optString("group"))) known = null;
          String host = device.has("host") ? device.optString("host") : peer.id;
          if (host.equals(peer.id)) {
            if (known != null && !peer.id.equals(known.optString("host")) && service.peers.containsKey(known.optString("host"))) continue;
            long last = known == null ? 0 : known.optLong("lastOnline");
            if (device.optBoolean("connected") || peer.externalConnected.contains(id)) last = System.currentTimeMillis();
            next.put(id, obj("name", name, "host", peer.id, "group", group, "lastOnline", last));
            if (device.optBoolean("connected")) connected.add(id);
          } else if (ID.matcher(host).matches() && !host.equals(service.deviceId) && known == null && members.has(host) && !service.peers.containsKey(host)) {
            // Another member remembers a device whose computer is offline; that computer corrects it later.
            hints.put(id, obj("name", name, "host", host, "group", group));
          }
        }
        for (Iterator<String> it = saved.keys(); it.hasNext();) {
          String id = it.next(); JSONObject device = saved.optJSONObject(id);
          if (device != null && group.equals(device.optString("group")) && !peer.id.equals(device.optString("host")) && !next.has(id)) next.put(id, device);
        }
        for (Iterator<String> it = hints.keys(); it.hasNext();) { String id = it.next(); if (!next.has(id)) next.put(id, hints.get(id)); }
      } catch (JSONException ignored) { return; }
      peer.externalConnected = connected;
      changed = !canonical(next).equals(canonical(saved));
      if (changed) prefs().edit().putString("external_devices", next.toString()).apply();
    }
    if (changed) try { service.groupLayout.reconcile(); } catch (IOException ignored) {}
  }

  private Wire master() throws IOException {
    JSONObject selected = service.groupLayout.master();
    if (selected == null) throw new IOException("请先在组内选择一台 Windows 或 Mac 电脑作为主设备");
    Wire host = service.peers.get(selected.optString("id"));
    if (host == null || !host.connected) throw new IOException("主设备不在线，无法添加蓝牙设备");
    JSONObject capabilities = host.info.optJSONObject("capabilities");
    if (capabilities == null || capabilities.optInt("externalDevices") != 1) throw new IOException("请升级主设备的 LanLink 后重试");
    return host;
  }
  private Wire host(String id, String offline) throws IOException {
    Wire peer = service.peers.get(id);
    if (peer == null || !peer.connected) throw new IOException(offline);
    return peer;
  }
  /** Asks the master to advertise its Bluetooth keyboard and mouse for one new device. */
  JSONObject addStart() throws Exception {
    Wire host = master(); JSONObject result = host.request("external-pair-start", obj());
    if (result.optString("requestId").isEmpty() || result.optString("name").isEmpty()) throw new IOException("主设备的蓝牙服务未就绪");
    return obj("requestId", result.optString("requestId"), "name", result.optString("name"), "host", host.id, "hostName", host.info.optString("name", "主设备"));
  }
  JSONObject addStatus(String host, String requestId) throws Exception {
    return host(host, "主设备已离线，请重新添加").request("external-pair-status", obj("requestId", requestId));
  }
  JSONObject addFinish(String host, String requestId, String name) throws Exception {
    return host(host, "主设备已离线，请重新添加").request("external-pair-finish", obj("requestId", requestId, "name", name));
  }
  void addCancel(String host, String requestId) {
    try { host(host, "").request("external-pair-cancel", obj("requestId", requestId)); } catch (Exception ignored) {}
  }
  void remove(String id) throws Exception {
    JSONObject device = list().optJSONObject(id);
    if (device == null) throw new IOException("蓝牙设备不存在或已被移除");
    host(device.optString("host"), "蓝牙设备所连接的电脑不在线，无法移除").request("external-remove", obj("id", id));
  }

  /** A US-layout key for one typed character: {code, "shift" or ""}; null when it has none. */
  static String[] key(char ch) {
    if (ch >= 'a' && ch <= 'z') return new String[]{"Key" + Character.toUpperCase(ch), ""};
    if (ch >= 'A' && ch <= 'Z') return new String[]{"Key" + ch, "shift"};
    if (ch >= '0' && ch <= '9') return new String[]{"Digit" + ch, ""};
    int digit = ")!@#$%^&*(".indexOf(ch);
    if (digit >= 0) return new String[]{"Digit" + digit, "shift"};
    if (ch == ' ') return new String[]{"Space", ""};
    if (ch == '\n') return new String[]{"Enter", ""};
    if (ch == '\t') return new String[]{"Tab", ""};
    String plain = "-=[]\\;'`,./", shifted = "_+{}|:\"~<>?";
    String[] codes = {"Minus", "Equal", "BracketLeft", "BracketRight", "Backslash", "Semicolon", "Quote", "Backquote", "Comma", "Period", "Slash"};
    int index = plain.indexOf(ch);
    if (index >= 0) return new String[]{codes[index], ""};
    index = shifted.indexOf(ch);
    return index >= 0 ? new String[]{codes[index], "shift"} : null;
  }
}
