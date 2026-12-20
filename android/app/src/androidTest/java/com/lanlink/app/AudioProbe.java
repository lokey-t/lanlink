package com.lanlink.app;

import static com.lanlink.app.Wire.obj;
import android.content.SharedPreferences;
import android.os.Bundle;
import java.lang.reflect.Field;
import java.net.Socket;
import java.util.UUID;
import org.json.JSONObject;

/** Disposable emulator only. A separate in-memory service uses the test runner's ephemeral group. */
final class AudioProbe {
  private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
  private static void set(LinkService s,String key,Object value)throws Exception{
    Field f=LinkService.class.getDeclaredField(key);f.setAccessible(true);f.set(s,value);
  }
  static void run(MainActivity app,Bundle options)throws Exception{
    LinkService s=new LinkService();
    s.name="Emulator";s.deviceId=UUID.randomUUID().toString();s.token=options.getString("testToken");
    SharedPreferences prefs=app.getSharedPreferences("audio-test-"+s.deviceId,0);
    s.group=LinkService.instance.group;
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
      check(audio.rows().getJSONObject(1).optString("outStatus").equals("待本机授权"),"audio before grant");
      audio.change(obj("owner",s.deviceId,"grant","listen","target",peer.id,"enabled",true),null);
      for(int n=0;n<120;n++){
        audio.tick();Thread.sleep(50);
        if(audio.rows().getJSONObject(1).optString("outStatus").equals("播放中"))break;
      }
      check(audio.rows().getJSONObject(1).optString("outStatus").equals("播放中"),"no desktop audio");
      audio.tick();Thread.sleep(400);
      audio.change(obj("owner",s.deviceId,"grant","listen","target",peer.id,"enabled",false),null);
      check(audio.rows().getJSONObject(1).optString("outStatus").equals("待本机授权"),"revoke failed");
      JSONObject edit=obj("owner",s.deviceId,"controller","","kind","out","target",peer.id,"rev",2);
      try{audio.change(edit,peer);throw new AssertionError("unauthorized write");}catch(java.io.IOException expected){}
      check(audio.rows().getJSONObject(1).optBoolean("manageRequested"),"request shown on owner");
      check(!audio.rows().getJSONObject(1).optBoolean("manage"),"request cannot grant itself");
      check(audio.rows().getJSONObject(0).getLong("rev")==2,"request cannot change route");
      audio.change(obj("owner",s.deviceId,"grant","manage","target",peer.id,"enabled",true),null);
      check(!audio.rows().getJSONObject(1).optBoolean("manageRequested"),"approval clears request");
      edit.put("rev",3);
      audio.change(edit,peer);
      try{audio.change(edit,null);throw new AssertionError("stale edit");}catch(java.io.IOException expected){}
      set(s,"owner",peer.id);set(s,"ownerPointer",false);set(s,"ownerScreen",true);set(s,"ownerUntil",System.currentTimeMillis()+5000);
      check(audio.rows().getJSONObject(0).optString("mic").equals(peer.id),"controller default");
      audio.change(obj("owner",s.deviceId,"controller",peer.id,"kind","both","target",s.deviceId,"rev",4),null);
      set(s,"owner",null);
      check(audio.rows().getJSONObject(0).optString("out").equals(peer.id),"daily restore");
      set(s,"owner",peer.id);
      check(audio.rows().getJSONObject(0).optString("out").equals(s.deviceId),"remote recall");
      check(new AudioSharing(s,prefs).rows().getJSONObject(0).optString("out").equals(s.deviceId),"restart");
    }finally{audio.close();app.deleteSharedPreferences("audio-test-"+s.deviceId);}
  }
}
