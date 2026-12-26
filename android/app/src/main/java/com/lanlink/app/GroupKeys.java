package com.lanlink.app;

import static com.lanlink.app.Wire.*;

import android.content.SharedPreferences;
import java.io.*;
import java.net.*;
import java.security.*;
import java.security.spec.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.json.*;

/** Per-device RSA keys and signed, recipient-encrypted membership updates. */
final class GroupKeys implements AutoCloseable, Pairing.Members {
  final LinkService service;
  final SharedPreferences prefs;
  final KeyPair keys;
  JSONObject data;
  volatile Set<String> revoked = Collections.emptySet();
  DatagramSocket socket;
  volatile boolean closed;

  GroupKeys(LinkService service, SharedPreferences prefs) throws Exception {
    this.service = service;
    this.prefs = prefs;
    KeyFactory factory = KeyFactory.getInstance("RSA");
    if (!prefs.contains("device_private")) {
      KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
      g.initialize(2048);
      keys = g.generateKeyPair();
      if (!prefs
          .edit()
          .putString("device_private", b64(keys.getPrivate().getEncoded()))
          .putString("device_public", b64(keys.getPublic().getEncoded()))
          .commit()) throw new IOException("设备密钥保存失败");
    } else
      keys =
          new KeyPair(
              factory.generatePublic(
                  new X509EncodedKeySpec(decode(prefs.getString("device_public", "")))),
              factory.generatePrivate(
                  new PKCS8EncodedKeySpec(decode(prefs.getString("device_private", "")))));
    String saved = prefs.getString("group", null);
    data = saved == null ? fresh(service.token) : new JSONObject(saved);
    if (!data.has("anchors")) data.put("anchors", obj());
    cacheRemoved();
    data.getJSONObject("members").put(service.deviceId, own());
    if (compact(null) && saved != null && !prefs.contains("group_before_compaction")
        && !prefs.edit().putString("group_before_compaction", saved).commit())
      throw new IOException("组备份保存失败");
    save();
  }

  private GroupKeys(GroupKeys source) throws Exception {
    service = source.service;
    prefs = source.prefs;
    keys = source.keys;
    data = new JSONObject(source.data.toString());
    cacheRemoved();
  }

  public synchronized boolean established() {
    return data.optLong("revision") > 0
        || data.optJSONObject("members").length() > 1
        || service.knownDevices().length() > 0;
  }

  public String credential() { return service.token; }

  public synchronized void joinPaired(JSONObject result) throws Exception {
    JSONObject meta = result.getJSONObject("group");
    validateMeta(meta); parseToken(result.getString("token"));
    rememberMigrations(result.optJSONObject("migrations"));
    JSONObject records = migration(meta, result.getString("token"));
    // The persisted pending transition makes crash recovery atomic across preference writes.
    JSONObject pending = new JSONObject(result.toString()).put("migrations", records);
    if (!prefs.edit().putString("pending_group_merge", pending.toString()).commit()) throw new IOException("加入信息保存失败");
    rememberMigrations(records);
    adopt(meta, result.getString("token"));
    for (int i = 0; i < data.getJSONArray("removed").length(); i++) service.forgetDevice(data.getJSONArray("removed").getString(i));
    service.groupChanged(); publish();
    prefs.edit().remove("pending_group_merge").commit();
  }

  public synchronized void admitGroup(JSONObject meta) throws Exception {
    prepare(meta, false).commit();
  }

  public synchronized Pairing.Admission prepare(JSONObject value, boolean single) throws Exception {
    JSONObject meta = single ? obj("members", obj(value.getString("id"), value), "removed", new JSONArray(),
        "id", data.getString("id"), "revision", data.getLong("revision")) : value;
    GroupKeys draft = new GroupKeys(this);
    String original = data.toString();
    boolean changed = draft.addMembers(meta);
    return new Pairing.Admission() {
      public JSONObject group() { return draft.data; }
      public void commit() throws Exception {
        synchronized (GroupKeys.this) {
          if (!original.equals(data.toString()) || isDissolved()) throw new IOException("组已发生变化，请重新配对");
          if (!changed) return;
          draft.save();
          data = draft.data;
          cacheRemoved();
          for (String id : revoked) service.forgetDevice(id);
          publish();
        }
      }
    };
  }

  public synchronized void preflight(JSONObject meta, JSONObject records) throws Exception {
    validateMeta(meta);
    if (dissolvedGroups().has(meta.getString("id"))) throw new IOException("该组已经解散，请生成新的组邀请");
    if (records != null) {
      validateMigrations(records);
      JSONObject combined = migration(meta, service.token);
      for (Iterator<String> it = records.keys(); it.hasNext();) {
        String id = it.next();
        if (!combined.has(id)) combined.put(id, records.get(id));
      }
      validateMigrations(combined);
    }
  }

