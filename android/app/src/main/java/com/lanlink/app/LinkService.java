package com.lanlink.app;

import static com.lanlink.app.Wire.obj;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.graphics.*;
import android.hardware.display.*;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.*;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.*;
import android.provider.OpenableColumns;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public class LinkService extends Service implements Wire.Listener {
  public static volatile LinkService instance;
  StagingFiles staging;
  final RuntimeLogs runtimeLogs = new RuntimeLogs();
  public volatile JSONObject remoteCursor;
  public volatile String cursorPeer;
  public final ConcurrentHashMap<String, Wire> peers = new ConcurrentHashMap<>();
  final Set<AuxLink> auxLinks = ConcurrentHashMap.newKeySet();
  private final Set<Wire> sockets = ConcurrentHashMap.newKeySet();
  private final Set<String> connecting = ConcurrentHashMap.newKeySet();
  public final ExecutorService jobs = Executors.newFixedThreadPool(6);
  final ThreadPoolExecutor inputJobs =
      new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(128));
  private final ScheduledExecutorService clock = Executors.newScheduledThreadPool(2);
  private final Handler main = new Handler(Looper.getMainLooper());
  private SharedPreferences prefs;
  volatile AudioSharing audioSharing;
  String audioController() {
    String id=owner;
    return id!=null && ownerScreen && !ownerPointer && ownerUntil>System.currentTimeMillis() && peers.containsKey(id) ? id : "";
  }
  ShizukuAuthorization shizuku;
  private RemoteDisplay remoteDisplay;
  BackgroundRecovery backgroundRecovery;
  KeepAlive keepAlive;
  GroupKeys group;
  final GroupLayout groupLayout = new GroupLayout(this);
  final ExternalDevices externals = new ExternalDevices(this);
  /** The Bluetooth device being driven through the computer in {@link #active}; null otherwise. */
  public volatile String relayExternal;
  private EdgeGlow edgeGlow;
  private long inboundGeneration;
  private final Map<Wire,String> preparedInbound = new WeakHashMap<>();
  private final Map<Wire,LinkedHashSet<String>> stoppedInbound = new WeakHashMap<>();
  public volatile String endedPeer;
  public volatile long endedAt;
  public String deviceId, name;
  final QuicManager quic=new QuicManager(this);
  public volatile String token;
  public volatile Pairing pairing;
  public volatile String status = "正在启动", active;
  private volatile String owner;
  private boolean ownerFallbackAccepted;
  private volatile boolean ownerPointer,ownerScreen;
  private String ownerEdgeSession;
  private final PhonePointer phonePointer = new PhonePointer(Build.VERSION.SDK_INT);
  private boolean gameLocked;
  private synchronized JSONObject pointerGame(JSONObject reply,boolean playing,String session) throws JSONException {
    if(session==null || !session.equals(ownerEdgeSession) || !ownerPointer || owner==null)return reply;
    boolean overlay=android.provider.Settings.canDrawOverlays(this);
    if(playing && !gameLocked && overlay)main.post(()->EdgeGlow.showGameNotice(this));
    if (gameLocked != playing) phonePointer.reset();
    gameLocked=playing;
    return reply.put("gameActive",playing).put("notifyHere",!overlay);
  }
  private long ownerGlowSeq;
  private volatile long glowGeneration;
  private volatile boolean ownerNativePointer;
  private volatile RootCapture rootCapture;
  private long rootCaptureRetry;

  public boolean rootEnabled() {
    return prefs.getBoolean("root_mode", false);
  }

  public boolean adbRevoked() {
    return prefs.getBoolean("adb_revoked", false);
  }

  public boolean adbAuthorized() {
    return !adbRevoked()
        && getSharedPreferences("adb-helper", 0).getBoolean("adb_authorized", false);
  }

  boolean nonRootAuthorized() {
    return adbAuthorized() || shizuku != null && shizuku.authorized();
  }

  public void enableAdbAuthorization() {
    prefs.edit().putBoolean("adb_revoked", false).apply();
    status = "已允许电脑授权，请在电脑安卓授权页选择本机";
  }

  public synchronized void revokeAdbAuthorization() {
    prefs.edit().putBoolean("adb_revoked", true).apply();
    shell.revokeAdb();
    if (!rootEnabled() && shell.shizukuReady()) {
      status = "ADB 授权已解除，已切换至 Shizuku";
      dismissPermissionNotice();
      return;
    }
    String previous = owner;
    owner = null;
    releaseInput();
    if (previous != null) {
      Wire peer = peers.get(previous);
      if (peer != null)
        try {
          peer.send(obj("type", "control-ended"));
        } catch (Exception ignored) {
        }
    }
    if (!rootEnabled()) stopProjection();
    dismissPermissionNotice();
    status = "已解除本应用的 ADB 授权";
  }

  synchronized void onShizukuDisabled() {
    if (rootEnabled() || shell.ready()) return;
    String previous = owner;
    owner = null;
    releaseInput();
    stopProjection();
    if (previous != null) {
      Wire peer = peers.get(previous);
      if (peer != null) try { peer.send(obj("type", "control-ended")); } catch (Exception ignored) {}
    }
    dismissPermissionNotice();
  }

  public void rename(String value) throws IOException {
    value = value.trim();
    if (value.isEmpty() || value.length() > 40 || value.matches("(?s).*[\\p{Cntrl}].*"))
      throw new IOException("请输入 1–40 字的设备名称");
    if (!prefs.edit().putString("name", value).commit()) throw new IOException("设备名称保存失败");
    name = value;
    lastCapabilities = null;
  }

  synchronized void restoreLegacyPlayback(Wire peer) throws IOException {
    if (peer == null || peers.get(peer.id) != peer || group.excluded(peer.id)) throw new IOException("设备已离线");
    String previous = prefs.getString("device_grants", "{}");
    if (!prefs.edit().putString("device_grants",consent.restorePlayback(peer.id)).commit()) {
      consent = new DeviceConsent(previous);
      throw new IOException("无法解除旧版播放限制");
    }
  }

  public synchronized void setDevicePermission(String id, String key, boolean enabled)
      throws IOException {
    if (!authorizationDevices().has(id))
      throw new IOException("设备不在当前组中");
    String previous = prefs.getString("device_grants", "{}");
    String saved = consent.setPermission(id, key, enabled);
    if (!prefs.edit().putString("device_grants", saved).commit()) {
      consent = new DeviceConsent(previous);
      throw new IOException("权限保存失败");
    }
    if (audioSharing != null) audioSharing.permissionsChanged(id, key);
    if (!enabled && id.equals(owner) && (key.equals("input") || ownerScreen && (key.equals("screen") || key.equals("audio")))) {
      owner = null;
      releaseInput();
      Wire peer = peers.get(id);
      if (peer != null)
        try {
          peer.send(obj("type", "control-ended"));
        } catch (Exception ignored) {
        }
    }
    if (!enabled && (key.equals("screen") || key.equals("audio"))) {
      screenViewers.remove(id);
      closeVideoHost(id);
    }
    if (!enabled && key.equals("clipboard") && clip != null && id.equals(clip.optString("source")))
      {clip=null;groupClipboard.prune();}
    PermissionNotice.Request guide = permissionNotice.peek(System.currentTimeMillis());
    if (!enabled || guide == null || !guide.explicit) permissionNotice.removePeer(id);
  }

  public boolean rootActive() {
    return rootEnabled() && shell != null && shell.rootReady();
  }

  private final java.util.concurrent.atomic.AtomicBoolean rootChanging =
      new java.util.concurrent.atomic.AtomicBoolean();

  public boolean rootModeChanging() {
    return rootChanging.get();
  }

  public void setRootMode(boolean enabled) throws Exception {
    if (!rootChanging.compareAndSet(false, true)) throw new IOException("权限模式正在切换，请稍候");
    try {
      if (enabled) {
        try {
          shell.root();
          if (projection != null || rootCapture != null) stopProjection();
          boolean restored=rootEnabled();
          prefs.edit().putBoolean("root_mode", true).commit();
          if (!restored) RootPermissions.enable(this);
          onHelperAuthenticated();
          status = "已 Root 授权";
          dismissPermissionNotice();
        } catch (Exception error) {
          shell.disableRoot();
          prefs.edit().putBoolean("root_mode", false).commit();
          throw error;
        }
      } else {
        owner = null;
        releaseInput();
        stopProjection();
        RootPermissions.restore(this);
        prefs.edit().putBoolean("root_mode", false).commit();
        shell.disableRoot();
        status = "Root 模式已关闭";
      }
    } finally {
      rootChanging.set(false);
    }
  }

  private String notifiedController, lastCapabilities;
  private volatile long ownerUntil;
  private boolean keepBright;
  private String outgoingPending;
  private volatile String outgoingViewer;
  private volatile long viewerBulkRate=8*BulkTransfer.MIB;
  private boolean outgoingCancelled, outgoingReleasing;
  private String outgoingSession;
  private final Map<String, Long> screenViewers = new ConcurrentHashMap<>();
  private volatile boolean running;
  private ServerSocket server;
  private DatagramSocket discovery;
  private WifiManager.MulticastLock multicast;
  private volatile MediaProjection projection;
  private final ProjectionIdle projectionIdle = new ProjectionIdle();
  private final Map<String, Long> discoveryReplies = new HashMap<>();
  private android.net.ConnectivityManager.NetworkCallback networkCallback;
  private VirtualDisplay display;
  private ImageReader reader;
  private final HandlerThread captureThread = new HandlerThread("lanlink-jpeg-capture");
  private Handler captureHandler;
  private final Map<String, VideoHost> videoHosts = new ConcurrentHashMap<>();
  private static final class VideoOpening {
    final Wire peer;
    final boolean h264;
    VideoOpening(Wire peer, boolean h264) { this.peer = peer; this.h264 = h264; }
  }
  private final Map<String, VideoOpening> openingVideoHosts = new ConcurrentHashMap<>();
  private volatile SharedVideoSource sharedVideoSource;
  private volatile boolean projectionJpegFallback;
  private volatile VideoEncoder videoEncoder;
  private volatile byte[] jpeg;
  private int screenWidth, screenHeight;
  private volatile long lastFrame;
  volatile JSONObject clip;
  private final Map<String, Map<String, Uri>> offers = new ConcurrentHashMap<>();
  final BulkTransfer bulk=new BulkTransfer(this);
  private final Map<String, Long> offerExpiry = new ConcurrentHashMap<>();
  private volatile boolean settingClipboard;final GroupClipboard groupClipboard=new GroupClipboard(this);
  private final java.util.concurrent.atomic.AtomicBoolean receiving =
      new java.util.concurrent.atomic.AtomicBoolean();
  private final ClipboardManager.OnPrimaryClipChangedListener clipListener =
      () -> {
        if (allowed("clipboard") && groupClipboard.upload())
          jobs.execute(
              () -> {
                try {
                  publishClipboard(false);
                } catch (Exception e) {
                  status = e.getMessage();
                }
              });
      };
  private ClipboardManager clipboard;
  public ShellChannel shell;
  final PermissionNotice permissionNotice = new PermissionNotice();
  DeviceConsent consent;
  final Map<String,JSONObject> peerAccess = new ConcurrentHashMap<>();
  final Set<String> accessPolling = ConcurrentHashMap.newKeySet();
  private long lastAccessPoll;
  public volatile boolean uiVisible;

  public boolean privilegedScreenReady() {
    RootCapture capture = rootCapture;
    return shell != null && shell.ready() || capture != null && capture.running();
  }

  public boolean screenReady() {
    return projection != null || privilegedScreenReady();
  }

  boolean adbAudioAvailable() { return Build.VERSION.SDK_INT >= 31 && shell != null && shell.adbAudioReady(); }

  boolean ownsRemoteAudio(Wire peer) {
    return peer.id.equals(owner) && ownerScreen && allowed("audio") && consent.allowed(peer.id,"audio") && !ownerPointer && ownerUntil > System.currentTimeMillis();
  }

  synchronized RootCapture requireRemoteAudio(Wire peer) throws IOException {
    requireScreen(peer);
    RootCapture source = rootCapture;
    if (!adbAudioAvailable() || !ownsRemoteAudio(peer) || source == null || !source.running()
        || !allowed("input") || !consent.allowed(peer.id, "input"))
      throw new IOException("ADB 声音仅在已授权的桌面控制期间可用");
    return source;
  }

  public void dismissPermissionNotice() {
    permissionNotice.dismiss();
    cancelPermissionNotifications();
  }

  void cancelPermissionNotifications() {
    NotificationManager notifications = getSystemService(NotificationManager.class);
    notifications.cancel(2);
  }

  public void clearResolvedPermissionNotice() {
    PermissionNotice.Request request = permissionNotice.peek(System.currentTimeMillis());
    if (request == null || request.explicit || request.needs.contains("consent")) return;
    for (String need : request.needs) {
      if (need.equals("adb") && !rootEnabled() && !nonRootAuthorized()) return;
      if (need.equals("input")
          && (!allowed("input") || !shell.ready() || shell.lastInputError != null)) return;
      if (need.equals("screen") && (!allowed("screen") || !screenReady())) return;
      if (Arrays.asList(PermissionPolicy.ALL).contains(need) && !allowed(need)) return;
    }
    dismissPermissionNotice();
  }

  private void needPermission(Wire peer, String need) {
    if ("microphone".equals(need)) return;
    // Only an authenticated, currently connected peer can produce a local prompt.
    if (peers.get(peer.id) != peer) return;
    String label = peer.info.optString("name", Language.t("已配对设备"));
    label = label.replaceAll("[\\p{Cntrl}]", " ");
    if (label.length() > 60) label = label.substring(0, 60);
    final String device = label;
    if (!permissionNotice.offer(peer.id, device, need, System.currentTimeMillis())) return;
    status = device + (need.equals("consent") ? Language.t(" 请求首次控制，请在手机确认") : Language.t(" 请求协作，请在手机上开启所需权限"));
    main.post(
        () -> {
          PermissionNotice.Request pending = permissionNotice.peek(System.currentTimeMillis());
          if (uiVisible || pending == null || !pending.peer.equals(peer.id) || !pending.needs.contains(need)) return;
          Intent open =
              new Intent(this, MainActivity.class)
                  .setAction("com.lanlink.app.PERMISSIONS")
                  .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
          PendingIntent target =
              PendingIntent.getActivity(
                  this, 2, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
          String explanation = need.equals("consent") ? Language.t("首次控制需要你同意，点击选择允许的功能")
                  : Language.t("需要开启手机权限，点击查看并设置");
          Notification n =
              new Notification.Builder(this, "lanlink-permissions")
                  .setSmallIcon(R.drawable.lanlink_notification)
                  .setContentTitle(device + Language.t(" 请求协作"))
                  .setContentText(explanation)
                  .setStyle(
                      new Notification.BigTextStyle()
                          .bigText(
                              need.equals("consent")
                                  ? Language.t("首次控制需要你同意。点击选择允许的功能，同意后记住此设备。")
                                  : Language.t("点击查看缺少的权限和设置入口，已具备的权限会显示已授权。")))
                  .setContentIntent(target)
                  .setAutoCancel(true)
                  .setOnlyAlertOnce(true)
                  .setVisibility(Notification.VISIBILITY_PRIVATE)
                  .setTimeoutAfter(PermissionNotice.TTL)
                  .addAction(new Notification.Action.Builder(null, Language.t("查看权限"), target).build())
                  .build();
          // Notification denial must not break the protocol error response; the in-app card
          // remains.
          try {
            getSystemService(NotificationManager.class).notify(2, n);
          } catch (SecurityException ignored) {
          }
        });
  }

  private void requireInputPermission(Wire p) throws IOException {
    requireConsent(p, "input");
    if (rootModeChanging()) throw new IOException("INPUT_RECOVERING: 权限模式正在切换，请稍候");
    if (adbRevoked() && !rootEnabled() && !nonRootAuthorized())
      throw new IOException("CONSENT_DENIED: 手机已解除 ADB 授权，请在手机重新开启");
    if (!allowed("input") || !shell.ready() || shell.lastInputError != null) {
      if (allowed("input") && shell.recovering())
        throw new IOException("INPUT_RECOVERING: 输入助手正在重连，请稍候");
      needPermission(p, "input");
      throw new IOException(
          "PERMISSION_REQUIRED: "
              + (shell.lastInputError != null
                  ? shell.lastInputError
                  : "手机输入助手尚未就绪，请恢复 ADB 连接或开启 Root 模式"));
    }
  }

  private void checkControlPermissions(Wire p, boolean screen) throws Exception {
    for (String key : PermissionPolicy.required(screen ? "remoteDesktop" : "sharedMouse")) {
      requireConsent(p, key);
      if (!allowed(key)) {
        needPermission(p,key);
        throw new IOException("PERMISSION_REQUIRED: 请在手机开启" + PermissionPolicy.label(key));
      }
    }
  }

  private void prepareControl(Wire p, boolean screen) throws Exception {
    checkControlPermissions(p, screen);
    if (shell.ready() && (!shell.inputVerified || shell.lastInputError != null)) {
      try {
        shell.request(obj("method", "probe"));
      } catch (Exception error) {
        if (!String.valueOf(error.getMessage()).startsWith("PERMISSION_REQUIRED:")) throw error;
      }
    }
    requireInputPermission(p);
    if (screen) requireScreen(p);
  }

  public long screenIdleDelay() {
    return prefs.getLong("screen_idle_delay", 60_000);
  }

  public void setScreenIdleDelay(long delay) {
    boolean valid = false;
    for (long option : ProjectionIdle.OPTIONS) if (option == delay) valid = true;
    if (!valid) return;
    prefs.edit().putLong("screen_idle_delay", delay).apply();
    main.post(this::updateProjectionIdle);
  }

  void updateProjectionIdle() {
    if (!running || (projection == null && rootCapture == null)) return;
    if (projectionIdle.expired(
        controlledBy() != null, SystemClock.elapsedRealtime(), screenIdleDelay())) {
      stopProjection();
      status = "桌面控制已结束，屏幕共享已按设置关闭";
    }
  }

  void screenSessionStarted() {
    main.post(() -> projectionIdle.expired(true, SystemClock.elapsedRealtime(), screenIdleDelay()));
  }

  void screenSessionEnded() {
    main.post(() -> {
      if (!hasVideoHosts()) projectionJpegFallback = false;
      updateProjectionIdle();
    });
  }

  private void requireConsent(Wire p, String key) throws IOException {
    if (group != null && group.isDissolved()) throw new IOException("当前组已解散");
    if (group != null && group.excluded(p.id) || peers.get(p.id) != p)
      throw new IOException("设备连接已结束");

    String name = p.info.optString("name", "已配对设备").replaceAll("[\\p{Cntrl}]", " ");
    if (name.length() > 60) name = name.substring(0, 60);
    try {
      consent.require(p.id, name, key);
    } catch (IOException e) {
      if (e.getMessage().startsWith("CONSENT_PENDING:")) needPermission(p, "consent");
      throw e;
    }
  }

  boolean canShareClipboard(String id) {
    return consent.allowed(id,"clipboard");
  }

  public synchronized void decideConsent(DeviceConsent.Request request, boolean accepted, JSONObject permissions)
      throws IOException {
    if (!peers.containsKey(request.id)) throw new IOException("设备已断开");
    String previous = prefs.getString("device_grants","{}");
    String saved = consent.decide(request.id, request.requestId, accepted, permissions);
    SharedPreferences.Editor decision = prefs.edit().putString("device_grants", saved);
    if (!decision.commit()) {
      consent = new DeviceConsent(previous);
      throw new IOException("设备授权保存失败，请重试");
    }
    dismissPermissionNotice();
  }

  public synchronized void revokeConsent(String id) {
    closeVideoHost(id);
    prefs.edit().putString("device_grants", consent.revoke(id)).apply();
    if (audioSharing != null) audioSharing.permissionsChanged(id, null);
    if (id.equals(owner)) {
      owner = null;
      releaseInput();
    }
    if (clip != null && id.equals(clip.optString("source"))) clip = null;
    permissionNotice.removePeer(id);
  }

  private float px = .5f, py = .5f, downX, downY;
  private long downTime;
  private boolean touched;

  public android.os.IBinder onBind(Intent i) {
    return null;
  }

  public boolean allowed(String key) {
    return Arrays.asList(PermissionPolicy.ALL).contains(key) && prefs.getBoolean("allow_" + key, true);
  }

  public synchronized void setAllowed(String key, boolean value) {
    if (!Arrays.asList(PermissionPolicy.ALL).contains(key)) return;
    prefs.edit().putBoolean("allow_" + key, value).apply();
    if (audioSharing != null) audioSharing.permissionsChanged(null, key);
    if (!value && (key.equals("input") || ownerScreen && (key.equals("screen") || key.equals("audio")))) {
      if (owner != null) closeVideoHost(owner);
      owner = null;
      releaseInput();
    }
    if (!value && key.equals("screen")) stopProjection();
  }

  public void onCreate() {
    super.onCreate();
    runtimeLogs.add("正在启动设备服务");
    Language.initialize(this);
    captureThread.start();
    captureHandler = new Handler(captureThread.getLooper());
    instance = this;
    prefs = getSharedPreferences("identity", MODE_PRIVATE);
    remoteDisplay = new RemoteDisplay(this);
    backgroundRecovery = new BackgroundRecovery(this);
    keepAlive = new KeepAlive(this,prefs);
    if (prefs.contains("paused_peers")) prefs.edit().remove("paused_peers").apply();
    consent = new DeviceConsent(prefs.getString("device_grants", "{}"));
    deviceId = prefs.getString("id", UUID.randomUUID().toString());
    token = prefs.getString("token", Wire.token());
    name = prefs.getString("name", Build.MODEL);
    prefs
        .edit()
        .putString("id", deviceId)
        .putString("token", token)
        .putString("name", name)
        .apply();
    createNotificationChannels();
    startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
    clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
    clipboard.addPrimaryClipChangedListener(clipListener);
    shell = new ShellChannel(this);
    shizuku = new ShizukuAuthorization(this);
    staging=new StagingFiles(this);
    if (rootEnabled())
      jobs.execute(
          () -> {
            try {
              setRootMode(true);
            } catch (Exception e) {
              status = e.getMessage();
            }
          });
    running = true;
    audioSharing = new AudioSharing(this,prefs);
    jobs.execute(this::network);
    clock.scheduleAtFixedRate(this::tick, 1, 1, TimeUnit.SECONDS);
    networkCallback =
        new android.net.ConnectivityManager.NetworkCallback() {
          public void onAvailable(android.net.Network network) {
            clock.execute(LinkService.this::announce);
          }
        };
    getSystemService(android.net.ConnectivityManager.class)
        .registerDefaultNetworkCallback(networkCallback);
  }

  private String stageNotificationSignature="",stageNotificationToken="";
  void updateStageNotification(){
    main.post(()->{
      if(staging==null||!running)return;
      JSONArray pending=staging.pending();NotificationManager nm=getSystemService(NotificationManager.class);
      if(pending.length()==0){nm.cancel(17);stageNotificationSignature="";stageNotificationToken="";return;}
      JSONObject first=pending.optJSONObject(0),version=first.optJSONObject("preview");
      String token=version==null?first.optString("id"):version.optString("id");
      String signature=token+":"+pending.length();if(signature.equals(stageNotificationSignature))return;
      if(!token.equals(stageNotificationToken))nm.cancel(17);stageNotificationToken=token;stageNotificationSignature=signature;
      Intent open=new Intent(this,MainActivity.class).setAction("com.lanlink.app.FILES");
      Notification.Builder notice=new Notification.Builder(this,"lanlink-files")
        .setSmallIcon(R.drawable.lanlink_notification).setContentTitle(Language.t("收到文件")+" · "+first.optString("sourceName"))
        .setContentText(first.optJSONObject("offer").optString("name")+(pending.length()>1?" · "+pending.length()+" "+Language.t("文件"):""))
        .setContentIntent(PendingIntent.getActivity(this,17,open,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE))
        .setAutoCancel(false).setOnlyAlertOnce(true);
      for(boolean accept:new boolean[]{true,false}){
        String action=accept?"stage-accept":"stage-reject";
        Intent intent=new Intent(this,LinkService.class).setAction(action).setData(Uri.parse("lanlink://file-preview/"+token+"/"+action)).putExtra("token",token);
        notice.addAction(new Notification.Action.Builder(null,Language.t(accept?"接受":"拒绝"),PendingIntent.getService(this,17,intent,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE)).build());
      }
      try{nm.notify(17,notice.build());}catch(SecurityException ignored){}
    });
  }
  private void createNotificationChannels() {
    getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("lanlink-files",Language.t("收到文件"),NotificationManager.IMPORTANCE_HIGH));
    NotificationManager nm = getSystemService(NotificationManager.class);
    nm.deleteNotificationChannel("lanlink-audio-permission");
    nm.createNotificationChannel(
        new NotificationChannel("lanlink", Language.t("局域网协作"), NotificationManager.IMPORTANCE_LOW));
    nm.createNotificationChannel(
        new NotificationChannel(
            "lanlink-permissions", Language.t("协作权限提醒"), NotificationManager.IMPORTANCE_DEFAULT));
  }

  void refreshLanguage() {
    Language.refresh(this);
    createNotificationChannels();
    try { getSystemService(NotificationManager.class).notify(1, notification()); }
    catch (SecurityException ignored) { /* Language changes also work with notifications disabled. */ }
  }

  @Override public void onConfigurationChanged(android.content.res.Configuration configuration) {
    super.onConfigurationChanged(configuration);
    refreshLanguage();
  }

  private Notification notification() {
    String controller = controlledBy();
    Intent stop =
        new Intent(this, LinkService.class).setAction(controller == null ? "stop" : "stop-control");
    return new Notification.Builder(this, "lanlink")
        .setContentTitle(controller == null ? Language.t("LanLink 正在运行") : Language.t("正在被 ") + controller + Language.t(" 控制 / 共享屏幕"))
        .setContentText(controller == null ? Language.t("同组设备可使用你已开启的功能") : Language.t("可随时结束本次控制"))
        .setSmallIcon(R.drawable.lanlink_notification)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
        .addAction(
            new Notification.Action.Builder(
                    null,
                    controller == null ? Language.t("停止协作") : Language.t("结束控制"),
                    PendingIntent.getService(
                        this, controller == null ? 1 : 3, stop, PendingIntent.FLAG_IMMUTABLE))
                .build())
        .setOngoing(true)
        .build();
  }

  public int onStartCommand(Intent i, int flags, int startId) {
    String action=i==null?null:i.getAction();
    if ("stop".equals(action)) {
      keepAlive.stop();
      backgroundRecovery.stopped();
      stopSelf();
      return START_NOT_STICKY;
    }
    if (!KeepAlive.OPEN.equals(action) && (keepAlive.stopped() || i==null && !keepAlive.recovery())) {
      stopSelf();
      return START_NOT_STICKY;
    }
    if ("stage-accept".equals(action) || "stage-reject".equals(action)) {
      jobs.execute(()->{
        try { if(staging!=null)staging.handlePending(i.getStringExtra("token"),"stage-accept".equals(action)); }
        catch(Exception e){status=String.valueOf(e.getMessage());}
        updateStageNotification();
      });
    } else if ("stop-control".equals(action)) stopInbound();
    return keepAlive.start(action);
  }

  void onHelperAuthenticated() {
    main.post(()->{
      if (running && instance==this && shell!=null && shell.ready()
          && (rootActive() || nonRootAuthorized())) keepAlive.injected();
    });
  }

  private volatile String qualityBuild = "";
  private final ConnectionQualityProbe qualityProbe = new ConnectionQualityProbe();

  public JSONObject capabilities() {
    if (qualityBuild.isEmpty()) {
      try (java.io.InputStream input = getAssets().open("build-info.json")) {
        qualityBuild = new JSONObject(AssetText.read(input))
            .optString("buildId", "unknown");
      } catch (Exception ignored) { qualityBuild = "unknown"; }
    }
    android.util.DisplayMetrics m = displayMetrics();
    boolean inputReady = shell != null && shell.ready();
    boolean privilegedScreen = privilegedScreenReady();
    return obj(
        "qualityProbe",1,"qualityBuild",qualityBuild,
        "staging",1,"quic",quic.enabled?1:0,"bulk",1,"bulkFast",1,"rtcVideo",1,"dualLink",
        true,
        "controlPrepare",
        true,
        "remoteDisplay", 1,
        "networkInputReady", inputReady,
        "orderedPointer", 1,
        "input", inputReady,
        "host",
        false,
        "screen",
        projection != null || privilegedScreen,
        "videoH264Only",
        rootEnabled() || privilegedScreen,
        "clipboard",
        true,
        "shutdown",
        false,
        "width",
        m.widthPixels,
        "height",
        m.heightPixels,
        "motionV2", quic!=null&&quic.nativeEngine!=null&&quic.nativeEngine.binaryMotion?2:0,
        "inputMode",
          inputReady ? shell.backend().equals("shizuku") ? "shizuku" : "adb/root" : "unavailable",
        "inputWarning",
        inputReady ? "" : "请在电脑端启用 ADB 键鼠授权，或启动 Root 助手");
  }

  android.util.DisplayMetrics displayMetrics() {
    android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
    getSystemService(android.view.WindowManager.class).getDefaultDisplay().getRealMetrics(metrics);
    return metrics;
  }

  private JSONObject identity() { return identity(capabilities()); }

  private JSONObject identity(JSONObject caps) {
    if (group != null)
      try {
        caps.put("memberKey", group.own().getString("key"))
            .put("groupId", group.data.getString("id")).put("groupRevision", group.data.getLong("revision"));
      } catch (Exception ignored) {
      }
    return groupLayout.attach(obj("id", deviceId, "name", name, "capabilities", caps));
  }

  public JSONObject knownDevices() {
    try {
      return new JSONObject(prefs.getString("known_devices", "{}"));
    } catch (JSONException e) {
      return new JSONObject();
    }
  }

  public JSONObject authorizationDevices() {
    JSONObject result = new JSONObject();
    if (group == null || group.isDissolved()) return result;
    // Membership is enough: a device need not have connected to this phone yet.
    JSONObject[] sources = {group.deviceLabels(), knownDevices()};
    for (JSONObject source : sources) for (Iterator<String> it = source.keys(); it.hasNext();) {
      String id = it.next();
      if (id.equals(deviceId) || group.excluded(id)) continue;
      try { result.put(id, source.getJSONObject(id)); } catch (JSONException ignored) {}
    }
    for (Wire peer : peers.values()) {
      if (peer.id.equals(deviceId) || group.excluded(peer.id)) continue;
      try { result.put(peer.id, peer.info); } catch (JSONException ignored) {}
    }
    return result;
  }

  private synchronized void rememberDevice(Wire p) {
    if (peers.get(p.id) != p) return;
    JSONObject known = knownDevices();
    // Bound storage from device-supplied metadata, and retain no account secrets here.
    if (!known.has(p.id) && known.length() >= 32) known.remove(known.keys().next());
    String label = p.info.optString("name", "已配对设备").replaceAll("[\\p{Cntrl}]", " ");
    if (label.length() > 60) label = label.substring(0, 60);
    try {
      JSONObject capabilities = p.info.optJSONObject("capabilities");
      known.put(p.id, obj("name", label, "lastOnline", p.lastSeen, "platform", p.info.optString("platform", "设备"),
          "capabilities", obj("relativeInput", capabilities != null && capabilities.optBoolean("relativeInput"))));
    } catch (JSONException ignored) {
      return;
    }
    p.lastRecorded = p.lastSeen;
    prefs.edit().putString("known_devices", known.toString()).apply();
  }

  public boolean groupEstablished() {
    return group != null && group.established();
  }

  public void joinGroup(JSONObject result, boolean dissolve, String expectedGroup)
      throws Exception {
    if (group == null) throw new IOException("组服务尚未就绪");
    synchronized (group) {
      if (group == null || !group.data.optString("id").equals(expectedGroup))
        throw new IOException("组已发生变化，请重新打开添加设备");
      JSONObject meta = result.getJSONObject("group");
      Wire.parseToken(result.getString("token"));
      GroupKeys.validateMeta(meta);
      if (group.dissolvedGroups().has(meta.getString("id")))
        throw new IOException("该组已经解散，请生成新的组邀请");
      if (!meta.getString("id").matches("[a-f0-9]{24}")
          || meta.getLong("revision") < 0
          || meta.getJSONObject("members").length() > 16) throw new IOException("组信息无效");
      for (Iterator<String> it = meta.getJSONObject("members").keys(); it.hasNext(); )
        GroupKeys.publicKey(meta.getJSONObject("members").getJSONObject(it.next()));
      if (meta.getString("id").equals(expectedGroup)) { connect(result.getString("host"), result.getInt("port")); return; }
      if (group.established()) {
        if (!dissolve) throw new IOException("组已发生变化，请重新配对以合并设备组");
        JSONObject pending = new JSONObject(result.toString()).put("previousGroup", expectedGroup);
        if (!prefs.edit().putString("pending_group_join", pending.toString()).commit())
          throw new IOException("加入信息保存失败");
        group.dissolve();
      }
      join(result.getString("token"), meta);
      prefs.edit().remove("pending_group_join").commit();
      connect(result.getString("host"), result.getInt("port"));
    }
  }

  public void join(String value) throws Exception {
    join(value, null);
  }

  public void join(String value, JSONObject meta) throws Exception {
    Wire.parseToken(value);
    permissionNotice.reset();
    cancelPermissionNotifications();
    releaseControl();
    for (Wire p : sockets) p.close();
    token = value;
    if (group != null) group.adopt(meta, value);
    if (pairing != null) pairing.hide();
    consent.reset();
    prefs.edit().putString("token", value).remove("known_devices").remove("device_grants").apply();
    synchronized (this) {
      outgoingViewer = null;
      screenViewers.clear();
    }
    offers.clear();
    offerExpiry.clear();
    clip = null;groupClipboard.clear();
    status = "已更新组，等待自动连接";
  }

  private void network() {
    try {
      server = new ServerSocket(45831);
      group = new GroupKeys(this, prefs);
      audioSharing.migrate();
      JSONObject pendingMerge = new JSONObject(prefs.getString("pending_group_merge", "{}"));
      if (pendingMerge.has("group")) {
        group.rememberMigrations(pendingMerge.optJSONObject("migrations"));
        group.adopt(pendingMerge.getJSONObject("group"), pendingMerge.getString("token"));
        for (int i = 0; i < group.data.getJSONArray("removed").length(); i++) forgetDevice(group.data.getJSONArray("removed").getString(i));
        prefs.edit().remove("pending_group_merge").commit();
      }
      groupLayout.reconcile();
      JSONObject pendingJoin = new JSONObject(prefs.getString("pending_group_join", "{}"));
      if (group.isDissolved()
          || group.dissolvedGroups().has(pendingJoin.optString("previousGroup"))) {
        if (pendingJoin.has("group"))
          join(pendingJoin.getString("token"), pendingJoin.getJSONObject("group"));
        else join(Wire.token(), null);
      }
      prefs.edit().remove("pending_group_join").commit();
      group.start();
      quic.start();
      pairing = new Pairing(() -> token, 45831);
      pairing.members = group;
      try {
        pairing.start(true);
      } catch (Exception e) {
        status = "配对发现受限：" + e.getMessage();
        runtimeLogs.add(status);
      }
      new Thread(
              () -> {
                while (running)
                  try {
                    attach(server.accept());
                  } catch (Exception e) {
                    if (running) status = "监听失败";
                  }
              },
              "lanlink-listener")
          .start();
      WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
      multicast = wifi.createMulticastLock("lanlink-discovery");
      multicast.setReferenceCounted(false);
      multicast.acquire();
      discovery = new DatagramSocket(null);
      discovery.setReuseAddress(true);
      discovery.bind(new InetSocketAddress(45832));
      discovery.setBroadcast(true);
      clock.scheduleAtFixedRate(this::announce, 0, 1, TimeUnit.SECONDS);
      clock.schedule(this::announce, 300, TimeUnit.MILLISECONDS);
      status = "已启动，可在设置中开启所需功能";
      runtimeLogs.add(status);
      byte[] buffer = new byte[2048];
      while (running) {
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        discovery.receive(packet);
        try {
          JSONObject r =
              new JSONObject(
                  new String(
                      packet.getData(),
                      0,
                      packet.getLength(),
                      java.nio.charset.StandardCharsets.UTF_8));
          String body = r.getString("body");
          if (!java.security.MessageDigest.isEqual(
              Wire.bytes(r.getString("proof")),
              Wire.bytes(Wire.proof(Wire.parseToken(token), "discovery|" + body)))) continue;
          JSONObject b = new JSONObject(body);
          String id = b.getString("id");
          long time = b.getLong("time");
          int port = b.getInt("port");
          if (!id.equals(deviceId)
              && b.optInt("v") == 1
              && id.matches("[a-f0-9-]{36}")
              && Math.abs(System.currentTimeMillis() - time) < 30000
              && System.currentTimeMillis() - discoveryReplies.getOrDefault(id, 0L) > 5000) {
            if (discoveryReplies.size() > 128) discoveryReplies.clear();
            discoveryReplies.put(id, System.currentTimeMillis());
            announce();
          }
          if (b.optInt("v") == 1
              && id.matches("[a-f0-9-]{36}")
              && Math.abs(System.currentTimeMillis() - time) < 30000
              && port > 0
              && port < 65536
              && deviceId.compareTo(id) < 0
              && !peers.containsKey(id)) connect(packet.getAddress().getHostAddress(), port);
        } catch (Exception ignored) {
        }
      }
    } catch (Exception e) {
      if (running) {
        status = "自动发现受限，可手动连接：" + e.getMessage();
        runtimeLogs.add(status);
      }
    }
  }

  void notifyChange() { announce(); }

  private void announce() {
    try {
      String body =
          obj("v", 1, "id", deviceId, "port", 45831, "time", System.currentTimeMillis()).toString();
      byte[] data =
          Wire.bytes(
              obj("body", body, "proof", Wire.proof(Wire.parseToken(token), "discovery|" + body))
                  .toString());
      Set<InetAddress> destinations = new HashSet<>();
      destinations.add(InetAddress.getByName("255.255.255.255"));
      Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
      while (interfaces.hasMoreElements())
        for (InterfaceAddress a : interfaces.nextElement().getInterfaceAddresses())
          if (a.getBroadcast() != null) destinations.add(a.getBroadcast());
      for (InetAddress a : destinations)
        discovery.send(new DatagramPacket(data, data.length, a, 45832));
    } catch (Exception ignored) {
    }
  }

  public void connect(String host, int port) {
    String key = host + ":" + port;
    if (!connecting.add(key)) return;
    jobs.execute(
        () -> {
          try {
            Socket s = new Socket();
            s.connect(new InetSocketAddress(host, port), 5000);
            attach(s, true);
          } catch (Exception e) {
            status = "连接失败：" + e.getMessage();
            runtimeLogs.add(status);
          } finally {
            connecting.remove(key);
          }
        });
  }

  private void attach(Socket socket) {
    attach(socket, false);
  }

  private void attach(Socket socket, boolean outgoing) {
    if (sockets.size() >= 24) {
      try {
        socket.close();
      } catch (Exception ignored) {
      }
      return;
    }
    Wire p = new Wire(socket, identity(), Wire.parseToken(token), this);
    p.outgoing = outgoing;
    sockets.add(p);
    p.start();
  }

  public synchronized void ready(Wire p) {
    if (!p.matchesGroupToken(token)) { p.close(); return; }
    if (group != null && group.excluded(p.id)) {
      p.close();
      return;
    }
    Wire old = peers.get(p.id);
    if (old != null) {
      boolean preferOutgoing = deviceId.compareTo(p.id) < 0;
      if (p.outgoing == preferOutgoing && old.outgoing != preferOutgoing) {
        peers.put(p.id, p);
        old.close();
      } else {
        p.close();
        return;
      }
    } else peers.put(p.id, p);
    status = "已连接同组设备";
    runtimeLogs.add("已建立加密连接 (" + p.id + ")");
    try{groupClipboard.inventory(p);JSONObject current=groupClipboard.latest();if(current!=null && canShareClipboard(p.id) && deviceId.equals(current.optString("source")))p.send(obj("type","clipboard","offer",current));}catch(Exception ignored){}

  }

  void offerInitialConsent(Wire peer) {
    if (peers.get(peer.id) != peer || consent.hasGrant(peer.id))
      return;
    try {
      consent.require(peer.id, peer.info.optString("name", "同组设备"), "input");
    } catch (IOException error) {
      if (error.getMessage().startsWith("CONSENT_PENDING:")) needPermission(peer, "consent");
    }
  }

  public void closed(Wire p) {
    for (AuxLink link : auxLinks) if (link.primary == p) link.close();
    VideoHost stream = p.id == null ? null : videoHosts.get(p.id);
    if (stream != null && stream.peer == p && videoHosts.remove(p.id, stream)) stream.close();
    VideoOpening opening = p.id == null ? null : openingVideoHosts.get(p.id);
    if (opening != null && opening.peer == p) openingVideoHosts.remove(p.id, opening);
    sockets.remove(p);
    boolean removed;
    synchronized (this) {
      if (p.id != null && peers.get(p.id) == p && knownDevices().has(p.id)) rememberDevice(p);
      removed = p.id != null && peers.remove(p.id, p);
      if (removed) externals.disconnected(p);
      if (removed) {
        screenViewers.remove(p.id);
        endViewing(p.id);
        if (p.id.equals(outgoingPending)) outgoingCancelled = true;
        if (p.id.equals(owner)) {
          owner = null;
          releaseInput();
        }
        if (p.id.equals(active)) releaseControl();
      }
    }
    if (removed) {
      runtimeLogs.add("同组设备连接已断开 (" + p.id + ")");
      if (staging != null) staging.disconnected(p.id);
      permissionNotice.removePeer(p.id);
      consent.disconnect(p.id);
      if (permissionNotice.peek(System.currentTimeMillis()) == null)
        cancelPermissionNotifications();
    }
  }

  void auxInputLost(Wire p) {
    try {
      inputJobs.execute(() -> {
        try {
          synchronized (LinkService.this) {
            if (peers.get(p.id) == p && p.fastPath == null && p.id.equals(owner))
              shell.request(obj("method", "release"));
          }
        } catch (Exception ignored) {}
      });
    } catch (RejectedExecutionException ignored) {}
  }

  public void message(Wire p, JSONObject m) { message(p, m, p); }

  void message(Wire p, JSONObject m, Wire reply) {
    if (p.id == null || peers.get(p.id) != p || !p.connected || !p.matchesGroupToken(token)) return;
    String type = m.optString("type");
    try {
      if(type.equals("audio-state")){if(audioSharing!=null)audioSharing.receive(p,m.optJSONObject("route"));return;}
      if(type.equals("edge-glow")){inboundEdge(p,m,false);return;}
      if (type.equals("cursor")) {
        if (peers.get(p.id) != p || !p.id.equals(active)) return;
        double x = m.optDouble("x", -1), y = m.optDouble("y", -1);
        if (!Double.isFinite(x) || !Double.isFinite(y) || x < 0 || x > 1 || y < 0 || y > 1) return;
        JSONObject previous = remoteCursor;
        if (!p.id.equals(cursorPeer)
            || previous == null
            || previous.optDouble("x") != x
            || previous.optDouble("y") != y) {
          cursorPeer = p.id;
          remoteCursor = m;
        }
        return;
      }
      if (group != null && group.excluded(p.id)) {
        p.close();
        return;
      }
      if (type.equals("group-dissolved")) {
        group.acceptDissolution(m.getJSONObject("notice"));
        return;
      }
      if (type.equals("group-members")) {
        group.merge(m);
        return;
      }
      if (type.equals("layout-update") || type.equals("master-selection")) {
        if (peers.get(p.id) != p || !p.connected) return;
        if (type.equals("layout-update")) groupLayout.applyLayout(m.optJSONObject("layout"));
        else groupLayout.applyMaster(m.optJSONObject("choice"));
        return;
      }
      if (type.equals("externals")) {
        externals.receive(p, m.optJSONArray("devices"));
        return;
      }
      if (type.equals("group-removed")) {
        join(Wire.token(), null);
        status = "本设备已移出组，需要重新配对";
        return;
      }
      if (type.equals("control-ended")) {
        synchronized (this) {
          if (m.has("session") && (!m.optString("session").equals(outgoingSession)
              || !p.id.equals(active) && !p.id.equals(outgoingPending))) return;
          endedPeer = p.id;
          endedAt = System.currentTimeMillis();
          // A remote end may arrive before acquire resolves; cancel the pending lease too.
          if (p.id.equals(active) || p.id.equals(outgoingPending)) releaseControl();
        }
        return;
      }
      if (type.equals("identity")) {
        boolean firstIdentity = !p.info.has("name");
        p.info = m;
        rememberDevice(p);
        jobs.execute(()->quic.connect(p));
        JSONObject caps = m.optJSONObject("capabilities");
        if (group != null) group.acknowledge(p.id, caps);
        if (group != null
            && caps != null
            && caps.has("memberKey")
            && group.learn(
                obj(
                    "id",
                    p.id,
                    "name",
                    m.optString("name"),
                    "platform",
                    m.optString("platform"),
                    "key",
                    caps.getString("memberKey")),
                false)) {
          group.save();
          group.publish();
        }
        // Consent is requested for an operation, never simply for joining the group.
        if (m.has("externals")) externals.receive(p, m.optJSONArray("externals"));
        groupLayout.receive(m);
        return;
      }
      if (type.equals("ping")) {
        if (peers.get(p.id) != p || !p.connected) return;
        groupLayout.noteVersion(p, m);
        groupLayout.receive(m);
        p.send(groupLayout.heartbeat(p, "pong"));
        return;
      }
      if (type.equals("pong")) { if (peers.get(p.id) == p && p.connected) { groupLayout.noteVersion(p, m); groupLayout.receive(m); } return; }
      if(type.equals("clipboard")){groupClipboard.receive(p,m.getJSONObject("offer"));return;}
      if(type.equals("clipboard-inventory")){groupClipboard.mergeInventory(p,m.optJSONArray("ids"));return;}
      if(type.equals("clipboard-record")){groupClipboard.record(p,m.getJSONObject("record"));return;}
      if (type.equals("request")) {
        String operation = m.optString("method");
        ExecutorService executor =
            (AuxLink.CONTROL.contains(operation) || operation.equals("prepare"))
                ? inputJobs
                : jobs;
        if (executor instanceof ThreadPoolExecutor
            && ((ThreadPoolExecutor) executor).getQueue().size() > 100) {
          p.close();
          return;
        }
        executor.execute(
            () -> {
              try {
                if (!reply.connected || peers.get(p.id) != p) return;
                reply.send(
                    obj(
                        "type",
                        "response",
                        "id",
                        m.optString("id"),
                        "result",
                        handle(p, m.optString("method"), m.optJSONObject("args"))));
              } catch (Exception e) {
                try {
                  reply.send(
                      obj(
                          "type",
                          "response",
                          "id",
                          m.optString("id"),
                          "error",
                          e.getMessage() == null ? "操作失败" : e.getMessage()));
                } catch (Exception ignored) {
                }
              }
            });
      }
    } catch (Exception e) {
      p.close();
    }
  }

  void allow(String k) throws Exception {
    if (!allowed(k)) throw new IOException("安卓端未允许此功能：" + k);
  }

  synchronized void requireOwner(Wire p) throws Exception {
    groupLayout.requireMaster(p.id, p.id.equals(owner) && ownerPointer);
    checkControlPermissions(p, ownerScreen);
    requireInputPermission(p);
    if (!p.id.equals(owner) || ownerUntil < System.currentTimeMillis())
      throw new IOException("请先取得控制权");
    ownerUntil = System.currentTimeMillis() + 4000;
  }

  JSONObject handle(Wire p, String method, JSONObject a) throws Exception {
    if (p.id == null || peers.get(p.id) != p || !p.matchesGroupToken(token)) throw new IOException("设备连接已结束");
    if (group != null && group.excluded(p.id)) throw new IOException("设备已移出组");
    if(method.equals("audio-route") && audioSharing!=null)return audioSharing.change(a,p);
    if (method.equals("runtime-logs")) return obj("logs", runtimeLogs.snapshot());
    if (method.equals("permission-guide-open") || method.equals("permission-toggle")) {
      String key = a.optString("permission");
      if (!Arrays.asList(PermissionPolicy.VISIBLE).contains(key)) throw new IOException("此设备不支持该功能");
      if (method.equals("permission-toggle") && !(a.opt("enabled") instanceof Boolean)) throw new IOException("权限开关无效");
      if (method.equals("permission-guide-open") || a.optBoolean("enabled") && (!allowed(key) || !consent.allowed(p.id, key))) {
        needPermission(p, key);
        permissionNotice.openGuide(p.id, p.info.optString("name", "设备"), key, System.currentTimeMillis());
        main.post(() -> { Intent intent = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP); intent.putExtra("permission", true); try { startActivity(intent); } catch (Exception ignored) {} });
        return obj("opened", true, "guideRequired", method.equals("permission-toggle"));
      }
      if (!(a.opt("enabled") instanceof Boolean)) throw new IOException("权限开关无效");
      setDevicePermission(p.id, key, a.optBoolean("enabled"));
      return obj("message", "权限已保存");
    }
    if(method.equals("quicOpen"))return quic.offer(p);
    if(method.equals("stage-cancel"))return staging.remoteStopped(p,a.optString("id"),false,"");
    if(method.equals("stage-failed"))return staging.remoteStopped(p,a.optString("id"),true,a.optString("error","接收失败，请重试"));
    if(method.equals("stage-receipt"))return staging.receipt(p,a.optString("id"));
    if(method.equals("stage-complete"))return staging.complete(p,a.optString("id"));
    if(method.equals("stage-preview"))return staging.applyPreview(p,a.optJSONObject("preview"));
    if(method.equals("stage-offer"))return staging.accept(p,a);
    if(method.equals("stage-retract"))return staging.retract(p,a.optString("session"));
    if(method.equals("stage-status")){requireClipboardPermission(p);return staging.available(p,a.optString("id"));}
    if(method.equals("stage-begin")){requireClipboardPermission(p);return staging.begin(p,a.optString("id"),a.optBoolean("resume"));}
    if (method.equals("adb-permission-request")) {
      if (peers.get(p.id) != p) throw new IOException("设备连接已结束");
      // Only a previously revoked grant needs a local restoration prompt.
      if (adbRevoked() && !rootEnabled() && !nonRootAuthorized()) needPermission(p, "adb");
      return obj();
    }
    if (method.equals("permission-request")) {
      if (peers.get(p.id) != p) throw new IOException("设备连接已结束");
      JSONArray requested = a == null ? null : a.optJSONArray("permissions");
      Set<String> keys = new LinkedHashSet<>();
      if (requested == null || requested.length()==0) keys.addAll(Arrays.asList(DeviceConsent.KEYS));
      else for (int i=0;i<requested.length();i++) {
        String key=requested.optString(i);
        if (Arrays.asList(DeviceConsent.KEYS).contains(key)) keys.add(key);
      }
      if (keys.isEmpty()) throw new IOException("请在本机管理对应权限");
      boolean ready = true;
      for (String key : keys) ready &= consent.allowed(p.id,key);
      if (ready) return obj("ready", true);
      consent.request(p.id, p.info.optString("name", "组内设备"),keys);
      needPermission(p, "consent"); return obj();
    }
    if(method.equals("permission-cancel")){consent.disconnect(p.id);permissionNotice.removePeer(p.id);return obj();}
    if (method.equals("permission-prepare")) {
      JSONArray keys=a.optJSONArray("permissions");
      if(keys!=null)for(int i=0;i<keys.length();i++) {
        String key=keys.optString(i);
        if(Arrays.asList(PermissionPolicy.ALL).contains(key) && (!allowed(key) || key.equals("input") && !shell.ready() || key.equals("screen") && !screenReady())) needPermission(p,key);
      }
      return obj();
    }
    if (method.equals("permission-status")) {
      if (peers.get(p.id) != p) throw new IOException("设备连接已结束");
      JSONObject entries = obj();
      boolean channelReady = shell != null && shell.healthy() && (rootActive() || nonRootAuthorized());
      boolean inputReady = channelReady && shell.lastInputError == null;
      for (String key : PermissionPolicy.REPORT)
        entries.put(
            key,
            obj(
                "supported",
                !key.equals("shutdown"),
                "appEnabled",
                allowed(key) && (!key.equals("microphone") || audioSharing != null && audioSharing.microphoneTesting()),
                "systemGranted",
                key.equals("input")
                    ? inputReady
                    : key.equals("screen") ? screenReady()
                    : key.equals("microphone") ? checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    : !key.equals("shutdown"),
                "peerAllowed",
                key.equals("microphone") && !consent.recorded(p.id,key) ? JSONObject.NULL : consent.allowed(p.id, key)));
      return obj(
          "version",
          1,
          "keepAlive", keepAlive.report(channelReady),
          "requestRejected", consent.rejected(p.id),
          "requestPending", consent.pending(p.id),
          "permissions",
          entries,
          "inputTransport", obj("schemaVersion", 1, "networkInputReady", inputReady, "bluetoothEnabled", false),
          "engine",
          obj(
              "ready",
              inputReady,
              "persistent",
              true,
              "root",
              rootEnabled(),
              "revoked",
              adbRevoked() && !nonRootAuthorized(),
              "authorized",
              nonRootAuthorized(),
              "adbAuthorized", adbAuthorized(),
              "shizukuAuthorized", shizuku != null && shizuku.authorized(),
              "backend", shell.backend(),
              "recovering",
              shell != null && shell.recovering(),
              "message",
              shell != null && shell.lastInputError != null
                  ? shell.lastInputError
                  : inputReady ? "控制通道已连接：" + shell.backend() : "等待 ADB 或 Shizuku 控制通道恢复"));
    }
    if (method.equals("group-dissolve")) {
      group.acceptDissolution(a.getJSONObject("notice"));
      return obj();
    }
    if (method.equals("group-update")) {
      group.accept(a.getJSONObject("box"));
      return obj();
    }
    if (method.equals("linkOpen")) {
      if (peers.get(p.id) != p || !p.connected || auxLinks.size() >= 8)
        throw new IOException("辅助通道暂不可用");
      AuxLink link = new AuxLink(this, p, identity());
      auxLinks.add(link);
      return link.info();
    }
    if (method.equals("linkPing")) return obj();
    if (method.equals("qualityTransfer")) return qualityProbe.transfer(p,a);
    if (method.equals("inputReset")) {
      requireOwner(p);
      shell.request(obj("method", "release"));
      return obj();
    }
    if (method.equals("videoOpen")) {
      VideoOpening ticket = new VideoOpening(p, a != null && a.optBoolean("h264"));
      VideoHost previous;
      synchronized (this) {
        requireScreen(p);
        videoHosts.values().removeIf(stream -> stream.closed);
        if (!privilegedScreenReady()) {
          screenViewers.values().removeIf(expires -> expires <= System.currentTimeMillis());
          if (ticket.h264) for (String viewer : screenViewers.keySet())
            if (!viewer.equals(p.id)) requireVideoCodec(false, true);
          for (VideoHost existing : videoHosts.values())
            if (existing.peer != p) requireVideoCodec(existing.h264Requested, ticket.h264);
          for (VideoOpening existing : openingVideoHosts.values())
            if (existing.peer != p) requireVideoCodec(existing.h264, ticket.h264);
        }
        if (!videoHosts.containsKey(p.id) && !openingVideoHosts.containsKey(p.id)
            && videoHosts.size() + openingVideoHosts.size() >= 16) throw new IOException("屏幕查看设备已达上限");
        previous = videoHosts.remove(p.id);
        screenViewers.remove(p.id);
        openingVideoHosts.put(p.id, ticket);
      }
      if (previous != null) previous.close();
      VideoHost stream = null;
      try {
        // RTC negotiation may take seconds; never hold the input/screen service monitor here.
        stream = new VideoHost(this, p, ticket.h264, a == null ? null : a.optString("rtc", null), a == null ? 0 : a.optLong("quic"), a != null && a.optInt("audio") == 1 && a.optInt("audioRouting")!=1, a == null ? 30 : a.optInt("maxFps",30), a == null ? 0 : a.optLong("maxBitrate", 0),
            a != null && a.optInt("videoParity") == 1);
        synchronized (this) {
          if (openingVideoHosts.get(p.id) != ticket || peers.get(p.id) != p)
            throw new IOException("CONTROL_ENDED: 屏幕请求已取消或设备连接已改变");
          requireScreen(p);
          videoHosts.put(p.id, stream);
          openingVideoHosts.remove(p.id, ticket);
        }
        return stream.info();
      } catch (Exception error) {
        if (stream != null) stream.close();
        throw error;
      } finally {
        openingVideoHosts.remove(p.id, ticket);
      }
    }
    if (method.equals("videoKeep") || method.equals("videoStop") || method.equals("videoKey")) {
      VideoHost stream = videoHosts.get(p.id);
      if (stream == null || stream.peer != p || a == null || !stream.id.equals(a.optString("id")))
        throw new IOException("串流已结束");
      if (method.equals("videoKeep")) return stream.keep(p, a.optJSONObject("feedback"));
      else if(method.equals("videoKey"))return stream.keep(p,obj("needKey",true));
      else stream.close();
      return obj();
    }
    if (a == null) a = new JSONObject();
    switch (method) {
      case "adbBootstrap":
          requireAdbPermission(p, true);
        return shell.bootstrap();
      case "adbStatus":
          requireAdbPermission(p, false);
        boolean ready = shell.healthy() && shell.lastInputError == null;
          return obj("ready", ready, "adbReady", shell.adbReady(), "backend", shell.backend(), "inputMode", capabilities().optString("inputMode"));
      case "prepare":
      case "acquire": {
        String session = a.optString("edgeSession", null);
        if (session != null && session.length() != 36) session = null;
        if ("bluetooth".equals(a.optString("inputTransport")))
          throw new IOException("BLUETOOTH_NOT_READY: 安卓端已停用蓝牙键鼠");
        boolean pointerMode = a.optBoolean("pointer", !a.optBoolean("screen"));
        JSONObject entry = pointerMode ? a.optJSONObject("pointerEntry") : null;
        if (entry != null && (!QuicMotion.unit(entry.optDouble("x")) || !QuicMotion.unit(entry.optDouble("y"))))
          throw new IOException("无效鼠标位置");
        boolean playing=false;
        final long generation;
        synchronized (this) {
          generation = inboundGeneration;
          checkInbound(generation,p,session);
          requireIncomingDirection();
          groupLayout.requireMaster(p.id, a.optBoolean("pointer", !a.optBoolean("screen")));
          if (owner != null && !owner.equals(p.id) && ownerUntil > System.currentTimeMillis())
            throw new IOException("CONTROL_CONFLICT: 本设备正在被另一台设备控制");
          if (session != null) preparedInbound.put(p, session);
        }
        prepareControl(p, a.optBoolean("screen"));
        synchronized (this) {
          checkInbound(generation,p,session);
          checkControlPermissions(p, a.optBoolean("screen"));
          if (method.equals("prepare")) return obj("ready", true);
          requireIncomingDirection();
          groupLayout.requireMaster(p.id, a.optBoolean("pointer", !a.optBoolean("screen")));
          if (owner != null && !owner.equals(p.id) && ownerUntil > System.currentTimeMillis())
            throw new IOException("CONTROL_CONFLICT: 本设备正在被另一台设备控制");
          if (!p.id.equals(owner) || ownerPointer != pointerMode || ownerScreen != a.optBoolean("screen")) {
            shell.request(obj("method", "release"));
            keepBright=false;
          }
          owner = p.id;
          ownerFallbackAccepted = a.optBoolean("fallbackAccepted");
          ownerPointer = pointerMode;
          ownerScreen = a.optBoolean("screen");
          ownerEdgeSession = session;
          preparedInbound.remove(p);
          ownerGlowSeq = 0;
          ownerNativePointer = false;
          ownerUntil = System.currentTimeMillis() + 4000;
          if (ownerPointer) {
            phonePointer.reset();
            try {
              JSONObject status=shell.request(obj("method","activatePointer","autoGame",a.optBoolean("autoGame")));
              ownerNativePointer=status.optBoolean("nativePointer");
              playing=status.optBoolean("gameActive");
            }
            catch (Exception ignored) {}
            if (!ownerNativePointer) {
              owner = null;
              releaseInput();
              throw new IOException("系统虚拟键鼠暂不可用，请恢复 ADB / Root 助手后重试");
            }
            if (entry != null) {
              try {
                input(p, obj("kind", "move", "x", entry.getDouble("x"), "y", entry.getDouble("y")));
              } catch (Exception e) {
                owner = null;
                releaseInput();
                throw e;
              }
            }
          }
          refreshRemoteDisplay();
        }
        main.post(
            () -> {
              if (p.id.equals(owner)) {
                projectionIdle.expired(true, SystemClock.elapsedRealtime(), screenIdleDelay());
              }
            });
        clearEdgeGlow();
        return pointerGame(capabilities(),playing,session).put("pointerPositioned", entry != null);
      }
      case "release":
        synchronized (this) {
          if (peers.get(p.id) != p) throw new IOException("设备连接已结束");
          String session = a.optString("edgeSession", "");
          if (p.id.equals(owner) && (session.isEmpty() || session.equals(ownerEdgeSession))) {
            boolean departing=a.has("edgeExit") && inboundEdge(p,a.optJSONObject("edgeExit"),true);
            owner = null;
            releaseInput(departing);
          }
        }
        return obj();
      case "keepControl": {
        requireOwner(p);
        boolean playing=false;
        if (shell.ready()) {
          if (ownerPointer) {
            JSONObject status=shell.request(obj("method","activatePointer","autoGame",a.optBoolean("autoGame")));
            ownerNativePointer=status.optBoolean("nativePointer");
            playing=status.optBoolean("gameActive");
          } else shell.request(obj("method", "heartbeat"));
        }
        refreshRemoteDisplay();
        return pointerGame(obj(),playing,a.optString("edgeSession",null));
      }
      case "remote-display":
        return handleRemoteDisplay(p, a);
      case "input":
        try {
          input(p, a);
        } catch (Exception error) {
          if (String.valueOf(error.getMessage()).startsWith("PERMISSION_REQUIRED:"))
            needPermission(p, "input");
          throw error;
        }
        return obj();
      case "text":
        requireOwner(p);
        String text = a.getString("text");
        if (text.length() > 100000) throw new IOException("文本过长");
        requireClipboardPermission(p);
        onMain(
            () -> {
              clipboard.setPrimaryClip(android.content.ClipData.newPlainText("LanLink 输入", text));
              return true;
            });
        pasteInput(p);
        return obj();
      case "screenStop":
        if (peers.get(p.id) != p) throw new IOException("设备连接已结束");
        screenViewers.remove(p.id);
        return obj();
      case "screen": {
        final long generation;
        if (privilegedScreenReady()) throw new IOException("ADB / Root 投屏使用 H.264 串流，请升级控制端并打开远程窗口");
        synchronized (this) {
          requireScreen(p);
          generation = inboundGeneration;
          if (videoEncoder != null) throw new IOException("VIDEO_H264_REQUIRED: 当前屏幕正在使用 H.264 串流，请更新控制端并打开远程窗口");
          screenViewers.put(p.id, System.currentTimeMillis() + 4000);
        }
        VideoWire.Frame frame = latestVideoFrame();
        synchronized (this) { checkInbound(generation,p,null); }
        if (frame == null) throw new IOException("手机正在准备屏幕画面，请稍后重试");
        return obj(
            "mime",
            "image/jpeg",
            "data",
            Base64.getEncoder().encodeToString(frame.data),
            "width",
            frame.width,
            "height",
            frame.height);
      }
      case "clipboard-sync":
        if(!allowed("clipboard") || !canShareClipboard(p.id))throw new IOException("剪贴板共享未授权");groupClipboard.mergeInventory(p,a.optJSONArray("ids"));return obj("latest",groupClipboard.latest());
      case "clipboardGet":
        requireClipboardPermission(p);
        return snapshotClipboard();
      case "fileChunk":
        requireClipboardPermission(p);
        byte[] fileData=fileBytes(a,p.id);return obj("data",Base64.getEncoder().encodeToString(fileData),"sha256",Wire.hex(Wire.sha(fileData)));
      case "bulkOpen":
        requireClipboardPermission(p);
        return bulk.open(p,a);
      case "paste":
        requireOwner(p);
        requireClipboardPermission(p);
        receive(a.getJSONObject("offer"));
        pasteInput(p);
        return obj();
      default:
        throw new IOException("安卓不支持此操作");
    }
  }

  void requireClipboardPermission(Wire p) throws IOException {
    requireConsent(p, "clipboard");
    if (!allowed("clipboard")) {
      needPermission(p, "clipboard");
      throw new IOException("PERMISSION_REQUIRED: 手机尚未允许剪贴板与文件共享，请在手机开启");
    }
  }

  private <T> T onMain(Callable<T> task) throws Exception {
    if (Looper.myLooper() == Looper.getMainLooper()) return task.call();
    FutureTask<T> f = new FutureTask<>(task);
    main.post(f);
    return f.get(8, TimeUnit.SECONDS);
  }

  synchronized void motionInputs(Wire peer, JSONObject motion) throws Exception {
    long now = SystemClock.elapsedRealtime();
    long queuedMs = Math.max(0, now - motion.optLong("__receivedAt", now));
    List<JSONObject> inputs = peer.quicRx.accept(motion, ownerPointer && !gameLocked, queuedMs);
    if(inputs.size()<2||!shell.supportsInputBatch()){for(JSONObject a:inputs)handle(peer,"input",a);return;}
    requireOwner(peer);if(!shell.ready())throw new IOException("INPUT_RECOVERING: 输入助手正在恢复连接");
    if(inputs.size()>64)throw new IOException("批量输入过多");org.json.JSONArray batch=new org.json.JSONArray();
    for(JSONObject a:inputs){String kind=a.optString("kind");if(!kind.equals("move")&&!kind.equals("relative"))throw new IOException("无效批量输入");batch.put(a);}
    try{shell.request(obj("method","inputBatch","inputs",batch,"pointer",ownerPointer));}
    catch(Exception error){if(shell.lastInputError!=null)needPermission(peer,"input");throw error;}
  }
  private synchronized void pasteInput(Wire peer) throws Exception {
    requireOwner(peer);
    requireClipboardPermission(peer);
    shell.request(obj("method", "paste", "remoteKeyboard", ownerScreen && !ownerPointer));
  }

  private synchronized void input(Wire peer, JSONObject a) throws Exception {
    requireOwner(peer);
    if (!shell.ready()) throw new IOException("INPUT_RECOVERING: 输入助手正在恢复连接");
    if (ownerPointer && !gameLocked && PhonePointer.raw(a))
      phonePointer.adjust(a, SystemClock.elapsedRealtime());
    JSONObject request=obj("method", "input", "args", a, "pointer", ownerPointer);
    String kind=a.optString("kind");
    // Derive the mode from the authorized session, never from peer input arguments.
    if (ownerScreen && !ownerPointer && ("button".equals(kind) || "key".equals(kind)))
      request.put("remoteKeyboard", true);
    boolean activity=(("button".equals(kind)||"key".equals(kind))&&a.optBoolean("down"))
        || "navigation".equals(kind) || ("wheel".equals(kind)&&a.optInt("delta")!=0);
    if(activity&&!ownerPointer&&!keepBright&&shell.toolVersion()>=15
        &&allowed("screen")&&consent.allowed(peer.id,"screen")&&remoteDisplay.interactive()&&!remoteDisplay.locked())
      request.put("autoPanel",true);
    shell.request(request);
  }

  private synchronized void clearEdgeGlow(){long generation=++glowGeneration;main.post(()->{if(generation==glowGeneration){if(edgeGlow!=null)edgeGlow.close();edgeGlow=null;}});}
  private synchronized boolean inboundEdge(Wire p,JSONObject m,boolean exiting){
    if(m==null || peers.get(p.id)!=p || !p.id.equals(owner) || ownerUntil<System.currentTimeMillis() || !ownerPointer || !allowed("input") || !consent.allowed(p.id,"input") || ownerEdgeSession==null || !ownerEdgeSession.equals(m.optString("session")))return false;
    long seq=m.optLong("seq");String phase=m.optString("phase"),edge=m.optString("edge");double progress=m.optDouble("progress",0);
    if(seq<=ownerGlowSeq || seq>9007199254740991L || !Arrays.asList("left","right","top","bottom").contains(edge) || !(exiting?phase.equals("depart"):phase.equals("countdown")||phase.equals("cancel")) || phase.equals("countdown")&&(!Double.isFinite(progress)||progress<0||progress>1))return false;
    ownerGlowSeq=seq;long generation=++glowGeneration;main.post(()->{if(generation==glowGeneration)edgeGlow=EdgeGlow.feedback(this,edgeGlow,phase,edge,progress);});return true;
  }
  private void releaseInput(){releaseInput(false);}
  private void releaseInput(boolean preserveGlow) {
    gameLocked=false;
    if (remoteDisplay != null) remoteDisplay.release();
    for (VideoHost stream : videoHosts.values()) stream.stopAudio();
    RootCapture capture = rootCapture;
    if (capture != null) capture.keepDim(-1);
    if(!preserveGlow)clearEdgeGlow();
    ownerNativePointer = false;
    main.post(this::updateProjectionIdle);
    touched = false;
    if (shell != null && shell.ready())
      jobs.execute(
          () -> {
            try {
              synchronized (LinkService.this) {
                if (owner == null) shell.request(obj("method", "release"));
              }
            } catch (Exception ignored) {
            }
          });
  }

  boolean preventRemoteAutoLock() { return prefs.getBoolean("remote_prevent_auto_lock", false); }

  synchronized void setPreventRemoteAutoLock(boolean enabled) {
    prefs.edit().putBoolean("remote_prevent_auto_lock", enabled).apply();
    refreshRemoteDisplay();
  }

  private synchronized void refreshRemoteDisplay() {
    if (remoteDisplay != null) remoteDisplay.keepAwake(preventRemoteAutoLock()
        && owner != null && !ownerPointer && ownerUntil > System.currentTimeMillis());
  }

  // Only use a sensor HAL that is already in injection mode. Never switch the device's sensor mode.
  private void shakePhone() throws IOException {
    android.hardware.SensorManager sensors=getSystemService(android.hardware.SensorManager.class);
    android.hardware.Sensor sensor=sensors.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER);
    try{
      Class<?> api=android.hardware.SensorManager.class;
      java.lang.reflect.Method enable=api.getMethod("initDataInjection",boolean.class);
      java.lang.reflect.Method sample=api.getMethod("injectSensorData",android.hardware.Sensor.class,float[].class,int.class,long.class);
      if(sensor==null||!Boolean.TRUE.equals(enable.invoke(sensors,true)))throw new IOException();
      try{
        for(float x:new float[]{18,-18,18,-18,18,-18,0}){
          if(!Boolean.TRUE.equals(sample.invoke(sensors,sensor,new float[]{x,0,9.81f},3,android.os.SystemClock.elapsedRealtimeNanos())))throw new IOException();
          android.os.SystemClock.sleep(48);
        }
      }finally{enable.invoke(sensors,false);}
    }catch(Exception error){throw new IOException("此设备不支持模拟摇一摇，请在手机上操作");}
  }

  private synchronized JSONObject handleRemoteDisplay(Wire peer, JSONObject args) throws Exception {
    if (!allowed("screen") || !consent.allowed(peer.id, "screen"))
      throw new IOException("未授权查看手机屏幕状态");
    String operation = args.optString("operation");
    boolean controls = peer.id.equals(owner) && !ownerPointer && ownerUntil > System.currentTimeMillis();
    if (!operation.equals("status")) {
      if (!controls) throw new IOException("请先开始桌面控制");
      requireOwner(peer);
      if (operation.equals("lock") || operation.equals("volume-up") || operation.equals("volume-down") || operation.equals("panel")) {
        if(operation.equals("panel")){
          if(!remoteDisplay.interactive()||remoteDisplay.locked())throw new IOException("请先唤醒并解锁手机");
          if(rootCapture!=null)rootCapture.keepDim(-1);
        }
        shell.request(obj("method","phone-tool","operation",operation));
      } else if(operation.equals("keep-bright")&&args.opt("enabled") instanceof Boolean){
        boolean enabled=args.getBoolean("enabled");
        if(enabled)shell.request(obj("method","phone-tool","operation","restore-auto"));
        keepBright=enabled;
      } else if(operation.equals("shake")){
        if(android.os.Build.HARDWARE.matches("ranchu|goldfish"))return obj("emulator",true);
        shakePhone();
      } else if (operation.equals("wake")) {
        RootCapture capture = rootCapture;
        if (capture != null) capture.keepDim(-1);
        remoteDisplay.wake();
      } else if (operation.equals("set") && args.opt("enabled") instanceof Boolean) {
        setPreventRemoteAutoLock(args.getBoolean("enabled"));
      } else throw new IOException("无效的屏幕操作");
    }
    int version=controls?shell.toolVersion():0;
    JSONObject panel=version>=15?shell.request(obj("method","phone-tool","operation","panel-status")):new JSONObject();
    return obj("tools",version>=13,"panelSupported",panel.optBoolean("panelSupported"),
        "panelDark",panel.optBoolean("panelDark"),"emulator",android.os.Build.HARDWARE.matches("ranchu|goldfish"),
        "supported", true, "interactive", remoteDisplay.interactive(),
        "locked", remoteDisplay.locked(), "preventAutoLock", preventRemoteAutoLock(), "canControl", controls, "keepBright", controls && keepBright);
  }

  private synchronized void requireIncomingDirection() throws IOException {
    if (active != null || outgoingPending != null || outgoingViewer != null || outgoingReleasing)
      throw new IOException("CONTROL_CONFLICT: 本设备正在控制或查看其他设备，请先关闭远程窗口");
  }

  private synchronized void requireOutgoingDirection() throws IOException {
    long now = System.currentTimeMillis();
    screenViewers.values().removeIf(expires -> expires < now);
    if (owner != null && ownerUntil > now
        || hasVideoHosts()
        || !screenViewers.isEmpty())
      throw new IOException("CONTROL_CONFLICT: 本设备正在被控制或共享屏幕，请先结束被控会话");
  }

  public synchronized void beginViewing(String id) throws IOException {
    requireOutgoingDirection();
    if (outgoingViewer != null && !id.equals(outgoingViewer))
      throw new IOException("CONTROL_CONFLICT: 请先关闭当前远程窗口");
    if(outgoingViewer==null)viewerBulkRate=8*BulkTransfer.MIB;
    outgoingViewer = id;
  }

  public synchronized void endViewing(String id) {
    if (id.equals(outgoingViewer)) outgoingViewer = null;
  }

  private void requireAdbPermission(Wire peer, boolean provisioning) throws IOException {
    if (adbRevoked() && !rootEnabled() && (provisioning || !nonRootAuthorized())) throw new IOException("CONSENT_DENIED: 手机已解除 ADB 授权，请在手机重新开启");
    // Preparing a local helper does not grant this peer input or screen access.
    // The computer still needs trusted USB debugging, and acquire enforces consent.
    if (peers.get(peer.id) != peer || group.excluded(peer.id)) throw new IOException("设备连接已结束");
    if (!allowed("input")) {
      needPermission(peer, "input");
      throw new IOException("PERMISSION_REQUIRED: 请先在手机同意远程输入");
    }
  }

  public void control(String id) throws Exception {
    control(id, false);
  }

  public void control(String id, boolean newSession) throws Exception {
    control(id, newSession, false);
  }

  public void control(String id, boolean newSession, boolean fallbackAccepted) throws Exception {
    control(id, newSession, fallbackAccepted, true);
  }

  /** A touchpad only needs native input permission; it never opens a screen session. */
  public void controlTouchpad(String id, boolean newSession) throws Exception {
    JSONObject capabilities = peer(id).info.optJSONObject("capabilities");
    if (capabilities == null || !capabilities.optBoolean("relativeInput"))
      throw new IOException("此设备不支持原生触控板控制");
    control(id, newSession, false, false);
  }

  private void control(String id, boolean newSession, boolean fallbackAccepted, boolean screen) throws Exception {
    Wire target = peer(id);
    String[] permissions = PermissionPolicy.required(screen ? "remoteDesktop" : "touchpad");
    final String session = UUID.randomUUID().toString();
    synchronized (this) {
      requireOutgoingDirection();
      if (outgoingPending != null || outgoingReleasing)
        throw new IOException("CONTROL_CONFLICT: 上次控制请求尚未结束，请稍后重试");
      if (active != null) {
        if (id.equals(active)) return;
        throw new IOException("CONTROL_CONFLICT: 请先结束当前控制");
      }
      outgoingPending = id;
      outgoingSession = session;
      outgoingCancelled = false;
    }
    boolean acquired = false;
    try {
      JSONObject report=target.request("permission-status",obj());peerAccess.put(id,report);
      JSONObject rows=report.optJSONObject("permissions");
      List<String> missing = new ArrayList<>(), denied = new ArrayList<>();
      for (String key : permissions) {
        JSONObject row = rows == null ? null : rows.optJSONObject(key);
        if (row == null || !row.optBoolean("supported",true)) missing.add(PermissionPolicy.label(key)+"（不支持或需升级）");
        else if (!row.optBoolean("appEnabled") || !row.optBoolean("systemGranted")) missing.add(PermissionPolicy.label(key));
        else if (!row.optBoolean("peerAllowed")) denied.add(PermissionPolicy.label(key));
      }
      if (!missing.isEmpty()) {
        target.request("permission-prepare",obj("permissions",new JSONArray(Arrays.asList(permissions))));
        missing.addAll(denied);
        throw new IOException("PERMISSION_REQUIRED: 请在「"+target.info.optString("name","被控设备")+"」检查"+android.text.TextUtils.join("、",missing));
      }
      if (!denied.isEmpty()) {
        if (!screen && rows.optJSONObject("input").isNull("peerAllowed")) {
          target.request("permission-request",obj("permissions",new JSONArray(Arrays.asList(permissions))));
          throw new IOException("CONSENT_PENDING: 请在被控设备允许键鼠控制");
        }
        throw new IOException("CONSENT_DENIED: 请在「"+target.info.optString("name","被控设备")+"」允许"+android.text.TextUtils.join("、",denied));
      }
      JSONObject capability = target.info.optJSONObject("capabilities");
      JSONObject args = obj("newSession", newSession, "fallbackAccepted", fallbackAccepted,
          "screen", screen, "edgeSession", session);
      if (capability != null && capability.optBoolean("controlPrepare")) target.request("prepare", args);
      JSONObject caps = target.request("acquire", args);
      acquired = true;
      synchronized (this) {
        if (outgoingCancelled || peers.get(id) != target)
          throw new IOException("CONTROL_ENDED: 控制请求已取消");
        target.info.put("capabilities", caps);
        active = id;
      }
    } finally {
      boolean cancel;
      synchronized (this) {
        cancel = acquired && !id.equals(active);
      }
      if (cancel)
        try {
          target.request("release", obj("edgeSession", session));
        } catch (Exception ignored) {
        }
      synchronized (this) {
        outgoingPending = null;
        outgoingCancelled = false;
        if (active == null) outgoingSession = null;
      }
    }
  }

  /** Drives a Bluetooth device through the computer that holds its link. */
  public void controlExternal(String externalId) throws Exception {
    JSONObject device = externals.list().optJSONObject(externalId);
    if (device == null) throw new IOException("蓝牙设备不存在或已被移除");
    final String host = device.optString("host");
    Wire target = peers.get(host);
    if (target == null || !target.connected) throw new IOException("蓝牙设备所连接的电脑不在线，暂时无法操控");
    if (!device.optBoolean("connected")) throw new IOException("BLUETOOTH_NOT_READY: 蓝牙设备尚未连接到电脑的蓝牙");
    final String session = UUID.randomUUID().toString();
    synchronized (this) {
      requireOutgoingDirection();
      if (outgoingPending != null || outgoingReleasing)
        throw new IOException("CONTROL_CONFLICT: 上次控制请求尚未结束，请稍后重试");
      if (active != null) {
        if (host.equals(active) && externalId.equals(relayExternal)) return;
        throw new IOException("CONTROL_CONFLICT: 请先结束当前控制");
      }
      outgoingPending = host;
      outgoingSession = session;
      outgoingCancelled = false;
    }
    boolean acquired = false;
    try {
      target.request("external-acquire", obj("id", externalId, "session", session));
      acquired = true;
      synchronized (this) {
        if (outgoingCancelled || peers.get(host) != target)
          throw new IOException("CONTROL_ENDED: 控制请求已取消");
        relayExternal = externalId;
        active = host;
      }
    } finally {
      boolean cancel;
      synchronized (this) {
        cancel = acquired && !(host.equals(active) && externalId.equals(relayExternal));
      }
      if (cancel)
        try {
          target.request("external-release", obj("id", externalId, "session", session));
        } catch (Exception ignored) {
        }
      synchronized (this) {
        outgoingPending = null;
        outgoingCancelled = false;
        if (active == null) outgoingSession = null;
      }
    }
  }

  /** Types text on a Bluetooth device as key presses; characters without a key are skipped. */
  public void typeExternal(String target, String text) throws Exception {
    for (int i = 0; i < text.length(); i++) {
      String[] key = ExternalDevices.key(text.charAt(i));
      if (key == null) continue;
      boolean shift = !key[1].isEmpty();
      if (shift) remoteInput(target, obj("kind", "key", "code", "ShiftLeft", "down", true));
      try {
        remoteInput(target, obj("kind", "key", "code", key[0], "down", true));
        remoteInput(target, obj("kind", "key", "code", key[0], "down", false));
      } finally {
        if (shift) remoteInput(target, obj("kind", "key", "code", "ShiftLeft", "down", false));
      }
    }
  }

  public void releaseControl() {
    final Wire target;
    final String session;
    final String external;
    synchronized (this) {
      String id = active;
      target = id == null ? null : peers.get(id);
      external = relayExternal;
      relayExternal = null;
      active = null;
      session = outgoingSession;
      if (outgoingPending != null) outgoingCancelled = true;
      else outgoingSession = null;
      if (target != null) outgoingReleasing = true;
    }
    if (target != null)
      jobs.execute(
          () -> {
            try {
              if (external != null) target.request("external-release", obj("id", external, "session", session == null ? "" : session));
              else target.request("release", session == null ? obj() : obj("edgeSession", session));
            } catch (Exception ignored) {
            } finally {
              synchronized (LinkService.this) {
                outgoingReleasing = false;
              }
            }
          });
  }

  public Wire peer(String id) throws IOException {
    Wire p = peers.get(id);
    if (p == null) throw new IOException("设备不在线");
    return p;
  }

  public JSONObject screen(String id) throws Exception {
    return peer(id).request("screen", obj());
  }

  public void remoteInput(JSONObject a) throws Exception {
    remoteInput(active, a);
  }

  public void remoteInput(String target, JSONObject a) throws Exception {
    if (target == null || !target.equals(active)) throw new IOException("等待电脑同意控制；已同意时请点击重新请求");
    Wire destination = peer(target);
    final String external = relayExternal;
    if (external != null) {
      String kind = a.optString("kind");
      JSONObject input = a;
      if (kind.equals("relative")) input = obj("kind", "move", "dx", a.optDouble("dx"), "dy", a.optDouble("dy"));
      else if (!kind.equals("key") && !kind.equals("button") && !kind.equals("wheel")) return;
      final String session;
      synchronized (this) { session = outgoingSession; }
      try {
        destination.request("external-input", obj("id", external, "session", session, "input", input));
      } catch (Exception error) {
        if (target.equals(active)) releaseControl();
        throw error;
      }
      return;
    }
    JSONObject caps = destination.info.optJSONObject("capabilities");
    if (a.optString("kind").equals("relative")
        && (caps == null || !caps.optBoolean("relativeInput")))
      throw new IOException("电脑端版本不支持触控板，请升级并启动新版电脑端");
    try {
      destination.request("input", a);
    } catch (Exception error) {
      if (!QuicNative.isBusy(error) && target.equals(active)) releaseControl();
      throw error;
    }
  }

  public void pasteRemote() throws Exception {
    if (active == null) throw new IOException("请先开始控制");
    if (clip == null) clip = snapshotClipboard();
    peer(active).request("paste", obj("offer", clip));
  }

  private void keepOutgoingControl(String id) {
    final String session;
    synchronized (this) {
      if (!id.equals(active)) return;
      session = outgoingSession;
    }
    try {
      final String external = relayExternal;
      if (external != null) peer(id).request("external-keep", obj("id", external, "session", session));
      else peer(id).request("keepControl", obj());
    } catch (Exception error) {
      synchronized (this) {
        if (id.equals(active) && Objects.equals(session, outgoingSession) && !QuicNative.isBusy(error))
          releaseControl();
      }
    }
  }

  private void tick() {
    if(audioSharing!=null)audioSharing.tick();
    if (shizuku != null) shizuku.poll();
    if(staging!=null)staging.poll();
    groupClipboard.poll();for(Wire peer:peers.values())try{groupClipboard.inventory(peer);}catch(Exception ignored){}
    if (!running) return;
    if (backgroundRecovery != null) backgroundRecovery.sample(false);
    main.post(this::updateProjectionIdle);
    if(System.currentTimeMillis()-lastAccessPoll>3000){lastAccessPoll=System.currentTimeMillis();for(Wire p:peers.values())if(accessPolling.add(p.id))jobs.execute(()->{try{JSONObject report=p.request("permission-status",obj());if(peers.get(p.id)==p)peerAccess.put(p.id,report);}catch(Exception ignored){peerAccess.remove(p.id);}finally{accessPolling.remove(p.id);}});}
    String controller = controlledBy();
    if (!java.util.Objects.equals(controller, notifiedController)) {
      notifiedController = controller;
      try {
        getSystemService(NotificationManager.class).notify(1, notification());
      } catch (SecurityException ignored) {
      }
    }
    try {
      JSONObject caps = capabilities();
      String currentCapabilities = caps.toString();
      if (!currentCapabilities.equals(lastCapabilities)) {
        lastCapabilities = currentCapabilities;
        JSONObject changed = identity(caps).put("type", "identity").put("platform", "android");
        for (Wire peer : peers.values())
          try {
            peer.send(changed);
          } catch (Exception ignored) {
          }
      }
      for (Wire p : peers.values())
        try {
          if (System.currentTimeMillis() - p.lastSeen > 10000) p.close();
          else {
            if (p.lastSeen - p.lastRecorded >= 60000 && p.info.has("name")) rememberDevice(p);
            p.send(groupLayout.heartbeat(p, "ping"));
          }
        } catch (Exception e) {
          p.close();
        }
      String outgoing = active;
      if (outgoing != null) jobs.execute(() -> keepOutgoingControl(outgoing));
      synchronized (this) {
        if (owner != null && ownerUntil < System.currentTimeMillis()) {
          owner = null;
          releaseInput();
        }
      }
    } catch (Exception ignored) {
    }
  }

  public static void validateOffer(JSONObject offer) throws Exception {
    if (offer.getString("id").length() > 64 || offer.getString("text").length() > 1000000)
      throw new IOException("剪贴板过大");
    JSONArray files = offer.getJSONArray("files");
    if (files.length() > 100) throw new IOException("文件过多");
    long total = 0;
    for (int i = 0; i < files.length(); i++) {
      JSONObject f = files.getJSONObject(i);
      safeName(f.getString("name"));
      long size = f.getLong("size");
      if (size < 0 || f.getString("id").length() > 64)
        throw new IOException("文件大小无效");
      total = Math.addExact(total, size);
    }
  }

  public static String safeName(String s) throws IOException {
    if (s.isEmpty()
        || s.length() > 180
        || s.matches(".*[<>:\"/\\\\|?*\\x00-\\x1f].*")
        || s.matches(".*[. ]$")
        || s.matches("(?i)^(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\..*)?$"))
      throw new IOException("文件名不兼容");
    return s;
  }

  JSONObject snapshotLocalClipboard() throws Exception {
    return onMain(
        () -> {
          ClipData c = clipboard.getPrimaryClip();
          if (c == null) return null;
          JSONArray files = new JSONArray();
          Map<String, Uri> uris = new HashMap<>();
          String text = "";
          for (int i = 0; i < c.getItemCount(); i++) {
            ClipData.Item item = c.getItemAt(i);
            if (item.getUri() != null) {
              Uri uri = item.getUri();
              String fileName = "shared-file";
              long size = -1;
              try (Cursor cursor =
                  getContentResolver()
                      .query(
                          uri,
                          new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                          null,
                          null,
                          null)) {
                if (cursor != null && cursor.moveToFirst()) {
                  fileName = cursor.getString(0);
                  size = cursor.getLong(1);
                }
              }
              String id = UUID.randomUUID().toString();
              files.put(obj("id", id, "name", safeName(fileName), "size", size));
              uris.put(id, uri);
            } else if (i == 0 && item.getText() != null) text = item.getText().toString();
          }
          JSONObject previous = groupClipboard.reusable(c.toString(), files);
          if (previous != null) { clip = previous; return previous; }
          String id = UUID.randomUUID().toString();
          JSONObject offer = obj("id", id, "text", text, "files", files, "source", deviceId,"_fingerprint",c.toString());
          validateOffer(offer);
          if (files.length() > 0 && offers.size() >= 20) {
            String first = offers.keySet().iterator().next();
            offers.remove(first);
            offerExpiry.remove(first);
          }
          if (files.length() > 0) { offers.put(id, uris); offerExpiry.put(id, System.currentTimeMillis() + 3600000); }
          clip = offer;
          return offer;
        });
  }

  public JSONObject snapshotClipboard() throws Exception {
    JSONObject local = snapshotLocalClipboard();
    if (local != null) return local;
    if (shell != null && shell.clipboardReady()) {
      JSONObject read = shell.request(obj("method", "clipboard-get"));
      if (read.optBoolean("exists"))
        return obj("id", UUID.randomUUID().toString(), "text", read.optString("text"),
            "files", new JSONArray(), "source", deviceId);
    }
    throw new IOException("暂时无法读取剪贴板，请打开 LanLink 后重试");
  }

  boolean clipboardOfferAvailable(String id){return offers.containsKey(id)&&offerExpiry.getOrDefault(id,0L)>System.currentTimeMillis();}
  public void publishClipboard() throws Exception {publishClipboard(true);}
  public void publishClipboard(boolean manual) throws Exception {allow("clipboard");groupClipboard.publish(snapshotClipboard(),manual);}
  void writeClipboardText(String text)throws Exception{
    groupClipboard.applied(text);
    if(shell!=null && shell.clipboardReady())try{shell.request(obj("method","clipboard-set","text",text));return;}catch(Exception ignored){}
    onMain(()->{settingClipboard=true;try{clipboard.setPrimaryClip(ClipData.newPlainText("LanLink",text));}finally{main.postDelayed(()->settingClipboard=false,300);}return true;});
  }
  public void publishText(String text) throws Exception {
    allow("clipboard");
    onMain(
        () -> {
          settingClipboard = true;
          try {
            clipboard.setPrimaryClip(ClipData.newPlainText("LanLink", text));
          } finally {
            main.postDelayed(() -> settingClipboard = false, 200);
          }
          return true;
        });
    publishClipboard();
  }

  public void publishUri(Uri uri) throws Exception {
    allow("clipboard");
    onMain(
        () -> {
          clipboard.setPrimaryClip(ClipData.newUri(getContentResolver(), "LanLink", uri));
          return true;
        });
    publishClipboard();
  }

  byte[] fileBytes(JSONObject args,String requester) throws Exception {
    try(FileCursor cursor=new FileCursor()){return cursor.read(args,requester);}
  }

  // Some document providers implement skip by reading every preceding byte.
  // Reuse one stream per contiguous transfer, checking the offer on each read.
  final class FileCursor implements Closeable {
    private InputStream input;
    private Uri opened;
    private long position;

    byte[] read(JSONObject args,String requester)throws Exception {
      String offerId=args.getString("offerId");
      if(staging!=null && staging.owns(offerId))return staging.bytes(args,requester);
      Map<String,Uri> map=offers.get(offerId);
      Uri uri=map==null?null:map.get(args.getString("fileId"));
      long offset=args.getLong("offset");
      if(uri==null || offset<0 || offerExpiry.getOrDefault(offerId,0L)<System.currentTimeMillis())
        throw new IOException("文件分享已过期");
      int limit=fileChunkLimit(args);
      if(input==null || !uri.equals(opened) || offset!=position){
        close();
        input=getContentResolver().openInputStream(uri);
        if(input==null)throw new IOException("无法打开文件");
        opened=uri;
        position=0;
        while(position<offset){
          long n=input.skip(offset-position);
          if(n<=0){
            if(input.read()==-1)throw new IOException("文件已变化");
            n=1;
          }
          position+=n;
        }
      }
      byte[] data=new byte[limit];
      int n=0,k;
      while(n<limit && (k=input.read(data,n,limit-n))!=-1)n+=k;
      position+=n;
      return n==limit?data:Arrays.copyOf(data,n);
    }
    public void close()throws IOException {
      if(input!=null){input.close();input=null;}
    }
  }

  static int fileChunkLimit(JSONObject args) throws IOException {
    if (!args.has("maxBytes")) return 192 * 1024;
    Object value = args.opt("maxBytes");
    if (!(value instanceof Number)) throw new IOException("文件块大小无效");
    double number = ((Number) value).doubleValue();
    if (!Double.isFinite(number) || number != Math.floor(number) || number < 1 || number > 192 * 1024)
      throw new IOException("文件块大小无效");
    return (int) number;
  }

  void updateViewerBulkRate(String id,int bitrate,long rtt,JSONObject report){
    if(id.equals(outgoingViewer))
      viewerBulkRate=BulkTransfer.mediaBudget(bitrate,rtt>120 || report.optLong("delayMs")>75 || report.optLong("stalledMs")>1500);
  }

  long bulkRate(){
    long rate=BulkTransfer.MAX_RATE;
    String control=active!=null?active:owner;
    if(control!=null){
      Wire wire=peers.get(control);
      QuicMotion.Pacing pacing=wire==null?null:quic.motionRates.get(wire.quicConn);
      int interval=pacing==null?4:pacing.currentInterval();
      rate=(interval>=16?1:interval>=12?4:32)*BulkTransfer.MIB;
    }
    if(outgoingViewer!=null)rate=Math.min(rate,viewerBulkRate);
    for(VideoHost stream:videoHosts.values())if(!stream.closed)
      rate=Math.min(rate,BulkTransfer.mediaBudget(stream.adaptive.rate,stream.bulkPressure));
    return rate;
  }

  public void receiveCurrent() throws Exception {
    if (clip == null) throw new IOException("没有共享内容");
    receive(clip);
  }

  void receive(JSONObject offer) throws Exception {receive(offer,()->true);}
  void receive(JSONObject offer,java.util.function.BooleanSupplier current) throws Exception {
    allow("clipboard");
    validateOffer(offer);
    if (!receiving.compareAndSet(false, true)) throw new IOException("正在接收文件，请稍后重试");
    JSONArray files = offer.getJSONArray("files");
    List<File> written = new ArrayList<>();
    try {
      if(offer.getJSONArray("files").length()==0){if(current.getAsBoolean())writeClipboardText(offer.getString("text"));return;}
      ClipData data;
      if (files.length() == 0) data = ClipData.newPlainText("LanLink", offer.getString("text"));
      else {
        File root = new File(getFilesDir(), "received");
        if (!root.exists() && !root.mkdirs()) throw new IOException("无法创建接收目录");
        data = null;
        for (int i = 0; i < files.length(); i++) {
          JSONObject f = files.getJSONObject(i);
          String filename = UUID.randomUUID() + "-" + safeName(f.getString("name"));
          File destination = new File(root, filename);
          written.add(destination);
          long size = f.getLong("size");
          try (FileOutputStream out = new FileOutputStream(destination)) {
            String source=offer.getString("source");
            JSONObject args=obj("offerId",offer.getString("id"),"fileId",f.getString("id"));
            if(source.equals(deviceId)){
              try(FileCursor cursor=new FileCursor()){
                for(long offset=0;offset<size;){
                  allow("clipboard");
                  byte[] bytes=cursor.read(args.put("offset",offset),null);
                  if(bytes.length==0 || bytes.length>size-offset)throw new IOException("文件传输校验失败");
                  out.write(bytes);offset+=bytes.length;
                }
              }
            }else{
              bulk.receive(source,offer.getString("id"),f.getString("id"),size,out,()->allow("clipboard"),
                offset->status="正在接收 "+f.getString("name")+" "+(offset*100/Math.max(1,size))+"%",reader->{});
            }
          }
          Uri uri =
              new Uri.Builder()
                  .scheme("content")
                  .authority("com.lanlink.app.received")
                  .appendPath(filename)
                  .build();
          if (data == null) data = ClipData.newUri(getContentResolver(), "LanLink", uri);
          else data.addItem(new ClipData.Item(uri));
        }
      }
      final ClipData result = data;
      onMain(
          () -> {
            settingClipboard = true;
            try {
              if(current.getAsBoolean()){groupClipboard.appliedFiles(result.toString());clipboard.setPrimaryClip(result);}
            } finally {
              main.postDelayed(() -> settingClipboard = false, 300);
            }
            return true;
          });
      status = "内容已放入安卓剪贴板，目标应用需支持相应格式";
    } catch (Exception e) {
      for (File f : written) f.delete();
      throw e;
    } finally {
      receiving.set(false);
    }
  }

  public void startProjection(int code, Intent data) {
    stopProjection();
    projectionIdle.reset();
    startForeground(
        1,
        notification(),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
    projection = getSystemService(MediaProjectionManager.class).getMediaProjection(code, data);
    final MediaProjection session = projection;
    projection.registerCallback(
        new MediaProjection.Callback() {
          public void onStop() {
            main.post(
                () -> {
                  if (projection == session) stopProjection();
                });
          }

          public void onCapturedContentResize(int width, int height) {
            main.post(
                () -> {
                  if (projection == session && display != null) resizeCapture(width, height);
                });
          }
        },
        main);
    android.util.DisplayMetrics metrics = displayMetrics();
    resizeCapture(metrics.widthPixels, metrics.heightPixels);
    display =
        projection.createVirtualDisplay(
            "LanLink",
            screenWidth,
            screenHeight,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.getSurface(),
            null,
            main);
    // A system projection grant does not change the application switch.
    status = "屏幕共享已授权";
  }


  private void resizeCapture(int width, int height) {
    if (width < 1 || height < 1) return;
    float scale = Math.min(1f, 1920f / Math.max(width, height));
    int w = Math.max(2, Math.round(width * scale / 2) * 2),
        h = Math.max(2, Math.round(height * scale / 2) * 2);
    if (reader != null && w == screenWidth && h == screenHeight) return;
    closeVideoHosts();
    closeSharedVideoSource();
    screenWidth = w;
    screenHeight = h;
    jpeg = null;
    ImageReader old = reader;
    reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
    reader.setOnImageAvailableListener(
        r -> {
          try (Image image = r.acquireLatestImage()) {
            if (image == null || System.currentTimeMillis() - lastFrame < 50) return;
            lastFrame = System.currentTimeMillis();
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int stride = plane.getRowStride() / plane.getPixelStride();
            Bitmap full = Bitmap.createBitmap(stride, h, Bitmap.Config.ARGB_8888);
            full.copyPixelsFromBuffer(buffer);
            Bitmap cropped = Bitmap.createBitmap(full, 0, 0, w, h);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            cropped.compress(Bitmap.CompressFormat.JPEG, 65, out);
            jpeg = out.toByteArray();
            if (cropped != full) cropped.recycle();
            full.recycle();
          } catch (Exception e) {
            status = "捕获失败：" + e.getMessage();
            runtimeLogs.add(status);
          }
        },
        captureHandler);
    if (display != null) {
      display.resize(w, h, getResources().getDisplayMetrics().densityDpi);
      display.setSurface(reader.getSurface());
    }
    if (old != null) old.close();
  }

  public void stopProjection() {
    MediaProjection old = projection;
    projection = null;
    RootCapture capture = rootCapture;
    rootCapture = null;
    if (capture != null) capture.close();
    projectionIdle.reset();
    closeVideoHosts();
    closeSharedVideoSource();
    jpeg = null;
    if (display != null) {
      display.release();
      display = null;
    }
    if (reader != null) {
      reader.close();
      reader = null;
    }
    if (old != null) old.stop();
  }

  public void forgetDevice(String id) {
    if(audioSharing!=null)audioSharing.forget(id);
    JSONObject known = knownDevices();
    known.remove(id);
    prefs.edit().putString("known_devices", known.toString()).apply();
    revokeConsent(id);
  }

  public void groupChanged() {
    releaseControl();
    if(audioSharing!=null)audioSharing.reset();
    peers.clear(); // Old-key traffic is no longer authorized while its update reply drains.
    try { groupLayout.reconcile(); } catch (IOException error) { status = error.getMessage(); }
    if(staging!=null)try{staging.clearExports();}catch(Exception ignored){}
    quic.reset();
    closeVideoHosts();
    owner = null;
    releaseInput();
    synchronized (this) {
      outgoingViewer = null;
      screenViewers.clear();
    }
    offers.clear();
    offerExpiry.clear();
    clip = null;groupClipboard.clear();
    permissionNotice.reset();
    List<Wire> old = new ArrayList<>(sockets);
    main.postDelayed(
        () -> {
          for (Wire p : old) p.close();
        },
        100);
    status = "组成员已更新";
    announce();
  }

  String incomingInputTransport() {
    return owner == null || ownerUntil < System.currentTimeMillis() ? "" : "network";
  }

  public String controlledBy() {
    String id = owner;
    if (id == null) for (VideoHost stream : videoHosts.values()) if (!stream.closed) { id = stream.peer.id; break; }
    if (id == null)
      for (Map.Entry<String, Long> viewer : screenViewers.entrySet())
        if (viewer.getValue() > System.currentTimeMillis()) {
          id = viewer.getKey();
          break;
        }
    Wire p = id == null ? null : peers.get(id);
    return p == null ? null : p.info.optString("name", "已配对设备");
  }

  void masterSelectionChanged() {
    try { inputJobs.execute(() -> {
      synchronized (LinkService.this) {
        JSONObject selected = groupLayout.master();
        if (selected == null || owner == null || !ownerPointer || owner.equals(selected.optString("id"))) return;
        Wire previous = peers.get(owner); String session = ownerEdgeSession;
        owner = null; ownerEdgeSession = null; releaseInput();
        if (previous != null) try {
          JSONObject message = obj("type", "control-ended");
          if (session != null) message.put("session", session);
          previous.send(message);
        } catch (Exception ignored) {}
      }
    }); } catch (RejectedExecutionException ignored) {}
  }

  private void checkInbound(long generation, Wire peer, String session) throws IOException {
    if (peers.get(peer.id) != peer || !peer.matchesGroupToken(token))
      throw new IOException("设备连接已结束");
    Set<String> ended = stoppedInbound.get(peer);
    if (generation != inboundGeneration || session != null && ended != null && ended.contains(session)) {
      if (owner == null) releaseInput();
      throw new IOException("CONTROL_ENDED: 被控设备已结束本次控制");
    }
  }

  public void stopInbound() {
    final List<VideoHost> streams;
    final Map<Wire,JSONObject> notices = new HashMap<>();
    synchronized (this) {
      inboundGeneration++;
      Set<String> viewers = new HashSet<>(openingVideoHosts.keySet());
      for (VideoHost stream : videoHosts.values()) if (!stream.closed) viewers.add(stream.peer.id);
      viewers.addAll(screenViewers.keySet());
      streams = new ArrayList<>(videoHosts.values());
      openingVideoHosts.clear();
      videoHosts.clear();
      screenViewers.clear();
      for (Wire peer : peers.values()) {
        String current = peer.id.equals(owner) ? ownerEdgeSession : null;
        String prepared = preparedInbound.remove(peer);
        if (current != null || prepared != null) {
          LinkedHashSet<String> ended = stoppedInbound.computeIfAbsent(peer, ignored -> new LinkedHashSet<>());
          if (current != null) ended.add(current);
          if (prepared != null) ended.add(prepared);
          while (ended.size() > 16) { Iterator<String> it = ended.iterator(); it.next(); it.remove(); }
        }
        if (peer.id.equals(owner) || viewers.contains(peer.id) || prepared != null) {
          String session = current != null ? current : prepared;
          notices.put(peer, session != null && !viewers.contains(peer.id)
              ? obj("type", "control-ended", "session", session) : obj("type", "control-ended"));
        }
      }
      owner = null;
      ownerEdgeSession = null;
      releaseInput();
    }
    for (Map.Entry<Wire,JSONObject> notice : notices.entrySet()) {
      try { notice.getKey().send(notice.getValue()); } catch (Exception ignored) {}
    }
    for (VideoHost stream : streams) stream.close();
    status = "已结束桌面控制";
  }

  public void onDestroy() {
    if(keepAlive!=null)keepAlive.close();
    if(audioSharing!=null)audioSharing.close();
    if (backgroundRecovery != null) backgroundRecovery.stopped();
    if(staging!=null)staging.close();
    getSystemService(NotificationManager.class).cancel(17);
    quic.close();
    bulk.close();
    if(edgeGlow!=null)edgeGlow.close();
    inputJobs.shutdownNow();
    if (group != null) group.close();
    running = false;
    if (networkCallback != null)
      getSystemService(android.net.ConnectivityManager.class)
          .unregisterNetworkCallback(networkCallback);
    permissionNotice.reset();
    cancelPermissionNotifications();
    if (pairing != null) pairing.close();
    releaseControl();
    owner = null;
    releaseInput();
    stopProjection();
    captureThread.quitSafely();
    clipboard.removePrimaryClipChangedListener(clipListener);
    for (Wire p : sockets) p.close();
    try {
      if (server != null) server.close();
    } catch (Exception ignored) {
    }
    if (discovery != null) discovery.close();
    if (multicast != null && multicast.isHeld()) multicast.release();
    if (shizuku != null) shizuku.close();
    if (shell != null) shell.close();
    clock.shutdownNow();
    jobs.shutdownNow();
    instance = null;
    super.onDestroy();
  }

  synchronized void requireScreen(Wire p) throws IOException {
    requireIncomingDirection();
    requireConsent(p, "screen");
    if (allowed("screen") && privilegedScreenReady()) {
      return;
    }
    if (rootEnabled() || allowed("screen") && shell.recovering()) {
      // A recovering input helper is not a missing MediaProjection grant.
      if (rootCapture != null && rootCapture.running()) return;
      throw new IOException("INPUT_RECOVERING: ADB / Root 助手正在恢复，屏幕连接将自动重试");
    }
    if (!allowed("screen") || projection == null) {
      needPermission(p, "screen");
      throw new IOException("PERMISSION_REQUIRED: 手机尚未授权本次屏幕共享，请在手机开启");
    }
  }

  VideoWire.Frame latestVideoFrame() {
    byte[] data = jpeg;
    return data == null ? null : new VideoWire.Frame(data, screenWidth, screenHeight, false, true);
  }

  private boolean hasVideoHosts() {
    if (!openingVideoHosts.isEmpty()) return true;
    for (VideoHost stream : videoHosts.values()) if (!stream.closed) return true;
    return false;
  }

  private void closeVideoHost(String id) {
    VideoHost stream;
    synchronized (this) {
      openingVideoHosts.remove(id);
      stream = videoHosts.remove(id);
    }
    if (stream != null) stream.close();
  }

  private void closeVideoHosts() {
    List<VideoHost> streams;
    synchronized (this) {
      openingVideoHosts.clear();
      streams = new ArrayList<>(videoHosts.values());
      videoHosts.clear();
    }
    for (VideoHost stream : streams) stream.close();
  }

  private static void requireVideoCodec(boolean existingH264, boolean requestedH264) throws IOException {
    if (existingH264 == requestedH264) return;
    throw new IOException(requestedH264
        ? "VIDEO_CODEC_CONFLICT: 当前设备正在使用兼容画面共享，请先结束该查看会话再启动 H.264 串流"
        : "VIDEO_H264_REQUIRED: 当前设备正在共享 H.264 画面，请更新控制端并启用 H.264 解码");
  }

  private void closeSharedVideoSource() {
    SharedVideoSource source = sharedVideoSource;
    sharedVideoSource = null;
    if (source != null) source.close();
    videoEncoder = null;
    projectionJpegFallback = false;
  }

  private void releaseIdleVideoSource() {
    main.post(() -> {
      SharedVideoSource source = sharedVideoSource;
      if (source == null || !source.empty()) return;
      if (videoEncoder != null && display != null && reader != null && projection != null)
        display.setSurface(reader.getSurface());
      closeSharedVideoSource();
    });
  }

  boolean usesSoftwareProjection() {
    VideoEncoder current = videoEncoder;
    return current != null && current.software;
  }

  VideoSource startVideoEncoder(VideoEncoder.Output output) throws Exception {
    return onMain(() -> {
      SharedVideoSource existing = sharedVideoSource;
      if (existing != null && existing.running()) return existing.attach(output);
      SharedVideoSource shared = new SharedVideoSource(this::releaseIdleVideoSource);
      try {
        if (privilegedScreenReady()) {
          if (rootCapture == null || !rootCapture.running()) {
            if (SystemClock.elapsedRealtime() < rootCaptureRetry)
              throw new IOException("Root 串流正在恢复，请稍后重试");
            rootCaptureRetry = SystemClock.elapsedRealtime() + 2000;
            rootCapture = new RootCapture(this);
          }
          shared.bind(rootCapture.attach(shared));
        } else {
          if (projection == null || display == null) throw new IOException("屏幕共享已结束");
          if (projectionJpegFallback) throw new IOException("当前查看会话正在使用兼容画面共享");
          ProjectionEncoder encoder = new ProjectionEncoder(shared);
          encoder.start();
          shared.bind(encoder);
        }
        sharedVideoSource = shared;
        return shared.attach(output);
      } catch (Exception error) {
        // Keep every current projection viewer on JPEG after an encoder failure;
        // a later viewer must not switch its surface away from existing readers.
        if (!privilegedScreenReady() && videoEncoder == null) projectionJpegFallback = true;
        shared.close();
        if (sharedVideoSource == shared) sharedVideoSource = null;
        throw error;
      }
    });
  }

  private final class ProjectionEncoder implements VideoSource {
    private final SharedVideoSource shared;
    private volatile VideoEncoder current;
    private final Object delivery = new Object();
    private Generation active;
    private boolean preparing;
    private long lastRecovery = -10000;
    private volatile boolean closed;
    private volatile int rate = 4_000_000;
    private volatile int requested = 30;

    ProjectionEncoder(SharedVideoSource shared) { this.shared = shared; }

    // Only one codec owns the display. Serialize the handoff with frame
    // delivery so an old delta cannot follow the new codec's first IDR.
    private final class Generation implements VideoEncoder.Output {
      final int fps;
      volatile boolean failed;
      Generation(int fps) { this.fps = fps; }
      public void frame(VideoWire.Frame frame) {
        synchronized (delivery) {
          if (!closed && active == this) shared.frame(frame);
        }
      }
      public void failed() {
        failed = true;
        main.post(() -> {
          if (!live() || active != this) return;
          long now = SystemClock.elapsedRealtime();
          if (now - lastRecovery < 10000) { shared.failed(); return; }
          lastRecovery = now;
          prepare();
        });
      }
    }

    void start() throws Exception {
      Generation initial = new Generation(30);
      install(initial, VideoEncoder.start(screenWidth, screenHeight, 30, rate, initial));
    }

    private void install(Generation generation, VideoEncoder next) throws Exception {
      VideoEncoder previous;
      synchronized (delivery) {
        try {
          if (closed || generation.failed) throw new IOException("视频编码器已停止");
          display.setSurface(next.surface);
        } catch (Exception error) { next.close(); throw error; }
        previous = current;
        active = generation;
        current = videoEncoder = next;
      }
      if (previous != null) previous.close();
      next.setBitrate(rate);
    }

    private boolean live() {
      return !closed && sharedVideoSource == shared && display != null && !shared.empty();
    }

    // Prepare off the UI thread while the old codec is still producing frames.
    // Coalesce requests and discard work after resize, revocation or close.
    private void prepare() {
      if (!live() || preparing || (!active.failed && requested == active.fps)) return;
      int width = screenWidth, height = screenHeight, initialRate = rate;
      Generation candidate = new Generation(requested);
      preparing = captureHandler.post(() -> {
        if (closed) return;
        try {
          VideoEncoder next = VideoEncoder.start(width, height, candidate.fps, initialRate, candidate);
          if (!main.post(() -> {
            preparing = false;
            if (!live()) { next.close(); return; }
            if (candidate.fps != requested && !active.failed) {
              next.close();
              prepare();
              return;
            }
            try { install(candidate, next); }
            catch (Exception error) { unavailable(error); return; }
            if (candidate.fps != requested) prepare();
          })) next.close();
        } catch (Exception error) {
          main.post(() -> unavailable(error));
        }
      });
      if (!preparing && active.failed) shared.failed();
    }

    private void unavailable(Exception error) {
      preparing = false;
      if (!live()) return;
      android.util.Log.w("LanLinkVideo", "Encoder replacement unavailable", error);
      if (active.failed) shared.failed();
    }

    @Override public void setFrameRate(int fps) {
      requested = fps;
      main.post(this::prepare);
    }

    @Override public void setBitrate(int bitrate) {
      rate = bitrate;
      VideoEncoder encoder = current;
      if (encoder != null) encoder.setBitrate(bitrate);
    }

    @Override public void requestKey() {
      VideoEncoder encoder = current;
      if (encoder != null) encoder.requestKey();
    }

    @Override public void close() {
      closed = true;
      VideoEncoder encoder = current;
      if (encoder != null) encoder.close();
    }
  }

  void stopVideoEncoder(VideoSource encoder) {
    // Each stream owns only its subscription; the last one releases the shared source.
    encoder.close();
  }
}
