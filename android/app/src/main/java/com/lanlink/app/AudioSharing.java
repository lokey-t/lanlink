package com.lanlink.app;

import static com.lanlink.app.Wire.obj;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import java.io.IOException;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Same audio-state and audio-route protocol as the two desktops.
 * Access the wire only from the service worker, never while waiting for a request reply. */
final class AudioSharing implements AutoCloseable {
  private final LinkService service;
  private final SharedPreferences prefs;
  private final Map<Wire,JSONObject> remote=new WeakHashMap<>();
  private final Map<Wire,String> sent=new WeakHashMap<>();
  private final Map<Wire,StreamAudio.Host> outputs=new HashMap<>(), mics=new HashMap<>();
  private final Map<Wire,StreamAudio.Player> players=new HashMap<>();
  private final Map<Wire,String> keys=new WeakHashMap<>();
  private static final String[] LANES={"mic","out"};
  private static final String[] GRANTS={"speaker","microphone"};
  private final Set<Wire> onceMic=Collections.newSetFromMap(new WeakHashMap<Wire,Boolean>());
  private final Map<Wire,Long> speakerRequests=new WeakHashMap<>();
  private JSONObject config;
  private boolean closed;

  AudioSharing(LinkService service,SharedPreferences prefs){
    this.service=service;this.prefs=prefs;
    try{config=new JSONObject(prefs.getString("audio_routes","{}"));}catch(Exception e){config=obj();}
  }
  synchronized void migrate() throws Exception {
    if (group().isEmpty() || prefs.getInt("permission_schema",0)>=3) return;
    if (prefs.getInt("permission_schema",0)==2) {
      prefs.edit().putInt("permission_schema",3).apply();
      return;
    }
    JSONObject routes = new JSONObject(config().toString());
    String saved = service.consent.migrate(routes);
    if (!prefs.edit().putInt("permission_schema",3).putString("audio_routes",routes.toString()).putString("device_grants",saved).commit())
      throw new IOException("音频授权迁移保存失败");
    config = routes;
  }
  synchronized void permissionsChanged(String id, String key) {
    if (key != null && !Arrays.asList("audio","microphone").contains(key)) return;
    if (id == null) { if ("microphone".equals(key)) onceMic.clear(); }
    else {
      if (key == null || key.equals("microphone")) onceMic.remove(service.peers.get(id));
      if (key == null || key.equals("audio")) speakerRequests.remove(service.peers.get(id));
    }
    tick();
  }
  private String group(){return service.group==null?"":service.group.data.optString("id");}
  private JSONObject config(){
    String active=group();
    if(active.isEmpty())return obj("rev",0);
    if(!active.equals(config.optString("group")))config=obj("group",active,"rev",0);
    return config;
  }
  // Only a local action in Developer Options can start this session.
  private volatile boolean testing;
  boolean microphoneTesting(){return testing;}
  synchronized void setMicrophoneTesting(boolean enabled){
    if(closed || enabled==testing)return;
    testing=enabled;
    onceMic.clear();
    tick();
  }
  private boolean grant(String id,String kind){
    if(kind.equals("microphone")&&!testing)return false;
    String feature = kind.equals("speaker") ? "audioSharing" : "microphone";
    for (String key : PermissionPolicy.required(feature)) {
      if (!service.allowed(key)) return false;
      if (!service.consent.allowed(id,key) && !(key.equals("microphone") && onceMic.contains(service.peers.get(id)))) return false;
    }
    return true;
  }
  private String target(String lane){
    if ("mic".equals(lane) && !testing) return service.deviceId;
    if ("out".equals(lane) && !service.allowed("audio")) return service.deviceId;
    String controller=service.audioController();
    String value=controller.isEmpty()?config().optString("daily."+lane,service.deviceId):config().optString("remote."+lane,"follow");
    return "follow".equals(value)?controller:value;
  }
  private boolean micReady(){
    return testing && service.uiVisible && service.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED;
  }
  private boolean playbackBlocked(String id) {
    return service.consent.playbackBlocked(id,!prefs.getBoolean("allow_playback",true));
  }
  private boolean accepts(Wire p){return service.deviceId.equals(target("out")) && !playbackBlocked(p.id);}
  private boolean online(Wire p){
    return !closed && p!=null && p.connected && service.peers.get(p.id)==p && p.matchesGroupToken(service.token)
        && service.group!=null && !service.group.excluded(p.id);
  }
  private JSONObject local(){
    return obj("controller",service.audioController(),"mic",target("mic"),"out",target("out"),
        "rev",config().optLong("rev"),"virtual",false,"microphoneTesting",testing,"capture",service.adbAudioAvailable());
  }
  private static boolean valid(String id){return id.matches("[a-zA-Z0-9_-]{1,80}");}
  synchronized void receive(Wire p,JSONObject d){
    if(!online(p)||d==null||!valid(d.optString("mic"))||!valid(d.optString("out"))||d.optLong("rev",-1)<0)return;
    if(!d.optString("controller").isEmpty()&&!valid(d.optString("controller")))return;
    JSONObject route=obj("mic",d.optString("mic"),"out",d.optString("out"),"controller",d.optString("controller"),"rev",d.optLong("rev"));
    try{
      for(String key:new String[]{"microphoneTesting","capture","virtual","canForward","accept","recording","playing","silent"})route.put(key,Boolean.TRUE.equals(d.opt(key)));
      JSONObject h=d.optJSONObject("outHost");
      if(h!=null&&h.optString("key").matches("[a-f0-9]{64}")&&h.optInt("port")>0&&h.optInt("port")<=65535)
        route.put("outHost",obj("port",h.optInt("port"),"key",h.optString("key")));
    }catch(JSONException ignored){return;}
    remote.put(p,route);
  }
  synchronized boolean canSend(Wire p,String lane){
    if(!online(p))return false;
    JSONObject r=remote.get(p);
    if(r==null)return false;
    if("mic".equals(lane))return testing && r.optBoolean("microphoneTesting") && service.deviceId.equals(r.optString("mic")) && r.optBoolean("virtual")
        && grant(p.id,"microphone") && micReady();
    return grant(p.id,"speaker") && p.id.equals(target("out")) && p.id.equals(r.optString("out")) && r.optBoolean("accept") && service.adbAudioAvailable();
  }
  JSONObject change(JSONObject a,Wire peer)throws Exception{
    boolean microphone="mic".equals(a.optString("kind")) || "both".equals(a.optString("kind")) || "microphone".equals(a.optString("grant"));
    if(microphone&&!testing)throw new IOException("请先在本机开发者选项中开启麦克风测试");
    String owner=a.getString("owner");
    if(peer==null && !service.deviceId.equals(owner)){
      Wire target=service.peers.get(owner);
      if(target==null)throw new IOException("设备不在线");
      return target.request("audio-route",a);
    }
    String dest=a.getString("target"), permission=a.optString("grant");
    if (!valid(dest)) throw new IOException("音频目标无效");
    if (peer==null && permission.equals("restorePlayback") && a.optBoolean("enabled") && playbackBlocked(dest)) {
      service.restoreLegacyPlayback(service.peers.get(dest));
      tick();
      return obj("message","已解除此设备的旧版播放限制");
    }
    if (peer==null && Arrays.asList(GRANTS).contains(permission)) {
      Wire target=service.peers.get(dest);
      if (!online(target) || !(a.opt("enabled") instanceof Boolean)) throw new IOException("授权无效");
      boolean once=permission.equals("microphone") && a.optBoolean("once") && a.getBoolean("enabled");
      synchronized (service) {
        if (!online(target)) throw new IOException("设备连接已结束");
        service.setDevicePermission(dest,PermissionPolicy.audioKey(permission),a.getBoolean("enabled") && !once);
        if (once) synchronized (this) { if(testing)onceMic.add(target); }
      }
      tick();
      return obj("message","音频授权已保存");
    }
    synchronized(this){
      if(microphone&&!testing)throw new IOException("麦克风测试已结束");
      if(closed || group().isEmpty() || !service.deviceId.equals(owner))throw new IOException("音频设备不匹配");
      if(peer!=null && !online(peer))throw new IOException("设备连接已结束");
      if(microphone && peer!=null && (!remote.containsKey(peer)||!remote.get(peer).optBoolean("microphoneTesting")))
        throw new IOException("对端未开启麦克风测试");
      if(peer!=null && a.has("grant"))throw new IOException("请在本机设置音频授权");
      JSONObject next=new JSONObject(config().toString());
      String controller=service.audioController(), kind=a.getString("kind");
      if(!controller.equals(a.getString("controller"))||next.optLong("rev")!=a.getLong("rev"))
        throw new IOException("配置已变化，请重新操作");
      if(!Arrays.asList("mic","out","both").contains(kind))throw new IOException("音频类型无效");
      String receiver=dest.equals("follow") ? controller : dest;
      if (!kind.equals("mic") && !receiver.equals(service.deviceId) && !service.allowed("audio"))
        throw new IOException("请在「"+service.name+"」开启扬声器转发");
      if(!kind.equals("mic") && peer!=null && !grant(peer.id,"speaker")){
        speakerRequests.put(peer,android.os.SystemClock.elapsedRealtime()+120000);
        throw new IOException("请在「"+service.name+"」打开音频共享，点击「"+peer.info.optString("name","请求设备")+"」旁的“扬声器转发”，再重试。");
      }
      if(dest.equals("follow")&&controller.isEmpty())throw new IOException("远程桌面未开启");
      if(!dest.equals("follow")&&!dest.equals(service.deviceId)){
        Wire p=service.peers.get(dest);
        if(!online(p)||!remote.containsKey(p))throw new IOException("对端未支持音频共享");
        if(!kind.equals("out"))throw new IOException("Android 暂不支持将远端麦克风设为系统输入，可单独移动输出");
      }
      if(!receiver.equals(service.deviceId) && !kind.equals("mic") && !grant(receiver,"speaker"))
        throw new IOException("请在「"+service.name+"」允许向目标设备转发扬声器声音");
      for(String lane:LANES)if(kind.equals("both")||kind.equals(lane))
        next.put((controller.isEmpty()?"daily.":"remote.")+lane,dest);
      next.put("rev",next.optLong("rev")+1);
      if(!prefs.edit().putString("audio_routes",next.toString()).commit())throw new IOException("音频设置保存失败");
      config=next;
    }
    tick();return obj("message","音频设置已保存");
  }
  synchronized void forget(String id){
    for(String key:GRANTS)config.remove(key+"."+id);
    for(String mode:new String[]{"daily.","remote."})for(String k:LANES)
      if(id.equals(config.optString(mode+k)))config.remove(mode+k);
    prefs.edit().putString("audio_routes",config.toString()).apply();
  }
  synchronized JSONArray rows(){
    JSONArray rows=new JSONArray();
    JSONObject me=local();
    try{
      rows.put(me.put("id",service.deviceId).put("name",service.name).put("ready",true).put("local",true));
      for(Wire p:service.peers.values()){
        if(!online(p))continue;
        JSONObject r=remote.get(p),row=obj("id",p.id,"name",p.info.optString("name",p.id),"ready",r!=null);
        for(String key:GRANTS)row.put(key,grant(p.id,key));
        row.put("microphoneGranted",testing && (service.consent.allowed(p.id,"microphone") || onceMic.contains(p)));
        row.put("legacyPlaybackBlocked",playbackBlocked(p.id));
        row.put("speakerRequested",speakerRequests.getOrDefault(p,0L)>android.os.SystemClock.elapsedRealtime()&&!grant(p.id,"speaker"));
        if(r!=null){
          row.put("microphoneRequested",testing && r.optBoolean("microphoneTesting") && service.allowed("microphone") && r.optBoolean("virtual") && service.deviceId.equals(r.optString("mic"))
              && !grant(p.id,"microphone") && !service.consent.recorded(p.id,"microphone"));
          if(r.has("canForward"))row.put("canForward",r.optBoolean("canForward"));
          for(String key:new String[]{"mic","out","rev","controller","virtual","capture","microphoneTesting"})row.put(key,r.opt(key));
          if(testing && service.deviceId.equals(r.optString("mic")))
            row.put("micStatus",!r.optBoolean("virtual")?"LanLink 虚拟麦克风未就绪":!grant(p.id,"microphone")?"待本机允许麦克风接管":
                !micReady()?"需前台和录音权限":r.optBoolean("recording")?"共享中":"连接中");
          if(service.deviceId.equals(r.optString("out")))row.put("outStatus",!service.deviceId.equals(target("out"))?"防回声暂停":!accepts(p)?"旧版播放限制":!r.optBoolean("canForward")?"对端未允许扬声器转发":
              players.containsKey(p)&&players.get(p).playing()?"播放中":"连接中");
        }
        rows.put(row);
      }
      for(int i=0;i<rows.length();i++){
        JSONObject row=rows.getJSONObject(i);
        if(!row.optBoolean("ready"))continue;
        for(String k:LANES){
          String dest=row.optString(k);
          if(dest.equals(row.optString("id")))continue;
          Wire p=service.peers.get(dest);
          if(!dest.equals(service.deviceId)&&p==null)row.put(k+"Status","等待上线");
          else if(row==me){
            JSONObject r=remote.get(p);
            row.put(k+"Status",k.equals("mic")?"系统输入不支持":!grant(dest,"speaker")?"本机未允许扬声器转发":!service.adbAudioAvailable()?"需 ADB 授权":
              r!=null&&!dest.equals(r.optString("out"))?"防回声暂停":r==null||!r.optBoolean("accept")?"对端暂停播放":
              !r.optBoolean("playing")?"连接中":r.optBoolean("silent")?"未收到媒体声音":"已转移");
          }
        }
      }
    }catch(Exception e){android.util.Log.w("LanLinkAudio","Audio status unavailable",e);}
    return rows;
  }
  private void host(Map<Wire,StreamAudio.Host> map,Wire p,String kind,JSONObject d)throws Exception{
    if(!canSend(p,kind))return;
    StreamAudio.Host h=map.get(p);
    if(h==null||!h.running()){h=new StreamAudio.Host(service,p,kind);map.put(p,h);}
    d.put(kind+"Host",h.info());
  }
  private JSONObject playback(Wire p){
    JSONObject r=remote.get(p);
    if(!online(p)||r==null||!r.optBoolean("canForward")||!accepts(p)||!service.deviceId.equals(r.optString("out")))return null;
    JSONObject h=r.optJSONObject("outHost");
    if(h==null||!h.optString("key").matches("[0-9a-f]{64}")||h.optInt("port")<1||h.optInt("port")>65535)return null;
    return obj("protocol",1,"port",h.optInt("port"),"key",h.optString("key"));
  }
  private void prune(Map<Wire,StreamAudio.Host> map,String kind){
    for(Wire p:new ArrayList<>(map.keySet()))if(!canSend(p,kind))map.remove(p).close();
  }
  synchronized void tick(){
    if(closed||service.group==null)return;
    prune(outputs,"out");prune(mics,"mic");
    for(Wire p:new ArrayList<>(players.keySet())){
      JSONObject h=playback(p);
      if(h==null||!h.optString("key").equals(keys.get(p)))players.remove(p).close();
    }
    for(Wire p:service.peers.values())try{
      if(!online(p))continue;
      JSONObject d=local().put("canForward",grant(p.id,"speaker")).put("accept",accepts(p)).put("allowMic",grant(p.id,"microphone")&&micReady());
      host(outputs,p,"out",d);host(mics,p,"mic",d);
      JSONObject h=playback(p);
      if(h!=null&&!players.containsKey(p)){
        players.put(p,new StreamAudio.Player(p.socket.getInetAddress().getHostAddress(),h));
        keys.put(p,h.getString("key"));
      }
      d.put("playing",players.containsKey(p)&&players.get(p).playing());
      if(!d.toString().equals(sent.get(p))){
        p.send(obj("type","audio-state","route",d));sent.put(p,d.toString());
      }
    }catch(Exception e){android.util.Log.w("LanLinkAudio","Route unavailable",e);}
  }
  synchronized void reset(){
    for(StreamAudio.Host h:outputs.values())h.close();
    for(StreamAudio.Host h:mics.values())h.close();
    for(StreamAudio.Player p:players.values())p.close();
    speakerRequests.clear();onceMic.clear();outputs.clear();mics.clear();players.clear();keys.clear();remote.clear();sent.clear();
  }
  public synchronized void close(){closed=true;reset();}
}