  private boolean addMembers(JSONObject meta) throws Exception {
    validateMeta(meta);
    JSONObject incoming = meta.getJSONObject("members"), current = data.getJSONObject("members");
    Set<String> ids = new HashSet<>();
    for (Iterator<String> it = current.keys(); it.hasNext();) ids.add(it.next());
    for (Iterator<String> it = incoming.keys(); it.hasNext();) {
      String id = it.next(); ids.add(id);
      if (current.has(id) && !current.getJSONObject(id).getString("key").equals(incoming.getJSONObject(id).getString("key"))) throw new IOException("设备公钥冲突，请重新配对");
    }
    if (ids.size() > 16) throw new IOException("每个组最多支持 16 台设备");
    Set<String> removed = new LinkedHashSet<>();
    for (JSONObject group : new JSONObject[] {data, meta}) {
      JSONArray list = group.getJSONArray("removed");
      for (int i = 0; i < list.length(); i++) {
        String id = list.getString(i); if (!id(id)) throw new IOException("组成员无效");
        if (!ids.contains(id)) removed.add(id);
      }
    }
    if (removed.size() > 64) throw new IOException("组成员变更过多，请创建新组");
    if (isDissolved()) throw new IOException("当前组已经解散");
    if (ids.size() == current.length() && new JSONArray(removed).toString().equals(data.getJSONArray("removed").toString())) return false;
    for (Iterator<String> it = incoming.keys(); it.hasNext();) {
      String id = it.next(); if (current.has(id)) continue;
      JSONObject member = new JSONObject(incoming.getJSONObject(id).toString());
      Signature cert = Signature.getInstance("SHA256withRSA"); cert.initSign(keys.getPrivate());
      cert.update(bytes("lanlink-member-v1|" + data.getString("id") + "|" + id + "|" + member.getString("key")));
      member.put("certificate", obj("issuer", service.deviceId, "signature", b64(cert.sign()))); learn(member, true);
    }
    data.put("removed", new JSONArray(removed)); cacheRemoved();
    data.put("revision", Math.max(System.currentTimeMillis(), data.getLong("revision") + 1));
    refresh();
    checkHistory();
    return true;
  }

  public JSONObject migrations() throws Exception { return new JSONObject(prefs.getString("merged_groups", "{}")); }

  static void validateMigrations(JSONObject records) throws Exception {
    if (records.length() > 64 || records.toString().length() > 4000000) throw new IOException("离线成员合并记录已满");
    for (Iterator<String> it = records.keys(); it.hasNext();) {
      String id = it.next(); JSONArray boxes = records.getJSONArray(id);
      if (!id.matches("[a-f0-9]{24}") || boxes.length() > 16) throw new IOException("组合并记录无效");
      for (int i = 0; i < boxes.length(); i++) {
        JSONObject b = boxes.getJSONObject(i);
        if (!id.equals(b.optString("group")) || !b.optString("kind").equals("lanlink-group-update-v1") || !id(b.optString("to")) || !id(b.optString("issuer")) || b.getLong("revision") < 0 || b.getString("body").length() > 40000 || b.getString("signature").length() > 500 || b.getString("wrapped").length() > 500 || b.toString().length() > 60000) throw new IOException("组合并记录无效");
      }
    }
  }

  public synchronized void rememberMigrations(JSONObject records) throws Exception {
    if (records == null) return; validateMigrations(records);
    JSONObject saved = migrations(); boolean changed = false;
    for (Iterator<String> it = records.keys(); it.hasNext();) {
      String id = it.next(); JSONArray boxes = records.getJSONArray(id), old = saved.optJSONArray(id);
      long revision = -1, prior = -1;
      for (int i = 0; i < boxes.length(); i++) revision = Math.max(revision, boxes.getJSONObject(i).getLong("revision"));
      for (int i = 0; old != null && i < old.length(); i++) prior = Math.max(prior, old.getJSONObject(i).getLong("revision"));
      if (old == null || revision > prior) { saved.put(id, boxes); changed = true; }
    }
    validateMigrations(saved);
    if (!changed) return;
    if (!prefs.edit().putString("merged_groups", saved.toString()).commit()) throw new IOException("组合并记录保存失败");
    publish();
  }

  JSONObject migration(JSONObject meta, String token) throws Exception {
    JSONObject result = migrations(), members = data.getJSONObject("members"); JSONArray boxes = new JSONArray();
    long revision = Math.max(System.currentTimeMillis(), data.getLong("revision") + 1);
    for (Iterator<String> it = members.keys(); it.hasNext();) {
      String id = it.next(); if (!excluded(id)) boxes.put(box(members.getJSONObject(id), meta, token, revision));
    }
    result.put(data.getString("id"), boxes); validateMigrations(result); return result;
  }

