package com.lanlink.app;

import static com.lanlink.app.Wire.obj;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.SystemClock;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.UUID;
import org.json.JSONObject;

/** Disposable emulator only. A separate in-memory service uses the test runner's ephemeral group. */
final class AudioProbe {
  private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
  private static void set(LinkService s,String key,Object value)throws Exception{
    Field f=LinkService.class.getDeclaredField(key);f.setAccessible(true);f.set(s,value);
  }
  private static void playbackBacklog()throws Exception{
    StreamAudio.PlaybackQueue queue=new StreamAudio.PlaybackQueue();
    for(int n=0;n<100;n++)
      queue.offer(new VideoWire.Frame(new byte[]{(byte)n},1,1,false,false));
    check(queue.take().data[0]==98 && queue.take().data[0]==99,"played stale burst");
    VideoWire.Frame stale=new VideoWire.Frame(new byte[1],1,1,false,false);
    queue.offer(stale);
    stale.queuedAt-=1000;
    VideoWire.Frame fresh=new VideoWire.Frame(new byte[1],1,1,false,false);
    queue.offer(fresh);
    check(queue.take()==fresh,"expired packet reached AudioTrack");
    queue.offer(fresh);
    queue.end();
    try{queue.take();throw new AssertionError("queued audio survived disconnect");}
    catch(java.io.IOException expected){}
  }
  static long burstMillis;
  private static void playbackBurst()throws Exception{
    byte[] key=VideoWire.random();
    try(ServerSocket server=new ServerSocket(0,1,java.net.InetAddress.getByName("127.0.0.1"));
        StreamAudio.Player player=new StreamAudio.Player("127.0.0.1",
            obj("protocol",1,"port",server.getLocalPort(),"key",Wire.hex(key)))){
      server.setSoTimeout(5000);
      try(Socket socket=server.accept();VideoWire writer=VideoWire.accept(socket,key)){
        VideoWire.Frame packet=new VideoWire.Frame(new byte[StreamAudio.PACKET],1,1,false,false);
        packet.audio=true;
        for(int i=1;i<=10;i++){packet.time=i;writer.send(packet);Thread.sleep(20);}
        check(player.playing(),"AudioTrack did not start");
        long start=SystemClock.elapsedRealtime();
        for(int i=11;i<=110;i++){packet.time=i;writer.send(packet);}
        while(player.playedThrough!=110 && SystemClock.elapsedRealtime()-start<1500)Thread.sleep(5);
        burstMillis=SystemClock.elapsedRealtime()-start;
        check(player.playedThrough==110 && burstMillis<750,"2s burst stalled player: "+burstMillis);
      }
    }
  }
  private static void sendTone(LinkService s,Wire peer)throws Exception{
    AudioSharing audio=s.audioSharing;
    s.shell=LinkService.instance.shell;
    for(int i=0;i<100&&!s.adbAudioAvailable();i++)Thread.sleep(50);
    check(s.adbAudioAvailable(),"no authorized shell audio helper");
    short[] tone=new short[StreamAudio.RATE*2];
    for(int i=0;i<StreamAudio.RATE;i++)
      tone[2*i]=tone[2*i+1]=(short)(2000*Math.sin(2*Math.PI*440*i/StreamAudio.RATE));
    AudioTrack track=new AudioTrack.Builder()
        .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setAudioFormat(StreamAudio.format(AudioFormat.CHANNEL_OUT_STEREO))
        .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(tone.length*2).build();
    try{
      check(track.write(tone,0,tone.length)==tone.length,"tone write");
      track.setLoopPoints(0,StreamAudio.RATE,-1);
      for(int i=0;i<120;i++){
        audio.tick();Thread.sleep(50);
        if("未收到媒体声音".equals(audio.rows().getJSONObject(0).optString("outStatus")))break;
      }
      check("未收到媒体声音".equals(audio.rows().getJSONObject(0).optString("outStatus")),"silence reported as playing");
      track.play();
      for(int i=0;i<240;i++){
        audio.tick();Thread.sleep(50);
        if("已转移".equals(audio.rows().getJSONObject(0).optString("outStatus")))break;
      }
      check("已转移".equals(audio.rows().getJSONObject(0).optString("outStatus")),
          "desktop did not acknowledge Android audio: "+audio.rows());
      Thread.sleep(800);
      s.setDevicePermission(peer.id,"audio",false);
      check(!audio.canSend(peer,"out"),"revoked speaker still sending");
      Thread.sleep(300);
    }finally{track.release();}
  }
  static void run(MainActivity app,Bundle options)throws Exception{
    playbackBacklog();
    playbackBurst();
    LinkService s=new LinkService(){{attachBaseContext(app);}};
    s.name="Emulator";s.deviceId=UUID.randomUUID().toString();s.token=options.getString("testToken");
    SharedPreferences prefs=app.getSharedPreferences("audio-test-"+s.deviceId,0);
    s.group=LinkService.instance.group;
    set(s,"prefs",prefs);
    s.consent=new DeviceConsent("{}");
    JSONObject old=obj("manage.prior",false,"listen.prior",true,"microphone.prior",true);
    DeviceConsent restored=new DeviceConsent(s.consent.migrate(old));
    check(!restored.allowed("prior","audio") && !restored.playbackBlocked("prior",false) && restored.allowed("prior","microphone") && old.length()==0,"migration");
    AudioSharing audio=s.audioSharing=new AudioSharing(s,prefs);
    Wire.Listener listener=new Wire.Listener(){
      public void ready(Wire p){s.peers.put(p.id,p);}
      public void message(Wire p,JSONObject m){
        if("audio-state".equals(m.optString("type")))audio.receive(p,m.optJSONObject("route"));
      }
      public void closed(Wire p){if(p.id!=null)s.peers.remove(p.id,p);}
    };
    try(Wire peer=new Wire(new Socket("10.0.2.2",Integer.parseInt(options.getString("audioProbe"))),
        obj("id",s.deviceId,"name",s.name),Wire.parseToken(s.token),listener)){
      peer.start();
      for(int n=0;n<100;n++){
        audio.tick();Thread.sleep(50);
        if(audio.rows().length()==2&&audio.rows().getJSONObject(1).optBoolean("ready"))break;
      }
      check(audio.rows().length()==2,"wire not connected");
      check(s.consent.allowed(peer.id,"audio") && !s.consent.playbackBlocked(peer.id,false) && !s.consent.allowed(peer.id,"microphone"),"default permissions");
      s.setDevicePermission(peer.id,"audio",false);
      check(!s.consent.allowed(peer.id,"audio"),"local speaker forwarding disabled");
      for(int n=0;n<120;n++){
        audio.tick();Thread.sleep(50);
        if(audio.rows().getJSONObject(1).optString("outStatus").equals("播放中"))break;
      }
      check(audio.rows().getJSONObject(1).optString("outStatus").equals("播放中"),"no desktop audio");
      audio.tick();Thread.sleep(400);
      prefs.edit().putBoolean("allow_playback",false).commit();
      audio.tick();
      check(audio.rows().getJSONObject(1).optString("outStatus").equals("旧版播放限制"),"old playback revocation preserved");
      audio.change(obj("owner",s.deviceId,"grant","restorePlayback","target",peer.id,"enabled",true),null);
      DeviceConsent saved=new DeviceConsent(prefs.getString("device_grants","{}"));
      check(!saved.playbackBlocked(peer.id,true) && !saved.allowed(peer.id,"audio"),"revoke persistence");
      JSONObject edit=obj("owner",s.deviceId,"controller","","kind","out","target",peer.id,"rev",0);
      try{audio.change(edit,peer);throw new AssertionError("unauthorized write");}catch(java.io.IOException expected){}
      check(audio.rows().getJSONObject(1).optBoolean("speakerRequested"),"request shown on owner");
      check(!audio.rows().getJSONObject(1).optBoolean("speaker"),"request cannot grant itself");
      check(audio.rows().getJSONObject(0).getLong("rev")==0,"request cannot change route");
      audio.change(obj("owner",s.deviceId,"grant","speaker","target",peer.id,"enabled",true),null);
      check(!audio.rows().getJSONObject(1).optBoolean("speakerRequested"),"approval clears request");
      edit.put("rev",0);
      audio.change(edit,peer);
      try{audio.change(edit,null);throw new AssertionError("stale edit");}catch(java.io.IOException expected){}
      set(s,"owner",peer.id);set(s,"ownerPointer",false);set(s,"ownerScreen",true);set(s,"ownerUntil",System.currentTimeMillis()+5000);
      check(!audio.microphoneTesting() && audio.rows().getJSONObject(0).optString("mic").equals(s.deviceId),"mic off by default");
      try{audio.change(obj("owner",s.deviceId,"controller",peer.id,"kind","both","target",s.deviceId,"rev",1),peer);
        throw new AssertionError("peer must not activate microphone");}catch(java.io.IOException expected){}
      audio.setMicrophoneTesting(true);
      check(audio.rows().getJSONObject(0).optString("mic").equals(peer.id),"opt-in controller default");
      audio.change(obj("owner",s.deviceId,"controller",peer.id,"kind","both","target",s.deviceId,"rev",1),null);
      audio.setMicrophoneTesting(false);
      check(!audio.microphoneTesting(),"stop experiment");
      set(s,"owner",null);
      check(audio.rows().getJSONObject(0).optString("out").equals(peer.id),"daily restore");
      set(s,"owner",peer.id);
      check(audio.rows().getJSONObject(0).optString("out").equals(s.deviceId),"remote recall");
      check(new AudioSharing(s,prefs).rows().getJSONObject(0).optString("out").equals(s.deviceId),"restart");
      set(s,"owner",null);
      sendTone(s,peer);
    }finally{audio.close();app.deleteSharedPreferences("audio-test-"+s.deviceId);}
  }
}
