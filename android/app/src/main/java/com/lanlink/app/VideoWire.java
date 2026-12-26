package com.lanlink.app;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.security.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.json.JSONObject;

/** Binary video v1: challenge authentication, per-session AES-GCM, strict frame sequence. */
public final class VideoWire implements AutoCloseable {
  static final int MAX = 4 * 1024 * 1024;
  static final int PCM_PACKET_BYTES = 3840;
  final Socket socket;
  final DataInputStream input;
  final DataOutputStream output;
  byte[] key;
  long sequence;
  private final ByteBuffer header = ByteBuffer.allocate(14);
  private final ByteBuffer prefix = ByteBuffer.allocate(12);
  private byte[] ciphertext = new byte[0];

  // Only the producer and the queues holding a picture own it. A slow viewer
  // never blocks the codec waiting for a free buffer. Bound idle storage too.
  static final class Pool {
    private final byte[][] spare = new byte[12][];
    private int count, bytes;

    synchronized Frame acquire(int length, int width, int height, boolean key) {
      int size = length <= 1024 ? 1024 : Integer.highestOneBit(length - 1) << 1;
      if (size > 512 * 1024) return new Frame(new byte[length], width, height, true, key);
      byte[] data = null;
      for (int i = 0; i < count; i++) {
        if (spare[i].length != size) continue;
        data = spare[i];
        spare[i] = spare[--count];
        spare[count] = null;
        bytes -= size;
        break;
      }
      Frame frame = new Frame(data == null ? new byte[size] : data, 0, length, width, height, true, key);
      frame.pool = this;
      return frame;
    }

    private synchronized void recycle(byte[] data) {
      while (count > 0 && (count == spare.length || bytes + data.length > 2 * 1024 * 1024)) {
        bytes -= spare[--count].length;
        spare[count] = null;
      }
      spare[count++] = data;
      bytes += data.length;
    }
  }

  public static final class Frame {
    public final byte[] data;
    public final int offset, length;
    private Pool pool;
    private int references = 1;
    public int width, height;
    public boolean h264, key, heartbeat, audio;
    public long time;
    boolean hevc; // Only negotiated QUIC access units may switch codecs at an IDR.
    long pointer; // Optional x, y, source width and height, each unsigned 16 bits.
    long queuedAt; // Local monotonic arrival time; never serialized.

    public Frame(byte[] data, int width, int height, boolean h264, boolean key) {
      this(data, 0, data.length, width, height, h264, key);
    }

    Frame(byte[] data, int offset, int length, int width, int height, boolean h264, boolean key) {
      if (offset < 0 || length < 0 || offset > data.length - length)
        throw new IllegalArgumentException("Invalid frame range");
      this.data = data;
      this.offset = offset;
      this.length = length;
      this.width = width;
      this.height = height;
      this.h264 = h264;
      this.key = key;
      this.time = System.currentTimeMillis();
    }

    synchronized Frame retain() {
      if (pool == null) return this;
      if (references == 0) throw new IllegalStateException("Picture already released");
      references++;
      return this;
    }

    synchronized void release() {
      if (pool == null) return;
      if (references == 0) throw new IllegalStateException("Picture already released");
      if (--references == 0) pool.recycle(data);
    }

    void putHeader(ByteBuffer target, int flags) {
      target.put((byte) (heartbeat ? 3 : h264 ? 2 : 1)).put((byte) (key ? 1 : 0))
          .putShort((short) width).putShort((short) height).putShort((short) flags).putLong(time);
    }
  }