  boolean isDissolved() {
    try {
      return dissolvedGroups().has(data.optString("id"));
    } catch (Exception e) {
      return true;
    }
  }

  JSONObject dissolvedGroups() throws Exception {
    return new JSONObject(prefs.getString("dissolved_groups", "{}"));
  }

  static String dissolutionTranscript(JSONObject b) {
    return "lanlink-group-dissolved-v1|"
        + b.optString("group")
        + "|"
        + b.optLong("revision")
        + "|"
        + b.optString("issuer");
  }

  synchronized JSONObject dissolutionRecord() throws Exception {
    JSONArray clean = new JSONArray(), chain = certificateChain();
    for (int i = 0; i < chain.length(); i++) {
      JSONObject m = chain.getJSONObject(i);
      clean.put(
          obj(
              "id",
              m.getString("id"),
              "key",
              m.getString("key"),
              "certificate",
              m.opt("certificate")));
    }
    JSONObject b =
        obj(
            "kind",
            "lanlink-group-dissolved-v1",
            "group",
            data.getString("id"),
            "revision",
            Math.max(System.currentTimeMillis(), data.getLong("revision") + 1),
            "issuer",
            service.deviceId,
            "chain",
            clean);
    Signature signature = Signature.getInstance("SHA256withRSA");
    signature.initSign(keys.getPrivate());
    signature.update(bytes(dissolutionTranscript(b)));
    b.put("signature", b64(signature.sign()));
    return b;
  }

  synchronized void verifyDissolution(JSONObject b) throws Exception {
    if (!b.optString("kind").equals("lanlink-group-dissolved-v1")
        || !b.optString("group").equals(data.optString("id"))
        || b.optLong("revision") <= 0
        || b.optLong("revision") > System.currentTimeMillis() + 86400000
        || b.optString("signature").length() > 500
        || b.toString().length() > 50000) throw new IOException("解散通知无效或已处理");
    JSONObject issuer = resolveIssuer(b, b.optString("issuer"), new HashSet<>());
    if (issuer == null) throw new IOException("解散通知签名无效");
    Signature signature = Signature.getInstance("SHA256withRSA");
    signature.initVerify(publicKey(issuer));
    signature.update(bytes(dissolutionTranscript(b)));
    if (!signature.verify(decode(b.getString("signature")))) throw new IOException("解散通知签名无效");
  }

  synchronized void rememberDissolution(JSONObject b) throws Exception {
    JSONObject records = dissolvedGroups();
    if (!records.has(b.getString("group")) && records.length() >= 64)
      throw new IOException("保留的解散通知已达上限，请联系支持以保留离线成员更新记录");
    records.put(b.getString("group"), b);
    if (!prefs.edit().putString("dissolved_groups", records.toString()).commit())
      throw new IOException("解散通知保存失败");
  }

  synchronized void dissolve() throws Exception {
    JSONObject notice;
    synchronized (this) {
      notice = dissolutionRecord();
      rememberDissolution(notice);
    }
    if (service.pairing != null) service.pairing.hide();
    service.stopInbound();
    service.releaseControl();
    for (Wire peer : new ArrayList<>(service.peers.values()))
      try {
        peer.send(obj("type", "group-dissolved", "notice", notice));
      } catch (Exception ignored) {
      }
    service.join(Wire.token(), null);
  }

  synchronized void acceptDissolution(JSONObject b) throws Exception {
    synchronized (this) {
      verifyDissolution(b);
      rememberDissolution(b);
    }
    service.stopInbound();
    service.join(Wire.token(), null);
    service.status = "原组已解散，所有成员已退出，请重新添加设备";
  }

  static String b64(byte[] b) {
    return Base64.getEncoder().encodeToString(b);
  }

  static byte[] decode(String s) {
    return Base64.getDecoder().decode(s);
  }

  static boolean id(String s) {
    return s.matches("[a-f0-9-]{36}");
  }

