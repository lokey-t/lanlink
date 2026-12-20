package com.lanlink.app;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.json.*;

/** Independent authenticated binary file transport; no file payload on the input connection. */
final class BulkTransfer implements AutoCloseable {
  static final int CHUNK=192*1024;
  static final long MIB=1024L*1024, LEGACY_RATE=32*MIB, MAX_RATE=128*MIB;
  private final java.util.concurrent.atomic.AtomicInteger downloads=new java.util.concurrent.atomic.AtomicInteger();

  // Same budgets as src/bulk.js. Protect congested links without penalizing
  // every file just because there is a keyboard or mouse lease.
  static long mediaBudget(long bitrate,boolean pressure){
    if(bitrate<2000000 || pressure)return Math.max(8192,Math.min(128*1024,bitrate*15/800));
    return (bitrate>=8000000?16:bitrate>=4000000?8:2)*MIB;
  }
  static final class Pacer {
    private long due=System.nanoTime();
    void charge(int bytes,long rate)throws InterruptedException{
      long now=System.nanoTime();
      due=Math.max(due+bytes*1000000000L/rate,now-20000000L);
      long wait=due-now;
      if(wait>=4000000L)Thread.sleep(wait/1000000L,(int)(wait%1000000L));
    }
  }
  final LinkService service;
  final Set<ServerSocket> servers=ConcurrentHashMap.newKeySet();
  final Set<Socket> sockets=ConcurrentHashMap.newKeySet();
  static final class Slot {long nextAt,until;Slot(long now){nextAt=now;until=now+10000;}}
  final Map<String,Slot> quicStreams=new HashMap<>();
  static long requestedRate(JSONObject args)throws IOException{if(!args.has("maxRate"))return LEGACY_RATE;Object value=args.opt("maxRate");if(!(value instanceof Number))throw new IOException("文件速率无效");double rate=((Number)value).doubleValue();if(!Double.isFinite(rate)||rate!=Math.floor(rate)||rate<128||rate>MAX_RATE)throw new IOException("文件速率无效");return (long)rate;}
  static int slice(long rate,int requested){return Math.max(1,Math.min(CHUNK,Math.min(requested,Math.max(128,(int)(rate/10)))));}
  synchronized long rate(){long now=android.os.SystemClock.elapsedRealtime();quicStreams.values().removeIf(slot->slot.until<now);return service.bulkRate()/Math.max(1,servers.size()+sockets.size()+quicStreams.size());}
  byte[] quicBytes(Wire peer,JSONObject args)throws Exception{
    service.requireClipboardPermission(peer);long requested=requestedRate(args);int requestedBytes=LinkService.fileChunkLimit(args);String key=peer.id+":"+args.getString("offerId")+":"+args.getString("fileId");long now=android.os.SystemClock.elapsedRealtime(),start;int maxBytes;
    synchronized(this){rate();Slot slot=quicStreams.get(key);if(slot==null){if(quicStreams.size()>=16)throw new IOException("文件传输会话已满");slot=new Slot(now);quicStreams.put(key,slot);}long budget=Math.min(rate(),requested);maxBytes=slice(budget,requestedBytes);start=Math.max(now,slot.nextAt);slot.nextAt=start+maxBytes*1000L/budget;slot.until=slot.nextAt+10000;}
    try{if(start>now)Thread.sleep(start-now);service.requireClipboardPermission(peer);if(!peer.connected||service.peers.get(peer.id)!=peer)throw new IOException("文件连接已结束");byte[] data=service.fileBytes(new JSONObject(args.toString()).put("maxBytes",maxBytes),peer.id);if(args.has("end")&&args.getLong("offset")+data.length>=args.getLong("end"))synchronized(this){quicStreams.remove(key);}return data;}
    catch(Exception error){synchronized(this){quicStreams.remove(key);}throw error;}
  }
  BulkTransfer(LinkService service){this.service=service;}
  static Cipher cipher(byte[] key,long seq,int mode)throws Exception{Cipher c=Cipher.getInstance("AES/GCM/NoPadding");c.init(mode,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,ByteBuffer.allocate(12).putInt(0).putLong(seq).array()));c.updateAAD(Wire.bytes("lanlink-bulk-v1:"+seq));return c;}
  static final class Reader implements AutoCloseable {
    final VideoWire wire;final boolean completeAck;long seq;
    Reader(VideoWire wire,boolean completeAck){this.wire=wire;this.completeAck=completeAck;}
    void complete(long end)throws Exception{if(completeAck){wire.output.write(Wire.hmac(wire.key,Wire.bytes("bulk-complete:"+end)));wire.output.flush();}}
    byte[] next()throws Exception{int length=wire.input.readInt();if(length<48||length>CHUNK+48)throw new IOException("文件块无效");byte[] bytes=new byte[length];wire.input.readFully(bytes);byte[] plain=cipher(wire.key,seq++,Cipher.DECRYPT_MODE).doFinal(bytes),data=Arrays.copyOfRange(plain,32,plain.length);if(!java.security.MessageDigest.isEqual(Arrays.copyOf(plain,32),Wire.sha(data)))throw new IOException("文件校验失败");return data;}
    public void close(){wire.close();}
  }
  static Reader connect(Wire peer,JSONObject info)throws Exception{return new Reader(VideoWire.connect(peer.socket.getInetAddress().getHostAddress(),info),info.optBoolean("completeAck"));}
  interface Progress { void update(long bytes)throws Exception; }
  interface Check { void run()throws Exception; }

  // Clipboard and staging must use the same transport selection, lease and
  // pacing. Keep only verified, committed offsets when changing transport.
  void receive(String source,String offerId,String fileId,long end,OutputStream out,
      Check check,Progress progress,java.util.function.Consumer<Reader> readerChanged)throws Exception {
    long offset=0,negotiated=0;
    int retries=0;
    Reader reader=null;
    Wire connected=null;
    boolean preferQuic=false;
    Pacer pace=new Pacer();
    downloads.incrementAndGet();
    try {
      while(offset<end){
        check.run();
        Wire peer=service.peer(source);
        service.requireClipboardPermission(peer);
        JSONObject caps=peer.info==null?null:peer.info.optJSONObject("capabilities");
        boolean bulk=caps!=null && caps.optInt("bulk")==1;
        boolean quic=peer.quicConn!=0 && peer.fastPath==null;
        long limit=caps!=null && caps.optInt("bulkFast")==1?MAX_RATE:LEGACY_RATE;
        long budget=Math.max(128,Math.min(limit,service.bulkRate()/downloads.get()));
        if(reader!=null && (connected!=peer || budget<negotiated*.75 || budget>negotiated*1.5)){
          reader.close();reader=null;readerChanged.accept(null);
        }
        JSONObject args=Wire.obj("offerId",offerId,"fileId",fileId,"offset",offset,"end",end,"maxRate",budget);
        byte[] bytes;
        if(reader==null && quic && (preferQuic || !bulk || end<MIB)){
          args.put("maxBytes",slice(budget,CHUNK));
          try { bytes=service.quic.file(peer,args); }
          catch(Exception failure){
            check.run();
            String reason=String.valueOf(failure.getMessage());
            if(!bulk || reason.contains("校验") || reason.contains("授权") || reason.contains("过期"))throw failure;
            service.quic.drop(peer);
            continue;
          }
        }else if(bulk){
          try {
            if(reader==null){
              reader=connect(peer,peer.request("bulkOpen",args.put("completeAck",true)));
              negotiated=budget;connected=peer;readerChanged.accept(reader);check.run();
            }
            bytes=reader.next();
          }catch(EOFException|SocketException|SocketTimeoutException interrupted){
            if(reader!=null){reader.close();reader=null;readerChanged.accept(null);}
            check.run();
            if(retries++>=2)throw interrupted;
            if(quic)preferQuic=true;
            else Thread.sleep(500);
            continue;
          }
        }else{
          JSONObject reply=peer.request("fileChunk",args);
          bytes=Base64.getDecoder().decode(reply.getString("data"));
          if(!Wire.hex(Wire.sha(bytes)).equals(reply.getString("sha256")))throw new IOException("文件校验失败");
        }
        check.run();
        if(!peer.connected || service.peers.get(source)!=peer)throw new IOException("文件连接已结束");
        service.requireClipboardPermission(peer);
        if(bytes.length==0 || bytes.length>CHUNK || bytes.length>end-offset)throw new IOException("文件校验失败");
        out.write(bytes);
        offset+=bytes.length;
        progress.update(offset);
        if(offset<end)pace.charge(bytes.length,budget);
      }
      check.run();
      if(reader!=null)reader.complete(end);
    } finally {
      downloads.decrementAndGet();
      if(reader!=null)reader.close();
      readerChanged.accept(null);
    }
  }

  synchronized JSONObject open(Wire peer,JSONObject args)throws Exception{
    service.requireClipboardPermission(peer);final long requested=requestedRate(args);final int requestedBytes=LinkService.fileChunkLimit(args);if(servers.size()+sockets.size()>=16)throw new IOException("文件传输会话已满");
    long offset=args.getLong("offset"),end=args.getLong("end");if(offset<0||end<offset)throw new IOException("文件范围无效");service.fileBytes(new JSONObject(args.toString()).put("maxBytes",1),peer.id);
    ServerSocket server=new ServerSocket(0);server.setSoTimeout(6000);servers.add(server);byte[] secret=VideoWire.random();
    service.jobs.execute(()->{Socket socket=null;try(LinkService.FileCursor cursor=service.new FileCursor()){socket=server.accept();synchronized(this){servers.remove(server);sockets.add(socket);}server.close();VideoWire wire=VideoWire.accept(socket,secret);long position=offset,seq=0;Pacer pace=new Pacer();
      while(position<end){service.requireClipboardPermission(peer);if(!peer.connected)throw new IOException("文件连接已结束");long rate=Math.min(rate(),requested);int maxBytes=slice(rate,requestedBytes);JSONObject request=new JSONObject(args.toString()).put("offset",position).put("maxBytes",maxBytes);byte[] data=cursor.read(request,peer.id);if(data.length>end-position)data=Arrays.copyOf(data,(int)(end-position));if(data.length==0)throw new IOException("文件已变化");byte[] encrypted=cipher(wire.key,seq++,Cipher.ENCRYPT_MODE).doFinal(VideoWire.join(Wire.sha(data),data));wire.output.writeInt(encrypted.length);wire.output.write(encrypted);wire.output.flush();position+=data.length;
      if(position<end)pace.charge(data.length,rate);}
      if(args.optBoolean("completeAck")){byte[] ack=new byte[32];wire.input.readFully(ack);if(!java.security.MessageDigest.isEqual(ack,Wire.hmac(wire.key,Wire.bytes("bulk-complete:"+end))))throw new IOException("文件接收确认无效");}
    }catch(Exception ignored){}finally{servers.remove(server);try{server.close();}catch(Exception ignored){}if(socket!=null){sockets.remove(socket);try{socket.close();}catch(Exception ignored){}}}});
    return Wire.obj("protocol",1,"port",server.getLocalPort(),"key",Wire.hex(secret),"completeAck",args.optBoolean("completeAck"));
  }
  public void close(){for(ServerSocket server:servers)try{server.close();}catch(Exception ignored){}for(Socket socket:sockets)try{socket.close();}catch(Exception ignored){}servers.clear();sockets.clear();synchronized(this){quicStreams.clear();}}
}