  static byte[] random() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    return bytes;
  }

  static byte[] join(byte[]... parts) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) out.write(p);
    return out.toByteArray();
  }

  static byte[] mac(byte[] key, String label, byte[] sn, byte[] cn) throws Exception {
    return Wire.hmac(key, join(Wire.bytes(label), sn, cn));
  }

  static byte[] unhex(String hex) throws IOException {
    if (hex == null || !hex.matches("[a-f0-9]{64}")) throw new IOException("串流密钥无效");
    byte[] bytes = new byte[32];
    for (int i = 0; i < 32; i++)
      bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
    return bytes;
  }

  VideoWire(Socket socket) throws IOException {
    this.socket = socket;
    socket.setTcpNoDelay(true);
    socket.setSoTimeout(6000);
    input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
    output = new DataOutputStream(socket.getOutputStream());
  }

  static VideoWire accept(Socket socket, byte[] secret) throws Exception {
    VideoWire wire = new VideoWire(socket);
    byte[] sn = random(), cn = new byte[32], proof = new byte[32];
    wire.output.write(sn);
    wire.input.readFully(cn);
    wire.input.readFully(proof);
    if (!MessageDigest.isEqual(proof, mac(secret, "auth", sn, cn)))
      throw new IOException("串流身份验证失败");
    wire.output.write(mac(secret, "ack", sn, cn));
    wire.key = mac(secret, "media", sn, cn);
    return wire;
  }

  public static VideoWire connect(String host, JSONObject info) throws Exception {
    int port = info.getInt("port");
    if (info.optInt("protocol") != 1 || port < 1 || port > 65535) throw new IOException("串流协商无效");
    Socket socket = new Socket();
    try {
      socket.connect(new InetSocketAddress(host, port), 5000);
      VideoWire wire = new VideoWire(socket);
      byte[] secret = unhex(info.getString("key")),
          sn = new byte[32],
          cn = random(),
          ack = new byte[32];
      wire.input.readFully(sn);
      wire.output.write(join(cn, mac(secret, "auth", sn, cn)));
      wire.input.readFully(ack);
      if (!MessageDigest.isEqual(ack, mac(secret, "ack", sn, cn)))
        throw new IOException("串流身份验证失败");
      wire.key = mac(secret, "media", sn, cn);
      return wire;
    } catch (Exception error) {
      socket.close();
      throw error;
    }
  }

  private Cipher cipher(int mode) throws Exception {
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(
        mode,
        new SecretKeySpec(key, "AES"),
        new GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(sequence).array()));
    cipher.updateAAD(
        join(Wire.bytes("lanlink-video-v1"), ByteBuffer.allocate(8).putLong(sequence).array()));
    return cipher;
  }

  static void validate(Frame f) throws IOException {
    if (f.width < 1
        || f.height < 1
        || f.width > 4096
        || f.height > 4096
        || (long) f.width * f.height > 8388608
        || f.length > MAX - 64
        || f.audio && f.length != PCM_PACKET_BYTES) throw new IOException("媒体帧尺寸无效");
  }

  private byte[] buffer(int size) {
    if (size > 512 * 1024) return new byte[size];
    if (ciphertext.length < size) ciphertext = new byte[Integer.highestOneBit(size - 1) << 1];
    return ciphertext;
  }

  public synchronized void send(Frame f) throws Exception {
    validate(f);
    header.clear();
    header
            .put((byte) (f.audio ? 4 : f.heartbeat ? 3 : f.h264 ? 2 : 1))
            .put((byte) (f.key ? 1 : 0))
            .putShort((short) f.width)
            .putShort((short) f.height)
            .putLong(f.time);
    Cipher enc = cipher(Cipher.ENCRYPT_MODE);
    byte[] packet = buffer(12 + enc.getOutputSize(14 + f.length));
    int n = enc.update(header.array(), 0, 14, packet, 12);
    n += enc.doFinal(f.data, f.offset, f.length, packet, 12 + n);
    prefix.clear();
    prefix.putInt(8 + n).putLong(sequence++);
    System.arraycopy(prefix.array(), 0, packet, 0, 12);
    output.write(packet, 0, 12 + n);
    output.flush();
  }

  public Frame next() throws Exception {
    return next(false);
  }

  Frame next(boolean audioOnly) throws Exception {
    int size = input.readInt();
    if (size < 38 || size > (audioOnly ? PCM_PACKET_BYTES + 38 : MAX) || input.readLong() != sequence)
      throw new IOException("视频帧序号或长度无效");
    byte[] bytes = buffer(size - 8);
    input.readFully(bytes, 0, size - 8);
    ByteBuffer b = ByteBuffer.wrap(cipher(Cipher.DECRYPT_MODE).doFinal(bytes, 0, size - 8));
    sequence++;
    int codec = b.get() & 255;
    if (audioOnly ? codec != 3 && codec != 4 : codec < 1 || codec > 3)
      throw new IOException("媒体编码无效");
    boolean keyframe = b.get() == 1;
    int w = b.getShort() & 65535, h = b.getShort() & 65535;
    long time = b.getLong();
    // Audio consumers operate on whole PCM packets. Video can reference the
    // authenticated plaintext directly, independent of the next socket read.
    Frame frame = audioOnly
        ? new Frame(java.util.Arrays.copyOfRange(b.array(), b.position(), b.limit()), w, h, false, keyframe)
        : new Frame(b.array(), b.position(), b.remaining(), w, h, codec == 2, keyframe);
    frame.heartbeat = codec == 3;
    frame.audio = codec == 4;
    frame.time = time;
    validate(frame);
    return frame;
  }

  public void close() {
    try {
      socket.close();
    } catch (IOException ignored) {
    }
  }
}