  static PublicKey publicKey(JSONObject m) throws Exception {
    String k = m.getString("key");
    if (!id(m.getString("id")) || k.length() > 800) throw new IOException("设备公钥无效");
    PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(decode(k)));
    if (((java.security.interfaces.RSAPublicKey) key).getModulus().bitLength() != 2048)
      throw new IOException("设备公钥无效");
    return key;
  }

  JSONObject fresh(String token) throws Exception {
    return obj(
        "id",
        hex(MessageDigest.getInstance("SHA-256").digest(parseToken(token))).substring(0, 24),
        "revision",
        0,
        "members",
        obj(),
        "removed",
        new JSONArray(),
        "history",
        new JSONArray(),
        "anchors",
        obj());
  }

  public JSONObject own() {
    return obj(
        "id",
        service.deviceId,
        "name",
        service.name,
        "platform",
        "android",
        "key",
        b64(keys.getPublic().getEncoded()),
        "certificate",
        data == null
                || data.optJSONObject("members") == null
                || data.optJSONObject("members").optJSONObject(service.deviceId) == null
            ? JSONObject.NULL
            : data.optJSONObject("members").optJSONObject(service.deviceId).opt("certificate"));
  }

  public synchronized JSONObject export() {
    return data;
  }

  boolean excluded(String id) {
    return revoked.contains(id);
  }

  synchronized JSONObject deviceLabels() {
    JSONObject result = new JSONObject(), members = data.optJSONObject("members");
    if (members == null || isDissolved()) return result;
    for (Iterator<String> it = members.keys(); it.hasNext();) {
      String id = it.next();
      JSONObject member = members.optJSONObject(id);
      if (member == null || id.equals(service.deviceId) || excluded(id)) continue;
      try { result.put(id, obj("name", member.optString("name", "组内设备"), "platform", member.optString("platform"))); }
      catch (JSONException ignored) {}
    }
    return result;
  }

  void cacheRemoved() {
    Set<String> ids = new HashSet<>();
    JSONArray list = data.optJSONArray("removed");
    for (int i = 0; list != null && i < list.length(); i++) ids.add(list.optString(i));
    revoked = Collections.unmodifiableSet(ids);
  }

  synchronized void save() throws IOException {
    if (!prefs
        .edit()
        .putString("group", data.toString())
        .putString("token", service.token)
        .commit()) throw new IOException("组身份保存失败");
  }

  synchronized boolean learn(JSONObject member, boolean explicit) throws Exception {
    if (isDissolved()) return false;
    publicKey(member);
    String id = member.getString("id");
    if (id.equals(service.deviceId) || excluded(id) && !explicit) return false;
    JSONObject members = data.getJSONObject("members"), prior = members.optJSONObject(id);
    if (prior != null && !prior.getString("key").equals(member.getString("key")) && !explicit)
      return false;
    if (prior == null && members.length() >= 16) throw new IOException("每个组最多支持 16 台设备");
    JSONObject clean =
        obj(
            "id",
            id,
            "key",
            member.getString("key"),
            "name",
            member.optString("name", "设备"),
            "platform",
            member.optString("platform"));
    if (clean.getString("name").length() > 80 || clean.getString("platform").length() > 30)
      throw new IOException("设备信息过长");
    JSONObject cert = member.optJSONObject("certificate");
    if (cert == null && prior != null) cert = prior.optJSONObject("certificate");
    if (cert != null && cert.toString().length() < 1000) clean.put("certificate", cert);
    members.put(id, clean);
    data.getJSONObject("anchors").remove(id);
    if (explicit) {
      JSONArray list = new JSONArray(), old = data.getJSONArray("removed");
      for (int i = 0; i < old.length(); i++)
        if (!id.equals(old.getString(i))) list.put(old.getString(i));
      data.put("removed", list);
      cacheRemoved();
    }
    return prior == null || !prior.toString().equals(clean.toString());
  }

  void checkHistory() throws Exception {
    Set<Long> revisions = new HashSet<>();
    JSONArray h = data.getJSONArray("history");
    for (int i = 0; i < h.length(); i++) revisions.add(h.getJSONObject(i).getLong("revision"));
    if (h.toString().length() > 1500000 || revisions.size() >= 64)
      throw new IOException("离线成员更新记录已满，请先让所有设备上线后创建新组");
  }

  public synchronized void admit(JSONObject m) throws Exception {
    prepare(m, true).commit();
  }

  // Match compactGroup in src/group.js. Each envelope contains a full snapshot.
  private boolean compact(String confirmed) throws Exception {
    JSONObject anchors = data.getJSONObject("anchors"), members = data.getJSONObject("members");
    int oldSize = anchors.length();
    for (Iterator<String> it = anchors.keys(); it.hasNext();) {
      String id = it.next();
      if (members.has(id) && members.getJSONObject(id).optString("key").equals(anchors.getJSONObject(id).optString("key"))) it.remove();
    }
    JSONArray history = data.getJSONArray("history");
    List<JSONObject> ordered = new ArrayList<>();
    for (int i = 0; i < history.length(); i++) ordered.add(history.getJSONObject(i));
    ordered.sort(Comparator.comparingLong(b -> b.optLong("revision")));
    Map<String, JSONObject> latest = new HashMap<>();
    Set<JSONObject> keep = new HashSet<>();
    for (JSONObject b : ordered) {
      String id = b.optString("to");
      if (excluded(id) && !members.has(id)) continue;
      JSONObject prior = latest.put(id, b);
      if (prior != null && (id.equals(confirmed) ||
          (prior.optString("issuer").equals(b.optString("issuer")) && prior.optString("chain").equals(b.optString("chain")))))
        keep.remove(prior);
      keep.add(b);
    }
    if (keep.size() == history.length()) return oldSize != anchors.length();
    JSONArray result = new JSONArray();
    for (int i = 0; i < history.length(); i++) if (keep.contains(history.get(i))) result.put(history.get(i));
    data.put("history", result);
    return true;
  }

  synchronized void acknowledge(String id, JSONObject caps) throws Exception {
    JSONObject member = data.getJSONObject("members").optJSONObject(id);
    if (caps != null && member != null && data.getString("id").equals(caps.optString("groupId"))
        && data.getLong("revision") == caps.optLong("groupRevision", -1)
        && member.getString("key").equals(caps.optString("memberKey")) && compact(id)) save();
  }

  static void validateMeta(JSONObject meta) throws Exception {
    JSONObject members = meta.getJSONObject("members");
    if (!meta.getString("id").matches("[a-f0-9]{24}")
        || members.length() > 16
        || meta.getLong("revision") < 0) throw new IOException("组信息无效");
    for (Iterator<String> it = members.keys(); it.hasNext(); )
      publicKey(members.getJSONObject(it.next()));
    if (meta.has("anchors") && meta.getJSONObject("anchors").length() > 128)
      throw new IOException("成员证明过多");
    if (meta.has("removed")) meta.getJSONArray("removed");
    if (meta.has("history")) {
      JSONArray history = meta.getJSONArray("history");
      if (history.length() > 1024) throw new IOException("组历史记录过多");
      for (int i = 0; i < history.length(); i++) history.getJSONObject(i);
    }
  }

  synchronized void adopt(JSONObject meta, String token) throws Exception {
    parseToken(token);
    if (meta == null) meta = fresh(token);
    validateMeta(meta);
    if (dissolvedGroups().has(meta.optString("id"))) throw new IOException("该组已经解散，请生成新的组邀请");
    JSONObject members = meta.getJSONObject("members");
    if (!meta.getString("id").matches("[a-f0-9]{24}")
        || members.length() > 16
        || meta.getLong("revision") < 0) throw new IOException("组信息无效");
    for (Iterator<String> it = members.keys(); it.hasNext(); )
      publicKey(members.getJSONObject(it.next()));
    data = new JSONObject(meta.toString());
    if (!data.has("anchors")) data.put("anchors", obj());
    if (data.getJSONObject("anchors").length() > 128) throw new IOException("成员证明过多");
    cacheRemoved();
    data.getJSONObject("members").put(service.deviceId, own());
    if (!data.has("history")) data.put("history", new JSONArray());
    service.token = token;
    refresh();
    save();
  }

  static String transcript(JSONObject b) {
    return "lanlink-group-v1|"
        + b.optString("group")
        + "|"
        + b.optString("to")
        + "|"
        + b.optLong("revision")
        + "|"
        + b.optString("issuer")
        + "|"
        + b.optString("wrapped")
        + "|"
        + b.optString("body");
  }

  static Cipher rsa(int mode, Key key) throws Exception {
    Cipher c = Cipher.getInstance("RSA/ECB/OAEPPadding");
    c.init(
        mode,
        key,
        new OAEPParameterSpec(
            "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
    return c;
  }

  static JSONObject open(byte[] key, String body) throws Exception {
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(
        Cipher.DECRYPT_MODE,
        new SecretKeySpec(key, "AES"),
        new GCMParameterSpec(128, new byte[12]));
    c.updateAAD(bytes("lanlink-v1:0"));
    return new JSONObject(
        new String(c.doFinal(decode(body)), java.nio.charset.StandardCharsets.UTF_8));
  }

  static String seal(byte[] key, JSONObject payload) throws Exception {
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(
        Cipher.ENCRYPT_MODE,
        new SecretKeySpec(key, "AES"),
        new GCMParameterSpec(128, new byte[12]));
    c.updateAAD(bytes("lanlink-v1:0"));
    return b64(c.doFinal(bytes(payload.toString())));
  }

  JSONArray certificateChain() {
    JSONArray chain = new JSONArray();
    Set<String> seen = new HashSet<>();
    JSONObject member = own();
    while (member != null && seen.add(member.optString("id")) && chain.length() < 32) {
      chain.put(member);
      JSONObject cert = member.optJSONObject("certificate");
      if (cert == null) break;
      member = data.optJSONObject("members").optJSONObject(cert.optString("issuer"));
      if (member == null)
        member = data.optJSONObject("anchors").optJSONObject(cert.optString("issuer"));
    }
    return chain;
  }

  JSONObject resolveIssuer(JSONObject box, String id, Set<String> seen) throws Exception {
    if (excluded(id) || !seen.add(id) || seen.size() > 32) return null;
    JSONObject trusted = data.getJSONObject("members").optJSONObject(id);
    if (trusted == null) trusted = data.getJSONObject("anchors").optJSONObject(id);
    if (trusted != null) {
      publicKey(trusted);
      return trusted;
    }
    JSONArray chain = box.optJSONArray("chain");
    if (chain == null || chain.length() > 32) return null;
    for (int i = 0; i < chain.length(); i++) {
      JSONObject member = chain.getJSONObject(i);
      if (!id.equals(member.optString("id"))) continue;
      publicKey(member);
      JSONObject cert = member.optJSONObject("certificate");
      if (cert == null || cert.optString("signature").length() > 500) return null;
      JSONObject parent = resolveIssuer(box, cert.optString("issuer"), seen);
      if (parent == null) return null;
      Signature sig = Signature.getInstance("SHA256withRSA");
      sig.initVerify(publicKey(parent));
      sig.update(
          bytes(
              "lanlink-member-v1|"
                  + data.getString("id")
                  + "|"
                  + id
                  + "|"
                  + member.getString("key")));
      return sig.verify(decode(cert.getString("signature"))) ? member : null;
    }
    return null;
  }

  synchronized JSONObject box(JSONObject member) throws Exception { return box(member, null, service.token, data.getLong("revision")); }

  synchronized JSONObject box(JSONObject member, JSONObject target, String token, long revision) throws Exception {
    JSONObject payload = obj("token", token, "removed", (target == null ? data : target).getJSONArray("removed"), "members", (target == null ? data : target).getJSONObject("members"));
    if (target != null) payload.put("group", obj("id", target.getString("id"), "revision", target.getLong("revision"), "anchors", target.optJSONObject("anchors") == null ? obj() : target.getJSONObject("anchors")));
    byte[] key = new byte[32];
    new SecureRandom().nextBytes(key);
    JSONObject b = obj("kind", "lanlink-group-update-v1", "group", data.getString("id"), "to", member.getString("id"), "revision", revision, "issuer", service.deviceId, "chain", certificateChain(), "wrapped", b64(rsa(Cipher.ENCRYPT_MODE, publicKey(member)).doFinal(key)), "body", seal(key, payload));
    if (b.getString("body").length() > 40000) throw new IOException("组更新成员信息过多");
    Signature signature = Signature.getInstance("SHA256withRSA");
    signature.initSign(keys.getPrivate());
    signature.update(bytes(transcript(b)));
    b.put("signature", b64(signature.sign()));
    return b;
  }

  boolean verifies(JSONObject b, JSONObject issuer) throws Exception {
    Signature s = Signature.getInstance("SHA256withRSA");
    s.initVerify(publicKey(issuer));
    s.update(bytes(transcript(b)));
    return s.verify(decode(b.getString("signature")));
  }

  synchronized void refresh() throws Exception {
    if (data.getLong("revision") == 0) return;
    JSONObject members = data.getJSONObject("members");
    JSONArray history = data.getJSONArray("history");
    for (Iterator<String> it = members.keys(); it.hasNext(); ) {
      String id = it.next();
      if (id.equals(service.deviceId) || excluded(id)) continue;
      boolean exists = false;
      for (int i = 0; i < history.length(); i++) {
        JSONObject b = history.getJSONObject(i);
        if (b.optString("to").equals(id) && b.optLong("revision") == data.getLong("revision"))
          exists = true;
      }
      if (!exists) history.put(box(members.getJSONObject(id)));
    }
    compact(null);
  }

  synchronized void accept(JSONObject b) throws Exception {
    if (isDissolved()) throw new IOException("当前组已经解散");
    long rev = b.getLong("revision");
    if (!b.optString("kind").equals("lanlink-group-update-v1")
        || !b.optString("group").equals(data.getString("id"))
        || !b.optString("to").equals(service.deviceId)
        || rev <= data.getLong("revision")
        || rev > System.currentTimeMillis() + 86400000
        || b.getString("body").length() > 40000
        || b.getString("signature").length() > 500
        || b.getString("wrapped").length() > 500) throw new IOException("组更新无效或已处理");
    JSONObject issuer = resolveIssuer(b, b.getString("issuer"), new HashSet<>());
    if (issuer == null || excluded(b.getString("issuer")) || !verifies(b, issuer))
      throw new IOException("组更新签名无效");
    JSONObject payload =
        open(
            rsa(Cipher.DECRYPT_MODE, keys.getPrivate()).doFinal(decode(b.getString("wrapped"))),
            b.getString("body"));
    parseToken(payload.getString("token"));
    JSONArray removed = payload.getJSONArray("removed");
    JSONObject members = payload.getJSONObject("members");
    if (removed.length() > 64
        || members.length() > 16
        || !members.getJSONObject(service.deviceId).getString("key").equals(own().getString("key")))
      throw new IOException("组成员无效");
    for (int i = 0; i < removed.length(); i++)
      if (!id(removed.getString(i)) || removed.getString(i).equals(service.deviceId))
        throw new IOException("成员变更无效");
    for (Iterator<String> it = members.keys(); it.hasNext(); )
      publicKey(members.getJSONObject(it.next()));
    if (payload.has("group")) {
      JSONObject meta = payload.getJSONObject("group").put("members", members).put("removed", removed).put("history", new JSONArray());
      validateMeta(meta); adopt(meta, payload.getString("token"));
      for (int i = 0; i < removed.length(); i++) service.forgetDevice(removed.getString(i));
      service.groupChanged(); publish(); return;
    }
    JSONObject oldMembers = data.getJSONObject("members");
    for (Iterator<String> it = oldMembers.keys(); it.hasNext(); ) {
      String id = it.next();
      data.getJSONObject("anchors").put(id, oldMembers.getJSONObject(id));
    }
    data.put("revision", rev).put("members", members).put("removed", removed);
    cacheRemoved();
    service.token = payload.getString("token");
    for (int i = 0; i < removed.length(); i++) service.forgetDevice(removed.getString(i));
    refresh();
    save();
    service.groupChanged();
    publish();
  }

  synchronized void merge(JSONObject m) throws Exception {
    if (!m.optString("group").equals(data.getString("id"))) return;
    JSONObject members = m.optJSONObject("members");
    if (members == null || members.length() > 16) return;
    String priorMigrations = migrations().toString();
    rememberMigrations(m.optJSONObject("migrations"));
    boolean changed = !priorMigrations.equals(migrations().toString());
    for (Iterator<String> it = members.keys(); it.hasNext(); )
      changed = learn(members.getJSONObject(it.next()), false) || changed;
    JSONArray incoming = m.optJSONArray("history"), history = data.getJSONArray("history");
    int oldCount = history.length();
    for (int i = 0; incoming != null && i < Math.min(1024, incoming.length()); i++) {
      JSONObject b = incoming.getJSONObject(i),
          issuer = data.getJSONObject("members").optJSONObject(b.optString("issuer"));
      if (issuer == null
          || !b.optString("group").equals(data.getString("id"))
          || b.optLong("revision") > data.getLong("revision")
          || b.optString("body").length() > 40000) continue;
      boolean exists = false;
      for (int j = 0; j < history.length(); j++) {
        JSONObject old = history.getJSONObject(j);
        if (old.optLong("revision") == b.optLong("revision")
            && old.optString("to").equals(b.optString("to"))) exists = true;
      }
      if (!exists && history.length() < 1024 && verifies(b, issuer)) {
        history.put(b);
      }
    }
    if (oldCount != history.length()) {
      compact(null);
      Set<JSONObject> kept = new HashSet<>();
      JSONArray current = data.getJSONArray("history");
      for (int i = 0; i < current.length(); i++) kept.add(current.getJSONObject(i));
      for (int i = oldCount; i < history.length(); i++) if (kept.contains(history.get(i))) changed = true;
    }
    if (changed) {
      save();
      publish();
    }
  }

  synchronized void publish() {
    for (Wire p : service.peers.values())
      if (!excluded(p.id))
        try {
          p.send(
              obj(
                  "type",
                  "group-members",
                  "group",
                  data.getString("id"),
                  "members",
                  data.getJSONObject("members"),
                  "history",
                  data.getJSONArray("history"), "migrations", migrations()));
        } catch (Exception ignored) {
        }
  }

  void remove(String id) throws Exception {
    List<Wire> peers;
    Map<String, JSONObject> updates = new HashMap<>();
    synchronized (this) {
      if (!id(id)
          || id.equals(service.deviceId)
          || !service.knownDevices().has(id) && !data.getJSONObject("members").has(id))
        throw new IOException("请选择组内其他设备");
      JSONObject known = service.knownDevices();
      for (Iterator<String> it = known.keys(); it.hasNext(); ) {
        String k = it.next();
        if (!k.equals(id) && !data.getJSONObject("members").has(k))
          throw new IOException("请先让其余组员升级并上线一次，保存设备公钥后才能保留离线成员身份");
      }
      checkHistory();
      if (data.getJSONArray("removed").length() >= 64) throw new IOException("组成员变更过多，请创建新组");
      data.getJSONArray("removed").put(id);
      cacheRemoved();
      JSONObject removedMember = data.getJSONObject("members").optJSONObject(id);
      if (removedMember != null) data.getJSONObject("anchors").put(id, removedMember);
      data.getJSONObject("members").remove(id);
      service.forgetDevice(id);
      service.token = Wire.token();
      data.put("revision", Math.max(System.currentTimeMillis(), data.getLong("revision") + 1));
      refresh();
      save();
      peers = new ArrayList<>(service.peers.values());
      for (Wire p : peers)
        if (!p.id.equals(id) && data.getJSONObject("members").has(p.id))
          updates.put(p.id, box(data.getJSONObject("members").getJSONObject(p.id)));
    }
    for (Wire p : peers)
      try {
        if (p.id.equals(id)) p.send(obj("type", "group-removed"));
        else if (updates.containsKey(p.id))
          p.request("group-update", obj("box", updates.get(p.id)));
      } catch (Exception ignored) {
      }
    service.groupChanged();
    publish();
  }

  synchronized JSONObject recoveryQuery() {
    return obj(
        "kind",
        "lanlink-group-recovery-v1",
        "group",
        data.optString("id"),
        "id",
        service.deviceId,
        "revision",
        data.optLong("revision"));
  }

  synchronized JSONObject recoveryResponse(JSONObject query) throws Exception {
    if (query.optString("kind").equals("lanlink-group-recovery-v1")
        && id(query.optString("id"))
        && query.optLong("revision", -1) >= 0) {
      JSONObject notice = dissolvedGroups().optJSONObject(query.optString("group"));
      if (notice != null) return notice;
      JSONArray boxes = migrations().optJSONArray(query.optString("group"));
      JSONObject found = null;
      for (int i = 0; boxes != null && i < boxes.length(); i++) {
        JSONObject box = boxes.getJSONObject(i);
        if (box.optString("to").equals(query.optString("id")) && box.optLong("revision") > query.optLong("revision") && (found == null || box.optLong("revision") < found.optLong("revision"))) found = box;
      }
      if (found != null) return found;
    }
    if (!query.optString("kind").equals("lanlink-group-recovery-v1")
        || !query.optString("group").equals(data.optString("id"))
        || !id(query.optString("id"))
        || excluded(query.optString("id"))
        || query.optLong("revision", -1) < 0) return null;
    JSONObject result = null;
    JSONArray history = data.getJSONArray("history");
    for (int i = 0; i < history.length(); i++) {
      JSONObject b = history.getJSONObject(i);
      if (b.optString("to").equals(query.optString("id"))
          && b.optLong("revision") > query.optLong("revision")
          && (result == null || b.optLong("revision") < result.optLong("revision"))) result = b;
    }
    return result;
  }

  void announceRecovery() throws Exception {
    byte[] raw = bytes(recoveryQuery().toString());
    Set<InetAddress> targets = new HashSet<>();
    targets.add(InetAddress.getByName("255.255.255.255"));
    Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
    while (interfaces.hasMoreElements())
      for (InterfaceAddress a : interfaces.nextElement().getInterfaceAddresses())
        if (a.getBroadcast() != null) targets.add(a.getBroadcast());
    for (InetAddress a : targets) socket.send(new DatagramPacket(raw, raw.length, a, 45834));
  }

  void start() throws Exception {
    socket = new DatagramSocket(null);
    socket.setReuseAddress(true);
    socket.bind(new InetSocketAddress(45834));
    socket.setBroadcast(true);
    socket.setSoTimeout(250);
    new Thread(
            () -> {
              long next = 0;
              Map<String, Long> replyTimes = new HashMap<>(), replyVersions = new HashMap<>();
              while (!closed) {
                try {
                  if (System.currentTimeMillis() >= next) {
                    next = System.currentTimeMillis() + 2000;
                    announceRecovery();
                  }
                  DatagramPacket packet = new DatagramPacket(new byte[60001], 60001);
                  socket.receive(packet);
                  if (packet.getLength() > 60000) continue;
                  JSONObject m =
                      new JSONObject(
                          new String(
                              packet.getData(),
                              0,
                              packet.getLength(),
                              java.nio.charset.StandardCharsets.UTF_8));
                  if (m.optString("kind").equals("lanlink-group-recovery-v1")) {
                    if (packet.getPort() != 45834) continue;
                    JSONObject reply = recoveryResponse(m);
                    if (reply == null) continue;
                    String id = m.optString("id");
                    long now = System.currentTimeMillis(), version = m.optLong("revision");
                    if (now - replyTimes.getOrDefault(id, 0L) < 1500
                        && replyVersions.getOrDefault(id, -1L) == version) continue;
                    replyTimes.put(id, now);
                    replyVersions.put(id, version);
                    byte[] raw = bytes(reply.toString());
                    if (raw.length <= 60000)
                      socket.send(
                          new DatagramPacket(
                              raw, raw.length, packet.getAddress(), packet.getPort()));
                  } else {
                    if (m.optString("kind").equals("lanlink-group-dissolved-v1"))
                      acceptDissolution(m);
                    else accept(m);
                    next = 0;
                  }
                } catch (Exception ignored) {
                }
              }
            },
            "lanlink-group-recovery")
        .start();
  }

  public void close() {
    closed = true;
    if (socket != null) socket.close();
  }
}
