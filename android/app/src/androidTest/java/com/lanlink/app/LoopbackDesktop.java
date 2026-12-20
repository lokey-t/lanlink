package com.lanlink.app;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.UUID;
import org.json.JSONObject;

/** A test desktop that survives service heartbeats and keeps pending drag offers alive. */
final class LoopbackDesktop implements AutoCloseable, Wire.Listener {
  final Wire peer;
  private final Wire desktop;
  private final LinkService service;
  volatile String lastStatusId;

  LoopbackDesktop(LinkService service) throws Exception {
    this.service = service;
    byte[] key = Wire.parseToken(service.token);
    InetAddress address = InetAddress.getLoopbackAddress();
    try (ServerSocket listener = new ServerSocket(0, 1, address)) {
      peer = new Wire(new Socket(address, listener.getLocalPort()),
          Wire.obj("id", service.deviceId, "name", "测试手机"), key, this);
      desktop = new Wire(listener.accept(), Wire.obj("id", UUID.randomUUID().toString(),
          "name", "测试电脑", "platform", "windows"), key, this);
    }
    try {
      peer.start();
      desktop.start();
      long deadline = System.nanoTime() + 5_000_000_000L;
      while (!peer.connected || !desktop.connected) {
        if (System.nanoTime() >= deadline) throw new java.io.IOException("Test desktop handshake timed out");
        Thread.sleep(20);
      }
    } catch (Exception e) {
      close();
      throw e;
    }
  }

  void attach() { service.peers.put(peer.id, peer); }
  public void ready(Wire p) {}
  public void closed(Wire p) { if (p == peer && p.id != null) service.closed(p); }

  public void message(Wire p, JSONObject m) {
    try {
      if ("ping".equals(m.optString("type"))) p.send(Wire.obj("type", "pong"));
      if (!"request".equals(m.optString("type"))) return;
      JSONObject result = Wire.obj();
      if ("stage-status".equals(m.optString("method"))) {
        lastStatusId = m.getJSONObject("args").getString("id");
        result.put("available", true);
      }
      p.send(Wire.obj("type", "response", "id", m.getString("id"), "result", result));
    } catch (Exception e) {
      p.close();
    }
  }

  public void close() {
    if (peer.id != null) service.peers.remove(peer.id, peer);
    peer.close();
    desktop.close();
  }
}
