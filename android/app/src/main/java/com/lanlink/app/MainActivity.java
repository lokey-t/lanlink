package com.lanlink.app;

import static com.lanlink.app.Wire.obj;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.graphics.*;
import android.media.projection.MediaProjectionManager;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;
import org.json.JSONArray;

public class MainActivity extends Activity {
  private static final int SAVE_LOGS = 44;
  private boolean exportingLogs, incompleteLogs;
  private File pendingLogExport;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ThreadPoolExecutor actions =
      new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
  private final ExecutorService frames = Executors.newSingleThreadExecutor();
  private Ui ui;
  private LinearLayout root, layout, devices, detail, noticeBox, navigation;
  private TextView status, mode;
  private GroupLayoutPanel groupLayoutPanel;
  private final Set<Dialog> sheets = new HashSet<>();
  private String page = "devices", selected = "local", noticeSignature = "";
  private String centerSelection="",centerSignature="",savingStage;
  private LinearLayout centerContent;private ScrollView centerScroll;
  private boolean resumed;
  private boolean tabletLayout, landscapeLayout, twoColumnLayout, phoneLandscape;
  private final Map<Dialog, Runnable> floatingLayouts = new HashMap<>();

  private boolean deviceColumns() {
    android.content.res.Configuration config = getResources().getConfiguration();
    return landscapeLayout || phoneLandscape && (config.screenWidthDp - 112) / config.fontScale >= 640;
  }

  private void updateWindowLayout() {
    android.content.res.Configuration config = getResources().getConfiguration();
    tabletLayout = config.screenWidthDp >= 600 && config.screenHeightDp >= 480;
    phoneLandscape = !tabletLayout && config.screenWidthDp > config.screenHeightDp;
    landscapeLayout = tabletLayout && config.screenWidthDp >= 1000
        && config.screenWidthDp > config.screenHeightDp;
    int contentWidth = Math.min(landscapeLayout ? 1320 : 960,
        config.screenWidthDp - (tabletLayout ? sidebarWidthDp() : phoneLandscape ? 112 : 0));
    twoColumnLayout = (tabletLayout || phoneLandscape) && (contentWidth - 88) / config.fontScale >= 640;
  }

  private int sidebarWidthDp() {
    int width = getResources().getConfiguration().screenWidthDp;
    return width >= 1000 ? 224 : width >= 800 ? 200 : 176;
  }

  private int pageWidthLimit() { return landscapeLayout ? 1320 : 960; }

  private String renderedPage;
  private FrameLayout pageHost;
  private Dialog popupDialog;
  private String popupParent = "devices";
  private ScrollView coreScroll;
  private int popupScrollY;
  private LinearLayout centerFunctions;

  private static boolean isCorePage(String value) {
    return "devices".equals(value) || "center".equals(value) || "settings".equals(value);
  }

  private boolean motionEnabled() {
    return android.animation.ValueAnimator.areAnimatorsEnabled();
  }

  @Override public void onBackPressed() {
    if(page.equals("center")&&(localFiles||!selectedFiles.isEmpty())){showLocalFiles(false);return;}
    if (popupDialog != null && popupDialog.isShowing()) popupDialog.cancel();
    else if (Build.VERSION.SDK_INT >= 31) super.onBackPressed();
    else moveTaskToBack(true);
  }

  private void dismissPopupPage() {
    if (popupDialog == null) return;
    peerKeepAliveRows.clear();
    Dialog previous = popupDialog; popupDialog = null;
    previous.setOnDismissListener(null); previous.dismiss();
  }

  private void showPopupPage() {
    String target = page;
    if (popupDialog == null) {
      if (isCorePage(renderedPage)) popupParent = renderedPage;
      if (root == null) {
        page = popupParent; renderPage(); page = target;
      }
      popupScrollY = coreScroll == null ? 0 : coreScroll.getScrollY();
    } else dismissPopupPage();
    PredictiveDialog dialog = new PredictiveDialog(this, Ui.dialogTheme());
    popupDialog = dialog;
    groupLayoutPanel = null;
    LinearLayout outer = ui.column(); outer.setBackgroundColor(Ui.BG);
    ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true);
    layout = ui.column();
    int inset = tabletLayout ? 32 : phoneLandscape ? 12 : 22;
    layout.setPadding(ui.dp(inset), ui.dp(inset), ui.dp(inset), ui.dp(24));
    final LinearLayout content = layout;
    scroll.addView(content);
    scroll.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
      int width = Math.min(r - l, ui.dp(pageWidthLimit()));
      FrameLayout.LayoutParams size = (FrameLayout.LayoutParams)content.getLayoutParams();
      if (size.width != width) {
        size.width = width; size.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        content.setLayoutParams(size);
      }
    });
    outer.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
    if ("layout".equals(target)) groupLayoutPage();
    else devicePermissionsPage();
    dialog.setContentView(outer);
    dialog.setOnDismissListener(ignored -> {
      if (popupDialog != dialog) return;
      popupDialog = null;
      if (!alive || isFinishing()) return;
      page = popupParent; renderPage();
      if (coreScroll != null) {
        ScrollView restored = coreScroll;
        restored.post(() -> restored.scrollTo(0, popupScrollY));
      }
    });
    dialog.show();
    Window window = dialog.getWindow();
    if (window != null) {
      window.setBackgroundDrawableResource(android.R.color.transparent);
      window.setLayout(-1, -1); applyInsets(outer, window);
    }
    update();
    animateEntrance(content, 0, ui.dp(20));
  }

  private void animateEntrance(View view, float x, float y) {
    if (!motionEnabled()) return;
    view.setAlpha(0); view.setTranslationX(x); view.setTranslationY(y);
    view.animate().alpha(1).translationX(0).translationY(0).setDuration(260)
        .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
  }

  private Dialog viewer;
  private Dialog pairDialog;
  private Dialog shareDialog;
  private java.util.ArrayList<android.net.Uri> pendingShareUris;
  private Dialog consentDialog;
  private Dialog permissionDialog;
  private Dialog backgroundGuide;
  private TextView backgroundGuideStatus;
  private final Map<String, TextView> peerKeepAliveRows = new HashMap<>();
  private final Map<String, Switch> keepAliveSwitches = new HashMap<>();
  private boolean syncingKeepAlive;
  private String permissionDialogKey = "";
  private String consentRequestId = "";
  private final Map<Button, java.util.function.BooleanSupplier> permissionRows = new HashMap<>();
  private final Map<Button, String> permissionTitles = new HashMap<>();
  private ImageView image;
  private volatile String viewing;
  private volatile boolean alive = true;
  private final Runnable refresh =
      new Runnable() {
        public void run() {
          if (!alive) return;
          update();
          main.postDelayed(this, 1500);
        }
      };

  interface Job {
    void run() throws Exception;
  }
  private void guardFeature(View view, Wire peer, String... keys) {
    LinkService s=LinkService.instance;if(peer==null||s==null)return;
    JSONObject report=s.peerAccess.get(peer.id);
    if(PeerAccess.allowed(report,keys))return;
    view.setAlpha(.45f);
    view.setOnClickListener(v->new AlertDialog.Builder(this).setTitle(Language.t("需要设备授权"))
      .setMessage(Language.t("请在「")+peer.info.optString("name")+Language.t("」上授权此功能。"))
      .setNegativeButton(Language.t("取消"),null).setPositiveButton(Language.t("发起授权"),(d,w)->run(()->{
        peer.request("permission-request",obj("permissions",new org.json.JSONArray(Arrays.asList(keys))));
        main.post(()->toast(Language.t("已发起授权，请在被控设备确认")));
      })).show());
  }

  private LinkService link() throws Exception {
    LinkService s = LinkService.instance;
    if (s == null) throw new Exception(Language.t("服务尚未启动"));
    return s;
  }

  private void run(Job job) {
    actions.execute(
        () -> {
          try {
            job.run();
          } catch (Exception e) {
            main.post(() -> showOperationError(e.getMessage()));
          }
        });
  }

  private final TimedToast timedToast = new TimedToast();
  private AlertDialog operationError;

  void toast(String s) { toast(s, false); }

  private void toast(String s, boolean warning) {
    if (!resumed || !alive || isFinishing()) return;
    View anchor = getWindow().getDecorView();
    ArrayList<Dialog> windows = new ArrayList<>(sheets);
    Collections.addAll(windows, popupDialog, pairDialog, viewer);
    for (Dialog dialog : windows) {
      if (dialog != null && dialog.isShowing() && dialog.getWindow() != null) {
        View decor = dialog.getWindow().getDecorView();
        if (decor.hasWindowFocus()) { anchor = decor; break; }
      }
    }
    timedToast.show(anchor, ui, Language.t(displayError(s)), warning);
  }

  void showOperationError(String s) {
    if (!resumed || !alive || isFinishing()) return;
    timedToast.dismiss();
    String message = Language.t(displayError(s));
    if (operationError != null && operationError.isShowing()) {
      operationError.setMessage(message);
      return;
    }
    operationError = new AlertDialog.Builder(this).setMessage(message)
        .setPositiveButton(Language.t("关闭"), null).show();
  }

  private String displayError(String s) {
    return s == null
        ? Language.t("操作失败")
        : s.replace("CONSENT_PENDING: ", "")
            .replace("CONSENT_DENIED: ", "")
            .replace("PERMISSION_REQUIRED: ", "")
            .replace("CONTROL_CONFLICT: ", "")
            .replace("MASTER_REQUIRED: ", "")
            .replace("CONTROL_ENDED: ", "")
            .replace("FALLBACK_CONFIRMATION: ", "");
  }

  private void showPairingDialog(String scannedCode, String scannedId) {
    if (pairJoining) return;
    if (pairDialog != null) pairDialog.dismiss();
    Set<String> connectedBefore = new HashSet<>();
    if (LinkService.instance != null) connectedBefore.addAll(LinkService.instance.peers.keySet());
    boolean[] awaitingConnection = {false};
    Dialog dialog = new PredictiveDialog(this, Ui.dialogTheme());
    pairDialog = dialog;
    LinearLayout outer = ui.column();
    ScrollView scroll = new ScrollView(this);
    scroll.setFillViewport(true);
    LinearLayout box = ui.column();
    box.setPadding(ui.dp(24), ui.dp(18), ui.dp(24), ui.dp(28));
    scroll.addView(box);
    outer.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
    FrameLayout content = new FrameLayout(this);
    content.setBackgroundColor(Ui.BG);
    content.addView(outer, new FrameLayout.LayoutParams(-1, -1));
    FrameLayout joiningOverlay = new FrameLayout(this);
    joiningOverlay.setBackgroundColor(0x66000000);
    joiningOverlay.setClickable(true);
    joiningOverlay.setVisibility(View.GONE);
    content.addView(joiningOverlay, new FrameLayout.LayoutParams(-1, -1));
    LinearLayout joiningCard = ui.card();
    joiningCard.setGravity(Gravity.CENTER_HORIZONTAL);
    joiningOverlay.addView(joiningCard, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
    ProgressBar joiningProgress = new ProgressBar(this);
    joiningProgress.setIndeterminate(true);
    joiningProgress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Ui.PURPLE));
    joiningCard.addView(joiningProgress, new LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)));
    ui.gap(joiningCard, 12);
    TextView joiningStatus = ui.text(Language.t("正在查找设备并配对…"), 14, Ui.MUTED);
    joiningStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    joiningCard.addView(joiningStatus);
    dialog.setContentView(content);
    box.addView(
        ui.iconButton(
            "back",
            Language.t("返回设备"),
            () -> {
              if (!pairJoining) dialog.dismiss();
            }),
        new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    ui.gap(box, 12);
    box.addView(ui.title(Language.t("添加设备"), 30));
    ui.gap(box, 8);
    box.addView(ui.text(Language.t("连接同一 Wi-Fi，扫码配对并合并设备组"), 14, Ui.MUTED));
    ui.gap(box, 18);
    LinearLayout joinCard = ui.card();
    box.addView(joinCard);
    TextView joinTitle = ui.title(Language.t("加入其他组"), 18);
    joinCard.addView(joinTitle);
    ui.gap(joinCard, 8);
    joinCard.addView(ui.text(Language.t("扫描另一台设备的邀请二维码"), 12, Ui.MUTED));
    View scanIcon = ui.icon("scan", Ui.PURPLE);
    LinearLayout.LayoutParams scanIconSize = new LinearLayout.LayoutParams(ui.dp(52), ui.dp(52));
    scanIconSize.gravity = Gravity.CENTER_HORIZONTAL;
    scanIconSize.setMargins(0, ui.dp(14), 0, ui.dp(12));
    joinCard.addView(scanIcon, scanIconSize);
    Button scan =
        ui.button(
            Language.t("点击扫码"), true, () -> startActivityForResult(new Intent(this, ScanActivity.class), 32));
    joinCard.addView(scan);
    ui.gap(joinCard, 10);
    LinearLayout entries = ui.row();
    joinCard.addView(entries);
    LinearLayout manual = ui.row();
    manual.setGravity(Gravity.CENTER);
    manual.setPadding(0, ui.dp(10), 0, ui.dp(10));
    manual.setBackground(ui.touch(Color.TRANSPARENT, 12));
    manual.setContentDescription(Language.t("手动输入"));
    manual.addView(
        ui.icon("keyboard", Ui.MUTED), new LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)));
    TextView manualText = ui.text(Language.t(" 手动输入"), 12, Ui.MUTED);
    manual.addView(manualText);
    entries.addView(manual, new LinearLayout.LayoutParams(0, -2, 1));
    LinearLayout photo = ui.row();
    photo.setGravity(Gravity.CENTER);
    photo.setPadding(0, ui.dp(10), 0, ui.dp(10));
    photo.setBackground(ui.touch(Color.TRANSPARENT, 12));
    photo.setContentDescription(Language.t("从图片选择"));
    photo.addView(
        ui.icon("picture", Ui.MUTED), new LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)));
    photo.addView(ui.text(Language.t(" 从图片选择"), 12, Ui.MUTED));
    photo.setOnClickListener(
        v -> {
          try {
            startActivityForResult(
                new Intent(Intent.ACTION_GET_CONTENT)
                    .setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE),
                31);
          } catch (ActivityNotFoundException e) {
            toast(Language.t("没有可用的图片选择器，请使用扫码或手动输入"));
          }
        });
    entries.addView(photo, new LinearLayout.LayoutParams(0, -2, 1));
    LinearLayout form = ui.card();
    form.setVisibility(scannedCode == null ? View.GONE : View.VISIBLE);
    joinCard.addView(form);
    form.addView(ui.title(Language.t("输入其他组的配对码"), 16));
    ui.gap(form, 8);
    form.addView(ui.text(Language.t("输入对方「添加设备」页面的八位数字"), 13, Ui.MUTED));
    ui.gap(form, 16);
    EditText entry = ui.edit(Language.t("八位数字配对码"));
    entry.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
    entry.setFilters(new android.text.InputFilter[] {new android.text.InputFilter.LengthFilter(8)});
    if (scannedCode != null) entry.setText(scannedCode);
    form.addView(entry);
    ui.gap(form, 12);
    Button submit = ui.button(Language.t("配对并加入"), true, () -> {});
    form.addView(submit);
    ui.gap(form, 8);
    TextView message = ui.text("", 12, Ui.MUTED);
    form.addView(message);
    ui.gap(box, 18);
    LinearLayout card = ui.card();
    box.addView(card);
    ui.gap(box, 18);
    box.addView(otherDeviceCard());
    card.addView(ui.title(Language.t("其他设备加入本组"), 18));
    card.addView(ui.text(Language.t("让另一台设备扫码，或输入下方八位数字；双方已有分组会一并合并"), 12, Ui.MUTED));
    ImageView qr = new ImageView(this);
    qr.setContentDescription(Language.t("二维码尚未显示"));
    qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
    LinearLayout.LayoutParams qp = new LinearLayout.LayoutParams(ui.dp(116), ui.dp(116));
    qp.gravity = Gravity.CENTER_HORIZONTAL;
    qp.setMargins(0, ui.dp(12), 0, ui.dp(16));
    LinearLayout invite = ui.row();
    invite.setGravity(Gravity.CENTER_VERTICAL);
    card.addView(invite);
    LinearLayout qrColumn = ui.column();
    invite.addView(qrColumn, new LinearLayout.LayoutParams(ui.dp(128), -2));
    qrColumn.addView(qr, qp);
    LinearLayout codeColumn = ui.column();
    codeColumn.setPadding(ui.dp(14), 0, 0, 0);
    invite.addView(codeColumn, new LinearLayout.LayoutParams(0, -2, 1));
    Bitmap skeleton = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(skeleton);
    Paint paint = new Paint(3);
    paint.setColor(Ui.ACCENT_LINE);
    paint.setStrokeWidth(8);
    paint.setStrokeCap(Paint.Cap.ROUND);
    paint.setStyle(Paint.Style.STROKE);
    for (int[] corner :
        new int[][] {{16, 16, 1, 1}, {184, 16, -1, 1}, {16, 184, 1, -1}, {184, 184, -1, -1}}) {
      canvas.drawLine(corner[0], corner[1], corner[0] + 30 * corner[2], corner[1], paint);
      canvas.drawLine(corner[0], corner[1], corner[0], corner[1] + 30 * corner[3], paint);
    }
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(Ui.dark ? 0xff383f66 : 0xffe1e4fa);
    for (int[] block :
        new int[][] {{58, 48}, {120, 47}, {88, 88}, {48, 123}, {121, 126}, {91, 151}})
      canvas.drawRoundRect(block[0], block[1], block[0] + 22, block[1] + 22, 6, 6, paint);
    qr.setImageBitmap(skeleton);
    Button reveal = ui.button(Language.t("隐藏二维码"), false, () -> {});
    LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
    rp.gravity = Gravity.CENTER_HORIZONTAL;
    reveal.setTextSize(12);
    reveal.setMinimumHeight(ui.dp(40));
    reveal.setPadding(0, 0, 0, 0);
    qrColumn.addView(reveal, rp);
    LinearLayout head = ui.row();
    head.addView(ui.title(Language.t("本机配对码"), 14), new LinearLayout.LayoutParams(0, -2, 1));

    codeColumn.addView(head);
    ui.gap(codeColumn, 12);
    TextView digits = ui.text("···· ····", 22, Ui.INK);
    digits.setTypeface(Typeface.MONOSPACE);
    digits.setGravity(Gravity.CENTER);
    digits.setLetterSpacing(0);
    digits.setSingleLine();
    digits.setAutoSizeTextTypeUniformWithConfiguration(
        14, 22, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
    codeColumn.addView(digits);
    ui.gap(codeColumn, 18);
    ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
    progress.setMax(60000);
    progress.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.PURPLE));
    progress.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(Ui.LILAC));
    codeColumn.addView(progress, new LinearLayout.LayoutParams(-1, ui.dp(6)));
    ui.gap(codeColumn, 10);
    TextView countdown = ui.text(Language.t("正在生成配对码…"), 12, Ui.MUTED);
    countdown.setGravity(Gravity.END);
    codeColumn.addView(countdown);
    boolean[] showing = {true};
    String[] lastQr = {""};
    Runnable refreshCode =
        new Runnable() {
          public void run() {
            if (!dialog.isShowing()) return;
            if (!pairJoining && LinkService.instance != null) {
              for (String peer : LinkService.instance.peers.keySet())
                if (awaitingConnection[0] || !connectedBefore.contains(peer)) {
                  finishPairing();
                  return;
                }
            }
            try {
              Pairing pairing = link().pairing;
              if (pairing == null) throw new Exception(Language.t("服务正在启动…"));
              boolean formed = link().groupEstablished();
              joinTitle.setText(Language.t("加入其他组"));
              submit.setText(formed ? Language.t("配对并合并设备组") : Language.t("配对并加入"));
              JSONObject info = pairing.show();
              String code = info.getString("code"), id = info.getString("id");
              digits.setText(code.substring(0, 4) + " " + code.substring(4));
              long left = info.getLong("remainingMs");
              progress.setProgress((int) left);
              countdown.setText(((left + 999) / 1000) + Language.t(" 秒后刷新"));
              if (showing[0] && !id.equals(lastQr[0])) {
                String url = "lanlink://pair?v=2&code=" + code + "&id=" + id;
                com.google.zxing.common.BitMatrix matrix =
                    new com.google.zxing.qrcode.QRCodeWriter()
                        .encode(url, com.google.zxing.BarcodeFormat.QR_CODE, 320, 320);
                Bitmap bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888);
                for (int y = 0; y < 320; y++)
                  for (int x = 0; x < 320; x++)
                    bitmap.setPixel(x, y, matrix.get(x, y) ? Color.BLACK : Color.WHITE);
                qr.setImageBitmap(bitmap);
                qr.setContentDescription(Language.t("本机配对二维码"));
                lastQr[0] = id;
              }
            } catch (Exception e) {
              digits.setText("···· ····");
              progress.setProgress(0);
              countdown.setText(e.getMessage());
              qr.setImageBitmap(skeleton);
              qr.setContentDescription(Language.t("二维码尚未显示"));
              lastQr[0] = "";
            }
            main.postDelayed(this, 500);
          }
        };
    reveal.setOnClickListener(
        v -> {
          showing[0] = !showing[0];
          lastQr[0] = "";
          qr.setImageBitmap(skeleton);
          qr.setContentDescription(Language.t("二维码尚未显示"));
          reveal.setText(showing[0] ? Language.t("隐藏二维码") : Language.t("查看二维码"));
          main.removeCallbacks(refreshCode);
          refreshCode.run();
        });
    manual.setOnClickListener(
        v -> {
          boolean open = form.getVisibility() != View.VISIBLE;
          form.setVisibility(open ? View.VISIBLE : View.GONE);
          manualText.setText(open ? Language.t(" 收起输入") : Language.t(" 手动输入"));
          if (open) form.post(() -> entry.requestRectangleOnScreen(
              new android.graphics.Rect(0, 0, entry.getWidth(), entry.getHeight()), false));
        });
    final String[] pairingHost = {null};
    Runnable beginJoin =
        () -> {
          if (pairJoining) return;
          String value = entry.getText().toString();
          if (!value.matches("[0-9]{8}")) {
            entry.setError(Language.t("请输入完整的八位数字"));
            return;
          }
          LinkService pairingService = LinkService.instance;
          if (pairingService == null || pairingService.group == null) {
            toast(Language.t("组服务尚未就绪，请重试"));
            return;
          }
          final boolean formed = pairingService.groupEstablished();
          final String expectedGroup = pairingService.group.data.optString("id");
          pairJoining = true;
          submit.setEnabled(false);
          scan.setEnabled(false);
          photo.setEnabled(false);
          manual.setEnabled(false);
          entry.setEnabled(false);
          Runnable unlock =
              () -> {
                pairJoining = false;
                joiningOverlay.setVisibility(View.GONE);
                outer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
                submit.setEnabled(true);
                scan.setEnabled(true);
                photo.setEnabled(true);
                manual.setEnabled(true);
                entry.setEnabled(true);
                dialog.setCancelable(true);
              };
          Runnable connect =
              () -> {
                dialog.setCancelable(false);
                android.view.inputmethod.InputMethodManager keyboard =
                    getSystemService(android.view.inputmethod.InputMethodManager.class);
                if (keyboard != null) keyboard.hideSoftInputFromWindow(entry.getWindowToken(), 0);
                entry.clearFocus();
                message.setText("");
                outer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
                joiningOverlay.setVisibility(View.VISIBLE);
                actions.execute(
                    () -> {
                      try {
                        if (pairingService.pairing == null) throw new Exception(Language.t("配对服务尚未就绪"));
                        JSONObject result =
                            pairingService.pairing.join(
                                value, pairingHost[0] == null && value.equals(scannedCode) ? scannedId : null, pairingHost[0]);
                        pairingService.joinGroup(result, false, expectedGroup);
                        main.post(
                            () -> {
                              unlock.run();
                              if (!alive) return;
                              awaitingConnection[0] = true;
                              message.setText(Language.t("已配对，正在同步组内设备…"));
                              if (!pairingService.peers.isEmpty()) finishPairing();
                            });
                      } catch (Exception error) {
                        main.post(
                            () -> {
                              unlock.run();
                              if (alive) message.setText(error.getMessage());
                            });
                      }
                    });
              };
          if (formed)
            new AlertDialog.Builder(this)
                .setTitle(Language.t("配对并合并设备组？"))
                .setMessage(Language.t("配对成功后，双方组内的所有设备将合并为一组，保留已有设备授权。离线设备重新上线后自动同步，无需逐台配对。"))
                .setNegativeButton(Language.t("取消"), (d, w) -> unlock.run())
                .setOnCancelListener(d -> unlock.run())
                .setPositiveButton(Language.t("加入"), (d, w) -> connect.run())
                .show();
          else connect.run();
        };
    submit.setOnClickListener(v -> { pairingHost[0] = null; beginJoin.run(); });
    TextView directPair = ui.text(Language.t("无法连接？"), 12, Ui.MUTED);
    joinCard.addView(directPair);
    directPair.setOnClickListener(v -> {
      if (pairJoining) return;
      LinearLayout fields = ui.column();
      fields.setPadding(ui.dp(24), ui.dp(12), ui.dp(24), 0);
      fields.addView(ui.text(Language.t("请让对方打开添加设备页面"), 13, Ui.MUTED));
      EditText address = ui.edit(Language.t("对方 IPv4 地址"));
      address.setSingleLine(true);
      address.setInputType(android.text.InputType.TYPE_CLASS_PHONE);
      fields.addView(address);
      EditText directCode = ui.edit(Language.t("八位数字配对码"));
      directCode.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
      directCode.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(8)});
      fields.addView(directCode);
      AlertDialog directDialog = new AlertDialog.Builder(this)
          .setTitle(Language.t("通过 IP 配对")).setView(fields)
          .setNegativeButton(Language.t("取消"), null)
          .setPositiveButton(Language.t("申请配对"), null).create();
      directDialog.setOnShowListener(d -> directDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
        String host = address.getText().toString().trim();
        if (!host.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) {
          address.setError(Language.t("请输入有效的 IPv4 地址")); return;
        }
        for (String part : host.split("\\.")) if (Integer.parseInt(part) > 255) {
          address.setError(Language.t("请输入有效的 IPv4 地址")); return;
        }
        if (!directCode.getText().toString().matches("[0-9]{8}")) {
          directCode.setError(Language.t("请输入完整的八位数字")); return;
        }
        pairingHost[0] = host;
        entry.setText(directCode.getText());
        form.setVisibility(View.VISIBLE);
        directDialog.dismiss();
        beginJoin.run();
      }));
      directDialog.show();
    });
    dialog.setOnDismissListener(
        d -> {
          main.removeCallbacks(refreshCode);
          if (pairDialog != dialog) return;
          pairDialog = null;
          if (LinkService.instance != null && LinkService.instance.pairing != null)
            LinkService.instance.pairing.hide();
        });
    View pairingBack = box.getChildAt(0);
    TextView pairingTitle = (TextView)box.getChildAt(2), pairingSubtitle = (TextView)box.getChildAt(4);
    Runnable reflow = () -> {
      android.content.res.Configuration config = getResources().getConfiguration();
      boolean compact = config.screenWidthDp > config.screenHeightDp && config.screenHeightDp < 480
          && config.screenWidthDp / config.fontScale >= 700;
      String tag = "pairing-columns-" + compact;
      if (tag.equals(box.getTag())) return;
      box.setTag(tag);
      for (View child : new View[]{pairingBack, pairingTitle, pairingSubtitle, joinCard, card})
        if (child.getParent() instanceof ViewGroup) ((ViewGroup)child.getParent()).removeView(child);
      box.removeAllViews();
      box.setPadding(ui.dp(24), ui.dp(compact ? 12 : 18), ui.dp(24), ui.dp(compact ? 12 : 28));
      if (compact) {
        LinearLayout header = ui.row();
        header.addView(pairingBack, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        LinearLayout.LayoutParams label = new LinearLayout.LayoutParams(0, -2, 1);
        label.setMargins(ui.dp(12), 0, 0, 0); header.addView(pairingTitle, label);
        pairingTitle.setTextSize(24); box.addView(header); ui.gap(box, 6);
      } else {
        pairingTitle.setTextSize(30);
        box.addView(pairingBack, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        ui.gap(box, 12); box.addView(pairingTitle); ui.gap(box, 8);
      }
      box.addView(pairingSubtitle); ui.gap(box, compact ? 12 : 18);
      if (compact) {
        LinearLayout columns = ui.row(); columns.setGravity(Gravity.TOP); columns.setTag("pairing-columns");
        columns.addView(joinCard, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, -2, 1);
        right.setMargins(ui.dp(16), 0, 0, 0); columns.addView(card, right); box.addView(columns);
      } else { box.addView(joinCard); ui.gap(box, 18); box.addView(card); }
    };
    outer.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> reflow.run());
    reflow.run();
    dialog.show();
    if (scannedCode != null) main.post(beginJoin);
    Window w = dialog.getWindow();
    if (w != null) {
      w.setLayout(-1, -1);
      w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
      w.setBackgroundDrawableResource(android.R.color.transparent);
      applyInsets(content, w);
    }
    refreshCode.run();
  }

  private AppUpdater appUpdater;

  public void onCreate(Bundle state) {
    Ui.applyTheme(this);
    super.onCreate(state);
    ui = new Ui(this);
    appUpdater=AppUpdater.get(this);
    if (state != null) {
      page = state.getString("page", "devices");
      popupParent = state.getString("popupParent", "permissions".equals(page) ? "settings" : "devices");
      selected = state.getString("selected", "local");
      savingStage=state.getString("savingStage");centerSelection=state.getString("centerSelection","");
      String logFile = state.getString("pendingLogExport");
      if (logFile != null) pendingLogExport = new File(getCacheDir(), logFile);
      incompleteLogs = state.getBoolean("incompleteLogs");
    }
    startForegroundService(new Intent(this, LinkService.class).setAction(KeepAlive.OPEN));
    renderPage();
    if (Build.VERSION.SDK_INT >= 33
        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED)
      requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 20);
    main.post(refresh);
    if(state==null)handleIntent(getIntent());
    else {pendingShareUris=state.getParcelableArrayList("pendingShareUris");if(pendingShareUris!=null&&!pendingShareUris.isEmpty())main.post(()->chooseShareDevices(pendingShareUris));}
  }

  private void applyInsets(View view, Window window) {
    window.setStatusBarColor(Ui.BG);
    window.setNavigationBarColor(Ui.BG);
    window
        .getDecorView()
        .setSystemUiVisibility(
            Ui.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
    if (Build.VERSION.SDK_INT >= 30) {
      window.setDecorFitsSystemWindows(false);
      view.setOnApplyWindowInsetsListener(
          (v, insets) -> {
            Insets bars =
                insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
          });
      view.requestApplyInsets();
    }
  }

  private void renderPage() {
    if ("clipboard".equals(page)) page = "center";
    updateWindowLayout();
    if (!isCorePage(page)) { showPopupPage(); return; }
    dismissPopupPage();
    boolean pageChanged = renderedPage != null && !renderedPage.equals(page);
    boolean enteringCenter = pageChanged && "center".equals(page);
    renderedPage = page;
    centerFunctions = null;
    groupLayoutPanel = null;
    signature = "";
    noticeSignature = "";
    root = ui.column();
    root.setBackgroundColor(Ui.BG);
    noticeBox = ui.column();

    ScrollView scroll = new ScrollView(this);
    coreScroll = scroll;
    scroll.setFillViewport(true);
    scroll.setClipToPadding(false);
    layout = ui.column();
    int pageInset = tabletLayout ? 32 : 22;
    layout.setPadding(ui.dp(pageInset), ui.dp(phoneLandscape ? 12 : tabletLayout ? 32 : 22),
        ui.dp(pageInset), ui.dp(phoneLandscape ? 12 : 24));
    final LinearLayout pageContent = layout;
    scroll.addView(pageContent);
    scroll.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
      int width = Math.min(r - l, ui.dp(pageWidthLimit()));
      android.widget.FrameLayout.LayoutParams params = (android.widget.FrameLayout.LayoutParams) pageContent.getLayoutParams();
      if (params.width != width) {
        params.width = width; params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        pageContent.setLayoutParams(params);
      }
    });
    if(page.equals("center")||page.equals("clipboard")){
      FrameLayout host=new FrameLayout(this);
      host.addView(scroll,new FrameLayout.LayoutParams(-1,-1));
      root.addView(host,new LinearLayout.LayoutParams(-1,0,1));
      installChatJump(host,scroll);
    }else root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
    if (page.equals("settings")) settingsPage();
    else if(page.equals("center")||page.equals("clipboard")){page="center";controlCenter(scroll);}
    else devicesPage();
    navigation = ui.row();
    navigation.setPadding(ui.dp(20), ui.dp(phoneLandscape ? 4 : 10), ui.dp(20), ui.dp(phoneLandscape ? 4 : 10));
    // A translucent surface over the pale page provides a quiet glass-like footer.
    // Keep text and icons sharp, including on devices without window blur support.
    navigation.setBackground(ui.shape(Ui.CARD, 26));
    navigation.setElevation(ui.dp(4));
    for (String tab : new String[] {"devices", "center", "settings"}) {
      boolean on = tab.equals(page) || tab.equals("settings") && page.equals("permissions") || tab.equals("devices") && page.equals("layout");
      LinearLayout nav = tabletLayout || phoneLandscape ? ui.row() : ui.column();
      nav.setGravity(tabletLayout ? Gravity.CENTER_VERTICAL : Gravity.CENTER);
      nav.setPadding(tabletLayout ? ui.dp(16) : 0, ui.dp(tabletLayout ? 12 : 6),
          tabletLayout ? ui.dp(12) : 0, ui.dp(tabletLayout ? 12 : 6));
      nav.setTag("navigation-item");
      nav.setSelected(on);
      nav.setMinimumHeight(ui.dp(tabletLayout ? 64 : phoneLandscape ? 48 : 0));
      nav.setBackground(ui.touch(on ? Ui.LILAC : Color.TRANSPARENT, 18));
      nav.addView(
          ui.icon(
              on && tab.equals("devices")
                  ? "monitor"
                  : tab.equals("settings") ? "settings" : tab.equals("center")?"center":"monitor",
              on ? Ui.PURPLE : Ui.MUTED),
          new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
      if (tabletLayout || phoneLandscape) {
        nav.addView(new View(this), new LinearLayout.LayoutParams(ui.dp(tabletLayout ? 16 : 10), 1));
      } else ui.gap(nav, 5);
      TextView navLabel =
          ui.text(tab.equals("devices") ? Language.t("设备") : tab.equals("center")?Language.t("控制中心"):Language.t("设置"), tabletLayout ? 16 : 12, on ? Ui.PURPLE : Ui.MUTED);
      navLabel.setGravity(tabletLayout ? Gravity.START | Gravity.CENTER_VERTICAL : Gravity.CENTER);
      if (tabletLayout) nav.addView(navLabel, new LinearLayout.LayoutParams(0, -2, 1));
      else nav.addView(navLabel);
      nav.setContentDescription(tab.equals("devices") ? Language.t("设备页面") : tab.equals("center")?Language.t("控制中心页面"):Language.t("设置页面"));
      nav.setOnClickListener(
          v -> {
            if (!tab.equals(page)) {
              page = tab;
              if(tab.equals("center"))centerSelection="";
              renderPage();
            }
          });
      navigation.addView(nav, new LinearLayout.LayoutParams(0, -2, 1));
    }
    root.addView(noticeBox);
    LinearLayout.LayoutParams dockSize = new LinearLayout.LayoutParams(-1, -2);
    dockSize.gravity = Gravity.CENTER_HORIZONTAL;
    if (tabletLayout) dockSize.setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(12));
    root.addView(navigation, dockSize);
    final LinearLayout dock = navigation;
    root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
      if (tabletLayout || phoneLandscape) return;
      int width = Math.min(ui.dp(720), r - l - root.getPaddingLeft() - root.getPaddingRight()
          - (tabletLayout ? ui.dp(32) : 0));
      LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) dock.getLayoutParams();
      if (width > 0 && params.width != width) { params.width = width; dock.setLayoutParams(params); }
    });
    if (tabletLayout) arrangeNavigationRail();
    else if (phoneLandscape) arrangePhoneDock();
    pageHost = new FrameLayout(this);
    pageHost.setBackgroundColor(Ui.BG);
    pageHost.addView(root, new FrameLayout.LayoutParams(-1, -1));
    setContentView(pageHost);
    applyInsets(root, getWindow());
    update();
    // Core tabs are peers. Leave Back to the framework so it can preview the
    // launcher (or previous task); each popup window owns its own callback.
    if (pageChanged) animateEntrance(layout, 0, ui.dp(20));
    if (enteringCenter && centerFunctions != null && motionEnabled()) {
      LinearLayout functions = centerFunctions;
      // Clip at the strip boundary: every tile starts fully below the dock edge.
      for (int i = 0; i < functions.getChildCount(); i++) {
        View tile = functions.getChildAt(i);
        tile.setTranslationY(ui.dp(160));
        final int delay = i * 40;
        tile.post(() -> tile.animate().translationY(0).setStartDelay(delay).setDuration(380)
            .setInterpolator(new android.view.animation.DecelerateInterpolator()).start());
      }
    }
  }

  private void arrangePhoneDock() {
    LinearLayout body = ui.column();
    while (root.getChildCount() > 0) {
      View child = root.getChildAt(0); root.removeViewAt(0);
      if (child != navigation) body.addView(child);
    }
    root.setOrientation(LinearLayout.HORIZONTAL);
    navigation.setOrientation(LinearLayout.VERTICAL);
    navigation.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    navigation.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
    navigation.setTag("phone-landscape-dock");
    for (int i = 0; i < navigation.getChildCount(); i++) {
      LinearLayout item = (LinearLayout)navigation.getChildAt(i);
      item.setOrientation(LinearLayout.VERTICAL); item.setGravity(Gravity.CENTER);
      item.setPadding(ui.dp(2), ui.dp(8), ui.dp(2), ui.dp(8));
      item.setMinimumHeight(ui.dp(64));
      item.getChildAt(1).setLayoutParams(new LinearLayout.LayoutParams(1, ui.dp(5)));
      LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, 0, 1);
      size.topMargin = i == 0 ? 0 : ui.dp(4); item.setLayoutParams(size);
    }
    LinearLayout.LayoutParams dockSize = new LinearLayout.LayoutParams(ui.dp(88), -2);
    dockSize.gravity = Gravity.CENTER_VERTICAL;
    dockSize.setMargins(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
    root.addView(navigation, dockSize);
    root.addView(body, new LinearLayout.LayoutParams(0, -1, 1));
    final LinearLayout viewport = root, dock = navigation;
    root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
      int height = Math.round((b - t - viewport.getPaddingTop() - viewport.getPaddingBottom()) * .9f);
      LinearLayout.LayoutParams size = (LinearLayout.LayoutParams)dock.getLayoutParams();
      if (height > 0 && size.height != height) { size.height = height; dock.setLayoutParams(size); }
    });
  }

  private void arrangeNavigationRail() {
    LinearLayout body = ui.column();
    while (root.getChildCount() > 0) {
      View child = root.getChildAt(0);
      root.removeViewAt(0);
      if (child != navigation) body.addView(child);
    }
    root.setOrientation(LinearLayout.HORIZONTAL);
    root.setGravity(Gravity.TOP);
    navigation.setOrientation(LinearLayout.VERTICAL);
    navigation.setGravity(Gravity.TOP | Gravity.START);
    navigation.setPadding(ui.dp(16), ui.dp(32), ui.dp(16), ui.dp(24));
    navigation.setElevation(0);
    navigation.setBackground(ui.sidebarSurface());
    navigation.setTag("navigation-rail");
    for (int i = 0; i < navigation.getChildCount(); i++) {
      LinearLayout.LayoutParams item = new LinearLayout.LayoutParams(-1, -2);
      item.setMargins(0, i == 0 ? 0 : ui.dp(12), 0, 0);
      navigation.getChildAt(i).setLayoutParams(item);
    }
    LinearLayout brand = ui.row(); brand.setGravity(Gravity.CENTER_VERTICAL);
    brand.setPadding(ui.dp(12), 0, 0, 0);
    brand.addView(ui.icon("link", Ui.PURPLE), new LinearLayout.LayoutParams(ui.dp(28), ui.dp(28)));
    TextView wordmark = ui.title("LanLink", 20);
    LinearLayout.LayoutParams wordmarkSize = new LinearLayout.LayoutParams(-2, -2);
    wordmarkSize.setMargins(ui.dp(10), 0, 0, 0); brand.addView(wordmark, wordmarkSize);
    LinearLayout.LayoutParams brandSize = new LinearLayout.LayoutParams(-1, ui.dp(44));
    brandSize.bottomMargin = ui.dp(32); navigation.addView(brand, 0, brandSize);
    root.addView(navigation, new LinearLayout.LayoutParams(ui.dp(sidebarWidthDp()), -1));
    root.addView(body, new LinearLayout.LayoutParams(0, -1, 1));
  }

  private void addCardColumn(LinearLayout column, View card) {
    if (column.getChildCount() > 0) ui.gap(column, 20);
    column.addView(card, new LinearLayout.LayoutParams(-1, -2));
  }

  private void arrangeDeviceOverview(View strip, View arrangement, View local) {
    if (!tabletLayout && !phoneLandscape) return;
    // Reparent existing controls so actions and live device updates keep their listeners.
    layout.removeView(arrangement); layout.removeView(local);
    boolean narrow = phoneLandscape || getResources().getConfiguration().screenWidthDp - sidebarWidthDp() < 700;
    LinearLayout shortcuts = narrow ? ui.column() : ui.row(); shortcuts.setGravity(Gravity.TOP);
    LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(narrow ? -1 : 0, -2, narrow ? 0 : 1);
    LinearLayout.LayoutParams second = new LinearLayout.LayoutParams(narrow ? -1 : 0, -2, narrow ? 0 : 1);
    second.setMargins(narrow ? 0 : ui.dp(16), narrow ? ui.dp(16) : 0, 0, 0);
    shortcuts.addView(arrangement, first); shortcuts.addView(local, second);
    // Remove the old spacers between detail and the two shortcut cards.
    int detailIndex = layout.indexOfChild(detail);
    for (int i = layout.getChildCount() - 1; i > detailIndex; i--) {
      View child = layout.getChildAt(i);
      if (child != status && child != mode) layout.removeViewAt(i);
    }
    if (deviceColumns()) {
      layout.removeView(strip); layout.removeView(detail);
      LinearLayout body = ui.row(); body.setGravity(Gravity.TOP); body.setTag("device-workspace");
      LinearLayout sidebar = ui.column();
      sidebar.addView(ui.title(Language.t("设备"), 15)); ui.gap(sidebar, 14);
      ((ViewGroup)devices.getParent()).removeView(devices);
      devices.setOrientation(LinearLayout.VERTICAL); sidebar.addView(devices);
      LinearLayout content = ui.column();
      content.addView(detail); ui.gap(content, 20); content.addView(shortcuts);
      body.addView(sidebar, new LinearLayout.LayoutParams(ui.dp(phoneLandscape ? 168 : 208), -2));
      LinearLayout.LayoutParams contentSize = new LinearLayout.LayoutParams(0, -2, 1);
      contentSize.setMargins(ui.dp(24), 0, 0, 0); body.addView(content, contentSize);
      layout.addView(body, Math.min(detailIndex - 1, layout.getChildCount()), new LinearLayout.LayoutParams(-1, -2));
    } else {
      layout.addView(shortcuts, layout.indexOfChild(detail) + 1,
          new LinearLayout.LayoutParams(-1, -2));
      ((LinearLayout.LayoutParams)shortcuts.getLayoutParams()).topMargin = ui.dp(20);
    }
    LinearLayout connection = narrow ? ui.column() : ui.row(); connection.setGravity(Gravity.TOP);
    layout.removeView(status); layout.removeView(mode);
    status.setMaxWidth(ui.dp(480));
    connection.addView(status, new LinearLayout.LayoutParams(narrow ? -1 : 0, -2, narrow ? 0 : 1));
    LinearLayout.LayoutParams connectionState = new LinearLayout.LayoutParams(narrow ? -1 : 0, -2, narrow ? 0 : 1);
    connectionState.setMargins(narrow ? 0 : ui.dp(20), narrow ? ui.dp(8) : 0, 0, 0); connection.addView(mode, connectionState);
    ui.gap(layout, 20); layout.addView(connection);
  }

  private void arrangeSettingsColumns(View identity, View permissions, View glow, View options) {
    if (!twoColumnLayout) return;
    View clipboard = layout.getChildAt(layout.getChildCount() - 1);
    for (View card : new View[]{identity, permissions, glow, options, clipboard}) layout.removeView(card);
    // The heading stays full width; distribute related cards into two balanced groups.
    while (layout.getChildCount() > 4) layout.removeViewAt(layout.getChildCount() - 1);
    LinearLayout columns = ui.row(); columns.setGravity(Gravity.TOP); columns.setTag("settings-columns");
    LinearLayout personal = ui.column(), access = ui.column();
    addCardColumn(personal, identity); addCardColumn(personal, clipboard);
    addCardColumn(access, permissions); addCardColumn(access, options); addCardColumn(access, glow);
    columns.addView(personal, new LinearLayout.LayoutParams(0, -2, 1));
    LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, -2, 1);
    right.setMargins(ui.dp(24), 0, 0, 0); columns.addView(access, right);
    layout.addView(columns);
  }

  private void heading(String title, String subtitle) {
    layout.addView(ui.title(title, phoneLandscape ? 24 : 30));
    ui.gap(layout, phoneLandscape ? 5 : 8);
    layout.addView(ui.text(subtitle, 14, Ui.MUTED));
    ui.gap(layout, phoneLandscape ? 12 : 24);
  }

  private void devicesPage() {
    LinearLayout brand = ui.row();
    brand.addView(ui.icon("link", Ui.PURPLE), new LinearLayout.LayoutParams(ui.dp(28), ui.dp(28)));
    TextView wordmark = ui.title("  LanLink", 18);
    brand.addView(wordmark);
    if (!tabletLayout && !phoneLandscape) {
      layout.addView(brand);
      ui.gap(layout, 20);
    }
    LinearLayout title = ui.row();
    title.addView(ui.title(Language.t("设备"), phoneLandscape ? 24 : 30), new LinearLayout.LayoutParams(0, -2, 1));
    if(getSharedPreferences("identity",0).getBoolean("clipboard_shortcuts",false) && (!getSharedPreferences("identity",0).getBoolean("clipboard_upload",true) || !getSharedPreferences("identity",0).getBoolean("clipboard_download",true))){LinearLayout.LayoutParams syncSpace=new LinearLayout.LayoutParams(-2,ui.dp(48));syncSpace.setMargins(0,0,ui.dp(12),0);title.addView(ui.clipboardShortcuts(()->manualClipboard(true),()->manualClipboard(false)),syncSpace);}
    title.addView(
        ui.iconButton("plus", Language.t("添加设备"), () -> showPairingDialog(null, null)),
        new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    layout.addView(title);
    layout.addView(ui.text(Language.t("让设备，自在协作"), 14, Ui.MUTED));
    ui.gap(layout, phoneLandscape ? 12 : 24);
    HorizontalScrollView strip = new HorizontalScrollView(this);
    strip.setHorizontalScrollBarEnabled(false);
    devices = ui.row();
    strip.addView(devices);
    layout.addView(strip);
    ui.gap(layout, 16);
    detail = ui.column();
    layout.addView(detail);
    ui.gap(layout, 16);
    LinearLayout arrangement = ui.card();
    arrangement.addView(ui.item("monitor", Language.t("组内布局与主控"), Language.t("查看全组设备布局并选择主控电脑"), null, () -> { page = "layout"; renderPage(); }));
    layout.addView(arrangement);
    ui.gap(layout, 16);
    LinearLayout local = ui.card();
    local.setBackground(ui.touch(Ui.MINT, 22));
    local.addView(
        ui.item(
            "phone",
            Language.t("本机协作"),
            Language.t("权限与连接状态"),
            null,
            () -> {
              page = "settings";
              renderPage();
            }));
    layout.addView(local);
    ui.gap(layout, 16);
    status = ui.text(Language.t("正在启动…"), 12, Ui.MUTED);
    layout.addView(status);
    mode = ui.text("", 12, Ui.MUTED);
    ui.gap(layout, 6);
    layout.addView(mode);
    arrangeDeviceOverview(strip, arrangement, local);
  }

  private void section(String label) {
    ui.gap(layout, 24);
    layout.addView(ui.title(label, 14));
    ui.gap(layout, 12);
  }

  private void compactPopupHeading(String title, String subtitle, String backLabel) {
    LinearLayout header = ui.row();
    header.addView(ui.iconButton("back", backLabel, this::onBackPressed),
        new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    TextView label = ui.title(title, 22);
    LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
    size.setMargins(ui.dp(12), 0, 0, 0); header.addView(label, size); layout.addView(header);
    ui.gap(layout, 8); layout.addView(ui.text(subtitle, 13, Ui.MUTED)); ui.gap(layout, 12);
  }

  private void groupLayoutPage() {
    if (phoneLandscape) compactPopupHeading(Language.t("组内布局与主控"),
        Language.t("同一组的设备共享这份布局与主控选择"), Language.t("返回设备"));
    else {
      layout.addView(ui.button(Language.t("返回设备"), false, this::onBackPressed));
      ui.gap(layout, 16);
      heading(Language.t("组内布局与主控"), Language.t("同一组的设备共享这份布局与主控选择"));
    }
    LinkService service = LinkService.instance;
    if (service == null || service.group == null) { layout.addView(ui.text(Language.t("服务正在启动…"), 14, Ui.MUTED)); return; }
    groupLayoutPanel = new GroupLayoutPanel(this, ui, service); layout.addView(groupLayoutPanel);
  }

  private void finishPairing() {
    if (!alive || isFinishing()) return;
    if (pairDialog != null) pairDialog.dismiss();
    page = "devices";
    signature = "";
    renderPage();
  }

  private boolean modeChanging;
  private boolean pairJoining;
  private String settingsSignature = "";
  private int rootUiState = -1;
  private Switch remoteAutoLockSwitch;
  private boolean syncingRemoteAutoLock;

  private String settingsState(LinkService service) {
    return service == null
        ? "starting"
        : service.name
            + ":"
            + service.rootEnabled()
            + ":"
            + service.rootActive()
            + ":"
            + service.adbAuthorized()
            + ":" + service.shell.adbReady()
            + ":" + (service.shizuku != null && service.shizuku.enabled())
            + ":" + service.shell.shizukuReady()
            + ":" + (service.shizuku == null ? "" : service.shizuku.status())
            + ":" + service.shell.backend()
            + ":" + keepAliveStatus(service)
            + ":"
            + service.shell.ready()
            + ":"
            + ":"
            + (modeChanging || service.rootModeChanging());
  }

  private void settingsPage() {
    heading(Language.t("设置"), Language.t("设备与权限 · 本页更改均立即保存"));
    LinkService service = LinkService.instance;
    boolean rootMode = service != null && service.rootEnabled();
    settingsSignature = settingsState(service);
    rootUiState = service != null && service.rootActive() ? 2 : rootMode ? 1 : 0;
    LinearLayout identity = ui.card();
    identity.addView(
        ui.item(
            "phone", Language.t("设备名称"), service == null ? Build.MODEL : service.name, null, this::showRename));
    try {
      String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
      JSONObject build = new JSONObject();
      try (java.io.InputStream input = getAssets().open("build-info.json")) { build = new JSONObject(AssetText.read(input)); } catch (Exception ignored) {}
      TextView buildLabel = ui.text(Language.t("版本 ") + version + Language.t(" · 构建 ") + build.optString("revision", Language.t("开发构建")) + (build.optString("sourceFingerprint").isEmpty() ? "" : Language.t("\n源码指纹 ") + build.optString("sourceFingerprint")) + (build.optString("builtAt").isEmpty() ? "" : Language.t("\n构建时间 ") + build.optString("builtAt")), 11, Ui.MUTED);
      buildLabel.setTextIsSelectable(true);ui.gap(identity, 12);identity.addView(buildLabel);
    } catch (Exception ignored) {}
    ui.line(identity);
    String appearance = Ui.themeMode(this);
    identity.addView(ui.item("settings", Language.t("外观"), Language.t("仅对本设备生效"), "dark".equals(appearance) ? Language.t("深色") : "light".equals(appearance) ? Language.t("浅色") : Language.t("跟随系统"), () -> {
      String[] modes = {"system", "dark", "light"};
      int selectedTheme = java.util.Arrays.asList(modes).indexOf(Ui.themeMode(this));
      showChoicePicker(Language.t("外观"), new String[]{Language.t("跟随系统"), Language.t("深色"), Language.t("浅色")}, selectedTheme, which -> {
        getSharedPreferences("identity", 0).edit().putString("theme", modes[which]).apply();
        recreate();
      });
    }));
    ui.line(identity);
    identity.addView(ui.item("settings", Language.t("语言"), Language.t("语言更改立即生效"), Language.label(this), this::showLanguagePicker));
    layout.addView(identity);
    ui.gap(layout, 16);

    LinearLayout permissions = ui.card();
    permissions.addView(ui.title(Language.t("权限使用模式"), 15));
    ui.gap(permissions, 14);
    LinearLayout segmented = ui.row();
    segmented.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
    segmented.setBackground(ui.shape(Ui.BG, 18));
    for (boolean option : new boolean[] {true, false}) {
      Button button =
          ui.button(
              option ? Language.t("Root 模式") : Language.t("非 Root 模式"),
              rootMode == option,
              () -> selectPermissionMode(option));
      button.setContentDescription(option ? Language.t("切换 Root 模式") : Language.t("切换非 Root 模式"));
      button.setEnabled(!modeChanging && service != null && !service.rootModeChanging());
      if (rootMode != option) {
        button.setBackground(ui.touch(Color.TRANSPARENT, 14));
        button.setTextColor(Ui.MUTED);
      }
      LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
      params.setMargins(ui.dp(2), 0, ui.dp(2), 0);
      segmented.addView(button, params);
    }
    permissions.addView(segmented);
    ui.gap(permissions, 12);
    if (modeChanging || service != null && service.rootModeChanging())
      permissions.addView(ui.text(Language.t("正在切换，请留意 Root 管理器的提示…"), 12, Ui.PURPLE));
    if (rootMode) {
      boolean ready = service.rootActive();
      permissions.addView(
          authorizationRow(
              "settings",
              Language.t("Root 授权"),
              ready ? Language.t("输入与 H.264 投屏自动运行") : Language.t("助手恢复中，保留已选择的模式"),
              ready ? Language.t("已授权") : Language.t("恢复中"),
              ready,
              this::showRootAuthorization));
    } else {
      boolean adb = service != null && service.adbAuthorized();
      permissions.addView(
          authorizationRow(
              "keyboard",
              Language.t("ADB 授权"),
              adb ? service.shell.adbReady() ? Language.t("键鼠与屏幕串流已就绪") : Language.t("授权已保存，等待助手恢复") : Language.t("通过电脑为本机开启键鼠与屏幕串流"),
              adb ? service.shell.adbReady() ? Language.t("已就绪") : Language.t("待恢复") : Language.t("未授权"),
              adb,
              this::showAdbAuthorization));
      ui.line(permissions);
      boolean shizukuReady = service != null && service.shell.shizukuReady();
      permissions.addView(authorizationRow("settings", Language.t("Shizuku 授权"),
          Language.t(service != null && service.shizuku.enabled() ? service.shizuku.status() : "通过 Shizuku 启用控制，与 ADB 自动互补"),
          service != null ? Language.t(service.shizuku.label()) : Language.t("未启用"),
          shizukuReady, this::showShizukuAuthorization));
      ui.gap(permissions, 10);
      permissions.addView(ui.text(Language.t("两种授权可同时开启，通道失效时自动使用另一可用方案。"), 12, Ui.MUTED));
      if (service != null && service.shell.ready())
        permissions.addView(ui.text(Language.t("当前控制通道：") + (service.shell.backend().equals("shizuku") ? "Shizuku" : "ADB"), 12, Ui.MUTED));
    }
    ui.line(permissions);
    String keepStatus=keepAliveStatus(service);
    permissions.addView(authorizationRow("settings",Language.t("增强保活"),
        Language.t("授权成功后自动开启，可随时关闭"),Language.t(keepStatus),
        "保活正常".equals(keepStatus),()->showBackgroundGuide(null)));
    layout.addView(permissions);
    ui.gap(layout, 16);
    LinearLayout glowCard=ui.card(),glowRow=ui.row();glowRow.addView(ui.text(Language.t("键鼠切换边缘光效"),14,Ui.INK),new LinearLayout.LayoutParams(0,-2,1));
    Switch glowToggle=new Switch(this);glowToggle.setContentDescription(Language.t("切换键鼠边缘光效"));glowToggle.setChecked(getSharedPreferences("identity",0).getBoolean("edge_glow",false));
    glowToggle.setOnCheckedChangeListener((button,enabled)->{if(enabled && !Settings.canDrawOverlays(this)){glowToggle.setChecked(false);requestEdgeGlowPermission();return;}getSharedPreferences("identity",0).edit().putBoolean("edge_glow",enabled).apply();});
    glowRow.addView(glowToggle);glowCard.addView(glowRow);glowCard.addView(ui.text(Language.t("默认关闭 · 切换到手机时在对应边缘显示短暂光效"),12,Ui.MUTED));layout.addView(glowCard);ui.gap(layout,16);
    LinearLayout options = ui.card();
    LinearLayout autoLockRow = ui.row();
    TextView autoLockLabel = ui.text(Language.t("控制期间防止自动锁定"), 14, Ui.INK);
    autoLockRow.addView(autoLockLabel, new LinearLayout.LayoutParams(0, -2, 1));
    remoteAutoLockSwitch = new Switch(this);
    remoteAutoLockSwitch.setContentDescription(Language.t("控制期间防止自动锁定"));
    remoteAutoLockSwitch.setEnabled(service != null);
    remoteAutoLockSwitch.setChecked(service != null && service.preventRemoteAutoLock());
    remoteAutoLockSwitch.setOnCheckedChangeListener((button, enabled) -> {
      LinkService current = LinkService.instance;
      if (!syncingRemoteAutoLock && current != null) current.setPreventRemoteAutoLock(enabled);
    });
    autoLockRow.addView(remoteAutoLockSwitch);
    options.addView(autoLockRow);
    options.addView(ui.text(Language.t("仅在手机已解锁且正在被远程控制时保持亮屏。"), 12, Ui.MUTED));
    ui.line(options);
    options.addView(
        ui.item(
            "monitor",
            Language.t("组设备授权管理"),
            Language.t("单独决定每台设备可以做什么"),
            null,
            () -> {
              page = "permissions";
              renderPage();
            }));
    ui.line(options);
    options.addView(ui.item("link", Language.t("使用说明"), Language.t("配对、授权与常见问题"), null, this::showUsage));
    layout.addView(options);
    clipboardSettingsCard();
    arrangeSettingsColumns(identity, permissions, glowCard, options);
    settingsFooter();
    ui.gap(layout, 16);
    LinearLayout about = ui.card();
    about.addView(ui.item("info", Language.t("关于"), null, null, this::showAbout));
    layout.addView(about);
  }

  void showAbout() {
    SharedPreferences preferences = getSharedPreferences("identity", MODE_PRIVATE);
    Dialog dialog = new PredictiveDialog(this);
    sheets.add(dialog);
    LinearLayout body = informationDialogBody(dialog, "关于", "关闭");
    LinearLayout brand = ui.column();
    brand.setGravity(Gravity.CENTER_HORIZONTAL);
    ImageView icon = new ImageView(this);
    icon.setImageResource(R.mipmap.ic_launcher);
    icon.setContentDescription(getApplicationInfo().loadLabel(getPackageManager()));
    icon.setFocusable(true);
    brand.addView(icon, new LinearLayout.LayoutParams(ui.dp(76), ui.dp(76)));
    ui.gap(brand, 12);
    TextView appName = ui.title(getApplicationInfo().loadLabel(getPackageManager()).toString(), 26);
    appName.setGravity(Gravity.CENTER);
    brand.addView(appName);
    try {
      String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
      ui.gap(brand, 6);
      TextView versionLabel = ui.text(Language.t("版本 ") + version, 14, Ui.MUTED);
      versionLabel.setGravity(Gravity.CENTER);
      brand.addView(versionLabel);
    } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {}
    body.addView(brand);

    LinearLayout developerSection = ui.column();
    ui.gap(developerSection, 20);
    LinearLayout developerCard = ui.card();
    developerCard.addView(ui.item("settings", Language.t("开发者选项"), null, null,
        () -> showDeveloperOptions(preferences, developerSection)));
    developerSection.addView(developerCard);
    developerSection.setVisibility(preferences.getBoolean("developer_options", false) ? View.VISIBLE : View.GONE);
    body.addView(developerSection);

    int[] iconTaps = {0};
    icon.setOnClickListener(view -> {
      if (preferences.getBoolean("developer_options", false) || ++iconTaps[0] < 10) return;
      iconTaps[0] = 0;
      preferences.edit().putBoolean("developer_options", true).apply();
      developerSection.setVisibility(View.VISIBLE);
      toast(Language.t("开发者选项已开启"));
    });

    ui.gap(body, 24);
    body.addView(ui.title(Language.t("软件更新"), 16));
    ui.gap(body, 10);
    LinearLayout updates = ui.card();
    updates.setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6));
    LinearLayout autoRow = ui.row();
    autoRow.addView(ui.icon("refresh", Ui.INK), new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
    Switch autoUpdate = new Switch(this);
    autoUpdate.setText(Language.t("自动检测更新"));
    autoUpdate.setTextColor(Ui.INK);
    autoUpdate.setTextSize(15);
    autoUpdate.setMinHeight(ui.dp(60));
    autoUpdate.setChecked(preferences.getBoolean("auto_check_updates", true));
    autoUpdate.setOnCheckedChangeListener((button, enabled) -> {
      preferences.edit().putBoolean("auto_check_updates", enabled).apply();
      appUpdater.automatic();
    });
    LinearLayout.LayoutParams switchLayout = new LinearLayout.LayoutParams(0, -2, 1);
    switchLayout.setMarginStart(ui.dp(14));
    autoRow.addView(autoUpdate, switchLayout);
    updates.addView(autoRow);
    ui.line(updates, 0);
    LinearLayout channel = ui.column();
    renderUpdateChannel(channel);
    updates.addView(channel);
    ui.line(updates, 0);
    Runnable updateStatus = bindUpdateStatus(updates);
    dialog.setOnDismissListener(ignored -> {
      appUpdater.unobserve(updateStatus);
      sheets.remove(dialog);
    });
    body.addView(updates);

    ui.gap(body, 20);
    body.addView(ui.title(Language.t("诊断"), 16));
    ui.gap(body, 10);
    LinearLayout diagnostics = ui.card();
    diagnostics.setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6));
    diagnostics.addView(ui.item("upload", Language.t("导出日志"),
        Language.t("收集组内设备的运行日志并另存为文本文件"), null, this::exportLogs));
    body.addView(diagnostics);

    dialog.show();
  }

  private void showDeveloperOptions(SharedPreferences preferences, View entry) {
    if (!preferences.getBoolean("developer_options", false)) return;
    Dialog dialog = new Dialog(this, Ui.dialogTheme());
    sheets.add(dialog);
    dialog.setOnDismissListener(ignored -> sheets.remove(dialog));

    LinearLayout body = informationDialogBody(dialog, "开发者选项", "返回");
    LinearLayout card = ui.card();
    card.addView(ui.button(Language.t("麦克风测试"), false, () -> showMicrophoneTest(preferences)));
    card.addView(ui.button(Language.t("关闭开发者选项"), false, () -> {
      LinkService service = LinkService.instance;
      if (service != null && service.audioSharing != null) service.audioSharing.setMicrophoneTesting(false);
      preferences.edit().putBoolean("developer_options", false).apply();
      entry.setVisibility(View.GONE);
      dialog.dismiss();
    }));
    body.addView(card);
    dialog.show();
  }

  private void showMicrophoneTest(SharedPreferences preferences) {
    if (!preferences.getBoolean("developer_options", false)) return;
    LinkService s = LinkService.instance;
    if (s == null || s.audioSharing == null) { toast("设备服务尚未就绪"); return; }
    AudioSharing audio = s.audioSharing;
    Dialog dialog = new Dialog(this, Ui.dialogTheme());
    sheets.add(dialog);
    LinearLayout body = informationDialogBody(dialog, "麦克风测试", "返回开发者选项");
    Runnable refresh = new Runnable() {
      String stamp = "";
      public void run() {
        if (!dialog.isShowing()) return;
        if (s != LinkService.instance || !preferences.getBoolean("developer_options",false)) {
          dialog.dismiss();
          return;
        }
        boolean testing = audio.microphoneTesting(), allowed = s.allowed("microphone");
        boolean granted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        String next = testing + ":" + allowed + ":" + granted + (testing ? audio.rows().toString() : "");
        if (!stamp.equals(next)) {
          stamp = next;
          body.removeAllViews();
          body.addView(ui.text(Language.t("请在两端开启测试。已有授权和路由会生效，重启应用后测试关闭。"),13,Ui.MUTED));
          body.addView(ui.button(Language.t(testing?"停止麦克风测试":"开启本次麦克风测试"),false,()->{
            audio.setMicrophoneTesting(!testing);
            main.removeCallbacks(this);
            run();
          }));
          if (testing) {
            body.addView(ui.button(Language.t(allowed?"禁止转发本机麦克风":"允许转发本机麦克风"),false,()->s.setAllowed("microphone",!allowed)));
            if (allowed && !granted) body.addView(ui.button(Language.t("授权录音"),false,MainActivity.this::requestMicrophoneIfNeeded));
            new AudioPanel(MainActivity.this,ui,audio,true,a->MainActivity.this.run(()->{
              audio.change(a,null);
              main.post(()->toast("音频设置已保存"));
            })).render(body);
          }
        }
        main.postDelayed(this,750);
      }
    };
    dialog.setOnDismissListener(ignored -> { main.removeCallbacks(refresh); sheets.remove(dialog); });
    dialog.show();
    refresh.run();
  }

  private LinearLayout informationDialogBody(Dialog dialog, String title, String backLabel) {
    LinearLayout panel = ui.column();
    panel.setBackgroundColor(Ui.BG);

    LinearLayout header = ui.row();
    header.setPadding(ui.dp(16), ui.dp(8), ui.dp(22), ui.dp(8));
    View back = ui.iconButton("back", Language.t(backLabel), dialog::dismiss);
    back.setBackground(ui.touch(Color.TRANSPARENT, 24));
    header.addView(back, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    header.addView(ui.title(Language.t(title), 24));
    panel.addView(header);

    ScrollView scroll = new ScrollView(this);
    LinearLayout body = ui.column();
    body.setPadding(ui.dp(22), ui.dp(16), ui.dp(22), ui.dp(24));
    scroll.addView(body);
    panel.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
    dialog.setContentView(panel);
    dialog.setOnShowListener(ignored -> {
      Window window = dialog.getWindow();
      window.setLayout(-1, -1);
      applyInsets(panel, window);
    });
    return body;
  }

  private void renderUpdateChannel(LinearLayout slot) {
    slot.removeAllViews();
    slot.addView(ui.item("layers", Language.t("更新通道"), null,
        Language.t(appUpdater.beta() ? "测试版" : "正式版"),
        () -> appUpdater.chooseChannel(() -> renderUpdateChannel(slot))));
  }

  private Runnable bindUpdateStatus(LinearLayout updates) {
    TextView status = ui.text("", 13, Ui.MUTED);
    status.setPadding(0, ui.dp(6), 0, ui.dp(6));
    ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
    progress.setMax(1000);
    View check = ui.item("refresh", Language.t("检查更新"), null, null, () -> appUpdater.check(true));
    View download = ui.item("download", Language.t("下载更新"), null, null, appUpdater::download);
    View install = ui.item("download", Language.t("立即安装"), null, null, appUpdater::install);
    View website = ui.item("download", Language.t("打开官网下载区"), null, null, appUpdater::openWebsite);
    View release = ui.item("download", Language.t("查看此版本发布页"), null, null, appUpdater::openWebsite);
    View migration = ui.item("info", Language.t("查看签名迁移说明"), null, null, appUpdater::showMigration);
    View retry = ui.item("refresh", Language.t("重试"), null, null, appUpdater::download);
    View discard = ui.item("close", Language.t("放弃本次更新"), null, null, appUpdater::discardDownload);
    for (View view : new View[]{status, progress, check, download, install, retry, website, release, migration, discard}) updates.addView(view);
    Runnable render = () -> {
      String text = appUpdater.status();
      status.setText(text);
      status.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
      AppUpdater.Phase phase = appUpdater.phase();
      boolean showProgress = phase == AppUpdater.Phase.DOWNLOADING || phase == AppUpdater.Phase.VERIFYING;
      progress.setVisibility(showProgress ? View.VISIBLE : View.GONE);
      long total = appUpdater.total();
      progress.setIndeterminate(total == 0);
      if (total > 0) progress.setProgress((int) (1000 * appUpdater.received() / total));
      check.setVisibility(appUpdater.canCheck() ? View.VISIBLE : View.GONE);
      download.setVisibility(appUpdater.hasOffer() ? View.VISIBLE : View.GONE);
      install.setVisibility(appUpdater.canInstall() ? View.VISIBLE : View.GONE);
      retry.setVisibility(appUpdater.canRetryDownload() ? View.VISIBLE : View.GONE);
      boolean fallback = appUpdater.websiteFallback() && !appUpdater.migrationRequired();
      website.setVisibility(fallback && !appUpdater.hasReleasePage() ? View.VISIBLE : View.GONE);
      release.setVisibility(fallback && appUpdater.hasReleasePage() ? View.VISIBLE : View.GONE);
      migration.setVisibility(appUpdater.migrationRequired() ? View.VISIBLE : View.GONE);
      discard.setVisibility(phase == AppUpdater.Phase.READY ? View.VISIBLE : View.GONE);
    };
    appUpdater.observe(render);
    return render;
  }

  private void exportLogs() {
    if (exportingLogs || pendingLogExport != null) return;
    exportingLogs = true;
    actions.execute(() -> {
      File file = null;
      try {
        JSONObject report = RuntimeLogs.collect(link());
        file = File.createTempFile("LanLink-logs-", ".txt", getCacheDir());
        Files.write(file.toPath(), report.getString("text").getBytes(StandardCharsets.UTF_8));
        File prepared = file;
        main.post(() -> {
          exportingLogs = false;
          if (!alive || isFinishing()) { prepared.delete(); return; }
          pendingLogExport = prepared;
          incompleteLogs = report.optBoolean("incomplete");
          try {
            startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain")
                .putExtra(Intent.EXTRA_TITLE, report.optString("name")), SAVE_LOGS);
          } catch (ActivityNotFoundException error) {
            pendingLogExport = null;
            prepared.delete();
            toast(Language.t("操作失败"));
          }
        });
      } catch (Exception error) {
        if (file != null) file.delete();
        main.post(() -> {
          exportingLogs = false;
          if (alive) toast(error.getMessage() == null ? Language.t("操作失败") : error.getMessage());
        });
      }
    });
  }

  private void fitFloatingDialog(Dialog dialog, View content, int preferredWidth, int preferredHeight) {
    Runnable fit = () -> {
      if (!dialog.isShowing() || dialog.getWindow() == null) return;
      android.graphics.Rect bounds = new android.graphics.Rect();
      getWindow().getDecorView().getWindowVisibleDisplayFrame(bounds);
      WindowInsets insets = dialog.getWindow().getDecorView().getRootWindowInsets();
      if (Build.VERSION.SDK_INT >= 30 && insets != null) {
        bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
            | WindowInsets.Type.ime());
        bounds.left += safe.left;
        bounds.top += safe.top;
        bounds.right -= safe.right;
        bounds.bottom -= safe.bottom;
      }
      int width = Math.max(1, Math.min(ui.dp(preferredWidth), bounds.width() - ui.dp(24)));
      int availableHeight = Math.max(1, bounds.height() - ui.dp(24));
      int wantedHeight = preferredHeight > 0 ? ui.dp(preferredHeight) : content.getMeasuredHeight();
      int height = wantedHeight > 0 ? Math.min(wantedHeight, availableHeight) : -2;
      Window window = dialog.getWindow();
      if (window.getAttributes().width != width || window.getAttributes().height != height)
        window.setLayout(width, height);
    };
    floatingLayouts.put(dialog, fit);
    View decor = dialog.getWindow().getDecorView();
    decor.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> fit.run());
    content.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> fit.run());
    decor.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
      public void onViewAttachedToWindow(View view) {}
      public void onViewDetachedFromWindow(View view) { floatingLayouts.remove(dialog); }
    });
    fit.run();
  }

  private Dialog showChoicePicker(String title, String[] labels, int selectedIndex,
      java.util.function.IntConsumer select) {
    Dialog dialog = new PredictiveDialog(this, Ui.dialogTheme());
    LinearLayout box = ui.column();
    box.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(12));
    box.setBackground(ui.shape(Ui.CARD, 24));
    box.addView(ui.title(title, 22)); ui.gap(box, 16);
    ScrollView choices = new ScrollView(this);
    LinearLayout rows = ui.column();
    for (int i = 0; i < labels.length; i++) {
      final int index = i;
      RadioButton row = new RadioButton(this);
      row.setTag("choice-" + i);
      row.setText(labels[i]); row.setTextSize(16); row.setTextColor(Ui.INK);
      row.setButtonTintList(android.content.res.ColorStateList.valueOf(Ui.PURPLE));
      row.setChecked(i == selectedIndex); row.setMinHeight(ui.dp(56));
      row.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
      row.setBackground(ui.touch(i == selectedIndex ? Ui.LILAC : Color.TRANSPARENT, 14));
      row.setOnClickListener(v -> { dialog.dismiss(); select.accept(index); });
      rows.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }
    choices.addView(rows); box.addView(choices, new LinearLayout.LayoutParams(-1, 0, 1));
    ui.gap(box, 8);
    box.addView(ui.button(Language.t("取消"), false, dialog::dismiss));
    dialog.setContentView(box); dialog.show();
    Window window = dialog.getWindow();
    if (window != null) {
      window.setBackgroundDrawableResource(android.R.color.transparent);
      window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
      window.setDimAmount(.35f);
      fitFloatingDialog(dialog, box, 440, 56 * labels.length + 150);
    }
    animateEntrance(box, 0, ui.dp(16));
    return dialog;
  }

  private Dialog showLanguagePicker() {
    String[] languages = LanguageSelection.IDS;
    int selectedLanguage = java.util.Arrays.asList(languages).indexOf(Language.mode(this));
    return showChoicePicker(Language.t("语言"), Language.labels(), selectedLanguage, which -> {
      Language.setMode(this, languages[which]);
      if (LinkService.instance != null) LinkService.instance.refreshLanguage();
      recreate();
    });
  }

  private boolean awaitingEdgeGlowPermission;
  private AlertDialog edgeGlowPermissionDialog;
  private void requestEdgeGlowPermission(){
    if(edgeGlowPermissionDialog!=null && edgeGlowPermissionDialog.isShowing())return;
    edgeGlowPermissionDialog=new AlertDialog.Builder(this).setTitle(Language.t("开启边缘切换光效"))
      .setMessage(Language.t("需要允许 LanLink 显示在其他应用上层，才能在使用其他应用时显示短暂的屏幕边缘光效。此权限仅用于光效，不是键鼠控制的必要权限。"))
      .setNegativeButton(Language.t("取消"),null).setPositiveButton(Language.t("前往设置"),(d,w)->{try{awaitingEdgeGlowPermission=true;startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,android.net.Uri.parse("package:"+getPackageName())));}catch(Exception e){awaitingEdgeGlowPermission=false;toast(Language.t("无法打开设置，请在系统设置中允许显示在其他应用上层"));}}).show();
  }
  private void settingsFooter() {
    ui.gap(layout, 18);
    status = ui.text("", 12, Ui.MUTED);
    mode = ui.text("", 12, Ui.MUTED);
    layout.addView(status);
    ui.gap(layout, 6);
    layout.addView(mode);
  }

  private LinearLayout authorizationRow(
      String icon,
      String title,
      String description,
      String state,
      boolean granted,
      Runnable action) {
    LinearLayout row = ui.item(icon, title, description, null, null);
    TextView badge = ui.text(state, 11, granted ? Ui.GREEN : Ui.MUTED);
    badge.setPadding(ui.dp(9), ui.dp(6), ui.dp(9), ui.dp(6));
    badge.setBackground(ui.shape(granted ? Ui.MINT : Ui.BG, 10));
    // Longer translations should not squeeze the permission title into fragments.
    if (badge.getPaint().measureText(state) > ui.dp(92)) {
      LinearLayout labels = (LinearLayout) row.getChildAt(1);
      ui.gap(labels, 8);
      labels.addView(badge, new LinearLayout.LayoutParams(-2, -2));
    } else row.addView(badge);
    row.addView(ui.icon("chevron", Ui.MUTED), new LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)));
    row.setContentDescription(title + "，" + state);
    row.setBackground(ui.touch(Color.TRANSPARENT, 14));
    row.setOnClickListener(v -> action.run());
    return row;
  }

  private void showRename() {
    LinearLayout box = sheet(Language.t("设备名称"));
    Dialog dialog = (Dialog) box.getTag();
    EditText name = ui.edit(Language.t("输入设备名称"));
    name.setContentDescription(Language.t("设备名称输入"));
    name.setFilters(new android.text.InputFilter[] {new android.text.InputFilter.LengthFilter(40)});
    name.setText(LinkService.instance == null ? Build.MODEL : LinkService.instance.name);
    box.addView(name);
    ui.gap(box, 16);
    box.addView(
        ui.button(
            Language.t("保存名称"),
            true,
            () ->
                run(
                    () -> {
                      link().rename(name.getText().toString());
                      main.post(
                          () -> {
                            dialog.dismiss();
                            renderPage();
                          });
                    })));
  }

  private void selectPermissionMode(boolean rootMode) {
    LinkService service = LinkService.instance;
    if (service == null
        || modeChanging
        || service.rootModeChanging()
        || service.rootEnabled() == rootMode) return;
    modeChanging = true;
    renderPage();
    run(
        () -> {
          try {
            service.setRootMode(rootMode);
          } finally {
            main.post(
                () -> {
                  modeChanging = false;
                  renderPage();
                });
          }
        });
  }

  private void showRootAuthorization() {
    if (modeChanging || LinkService.instance != null && LinkService.instance.rootModeChanging())
      return;
    LinearLayout box = sheet(Language.t("Root 授权"));
    Dialog dialog = (Dialog) box.getTag();
    LinkService service = LinkService.instance;
    boolean enabled = service != null && service.rootEnabled();
    box.addView(
        ui.text(
            enabled
                ? service.rootActive()
                    ? Language.t("已授权。是否解除 LanLink 的 Root 模式？")
                    : Language.t("Root 模式已开启，输入助手尚未就绪。可先解除模式后重新授权。")
                : Language.t("未授权。开启后，请在 Root 管理器中允许 LanLink。"),
            15,
            Ui.INK));
    ui.gap(box, 12);
    box.addView(
        ui.text(
            Language.t("Root 用于增强键鼠与 H.264 屏幕串流。解除会停止 Root 输入和屏幕采集；如需彻底撤销系统 Root 许可，请在 Root 管理器中操作。"),
            13,
            Ui.MUTED));
    ui.gap(box, 18);
    box.addView(
        ui.button(
            enabled ? Language.t("解除授权") : Language.t("开启 Root 授权"),
            true,
            () -> {
              dialog.dismiss();
              selectPermissionMode(!enabled);
            }));
    ui.gap(box, 10);
    box.addView(ui.button(Language.t("取消"), false, dialog::dismiss));
  }

  private void showShizukuAuthorization() {
    LinkService service = LinkService.instance;
    if (service == null || service.shizuku == null) return;
    LinearLayout box = sheet(Language.t("Shizuku 授权"));
    Dialog dialog = (Dialog) box.getTag();
    box.addView(ui.text(Language.t(service.shizuku.status()), 15, Ui.INK));
    ui.gap(box, 12);
    box.addView(ui.text(Language.t("1. 安装并启动 Shizuku，支持无线调试、ADB 或 Root 启动。\n2. 点击下方按钮，允许 LanLink 使用 Shizuku。\n3. 可同时保留 ADB 授权，任一通道不可用时自动使用另一通道。\nRoot 启动的 Shizuku 也可在本应用非 Root 模式下使用。手机重启后需确保 Shizuku 已运行。设备控制权限仍由你单独决定。"), 13, Ui.MUTED));
    ui.gap(box, 18);
    box.addView(ui.button(Language.t("请求 Shizuku 授权"), true, () -> {
      service.shizuku.request(); dialog.dismiss(); renderPage();
    }));
    ui.gap(box, 10);
    box.addView(ui.button(Language.t("打开 Shizuku"), false, () -> {
      Intent intent = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
      if (intent == null) intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://shizuku.rikka.app/download/"));
      try { startActivity(intent); } catch (Exception e) { toast(Language.t("无法打开 Shizuku，请手动打开")); }
    }));
    if (service.shizuku.enabled()) {
      ui.gap(box, 10);
      box.addView(ui.button(Language.t("关闭 Shizuku 授权"), false, () -> {
        service.shizuku.disable(); dialog.dismiss(); renderPage();
      }));
    }
    ui.gap(box, 10);
    box.addView(ui.button(Language.t("关闭"), false, dialog::dismiss));
  }

  private void showAdbAuthorization() {
    LinearLayout box = sheet(Language.t("ADB 授权"));
    Dialog dialog = (Dialog) box.getTag();
    LinkService service = LinkService.instance;
    boolean granted = service != null && service.adbAuthorized();
    box.addView(ui.text(granted ? service.shell.adbReady() ? Language.t("ADB 助手已就绪，同组设备可直接使用，无需重复连接数据线。") : Language.t("ADB 授权已保存，但助手尚未运行。请连接已信任的电脑恢复助手，恢复后同组设备均可直接使用。") : Language.t("未授权。需要通过电脑完成一次配置。"), 15, Ui.INK));
    ui.gap(box, 12);
    box.addView(
        ui.text(
            granted
                ? Language.t("解除后停止本应用的输入助手，并阻止电脑自动恢复。不会替你撤销系统 USB 调试信任；如需撤销，请在开发者选项操作。")
                : Language.t("1. 手机与电脑加入同一组。\n")
                    + Language.t("2. 用数据线连接电脑，在手机开发者选项中开启 USB 调试并信任电脑。\n")
                    + Language.t("3. 在电脑「安卓授权」选择本机并点击授权。小米等手机还需开启「USB 调试（安全设置）」。"),
            13,
            Ui.MUTED));
    ui.gap(box, 18);
    box.addView(
        ui.button(
            granted ? Language.t("解除授权") : Language.t("允许电脑授权"),
            true,
            () ->
                run(
                    () -> {
                      if (granted) link().revokeAdbAuthorization();
                      else link().enableAdbAuthorization();
                      main.post(
                          () -> {
                            dialog.dismiss();
                            renderPage();
                          });
                    })));
    ui.gap(box, 10);
    box.addView(ui.button(Language.t("打开开发者选项"), false, this::openAdbSettings));
    ui.gap(box, 10);
    box.addView(ui.button(Language.t("取消"), false, dialog::dismiss));
  }

  private void devicePermissionsPage() {
    Button back =
        ui.button(
            Language.t("‹ 返回设置"),
            false,
            this::onBackPressed);
    if (phoneLandscape) compactPopupHeading(Language.t("组设备授权管理"),
        Language.t("设置每台组设备可以在本机使用的功能"), Language.t("‹ 返回设置"));
    else {
      layout.addView(back); ui.gap(layout, 20);
      heading(Language.t("组设备授权管理"), Language.t("设置每台组设备可以在本机使用的功能"));
    }
    LinkService service = LinkService.instance;
    if (service == null || service.group == null) {
      layout.addView(ui.text(Language.t("服务正在启动…"), 14, Ui.MUTED));
      settingsFooter();
      return;
    }
    layout.addView(ui.text(Language.t("同组设备默认允许全部功能，无需首次确认。可单独关闭某台设备的功能；离线设备的设置也会保存。系统 ADB / Root 权限仍需单独配置。"), 13, Ui.MUTED));
    ui.gap(layout, 16);
    peerKeepAliveRows.clear();
    JSONObject known = service.authorizationDevices();
    ArrayList<String> ids = new ArrayList<>();
    Iterator<String> iterator = known.keys();
    while (iterator.hasNext()) ids.add(iterator.next());
    Collections.sort(ids);
    for (String id : ids) {
      if (service.group.excluded(id)) continue;
      JSONObject info = known.optJSONObject(id);
      if (info == null) continue;
      LinearLayout card = ui.card();
      card.addView(
          ui.item(
              platformIcon(info.optString("platform")),
              info.optString("name", Language.t("已配对设备")),
              service.peers.containsKey(id) ? Language.t("在线 · 可随时编辑授权") : Language.t("离线 · 可提前设置授权"),
              null,
              null));
      TextView background = ui.text(peerKeepAlive(service,id,info.optString("platform")),12,Ui.MUTED);
      background.setTag(info.optString("platform"));
      peerKeepAliveRows.put(id,background);
      card.addView(background);
      TextView grantSummary = ui.text(deviceGrantSummary(service, id), 13, Ui.MUTED);
      card.addView(grantSummary);
      card.addView(ui.text(Language.t("扬声器转发允许此设备接收本机播放的声音。"),12,Ui.MUTED));
      String[] names = {Language.t("键鼠标操作"), Language.t("屏幕共享"), Language.t("剪贴板文件共享"), Language.t("扬声器转发")};
      for (int i = 0; i < PermissionPolicy.VISIBLE.length; i++) {
        final String key = PermissionPolicy.VISIBLE[i];
        ui.line(card);
        LinearLayout row = ui.row();
        row.addView(ui.text(names[i], 14, Ui.INK), new LinearLayout.LayoutParams(0, -2, 1));
        Switch toggle = new Switch(this);
        toggle.setContentDescription(info.optString("name") + " " + names[i]);
        toggle.setChecked(service.consent.allowed(id, key));
        toggle.setThumbTintList(
            new android.content.res.ColorStateList(
                new int[][] {new int[] {android.R.attr.state_checked}, new int[] {}},
                new int[] {Ui.PURPLE, Ui.THUMB}));
        toggle.setTrackTintList(
            new android.content.res.ColorStateList(
                new int[][] {new int[] {android.R.attr.state_checked}, new int[] {}},
                new int[] {Ui.LILAC, Ui.LINE}));
        toggle.setOnCheckedChangeListener(
            (button, enabled) -> {
              toggle.setEnabled(false);
              run(
                  () -> {
                    try {
                      service.setDevicePermission(id, key, enabled);
                      main.post(() -> grantSummary.setText(deviceGrantSummary(service, id)));
                    } catch (Exception error) {
                      main.post(this::renderPage);
                      throw error;
                    } finally {
                      main.post(() -> toggle.setEnabled(true));
                    }
                  });
            });
        row.addView(toggle);
        card.addView(row);
      }
      layout.addView(card);
      ui.gap(layout, 16);
    }
    if (ids.isEmpty()) layout.addView(ui.text(Language.t("暂无组设备，请先在设备页添加。"), 14, Ui.MUTED));
    settingsFooter();
  }

  private void requestMicrophoneIfNeeded() {
    if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
      requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO},633);
  }

  private String deviceGrantSummary(LinkService service, String id) {
    if (!service.consent.hasGrant(id)) return Language.t("组内默认 · 全部允许");
    int count = 0;
    for (String key : PermissionPolicy.VISIBLE) if (service.consent.allowed(id, key)) count++;
    return count == 0 ? Language.t("已保存 · 暂不允许任何功能") : count == PermissionPolicy.VISIBLE.length ? Language.t("已保存 · 全部授权") : Language.t("已保存 · 有限授权（") + count + "/" + PermissionPolicy.VISIBLE.length + "）";
  }

  private void showUsage() {
    LinearLayout box = sheet(Language.t("使用说明"));
    box.addView(ui.title(Language.t("连接设备"), 15));
    ui.gap(box, 8);
    box.addView(ui.text(Language.t("让设备连接同一局域网，在设备页右上角添加设备，扫码或输入八位数字码加入组。同组设备默认允许协作，无需首次确认；可在组设备授权管理中关闭指定功能。"), 13, Ui.MUTED));
    ui.gap(box, 18);
    box.addView(ui.title(Language.t("选择权限模式"), 15));
    ui.gap(box, 8);
    box.addView(
        ui.text(
            Language.t("非 Root 模式可使用 ADB 或 Shizuku 授权，两种通道可同时开启并自动互补。Root 模式需手机已 Root，并在 Root 管理器中允许 LanLink 使用 Root 权限。"),
            13,
            Ui.MUTED));
    ui.gap(box, 18);
    box.addView(ui.title(Language.t("随时收回控制"), 15));
    ui.gap(box, 8);
    box.addView(
        ui.text(Language.t("在首页的被控提示中结束当前控制；在组设备授权管理中单独关闭某台设备的键鼠、屏幕或剪贴板权限。跨屏键鼠使用 Android 原生鼠标光标。"), 13, Ui.MUTED));
    ui.gap(box, 18);
    box.addView(ui.button(Language.t("连接与故障排查"), false, this::showAdvanced));
    ui.gap(box, 10);
    box.addView(ui.button(Language.t("关闭说明"), false, ((Dialog) box.getTag())::dismiss));
  }

  private String platformIcon(String platform) {
    return "android".equals(platform)
        ? "phone"
        : "darwin".equals(platform) || "macos".equals(platform) ? "laptop" : "monitor";
  }

  private String platformName(String platform) {
    return "android".equals(platform)
        ? "Android"
        : "darwin".equals(platform) || "macos".equals(platform)
            ? "macOS"
            : "win32".equals(platform) || "windows".equals(platform) ? "Windows" : platform;
  }

  private boolean localInputReady(LinkService service) {
    return service != null && service.shell != null && service.shell.ready();
  }

  private void showReadinessGuide() {
    LinkService service = LinkService.instance;
    if (localInputReady(service)) {
      update();
      return;
    }
    LinearLayout box = sheet(Language.t("未就绪 · 查看授权教程"));
    Dialog dialog = (Dialog) box.getTag();
    android.webkit.WebView illustration = ReadinessGuide.populate(this, ui, box, service, dialog::dismiss);
    dialog.setOnDismissListener(ignored -> {
      sheets.remove(dialog);
      box.removeView(illustration);
      illustration.destroy();
    });
  }

  private void bubble(String id, String name, String icon, String state, boolean showReadinessGuide) {
    LinearLayout b = ui.column();
    b.setGravity(Gravity.CENTER);
    b.setPadding(ui.dp(14), ui.dp(16), ui.dp(14), ui.dp(16));
    b.setBackground(ui.touch(selected.equals(id) ? Ui.LILAC : Ui.CARD, 22));
    View glyph = ui.icon(showReadinessGuide ? "phone-not-ready" : icon,
        showReadinessGuide ? Ui.RED : selected.equals(id) ? Ui.PURPLE : Ui.INK);
    if (showReadinessGuide) {
      glyph.setContentDescription(Language.t("未就绪 · 查看授权教程"));
      glyph.setFocusable(true);
      glyph.setOnClickListener(v -> showReadinessGuide());
    }
    TextView label = ui.title(name, 14);
    label.setMaxLines(1);
    label.setEllipsize(android.text.TextUtils.TruncateAt.END);
    int stateColor=state.equals(Language.t("● 在线"))?Ui.GREEN:state.equals(Language.t("● 未就绪"))?Ui.AMBER:state.equals(Language.t("● 未授权"))?Ui.RED:state.equals(Language.t("● 有限授权"))?Ui.MASTER:Ui.MUTED;
    TextView stateLabel = ui.text(state, 12, showReadinessGuide ? Ui.RED : stateColor);
    int glyphWidth = ui.dp(showReadinessGuide ? 48 : 30);
    if (deviceColumns()) {
      b.setOrientation(LinearLayout.HORIZONTAL); b.setGravity(Gravity.CENTER_VERTICAL);
      b.setMinimumHeight(ui.dp(96));
      b.addView(glyph, new LinearLayout.LayoutParams(glyphWidth, ui.dp(30)));
      LinearLayout labels = ui.column(); labels.addView(label); ui.gap(labels, 8); labels.addView(stateLabel);
      LinearLayout.LayoutParams labelsSize = new LinearLayout.LayoutParams(0, -2, 1);
      labelsSize.setMargins(ui.dp(14), 0, 0, 0); b.addView(labels, labelsSize);
    } else {
      b.addView(glyph, new LinearLayout.LayoutParams(glyphWidth, ui.dp(30)));
      ui.gap(b, 12); label.setGravity(Gravity.CENTER); b.addView(label);
      ui.gap(b, 6); stateLabel.setGravity(Gravity.CENTER); b.addView(stateLabel);
    }
    b.setTag(id);
    b.setContentDescription(name + "，" + state);
    b.setOnClickListener(
        v -> {
          if (selected.equals(id)) return;
          int previous = 0;
          for (int i = 0; i < devices.getChildCount(); i++)
            if (selected.equals(devices.getChildAt(i).getTag())) previous = i;
          int direction = devices.indexOfChild(b) >= previous ? 1 : -1;
          selected = id;
          signature = "";
          detail.animate().cancel();
          update();
          if (getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
            animateEntrance(detail, 0, direction * ui.dp(48));
          else animateEntrance(detail, direction * ui.dp(48), 0);
        });
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(deviceColumns() ? -1 : ui.dp(118), -2);
    p.setMargins(0, 0, deviceColumns() ? 0 : ui.dp(10), deviceColumns() ? ui.dp(12) : 0);
    devices.addView(b, p);
  }

  private void updateDevices(LinkService service) {
    if (!page.equals("devices")) return;
    ArrayList<Wire> peers = new ArrayList<>();
    if (service != null) peers.addAll(service.peers.values());
    peers.sort(Comparator.comparing(p -> p.info.optString("name", "")));
    JSONObject known = service == null ? new JSONObject() : service.authorizationDevices();
    JSONObject externals = service == null ? new JSONObject() : service.externals.list();
    // Offline members and disconnected Bluetooth devices are shelved behind one trailing entry.
    ArrayList<String> offline = new ArrayList<>();
    for (Iterator<String> it = known.keys(); it.hasNext();) {
      String id = it.next();
      if (service == null || !service.peers.containsKey(id)) offline.add(id);
    }
    for (Iterator<String> it = externals.keys(); it.hasNext();) {
      String id = it.next();
      if (!externals.optJSONObject(id).optBoolean("connected")) offline.add(id);
    }
    offline.sort((a, b) -> {
      JSONObject left = externals.has(a) ? externals.optJSONObject(a) : known.optJSONObject(a);
      JSONObject right = externals.has(b) ? externals.optJSONObject(b) : known.optJSONObject(b);
      int order = Long.compare(right.optLong("lastOnline"), left.optLong("lastOnline"));
      if (order == 0) order = left.optString("name").compareToIgnoreCase(right.optString("name"));
      return order != 0 ? order : a.compareTo(b);
    });
    if (selected.equals("offline") ? offline.isEmpty() : !selected.equals("local")
        && !known.has(selected) && !externals.has(selected)
        && (service == null || !service.peers.containsKey(selected))) selected = "local";
    boolean notReady = !localInputReady(service);
    StringBuilder sig = new StringBuilder(selected).append(notReady).append(known.toString()).append(externals.toString());
    for (Wire p : peers) sig.append(p.id).append(p.info.toString()).append(p.fastPath != null && p.fastPath.connected).append(service.peerAccess.get(p.id));
    if (sig.toString().equals(signature)) return;
    signature = sig.toString();
    devices.removeAllViews();
    detail.removeAllViews();
    bubble("local", Language.t("本机"), "phone", Language.t(notReady ? "未就绪" : "此设备"), notReady);
    for (Wire p : peers)
      bubble(
          p.id,
          p.info.optString("name", Language.t("已配对设备")),
          platformIcon(p.info.optString("platform")),
          "● " + PeerAccess.status(service.peerAccess.get(p.id),p.info.optString("platform")), false);
    for (Iterator<String> it = externals.keys(); it.hasNext();) {
      String id = it.next(); JSONObject device = externals.optJSONObject(id);
      if (device.optBoolean("connected"))
        bubble(id, device.optString("name", Language.t("蓝牙设备")), "bluetooth", "● " + Language.t("蓝牙") + " · " + device.optString("hostName"), false);
    }
    if (!offline.isEmpty())
      bubble("offline", Language.t("不在线设备"), "layers", offline.size() + Language.t(" 台 · 点击管理"), false);

    LinearLayout card = ui.card();
    detail.addView(card);
    if (selected.equals("offline")) { offlineDevicesCard(card, known, externals, offline); return; }
    if (externals.has(selected)) { externalDeviceCard(card, selected, externals.optJSONObject(selected)); return; }
    Wire peer = service == null ? null : service.peers.get(selected);
    if (peer == null && !selected.equals("local")) {
      JSONObject device = known.optJSONObject(selected);
      card.addView(ui.title(device == null ? Language.t("已配对设备") : device.optString("name"), 22));
      ui.gap(card, 12);
      card.addView(ui.text(Language.t("设备离线"), 14, Ui.MUTED));
      final String removeId = selected;
      card.addView(ui.button(Language.t("移出设备"), false, () -> removeDevice(removeId)));
      ui.gap(card, 28);
      View icon =
          ui.icon(
              device == null ? "monitor" : platformIcon(device.optString("platform")), Ui.MUTED);
      card.addView(icon, new LinearLayout.LayoutParams(-1, ui.dp(96)));
      ui.gap(card, 28);
      card.addView(ui.text(Language.t("让两台设备连接同一局域网，并打开 LanLink。设备上线后会自动连接。"), 14, Ui.MUTED));
      return;
    }
    card.addView(ui.title(peer == null ? Language.t("我的手机") : peer.info.optString("name", Language.t("已配对设备")), 22));
    ui.gap(card, 8);
    card.addView(
        ui.text(
            peer == null
                ? Build.MODEL + Language.t(" · 本机")
                : platformName(peer.info.optString("platform")) + Language.t(" · 已连接"),
            13,
            Ui.MUTED));
    ui.gap(card, 8);
    card.addView(
        ui.text(
            peer == null
                ? (peers.isEmpty() ? Language.t("等待其他设备加入") : Language.t("与 ") + peers.size() + Language.t(" 台设备连接"))
                : Language.t("● 同一局域网"),
            12,
            peer == null ? Ui.MUTED : Ui.GREEN));
    FrameLayout picture = new FrameLayout(this);
    View glyph =
        ui.icon(peer == null ? "phone" : platformIcon(peer.info.optString("platform")), Ui.PURPLE);
    picture.addView(glyph, new FrameLayout.LayoutParams(ui.dp(92), ui.dp(92), Gravity.CENTER));
    if (!phoneLandscape) card.addView(picture, new LinearLayout.LayoutParams(-1, ui.dp(134)));
    card.addView(
        ui.button(
            peer == null ? Language.t("添加设备") : Language.t("桌面控制"),
            true,
            () -> {
              if (peer == null) showPairingDialog(null, null);
              else openViewer(peer);
            }));
    if(peer!=null)guardFeature(card.getChildAt(card.getChildCount()-1),peer,"input","screen");
    ui.line(card);
    LinearLayout buttons = ui.row();
    Button paste =
        ui.button(
            peer == null ? Language.t("共享本机内容") : Language.t("粘贴内容"),
            false,
            () -> {
              if (peer == null) showClipboard();
              else
                run(
                    () -> {
                      LinkService s = link();
                      s.control(peer.id);
                      try {
                        s.pasteRemote();
                        main.post(() -> toast(Language.t("已发送粘贴请求")));
                      } finally {
                        s.releaseControl();
                      }
                    });
            });
    if(peer!=null)guardFeature(paste,peer,"input","clipboard");
    Button more =
        ui.button(
            Language.t("更多"),
            false,
            () -> {
              if (peer == null) {
                page = "settings";
                renderPage();
              } else showDeviceActions(peer);
            });
    buttons.addView(paste, new LinearLayout.LayoutParams(0, -2, 1));
    Space space = new Space(this);
    buttons.addView(space, new LinearLayout.LayoutParams(ui.dp(10), 1));
    buttons.addView(more, new LinearLayout.LayoutParams(0, -2, 1));
    card.addView(buttons);
  }

  private LinearLayout sheet(String title) {
    Dialog d = new PredictiveDialog(this);
    sheets.add(d);
    d.setOnDismissListener(ignored -> sheets.remove(d));
    LinearLayout box = ui.column();
    box.setTag(d);
    box.setPadding(ui.dp(22), ui.dp(20), ui.dp(22), ui.dp(24));
    box.setBackground(ui.shape(Ui.BG, 28));
    LinearLayout top = ui.row();
    top.addView(ui.title(title, 22), new LinearLayout.LayoutParams(0, -2, 1));
    top.addView(
        ui.iconButton("close", Language.t("关闭"), d::dismiss),
        new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    box.addView(top);
    ui.gap(box, 18);
    ScrollView scroll = new ScrollView(this);
    scroll.addView(box);
    scroll.setClickable(true);
    FrameLayout sheetRoot = new FrameLayout(this);
    sheetRoot.setOnClickListener(v -> d.cancel());
    FrameLayout.LayoutParams sheetSize = new FrameLayout.LayoutParams(-1, -2,
        Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
    sheetSize.setMargins(ui.dp(12), ui.dp(24), ui.dp(12), 0);
    sheetRoot.addView(scroll, sheetSize);
    sheetRoot.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
      int availableWidth = v.getWidth() - v.getPaddingLeft() - v.getPaddingRight()
          - sheetSize.leftMargin - sheetSize.rightMargin;
      int width = Math.max(1, Math.min(ui.dp(720), availableWidth));
      if (sheetSize.width != width) {
        sheetSize.width = width;
        scroll.setLayoutParams(sheetSize);
      }
    });
    d.setContentView(sheetRoot);
    d.show();
    Window w = d.getWindow();
    if (w != null) {
      w.setBackgroundDrawableResource(android.R.color.transparent);
      w.setLayout(-1, -1);
      w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
      applyInsets(sheetRoot, w);
      if (Build.VERSION.SDK_INT >= 31
          && getSystemService(WindowManager.class).isCrossWindowBlurEnabled()) {
        w.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
        WindowManager.LayoutParams attrs = w.getAttributes();
        attrs.setBlurBehindRadius(ui.dp(18));
        w.setAttributes(attrs);
      }
    }
    return box;
  }

  private void showDeviceActions(Wire peer) {
    LinearLayout box = sheet(peer.info.optString("name", Language.t("设备操作")));
    box.addView(ui.item("settings", Language.t("连接质量分析"), Language.t("延迟、抖动与探测超时率"), null, () -> {
      ((Dialog)box.getTag()).dismiss();
      AlertDialog progress=new AlertDialog.Builder(this).setTitle(Language.t("连接质量分析")).setMessage(Language.t("正在分析连接质量…")).setNegativeButton(Language.t("取消"),null).create();
      progress.show();
      run(() -> { String report=ConnectionQuality.analyze(peer); main.post(() -> { if(!progress.isShowing()||isFinishing())return; progress.dismiss(); new AlertDialog.Builder(this).setTitle(Language.t("连接质量分析")).setMessage(report).setPositiveButton(Language.t("确定"),null).show(); }); });
    }));
    box.addView(
        ui.item(
            "settings",
            Language.t("撤销此设备的本机授权"),
            Language.t("关闭此设备的全部功能，需要重新申请恢复"),
            null,
            () -> {
              if (LinkService.instance != null) LinkService.instance.revokeConsent(peer.id);
              toast(Language.t("已撤销此设备的授权"));
              ((Dialog) box.getTag()).dismiss();
            }));
    box.addView(
        ui.item(
            "close",
            Language.t("移出设备"),
            Language.t("需要重新配对才能加入"),
            null,
            () -> {
              ((Dialog) box.getTag()).dismiss();
              removeDevice(peer.id);
            }));
    box.addView(ui.item("clipboard", Language.t("共享本机内容"), Language.t("选择要发送的文字或剪贴板内容"), null, this::showClipboard));
    if (!peer.info.optString("platform").equals("android")) {
      box.addView(
          ui.item(
              "power",
              Language.t("请求关机"),
              Language.t("设备将在 30 秒后关机"),
              null,
              () ->
                  new AlertDialog.Builder(this)
                      .setTitle(Language.t("请求关机？"))
                      .setMessage(peer.info.optString("name") + Language.t(" 将在 30 秒后关机。"))
                      .setNegativeButton(Language.t("取消"), null)
                      .setPositiveButton(
                          Language.t("发送请求"),
                          (d, w) ->
                              run(
                                  () -> {
                                    peer.request("shutdown", obj());
                                    main.post(() -> toast(Language.t("已发送关机请求")));
                                  }))
                      .show()));
      guardFeature(box.getChildAt(box.getChildCount()-1),peer,"shutdown");
      box.addView(
          ui.item(
              "back",
              Language.t("取消关机"),
              null,
              null,
              () ->
                  run(
                      () -> {
                        peer.request("cancelShutdown", obj());
                        main.post(() -> toast(Language.t("已发送取消请求")));
                      })));
    }
  }

  private View otherDeviceCard() {
    LinearLayout card = ui.card();
    LinearLayout head = ui.row();
    head.setGravity(Gravity.CENTER_VERTICAL);
    head.addView(ui.icon("bluetooth", Ui.PURPLE), new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));
    LinearLayout.LayoutParams titleSize = new LinearLayout.LayoutParams(0, -2, 1);
    titleSize.setMargins(ui.dp(10), 0, 0, 0);
    head.addView(ui.title(Language.t("其他设备"), 18), titleSize);
    card.addView(head);
    ui.gap(card, 8);
    card.addView(ui.text(Language.t("没有安装 LanLink 的平板、手机或电脑，可以把主设备当作蓝牙键盘和鼠标连接。添加后会显示在设备列表和布局中。"), 12, Ui.MUTED));
    ui.gap(card, 14);
    Button add = ui.button(Language.t("添加其他设备"), false, this::startExternalAdd);
    add.setTag("addOtherDevice");
    card.addView(add);
    return card;
  }

  private boolean externalAddStarting;

  private void startExternalAdd() {
    if (externalAddStarting) return;
    externalAddStarting = true;
    actions.execute(() -> {
      JSONObject started = null; String failure = null;
      try { started = link().externals.addStart(); } catch (Exception error) { failure = error.getMessage(); }
      final JSONObject request = started; final String message = failure;
      main.post(() -> {
        externalAddStarting = false;
        if (!alive || isFinishing()) { if (request != null) cancelExternalAdd(request); return; }
        if (request == null) showOperationError(message); else showExternalAddGuide(request);
      });
    });
  }

  private void cancelExternalAdd(JSONObject request) {
    actions.execute(() -> {
      LinkService service = LinkService.instance;
      if (service != null) service.externals.addCancel(request.optString("host"), request.optString("requestId"));
    });
  }

  private void guideStep(LinearLayout box, int number, View body) {
    LinearLayout row = ui.row();
    row.setGravity(Gravity.TOP);
    TextView index = ui.title(String.valueOf(number), 12);
    index.setTextColor(Ui.PURPLE);
    index.setGravity(Gravity.CENTER);
    index.setBackground(ui.shape(Ui.LILAC, 12));
    row.addView(index, new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
    LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
    size.setMargins(ui.dp(12), ui.dp(2), 0, 0);
    row.addView(body, size);
    box.addView(row);
    ui.gap(box, 14);
  }

  /** The device being added has no LanLink; the user pairs it from its own Bluetooth settings. */
  private void showExternalAddGuide(JSONObject request) {
    final String host = request.optString("host"), requestId = request.optString("requestId");
    LinearLayout box = sheet(Language.t("添加其他设备"));
    Dialog dialog = (Dialog) box.getTag();
    box.addView(ui.text(Language.t("主设备「") + request.optString("hostName") + Language.t("」已作为蓝牙键盘和鼠标等待连接。"), 13, Ui.MUTED));
    ui.gap(box, 18);
    guideStep(box, 1, ui.text(Language.t("在要添加的设备上打开系统设置里的蓝牙。"), 14, Ui.INK));
    LinearLayout second = ui.column();
    second.addView(ui.text(Language.t("在可连接的设备中选择下面这个名称并配对："), 14, Ui.INK));
    ui.gap(second, 8);
    TextView bluetoothName = ui.title(request.optString("name"), 17);
    bluetoothName.setTextColor(Ui.PURPLE);
    bluetoothName.setTextIsSelectable(true);
    bluetoothName.setTag("externalBluetoothName");
    bluetoothName.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
    bluetoothName.setBackground(ui.shape(Ui.LILAC, 10));
    second.addView(bluetoothName, new LinearLayout.LayoutParams(-2, -2));
    guideStep(box, 2, second);
    guideStep(box, 3, ui.text(Language.t("如果主设备或该设备弹出配对请求，请在两边都选择允许。"), 14, Ui.INK));
    LinearLayout fourth = ui.column();
    fourth.addView(ui.text(Language.t("连接成功后给它起个名字，再点击完成添加。"), 14, Ui.INK));
    ui.gap(fourth, 8);
    EditText name = ui.edit(Language.t("蓝牙设备名称"));
    name.setText(Language.t("蓝牙设备"));
    name.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(40)});
    fourth.addView(name);
    guideStep(box, 4, fourth);
    TextView status = ui.text(Language.t("正在等待设备连接…"), 13, Ui.AMBER);
    status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    box.addView(status);
    ui.gap(box, 16);
    boolean[] state = {false, false, false}; // detected, finished, busy
    Button[] finish = new Button[1];
    finish[0] = ui.button(Language.t("完成添加"), true, () -> {
      if (state[2] || !state[0]) return;
      state[2] = true; finish[0].setEnabled(false);
      final String label = name.getText().toString();
      actions.execute(() -> {
        JSONObject added = null; String failure = null;
        try { added = link().externals.addFinish(host, requestId, label); } catch (Exception error) { failure = error.getMessage(); }
        final JSONObject result = added; final String message = failure;
        main.post(() -> {
          state[2] = false;
          if (result == null) { status.setTextColor(Ui.RED); status.setText(Language.t(displayError(message))); finish[0].setEnabled(state[0]); finish[0].setAlpha(state[0] ? 1f : .45f); return; }
          state[1] = true; dialog.dismiss();
          if (pairDialog != null && !pairJoining) pairDialog.dismiss();
          signature = ""; update();
          toast(Language.t("已添加蓝牙设备 ") + result.optString("name"));
        });
      });
    });
    finish[0].setEnabled(false); finish[0].setAlpha(.45f);
    box.addView(finish[0]);
    Runnable[] poll = new Runnable[1];
    poll[0] = () -> {
      if (state[1] || !dialog.isShowing()) return;
      actions.execute(() -> {
        JSONObject result = null; String failure = null;
        try { result = link().externals.addStatus(host, requestId); } catch (Exception error) { failure = error.getMessage(); }
        final JSONObject found = result; final String message = failure;
        main.post(() -> {
          if (state[1] || !dialog.isShowing()) return;
          if (found == null) { state[0] = false; status.setTextColor(Ui.RED); status.setText(Language.t(displayError(message))); }
          else {
            state[0] = found.optBoolean("detected"); int count = found.optInt("count");
            status.setTextColor(state[0] ? Ui.GREEN : count > 1 ? Ui.RED : Ui.AMBER);
            status.setText(Language.t(state[0] ? "已检测到新的蓝牙连接，可以完成添加。" : count > 1 ? "检测到多个尚未绑定的蓝牙连接，请只保留要添加的设备。" : count == 1 ? "设备已连接，正在等待键鼠通道就绪…" : "正在等待设备连接…"));
          }
          if (!state[2]) { finish[0].setEnabled(state[0]); finish[0].setAlpha(state[0] ? 1f : .45f); }
          if (found != null) main.postDelayed(poll[0], 1500);
        });
      });
    };
    dialog.setOnDismissListener(ignored -> {
      sheets.remove(dialog);
      main.removeCallbacks(poll[0]);
      if (!state[1]) cancelExternalAdd(request);
    });
    main.postDelayed(poll[0], 1200);
  }

  private void offlineDevicesCard(LinearLayout card, JSONObject known, JSONObject externals, List<String> offline) {
    card.addView(ui.title(Language.t("不在线设备"), 22));
    ui.gap(card, 8);
    card.addView(ui.text(Language.t("不在线的设备收纳在这里，重新上线后会自动回到设备列表。"), 13, Ui.MUTED));
    ui.gap(card, 10);
    for (String id : offline) {
      JSONObject external = externals.optJSONObject(id), device = external != null ? external : known.optJSONObject(id);
      if (device == null) continue;
      ui.line(card, 4);
      String name = device.optString("name", Language.t("已配对设备"));
      String state = external != null ? Language.t("蓝牙设备") + " · " + ExternalDevices.status(external)
          : platformName(device.optString("platform")) + " · " + Language.t("离线");
      long last = device.optLong("lastOnline");
      state += "\n" + Language.t("上次在线") + " " + (last > 0
          ? new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(new java.util.Date(last))
          : Language.t("暂无记录"));
      View row = ui.item(external != null ? "bluetooth" : platformIcon(device.optString("platform")), name, state,
          Language.t(external != null ? "移除" : "移出"), () -> { if (external != null) removeExternal(id, name); else removeDevice(id); });
      row.setContentDescription(name + "，" + state);
      row.setTag("offlineDevice-" + id);
      card.addView(row);
    }
  }

  private void externalDeviceCard(LinearLayout card, String id, JSONObject device) {
    String name = device.optString("name", Language.t("蓝牙设备"));
    boolean connected = device.optBoolean("connected");
    card.addView(ui.title(name, 22));
    ui.gap(card, 8);
    card.addView(ui.text(Language.t("蓝牙设备") + " · " + ExternalDevices.status(device), 13, connected ? Ui.GREEN : Ui.MUTED));
    ui.gap(card, 8);
    card.addView(ui.text(Language.t("通过它所连接电脑的蓝牙键鼠控制；那台电脑不在线时无法操控。"), 12, Ui.MUTED));
    FrameLayout picture = new FrameLayout(this);
    picture.addView(ui.icon("bluetooth", Ui.PURPLE), new FrameLayout.LayoutParams(ui.dp(84), ui.dp(84), Gravity.CENTER));
    if (!phoneLandscape) card.addView(picture, new LinearLayout.LayoutParams(-1, ui.dp(124)));
    else ui.gap(card, 14);
    Button pad = ui.button(Language.t("触控板控制"), true, () -> openExternalTouchpad(id));
    pad.setEnabled(connected); pad.setAlpha(connected ? 1f : .45f);
    card.addView(pad);
    ui.line(card);
    card.addView(ui.button(Language.t("移除蓝牙设备"), false, () -> removeExternal(id, name)));
  }

  private void openExternalTouchpad(String id) {
    LinkService service = LinkService.instance;
    JSONObject device = service == null ? null : service.externals.list().optJSONObject(id);
    Wire host = device == null ? null : service.peers.get(device.optString("host"));
    if (host == null || !host.connected) { showOperationError("蓝牙设备所连接的电脑不在线，暂时无法操控"); return; }
    if (viewer != null) viewer.dismiss();
    TouchpadDialog session = new TouchpadDialog(this, service, host, this::openTouchpad, id, device.optString("name"));
    viewer = session;
    session.setOnDismissListener(ignored -> { if (viewer == session) viewer = null; });
    session.show();
  }

  private void removeExternal(String id, String name) {
    new AlertDialog.Builder(this)
        .setTitle(Language.t("移除蓝牙设备"))
        .setMessage(Language.t("将「") + name + Language.t("」从本组移除？移除后可在该设备的蓝牙设置中忽略这台电脑。"))
        .setNegativeButton(Language.t("取消"), null)
        .setPositiveButton(Language.t("移除"), (d, w) -> run(() -> {
          link().externals.remove(id);
          main.post(() -> { if (selected.equals(id)) selected = "local"; signature = ""; update(); toast(Language.t("蓝牙设备已移除")); });
        }))
        .show();
  }

  private void removeDevice(String id) {
    new AlertDialog.Builder(this)
        .setTitle(Language.t("移出设备？"))
        .setMessage(Language.t("该设备需要重新配对才能加入。其他离线成员会保留身份，上线后自动更新。"))
        .setNegativeButton(Language.t("取消"), null)
        .setPositiveButton(
            Language.t("移出"),
            (d, w) ->
                run(
                    () -> {
                      link().group.remove(id);
                      main.post(
                          () -> {
                            selected = "local";
                            update();
                            toast(Language.t("设备已移出组"));
                          });
                    }))
        .show();
  }

  private String clipboardHistorySignature="";
  static String fileSize(long size){if(size<1024)return size+" B";if(size<1024*1024)return String.format(java.util.Locale.ROOT,"%.1f KB",size/1024.0);if(size<1024L*1024*1024)return String.format(java.util.Locale.ROOT,"%.1f MB",size/1048576.0);return String.format(java.util.Locale.ROOT,"%.2f GB",size/1073741824.0);}
  private String centerKey() {
    LinkService service = LinkService.instance;
    if(centerSelection.equals("audio"))return service==null||service.audioSharing==null?"audio":service.audioSharing.rows().toString();
    if(centerSelection.equals("clipboard"))return clipboardHistoryKey();
    StringBuilder value=new StringBuilder(centerSelection);
    if(centerSelection.equals("files")&&service!=null&&service.staging!=null){
      for(JSONArray rows:new JSONArray[]{service.staging.list(),service.staging.outgoingList()}){
        for(int i=0;i<rows.length();i++){
          JSONObject row=rows.optJSONObject(i);
          String key=(row.has("targetName")?"out:":"in:")+row.optString("id");
          TransferMeter meter=meters.get(key);
          if(meter!=null)meter.update(row);
          value.append(key).append(row.optBoolean("hidden")).append(row.optString("state")).append(row.optString("error"));
        }
      }
    }
    if (service != null && centerSelection.equals("touchpad")) {
      JSONObject devices = service.authorizationDevices();
      List<String> ids = new ArrayList<>();
      for (Iterator<String> it = devices.keys(); it.hasNext();) ids.add(it.next());
      Collections.sort(ids);
      for (String id : ids) {
        Wire peer = service.peers.get(id);
        value.append(id).append(devices.optJSONObject(id)).append(peer != null && peer.connected)
            .append(service.peerAccess.get(id));
      }
    }
    return value.toString();
  }

  private void controlCenter(ScrollView scroll) {
    LinkService service = LinkService.instance;
    if (centerSelection.isEmpty()) centerSelection = service != null && service.staging != null
        && (service.staging.list().length() > 0 || service.staging.outgoingList().length() > 0) ? "files" : "clipboard";
    centerContent = layout;
    centerScroll = scroll;
    refreshCenter();
    LinearLayout functions = ui.row();
    centerFunctions = functions;
    functions.setClipChildren(true);
    functions.setClipToPadding(true);
    functions.setGravity(Gravity.CENTER);
    String[] keys = {"files", "clipboard", "audio", "touchpad"};
    String[] titles = {Language.t("文件暂存区"), Language.t("剪贴板"), Language.t("音频共享"), Language.t("触控板")};
    for (int i = 0; i < keys.length; i++) {
      final String key = keys[i];
      View tile = ui.controlTile(key, titles[i], key.equals(centerSelection), phoneLandscape, () -> {
        if (!key.equals(centerSelection)) {
          localFiles=false;selectedFiles.clear();centerSelection = key;
          renderPage();
        }
      });
      LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, ui.dp(phoneLandscape ? 56 : 112), 1);
      if (i > 0) size.setMargins(ui.dp(10), 0, 0, 0);
      functions.addView(tile, size);
    }
    LinearLayout.LayoutParams stripSize = new LinearLayout.LayoutParams(-1, -2);
    stripSize.setMargins(ui.dp(22), ui.dp(phoneLandscape ? 4 : 8), ui.dp(22), ui.dp(phoneLandscape ? 6 : 14));
    stripSize.gravity = Gravity.CENTER_HORIZONTAL;
    root.addView(functions, stripSize);
    functions.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
      View parent = (View) functions.getParent();
      int width = Math.min(ui.dp(720), parent.getWidth() - parent.getPaddingLeft()
          - parent.getPaddingRight() - ui.dp(44));
      LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) functions.getLayoutParams();
      if (width > 0 && params.width != width) { params.width = width; functions.setLayoutParams(params); }
    });
  }
  private void refreshCenter(){
    if(centerContent==null||!page.equals("center"))return;meters.clear();centerContent.removeAllViews();layout=centerContent;centerSignature=centerKey();
    if(centerSelection.equals("audio")){
      LinkService s=LinkService.instance;
      if(s!=null&&s.audioSharing!=null)new AudioPanel(this,ui,s.audioSharing,false,a->run(()->{
        s.audioSharing.change(a,null);
        main.post(()->{toast("音频设置已保存");if(centerSelection.equals("audio"))refreshCenter();});
      })).render(layout);
      return;
    }
    if(centerSelection.equals("clipboard")){clipboardPage();return;}
    if(centerSelection.equals("touchpad")){touchpadDevicesPage();return;}
    renderTransfers(LinkService.instance);
  }
  private boolean localFiles;
  private FileSymbols fileSymbols;
  private final Map<String,JSONObject> selectedFiles=new LinkedHashMap<>();
  private String stageKey(JSONObject row){return (row.has("targetName")?"out:":"in:")+row.optString("id");}
  private void showLocalFiles(boolean value){
    localFiles=value;readingHistory=false;if(historyJump!=null)historyJump.setVisibility(View.GONE);selectedFiles.clear();if(value&&centerScroll!=null)centerScroll.scrollTo(0,0);refreshCenter();
  }
  private void selectFile(JSONObject row){
    String key=stageKey(row);
    if(selectedFiles.remove(key)==null)selectedFiles.put(key,row);
    refreshCenter();
    if(!selectedFiles.isEmpty()&&centerScroll!=null)centerScroll.smoothScrollTo(0,0);
  }
  private void confirmDeletion(List<JSONObject> items,boolean local){
    if(items.isEmpty())return;
    boolean choice=!local&&items.stream().anyMatch(x->!x.has("targetName")&&"ready".equals(x.optString("state")));
    AlertDialog.Builder dialog=new AlertDialog.Builder(this)
        .setTitle(Language.t("删除")+" ("+items.size()+")")
        .setMessage(Language.t(local?"永久删除所选本机暂存文件？此操作无法撤销。":choice?"是否同时删除本机暂存文件？":"删除所选记录？发送方原件不受影响。"))
        .setNegativeButton(Language.t("取消"),null)
        .setPositiveButton(Language.t(choice?"同时删除文件":"删除"),(d,i)->deleteRecords(items,local||choice));
    if(choice)dialog.setNeutralButton(Language.t("仅删除记录"),(d,i)->deleteRecords(items,false));
    dialog.show();
  }
  private void deleteRecords(List<JSONObject> items,boolean erase){
    run(()->{
      try{for(JSONObject item:items)link().staging.deleteRecord(item,erase);}
      finally{main.post(()->{selectedFiles.clear();refreshCenter();});}
    });
  }
  private static void marquee(TextView label){
    label.setSingleLine(true);
    label.setEllipsize(android.text.TextUtils.TruncateAt.MARQUEE);
    label.setMarqueeRepeatLimit(-1);label.setSelected(true);
  }
  private void fileMenu(View anchor,JSONObject row,boolean local){
    PopupMenu menu=new PopupMenu(this,anchor);
    boolean ready="ready".equals(row.optString("state"));
    for(String key:new String[]{"打开","另存为","删除","在文件夹中显示","属性"}){
      if(!ready&&!key.equals("删除")&&!key.equals("属性"))continue;
      menu.getMenu().add(Language.t(key)).setOnMenuItemClickListener(item->{
        switch(key){
          case "打开":openStage(row);break;
          case "另存为":saveStage(row);break;
          case "删除":confirmDeletion(Collections.singletonList(row),local);break;
          case "在文件夹中显示":highlightFile=row.optString("id");showLocalFiles(true);break;
          case "属性":
            new AlertDialog.Builder(this).setTitle(row.optString("name")).setMessage(fileSize(row.optLong("size"))+"\n"+
                java.text.DateFormat.getDateTimeInstance().format(new Date(row.optLong("created")))+"\n"+
                row.optString(row.has("targetName")?"targetName":"sourceName")).setPositiveButton(android.R.string.ok,null).show();
            break;
        }
        return true;
      });
    }
    menu.show();
  }
  // External Android drops grant read access only. ACTION_CREATE_DOCUMENT confirms a saved copy.
  private void bindStageDrag(View view,JSONObject row){
    JSONArray files=row.optJSONArray("files");
    if("folder".equals(row.optString("type"))||files==null||files.length()!=1)return;
    view.setOnTouchListener(new View.OnTouchListener(){
      float x,y;
      boolean tracking;
      public boolean onTouch(View v,MotionEvent event){
        if(event.getActionMasked()==MotionEvent.ACTION_DOWN){
          x=event.getX();y=event.getY();tracking=true;
        }else if(event.getActionMasked()==MotionEvent.ACTION_MOVE&&tracking){
          float dx=Math.abs(event.getX()-x),dy=Math.abs(event.getY()-y);
          if(Math.max(dx,dy)<ui.dp(12))return false;
          tracking=false;
          if(dx<dy&&!event.isFromSource(android.view.InputDevice.SOURCE_MOUSE))return false;
          LinkService service=LinkService.instance;
          if(service==null||service.staging==null)return false;
          android.net.Uri uri=service.staging.uri(row.optString("id"),files.optJSONObject(0).optString("relative"));
          android.content.ClipData data=android.content.ClipData.newUri(getContentResolver(),row.optString("name"),uri);
          v.cancelLongPress();
          return v.startDragAndDrop(data,new View.DragShadowBuilder(v),null,View.DRAG_FLAG_GLOBAL|View.DRAG_FLAG_GLOBAL_URI_READ);
        }else if(event.getActionMasked()!=MotionEvent.ACTION_MOVE)tracking=false;
        return false;
      }
    });
  }
  private String highlightFile="";
  private void localGrid(List<JSONObject> rows){
    List<JSONObject> items=new ArrayList<>();
    for(JSONObject row:rows)if(!row.has("targetName")&&"ready".equals(row.optString("state")))items.add(row);
    LinearLayout header=ui.row();
    header.addView(stageButton("back","返回",()->showLocalFiles(false)));
    header.addView(ui.title(Language.t("本机暂存文件"),19),new LinearLayout.LayoutParams(0,-2,1));
    View clear=stageButton("clear","移除全部",()->confirmDeletion(items,true));
    clear.setEnabled(!items.isEmpty());header.addView(clear);
    layout.addView(header);ui.gap(layout,12);
    if(items.isEmpty())layout.addView(ui.emptyState("files",Language.t("其他设备发送的文件会出现在这里"),140));
    int columns=tabletLayout||phoneLandscape?4:3;
    for(int i=0;i<items.size();i+=columns){
      LinearLayout line=ui.row();layout.addView(line);
      for(int index=i;index<i+columns;index++){
        LinearLayout tile=ui.column();tile.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(0,-2,1);size.setMargins(ui.dp(3),ui.dp(4),ui.dp(3),ui.dp(4));
        line.addView(tile,size);if(index>=items.size())continue;
        JSONObject row=items.get(index);
        boolean highlight=row.optString("id").equals(highlightFile);
        tile.setBackground(ui.touch(highlight?Ui.LILAC:Ui.CARD,16));tile.setPadding(ui.dp(6),ui.dp(12),ui.dp(6),ui.dp(12));
        tile.addView(fileBadge(row),new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));
        ui.gap(tile,6);
        TextView label=ui.title(row.optString("name"),14);marquee(label);label.setGravity(Gravity.CENTER);
        tile.addView(label,new LinearLayout.LayoutParams(-1,-2));
        tile.addView(ui.text(new java.text.SimpleDateFormat("yyyy-MM-dd",Locale.getDefault()).format(new Date(row.optLong("created"))),11,Ui.MUTED));
        bindStageDrag(tile,row);
        tile.setOnClickListener(v->openStage(row));
        tile.setOnLongClickListener(v->{fileMenu(v,row,true);return true;});
        tile.setOnContextClickListener(v->{fileMenu(v,row,true);return true;});
        if(highlight)tile.post(()->tile.requestRectangleOnScreen(new android.graphics.Rect(0,0,tile.getWidth(),tile.getHeight())));
      }
    }
    highlightFile="";
  }
  private int stagePercent(JSONObject row) {
    return (int)Math.min(100, 100.0 * row.optLong("received") / Math.max(1, row.optLong("size")));
  }
  private static final int PICK_STAGE_FILES = 705;
  private String fileFilter="", clipFilter="";
  private final Map<String,TransferMeter> meters = new HashMap<>();
  private Button chatButton(String title, boolean primary, Runnable action) {
    Button b=ui.button(Language.t(title),primary,action);
    b.setTextSize(13);
    b.setPadding(ui.dp(6),ui.dp(6),ui.dp(6),ui.dp(6));
    b.setMinHeight(ui.dp(44));b.setMinimumHeight(ui.dp(44));
    b.setBackground(ui.touch(primary?Ui.PURPLE:Color.TRANSPARENT,10));
    return b;
  }

  private View stageButton(String key,String title,Runnable action){
    if(fileSymbols==null)fileSymbols=new FileSymbols(this);
    FrameLayout button=new FrameLayout(this);
    button.setLayoutParams(new LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)));
    button.setBackground(ui.touch(Color.TRANSPARENT,10));
    button.setContentDescription(Language.t(title));button.setFocusable(true);
    button.addView(fileSymbols.action(this,key),new FrameLayout.LayoutParams(ui.dp(22),ui.dp(22),Gravity.CENTER));
    Runnable explain=()->{if(button.isShown())toast(Language.t(title));};
    button.setOnHoverListener((v,event)->{
      if(event.getActionMasked()==MotionEvent.ACTION_HOVER_ENTER)v.postDelayed(explain,5000);
      if(event.getActionMasked()==MotionEvent.ACTION_HOVER_EXIT)v.removeCallbacks(explain);
      return false;
    });
    button.setOnLongClickListener(v->{explain.run();return true;});
    button.setOnClickListener(v->{v.removeCallbacks(explain);action.run();});
    return button;
  }
  private void chatHeader(boolean files, Set<String> names) {
    String selected=files?fileFilter:clipFilter;
    if(!names.contains(selected)){if(files)fileFilter="";else clipFilter="";selected="";}
    LinearLayout head=ui.row();
    head.addView(ui.title(Language.t(files?"文件暂存区":"剪贴板"),22),new LinearLayout.LayoutParams(0,-2,1));
    Button filter=chatButton("全部设备",false,()->{
      List<String> options=new ArrayList<>(names);options.add(0,Language.t("全部设备"));
      new AlertDialog.Builder(this).setItems(options.toArray(new String[0]),(dialog,index)->{
        String value=index==0?"":options.get(index);
        readingHistory=false;if(files){selectedFiles.clear();fileFilter=value;}else clipFilter=value;
        if(page.equals("center"))refreshCenter();else renderPage();
      }).show();
    });
    filter.setMaxWidth(ui.dp(files?104:126));filter.setSingleLine();filter.setEllipsize(android.text.TextUtils.TruncateAt.END);
    filter.setText((selected.isEmpty()?Language.t("全部设备"):selected)+" ▾");
    head.addView(filter);
    if(files){
      if(selectedFiles.isEmpty()){
        head.addView(stageButton("folder","本机暂存文件",()->showLocalFiles(true)));
        head.addView(stageButton("send","发送文件",()->startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true),PICK_STAGE_FILES)));
      }else{
        head.addView(stageButton("cancel","取消",()->showLocalFiles(false)));
        head.addView(stageButton("delete","删除",()->confirmDeletion(new ArrayList<>(selectedFiles.values()),false)));
      }
    }
    layout.addView(head);
    if(!files)layout.addView(ui.text(Language.t("最近 10 分钟 · 最多 30 条文字记录"),13,Ui.MUTED));
    ui.gap(layout,12);
  }

  // A single shell for clipboard and file records, mirrored around the device avatar.
  private LinearLayout messageBubble(boolean mine,String name,String source,long at) {
    LinearLayout row=ui.row(), group=ui.column(), body=ui.column();
    row.setGravity(Gravity.TOP|(mine?Gravity.END:Gravity.START));
    String glyph="monitor";
    LinkService service=LinkService.instance;
    Wire peer=service==null?null:service.peers.get(source);
    if(mine||peer!=null&&"android".equals(peer.info.optString("platform")))glyph="phone";
    FrameLayout avatar=new FrameLayout(this);
    avatar.setBackground(ui.shape(Ui.LILAC,16));
    avatar.addView(ui.icon(glyph,Ui.PURPLE),new FrameLayout.LayoutParams(ui.dp(18),ui.dp(18),Gravity.CENTER));
    LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(ui.dp(32),ui.dp(32));
    slot.topMargin=ui.dp(22);
    if(!mine)row.addView(avatar,slot);
    int side=mine?Gravity.END:Gravity.START;
    group.setGravity(side);
    String time=android.text.format.DateUtils.isToday(at)?"HH:mm":"MM-dd HH:mm";
    TextView meta=ui.text(name+"   "+new java.text.SimpleDateFormat(time,Locale.getDefault()).format(new Date(at)),12,Ui.MUTED);
    meta.setMaxLines(2);meta.setEllipsize(android.text.TextUtils.TruncateAt.END);meta.setGravity(side);
    group.addView(meta);ui.gap(group,5);
    android.graphics.drawable.GradientDrawable surface=ui.outlinedShape(mine?Ui.LILAC:Ui.CARD,16,mine?Ui.ACCENT_LINE:Ui.LINE);
    float r=ui.dp(16),s=ui.dp(5),l=mine?r:s,h=mine?s:r;
    surface.setCornerRadii(new float[]{l,l,h,h,r,r,r,r});
    body.setBackground(surface);body.setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(5));
    group.addView(body,new LinearLayout.LayoutParams(-1,-2));
    LinearLayout.LayoutParams width=new LinearLayout.LayoutParams(0,-2,1);
    int space=ui.dp(tabletLayout||phoneLandscape?72:10);
    width.setMargins(mine?space:ui.dp(8),0,mine?ui.dp(8):space,0);
    row.addView(group,width);if(mine)row.addView(avatar,slot);
    layout.addView(row,new LinearLayout.LayoutParams(-1,-2));ui.gap(layout,14);
    return body;
  }

  private View fileBadge(JSONObject row){
    if(fileSymbols==null)fileSymbols=new FileSymbols(this);
    return fileSymbols.icon(this,row);
  }

  // The bubble's own rounded background clips the progress and moving highlight, below all content.
  private final class ReceiveFill extends android.graphics.drawable.GradientDrawable {
    final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    final android.graphics.Path shape=new android.graphics.Path();
    final Matrix translation=new Matrix();
    final android.animation.ValueAnimator sweep=android.animation.ValueAnimator.ofFloat(0,1);
    LinearGradient light;
    float fraction,from,target,phase;
    long changed;

    ReceiveFill(LinearLayout body){
      float[] radii=((android.graphics.drawable.GradientDrawable)body.getBackground()).getCornerRadii();
      setCornerRadii(radii);setColor(Ui.CARD);setStroke(ui.dp(1),Ui.LINE);
      sweep.setDuration(1650);sweep.setRepeatCount(android.animation.ValueAnimator.INFINITE);
      sweep.setInterpolator(new android.view.animation.LinearInterpolator());
      sweep.addUpdateListener(v->{
        phase=v.getAnimatedFraction();
        float elapsed=(android.os.SystemClock.uptimeMillis()-changed)/260f;
        fraction=from+(target-from)*Math.min(1,elapsed);
        invalidateSelf();
      });
      body.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
        public void onViewAttachedToWindow(View v){
          if(android.animation.ValueAnimator.areAnimatorsEnabled())sweep.start();
        }
        public void onViewDetachedFromWindow(View v){sweep.cancel();}
      });
      body.setBackground(this);
      if(body.isAttachedToWindow()&&android.animation.ValueAnimator.areAnimatorsEnabled())sweep.start();
    }
    @Override protected void onBoundsChange(Rect bounds){
      super.onBoundsChange(bounds);
      if(bounds.isEmpty())return;
      shape.reset();
      RectF inner=new RectF(bounds);inner.inset(ui.dp(1),ui.dp(1));
      shape.addRoundRect(inner,getCornerRadii(),android.graphics.Path.Direction.CW);
      light=new LinearGradient(0,0,bounds.width()*.32f,0,
          new int[]{0x00ffffff,Ui.dark?0x32ffffff:0x90ffffff,0x00ffffff},new float[]{0,.72f,1},Shader.TileMode.CLAMP);
    }
    void setFraction(float next){
      if(next==target)return;
      boolean initial=changed==0;
      from=fraction;target=next;changed=android.os.SystemClock.uptimeMillis();
      if(initial||!sweep.isRunning()||next<from)fraction=from=next;
      invalidateSelf();
    }
    @Override public void draw(Canvas canvas){
      super.draw(canvas);
      if(fraction<=0||light==null)return;
      Rect box=getBounds();
      float width=box.width()*fraction;
      int saved=canvas.save();
      canvas.clipRect(box.left,box.top,box.left+width,box.bottom);
      paint.setShader(null);paint.setColor(Ui.LILAC);canvas.drawPath(shape,paint);
      paint.setColor(Ui.ACCENT_LINE);paint.setAlpha(82);canvas.drawPath(shape,paint);
      if(sweep.isRunning()){
        float beam=box.width()*.32f;
        translation.setTranslate(box.left+phase*(width+beam)-beam,0);
        light.setLocalMatrix(translation);
        paint.setAlpha(255);paint.setShader(light);canvas.drawPath(shape,paint);
      }
      canvas.restoreToCount(saved);
    }
  }
  private final class TransferMeter {
    final ProgressBar progress;
    final TextView detail;
    final ReceiveFill fill;
    TransferMeter(LinearLayout body,JSONObject row,TextView status) {
      if("receiving".equals(row.optString("state"))){
        progress=null;fill=new ReceiveFill(body);detail=status;
        detail.setSingleLine();detail.setEllipsize(android.text.TextUtils.TruncateAt.END);detail.setTextColor(Ui.INK);
        body.setOnClickListener(v->toast(detail.getContentDescription().toString()));
        update(row);return;
      }
      fill=null;
      progress=new ProgressBar(MainActivity.this,null,android.R.attr.progressBarStyleHorizontal);
      progress.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.PURPLE));
      progress.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(Ui.LINE));
      body.addView(progress,new LinearLayout.LayoutParams(-1,ui.dp(16)));
      detail=ui.text("",12,Ui.MUTED);body.addView(detail);update(row);
    }
    void update(JSONObject row) {
      long size=row.optLong("size"),done=row.optLong("received"),rate=row.optLong("bytesPerSecond");
      if(fill!=null){
        fill.setFraction(size>0?Math.max(0,Math.min(1,done/(float)size)):0);
        String percent=size>0?stagePercent(row)+"%":Language.t("正在接收文件…");
        String amount=fileSize(done)+" / "+fileSize(size);
        String speed=rate>0&&done<size?fileSize(rate)+"/s":"";
        String eta=speed.isEmpty()?"":Language.t("剩余 {0} 秒").replace("{0}",String.valueOf((long)Math.ceil((size-done)/(double)rate)));
        String full=percent+" · "+amount+(speed.isEmpty()?"":" · "+speed+" · "+eta);
        detail.setText(percent+" · "+(speed.isEmpty()?fileSize(size):speed));
        detail.setContentDescription(full);detail.setTooltipText(full);
        return;
      }
      progress.setIndeterminate(size==0);progress.setProgress(stagePercent(row));
      String text=stagePercent(row)+"% · "+fileSize(done)+" / "+fileSize(size);
      if(rate>0&&done<size) text+="\n"+fileSize(rate)+"/s · "+Language.t("剩余 {0} 秒").replace("{0}",String.valueOf((long)Math.ceil((size-done)/(double)rate)));
      detail.setText(text);
    }
  }
  private void renderTransfers(LinkService service) {
    List<JSONObject> rows=new ArrayList<>();
    if(service!=null&&service.staging!=null) {
      for(JSONArray records:new JSONArray[]{service.staging.list(),service.staging.outgoingList()}){
        for(int i=0;i<records.length();i++){
          JSONObject row=records.optJSONObject(i);rows.add(row);
        }
      }
    }
    transferHistory(rows);
  }

  private boolean readingHistory;
  private View historyJump;
  private boolean chatVisible(){
    return page.equals("center") && (centerSelection.equals("clipboard") || centerSelection.equals("files")&&!localFiles);
  }
  private void installChatJump(FrameLayout host,ScrollView scroll){
    readingHistory=false;
    View jump=stageButton("down","回到底部",()->{
      readingHistory=false;
      scroll.scrollTo(0,scroll.getChildAt(0).getHeight());
      latestChat();
    });
    jump.setBackground(ui.outlinedShape(Ui.CARD,22,Ui.ACCENT_LINE));jump.setElevation(ui.dp(4));
    jump.setVisibility(View.GONE);historyJump=jump;
    FrameLayout.LayoutParams params=new FrameLayout.LayoutParams(ui.dp(44),ui.dp(44),Gravity.BOTTOM|Gravity.END);
    params.setMargins(0,0,ui.dp(14),ui.dp(14));host.addView(jump,params);
    Runnable update=()->{
      if(scroll!=centerScroll||scroll.getChildCount()==0)return;
      readingHistory=chatVisible()&&scroll.getChildAt(0).getHeight()-scroll.getHeight()-scroll.getScrollY()>ui.dp(36);
      jump.setVisibility(readingHistory?View.VISIBLE:View.GONE);
    };
    scroll.setOnScrollChangeListener((v,x,y,oldX,oldY)->update.run());
    // A second measure (text, icons or system insets) can move the last row.
    // Only follow the bottom when the user isn't reading an older message.
    View.OnLayoutChangeListener followBottom=(v,l,t,r,b,ol,ot,or,ob)->{
      if(scroll!=centerScroll||!chatVisible()||scroll.getChildCount()==0)return;
      if(!readingHistory && selectedFiles.isEmpty() && b-t!=ob-ot)
        scroll.scrollTo(0,scroll.getChildAt(0).getHeight());
      update.run();
    };
    scroll.addOnLayoutChangeListener(followBottom);
    scroll.getChildAt(0).addOnLayoutChangeListener(followBottom);
  }
  private void latestChat(){
    final ScrollView scroll=centerScroll;
    if(scroll==null || !chatVisible())return;
    // During a refresh the previous content height is still visible to post().
    // Wait for measurement so both the latest item and the arrow have a stable position.
    final int previousY=readingHistory?scroll.getScrollY():-1;
    scroll.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener(){
      public boolean onPreDraw(){
        scroll.getViewTreeObserver().removeOnPreDrawListener(this);
        if(scroll==centerScroll && chatVisible() && scroll.getChildCount()>0){
          int height=scroll.getChildAt(0).getHeight();
          scroll.scrollTo(0,previousY<0?height:previousY);
          readingHistory=height-scroll.getHeight()-scroll.getScrollY()>ui.dp(36);
          historyJump.setVisibility(readingHistory?View.VISIBLE:View.GONE);
        }
        return true;
      }
    });
  }
  void transferHistory(List<JSONObject> records) {
    if(localFiles){localGrid(records);return;}
    List<JSONObject> rows=new ArrayList<>();
    Set<String> valid=new HashSet<>();
    for(JSONObject entry:records)if(!entry.optBoolean("hidden")){
      rows.add(entry);
      if(!Arrays.asList("queued","stopping","preparing","sending","receiving").contains(entry.optString("state")))valid.add(stageKey(entry));
    }
    selectedFiles.keySet().retainAll(valid);
    Set<String> names=new TreeSet<>();
    for(JSONObject row:rows)names.add(row.optString(row.has("targetName")?"targetName":"sourceName"));
    chatHeader(true,names);
    ui.gap(layout,8);
    rows.sort((x,y)->Long.compare(x.optLong("created"),y.optLong("created")));
    if(selectedFiles.isEmpty())latestChat();
    if(rows.isEmpty())layout.addView(ui.emptyState("files",Language.t("其他设备发送的文件会出现在这里"),140));
    for(JSONObject row:rows){
      boolean sending=row.has("targetName");
      String peer=row.optString(sending?"targetName":"sourceName");
      if(!fileFilter.isEmpty()&&!fileFilter.equals(peer))continue;
      String state=row.optString("state"),id=row.optString("id");
      LinearLayout body=messageBubble(sending,sending?Language.t("本机")+" → "+peer:peer,row.optString("source"),row.optLong("created"));
      if(sending)body.setTag("outgoing-"+id);
      LinearLayout top=ui.row(), text=ui.column();
      top.addView(fileBadge(row),new LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)));
      LinearLayout.LayoutParams column=new LinearLayout.LayoutParams(0,-2,1);column.leftMargin=ui.dp(10);
      top.addView(text,column);
      TextView title=ui.title(row.optString("name"),15);marquee(title);
      text.addView(title);ui.gap(text,4);
      boolean active=state.equals("sending")||state.equals("receiving");
      String label;
      switch(state){
        case "ready":label="已接收";break;
        case "completed":label="对方已接收";break;
        case "sending":label="发送中";break;
        case "receiving":label="正在接收文件…";break;
        case "preparing":label="准备发送";break;
        case "stopping":label="正在取消…";break;
        case "cancelled":label="已取消";break;
        case "failed":label=sending?"发送失败":"传输失败";break;
        default:label=sending?"等待对方接收":state.equals("pending")?"待传输":"等待传输";
      }
      boolean complete=state.equals("ready")||state.equals("completed");
      TextView status=ui.text((active?"":fileSize(row.optLong("size"))+" · ")+Language.t(label),12,complete?Ui.GREEN:state.equals("failed")?Ui.RED:Ui.PURPLE);
      status.setSingleLine(true);status.setEllipsize(android.text.TextUtils.TruncateAt.END);
      if(state.equals("failed")&&!row.optString("error").isEmpty()){
        String reason=displayError(row.optString("error"));status.append(" · "+reason);
        status.setOnClickListener(v->{if(selectedFiles.isEmpty())toast(reason);else selectFile(row);});
      }
      text.addView(status);
      boolean receiving=state.equals("receiving");
      if(receiving||!sending&&state.equals("queued")){
        top.addView(stageButton("cancel","取消传输",()->run(()->{link().staging.cancel(id);main.post(this::refreshCenter);})));
      }else if(sending&&(active||state.equals("queued")||state.equals("preparing"))){
        top.addView(stageButton("cancel","取消发送",()->run(()->{link().staging.cancelOutgoing(id);main.post(this::refreshCenter);})));
      }else if(!complete&&!state.equals("stopping")&&selectedFiles.isEmpty()){
        if(sending)top.addView(stageButton("retry","重新发送",()->run(()->{link().staging.retryOutgoing(id);main.post(this::refreshCenter);})));
        else {
          boolean start=state.equals("pending");
          top.addView(stageButton(start?"start":"retry",start?"开始传输":"重新传输",()->run(()->{link().staging.start(id);main.post(()->toast(Language.t("接收请求已提交")));})));
        }
      }
      if(valid.contains(stageKey(row))){
        if(selectedFiles.containsKey(stageKey(row)))((android.graphics.drawable.GradientDrawable)body.getBackground()).setStroke(ui.dp(2),Ui.PURPLE);
        if(state.equals("ready")&&selectedFiles.isEmpty())bindStageDrag(body,row);
        body.setOnLongClickListener(v->{selectFile(row);return true;});
        body.setOnClickListener(v->{
          if(!selectedFiles.isEmpty())selectFile(row);
          else if(state.equals("ready"))openStage(row);
          else fileMenu(v,row,false);
        });
        body.setOnContextClickListener(v->{fileMenu(v,row,false);return true;});
        if(selectedFiles.isEmpty()&&complete)top.addView(stageButton("more","更多操作",()->fileMenu(body,row,false)));
      }
      body.addView(top);
      if(active)meters.put((sending?"out:":"in:")+id,new TransferMeter(body,row,status));
      if(!state.equals("failed")&&!row.optString("error").isEmpty()){ui.gap(body,6);body.addView(ui.text(displayError(row.optString("error")),12,Ui.RED));}
      ui.gap(body,7);
    }
  }

  private void touchpadDevicesPage() {
    heading(Language.t("触控板"), Language.t("将手机变成触控板，控制组内设备"));
    LinkService service = LinkService.instance;
    JSONObject devices = service == null ? new JSONObject() : service.authorizationDevices();
    List<String> ids = new ArrayList<>();
    for (Iterator<String> it = devices.keys(); it.hasNext();) {
      String id = it.next();
      JSONObject device = devices.optJSONObject(id);
      JSONObject capabilities = device == null ? null : device.optJSONObject("capabilities");
      if (capabilities != null && capabilities.optBoolean("relativeInput")) ids.add(id);
    }
    ids.sort((first, second) -> {
      Wire a = service.peers.get(first), b = service.peers.get(second);
      int online = Boolean.compare(b != null && b.connected, a != null && a.connected);
      return online != 0 ? online : devices.optJSONObject(first).optString("name")
          .compareToIgnoreCase(devices.optJSONObject(second).optString("name"));
    });
    if (ids.isEmpty()) {
      LinearLayout empty = ui.card();
      empty.addView(ui.item("touchpad", Language.t("暂无支持触控板的设备"),
          Language.t("请打开组内电脑的 LanLink，并更新到支持原生触控板的版本。设备上线后会自动出现在这里。"), null, null));
      layout.addView(empty);
    } else {
      for (String id : ids) {
        Wire peer = service.peers.get(id);
        JSONObject device = devices.optJSONObject(id);
        boolean online = peer != null && peer.connected;
        JSONObject report = service.peerAccess.get(id);
        String state = online ? touchpadAccessStatus(report) : Language.t("离线 · 等待设备上线");
        LinearLayout card = ui.card();
        View row = ui.item(platformIcon(device.optString("platform")), device.optString("name", Language.t("设备")),
            state, online ? Language.t("进入") : null, online ? () -> openTouchpad(peer) : null);
        row.setContentDescription(device.optString("name", Language.t("设备")) + "，" + state
            + (online ? Language.t("，打开触控板") : ""));
        if (!online) row.setAlpha(.55f);
        else if (report != null && !PeerAccess.allowed(report, "input")) guardFeature(row, peer, "input");
        card.addView(row);
        layout.addView(card);
        ui.gap(layout, 12);
      }
    }
    ui.gap(layout, 14);
    LinearLayout help = ui.card();
    help.addView(ui.title(Language.t("原生触控板"), 16));
    ui.gap(help, 8);
    help.addView(ui.text(Language.t("单指移动与轻点单击，双指滚动与轻点右键，长按后拖动。连接只需远程输入授权，无需共享屏幕。"), 13, Ui.MUTED));
    layout.addView(help);
  }

  private String touchpadAccessStatus(JSONObject report) {
    JSONObject permissions = report == null ? null : report.optJSONObject("permissions");
    JSONObject input = permissions == null ? null : permissions.optJSONObject("input");
    if (input == null) return Language.t("在线 · 正在检查授权");
    if (!input.optBoolean("appEnabled") || !input.optBoolean("systemGranted"))
      return Language.t("在线 · 需要开启输入权限");
    return input.optBoolean("peerAllowed") ? Language.t("在线 · 已授权") : Language.t("在线 · 点击请求授权");
  }

  private void openTouchpad(Wire peer) {
    LinkService service = LinkService.instance;
    if (service == null || !peer.connected || service.peers.get(peer.id) != peer) {
      showOperationError("设备已离线，请等待设备重新连接");
      refreshCenter();
      return;
    }
    if (viewer != null) viewer.dismiss();
    TouchpadDialog session = new TouchpadDialog(this, service, peer, this::openTouchpad);
    viewer = session;
    session.setOnDismissListener(ignored -> {
      if (viewer == session) viewer = null;
      if (page.equals("center") && centerSelection.equals("touchpad")) refreshCenter();
    });
    session.show();
  }

  private void openStage(org.json.JSONObject row){org.json.JSONArray files=row.optJSONArray("files");if(files==null)return;if(row.optString("type").equals("folder")){LinearLayout box=sheet(row.optString("name"));for(int i=0;i<files.length();i++){org.json.JSONObject f=files.optJSONObject(i);box.addView(ui.item("files",f.optString("relative"),fileSize(f.optLong("size")),null,()->viewStageFile(row.optString("id"),f.optString("relative"))));}if(files.length()==0)box.addView(ui.text(Language.t("这是一个空文件夹"),14,Ui.MUTED));}else if(files.length()>0)viewStageFile(row.optString("id"),files.optJSONObject(0).optString("relative"));}
  private void viewStageFile(String id,String relative) {
    try {
      StagingFiles staging = link().staging;
      if (!staging.file(id, relative).isFile()) throw new java.io.IOException(Language.t("暂存文件不存在"));
      android.net.Uri uri = staging.uri(id, relative);
      String mime = getContentResolver().getType(uri);
      startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime == null ? "application/octet-stream" : mime)
          .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    } catch (ActivityNotFoundException e) {
      showOperationError("没有可打开此文件的应用，可以先保存到手机");
    } catch (Exception e) {
      showOperationError(e.getMessage());
    }
  }
  private void saveStage(org.json.JSONObject row){savingStage=row.optString("id");if(row.optString("type").equals("folder"))startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),43);else{String name=row.optString("name");String ext=android.webkit.MimeTypeMap.getFileExtensionFromUrl(name),mime=android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase(java.util.Locale.ROOT));startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime==null?"application/octet-stream":mime).putExtra(Intent.EXTRA_TITLE,name),42);}}
  private void chooseShareDevices(java.util.List<android.net.Uri> uris){
    if(!alive||isFinishing())return;pendingShareUris=new java.util.ArrayList<>(uris);LinkService service=LinkService.instance;
    if(service==null){main.postDelayed(()->chooseShareDevices(uris),500);return;}
    LinearLayout box=sheet(Language.t("发送文件到设备"));TextView progress=ui.text(uris.size()+Language.t(" 个文件 · 接收到对方暂存区"),14,Ui.MUTED);box.addView(progress);
    Dialog dialog=(Dialog)box.getTag();shareDialog=dialog;String requestId=java.util.UUID.randomUUID().toString();java.util.concurrent.atomic.AtomicBoolean busy=new java.util.concurrent.atomic.AtomicBoolean();List<View> choices=new ArrayList<>();
    Runnable reset=()->{if(!dialog.isShowing())return;busy.set(false);for(View item:choices){item.setEnabled(true);item.setAlpha(1f);}};
    dialog.setOnDismissListener(d->{sheets.remove(dialog);if(shareDialog==dialog){shareDialog=null;if(!isChangingConfigurations())pendingShareUris=null;}});
    boolean any=false;
    for(Wire peer:service.peers.values()){
      if(!peer.connected)continue;any=true;View item=ui.item(peer.info.optString("platform").equals("android")?"monitor":"laptop",peer.info.optString("name",Language.t("设备")),Language.t("在线 · 点击发送"),null,()->{
        if(!dialog.isShowing()||!busy.compareAndSet(false,true))return;
        for(View choice:choices){choice.setEnabled(false);choice.setAlpha(.5f);}progress.setText(Language.t("正在检查设备授权…"));
        actions.execute(()->{
          try{
            if(!dialog.isShowing())return;JSONObject report=peer.request("permission-status",obj());service.peerAccess.put(peer.id,report);
            main.post(()->{
              if(!alive||!dialog.isShowing())return;
              if(!PeerAccess.allowed(report,"clipboard")){
                progress.setText(Language.t("需要对方允许剪贴板文件共享"));reset.run();
                new AlertDialog.Builder(this).setTitle(Language.t("需要设备授权")).setMessage(Language.t("请在「")+peer.info.optString("name")+Language.t("」上允许剪贴板文件共享。"))
                    .setNegativeButton(Language.t("取消"),null).setPositiveButton(Language.t("发起授权"),(d,w)->run(()->{peer.request("permission-request",obj("permissions",new JSONArray().put("clipboard")));main.post(()->toast(Language.t("已发起授权，请在对方设备确认后再次选择")));})).show();return;
              }
              pendingShareUris=null;dialog.dismiss();Intent keep=new Intent(this,LinkService.class);ClipData clips=ClipData.newRawUri(Language.t("LanLink 文件分享"),uris.get(0));for(int n=1;n<uris.size();n++)clips.addItem(new ClipData.Item(uris.get(n)));keep.setClipData(clips);keep.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);startForegroundService(keep);
              service.jobs.execute(()->{try{service.staging.share(peer,uris,requestId);main.post(()->{if(alive){toast(Language.t("已开始发送，可在文件暂存区查看结果"));if(page.equals("center"))refreshCenter();}});}catch(Exception failure){main.post(()->{if(alive){showOperationError(failure.getMessage());if(page.equals("center"))refreshCenter();}});}});
              toast(Language.t("正在准备发送文件"));page="center";centerSelection="files";renderPage();
            });
          }catch(Exception failure){main.post(()->{if(dialog.isShowing()){progress.setText(Language.t("无法发送：")+displayError(failure.getMessage()));reset.run();}});}
        });
      });
      choices.add(item);box.addView(item);
    }
    if(!any)box.addView(ui.text(Language.t("暂无在线设备。请打开对方 LanLink，并保持同一网络。"),14,Ui.MUTED));
    View refresh=ui.button(Language.t("刷新设备"),false,()->{if(busy.get())return;dialog.dismiss();chooseShareDevices(uris);});choices.add(refresh);box.addView(refresh);
  }
  private void manualClipboard(boolean upload){run(()->{if(upload)link().publishClipboard();else link().groupClipboard.downloadNow();main.post(()->toast(upload?Language.t("剪贴板已上传到组"):Language.t("组剪贴板已同步到本机")));});}
  private void clipboardSettingsCard(){
    ui.gap(layout,16);LinearLayout card=ui.card();card.addView(ui.title(Language.t("共享剪贴板"),17));ui.gap(card,12);
    for(String key:new String[]{"upload","download","shortcuts"}){
      if(key.equals("shortcuts") && getSharedPreferences("identity",0).getBoolean("clipboard_upload",true) && getSharedPreferences("identity",0).getBoolean("clipboard_download",true))continue;
      String title=key.equals("upload")?Language.t("允许自动上传剪贴板信息到组"):key.equals("download")?Language.t("允许自动获取组剪贴板到本机"):Language.t("在首页显示快捷同步剪贴板按钮");
      LinearLayout row=ui.row();TextView label=ui.text(title,13,Ui.INK);row.addView(label,new LinearLayout.LayoutParams(0,-2,1));Switch toggle=new Switch(this);toggle.setContentDescription(title);toggle.setChecked(getSharedPreferences("identity",0).getBoolean("clipboard_"+key,!key.equals("shortcuts")));toggle.setThumbTintList(new android.content.res.ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},new int[]{Ui.PURPLE,Ui.THUMB}));toggle.setTrackTintList(new android.content.res.ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},new int[]{Ui.LILAC,Ui.LINE}));row.addView(toggle);card.addView(row);
      boolean upload=key.equals("upload");if(!key.equals("shortcuts") && !toggle.isChecked()){ui.gap(card,8);Button manual=ui.button(upload?Language.t("上传"):Language.t("下载"),false,()->manualClipboard(upload));manual.setContentDescription(upload?Language.t("上传剪贴板"):Language.t("下载剪贴板"));manual.setTextSize(12);manual.setMinWidth(0);manual.setMinimumWidth(0);manual.setPadding(ui.dp(10),ui.dp(8),ui.dp(10),ui.dp(8));LinearLayout.LayoutParams compact=new LinearLayout.LayoutParams(-2,-2);compact.setMargins(ui.dp(8),0,0,0);row.addView(manual,compact);}
      toggle.setOnCheckedChangeListener((button,on)->{getSharedPreferences("identity",0).edit().putBoolean("clipboard_"+key,on).apply();renderPage();});ui.gap(card,12);
    }
    LinkService service=LinkService.instance;card.addView(ui.text(service==null?Language.t("服务正在启动"):Language.t(service.groupClipboard.capability),12,Ui.MUTED));layout.addView(card);
  }
  private String clipboardHistoryKey(){LinkService service=LinkService.instance;if(service==null)return "starting";org.json.JSONArray list=service.groupClipboard.history();StringBuilder key=new StringBuilder();for(int i=0;i<list.length();i++)key.append(list.optJSONObject(i).optString("id")).append(';');return key.toString();}
  private void clipboardPage(){
    LinkService service=LinkService.instance;
    JSONArray records=service==null?new JSONArray():service.groupClipboard.history();
    clipboardHistorySignature=clipboardHistoryKey();
    clipboardHistory(records,service==null?"":service.deviceId);
  }

  void clipboardHistory(JSONArray records, String localId) {
    Set<String> names=new TreeSet<>();
    for(int i=0;i<records.length();i++)names.add(records.optJSONObject(i).optString("name"));
    chatHeader(false,names);latestChat();
    if(records.length()==0)layout.addView(ui.emptyState("clipboard",Language.t("暂无同步记录，复制文字后将在这里出现。"),tabletLayout?260:200));
    List<JSONObject> ordered=new ArrayList<>();
    for(int i=0;i<records.length();i++)ordered.add(records.optJSONObject(i));
    ordered.sort(Comparator.comparingLong(r->r.optLong("at")));
    for(JSONObject record:ordered){
      String id=record.optString("id"),source=record.optString("source"),name=record.optString("name");
      if(!clipFilter.isEmpty()&&!clipFilter.equals(name))continue;
      boolean mine=source.equals(localId);
      LinearLayout body=messageBubble(mine,mine?Language.t("本机"):name,source,record.optLong("at"));
      String value=record.optString("text");
      TextView text=ui.text(value.substring(0,Math.min(value.length(),2000)),15,
          value.startsWith("https://")||value.startsWith("http://")?Ui.PURPLE:Ui.INK);
      marquee(text);body.addView(text,new LinearLayout.LayoutParams(-1,-2));
      if(value.length()>2000)body.addView(ui.text(Language.t("长文本预览 · 复制可获取完整内容"),12,Ui.MUTED));
      Button copy=chatButton("复制",false,()->{});
      copy.setOnClickListener(v->run(()->{
        link().groupClipboard.copy(id);
        main.post(()->{
          copy.setText("✓ "+Language.t("已复制"));copy.setTextColor(Ui.GREEN);
          copy.postDelayed(()->{copy.setText(Language.t("复制"));copy.setTextColor(Ui.PURPLE);},1500);
          toast(Language.t("已复制到本机剪贴板"));
        });
      }));
      LinearLayout.LayoutParams button=new LinearLayout.LayoutParams(-2,-2);button.gravity=Gravity.END;
      body.addView(copy,button);
    }
    settingsFooter();
  }
  private void showClipboard() {
    LinearLayout box = sheet(Language.t("本机内容"));
    box.addView(ui.text(Language.t("自动同步可在设置的「共享剪贴板」中开关；允许哪些设备访问本机内容，可在「组设备授权管理」中调整。手动共享的内容将发送给已授权的同组设备。"), 13, Ui.MUTED));
    ui.gap(box, 16);
    box.addView(ui.button(Language.t("打开共享设置"), false, () -> { ((Dialog) box.getTag()).dismiss(); page = "settings"; renderPage(); }));
    ui.gap(box, 12);
    EditText shared = ui.edit(Language.t("输入要共享的文本"));
    shared.setSingleLine(false);
    shared.setMinLines(3);
    box.addView(shared);
    ui.gap(box, 12);
    box.addView(
        ui.button(
            Language.t("共享文本"),
            true,
            () -> {
              String value = shared.getText().toString();
              run(
                  () -> {
                    link().publishText(value);
                    main.post(() -> toast(Language.t("文本已共享")));
                  });
            }));
    ui.gap(box, 10);
    box.addView(
        ui.button(
            Language.t("共享当前剪贴板"),
            false,
            () ->
                run(
                    () -> {
                      link().publishClipboard();
                      main.post(() -> toast(Language.t("剪贴板已共享")));
                    })));
    ui.gap(box, 10);
    box.addView(
        ui.button(
            Language.t("接收共享内容"),
            false,
            () ->
                run(
                    () -> {
                      link().receiveCurrent();
                      main.post(() -> toast(Language.t("已接收到剪贴板")));
                    })));
  }

  private void openAdbSettings() {
    try {
      startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
    } catch (ActivityNotFoundException e) {
      startActivity(new Intent(Settings.ACTION_SETTINGS));
    }
  }

  private void showInputSetup() {
    LinearLayout box = sheet(Language.t("ADB / Root 输入"));
    box.addView(ui.text(Language.t("在电脑端打开「安卓授权」，选择本机。首次允许 USB 调试时勾选始终允许此电脑；绑定会保存，连接可用时自动恢复。"), 14, Ui.MUTED));
    ui.gap(box, 14);
    box.addView(
        ui.text(Language.t("应用重启后助手会自动重连。非 Root 手机重启后，需已信任的 USB 或无线调试连接可用；不会使用无障碍或专用输入法接管输入。"), 13, Ui.MUTED));
    ui.gap(box, 16);
    box.addView(ui.button(Language.t("打开开发者选项"), true, this::openAdbSettings));
    ui.gap(box, 10);
    box.addView(
        ui.button(
            LinkService.instance != null && LinkService.instance.rootActive()
                ? Language.t("已 Root 授权 · 关闭 Root 模式")
                : Language.t("开启 Root 模式"),
            false,
            this::toggleRootMode));
  }

  private void toggleRootMode() {
    if (LinkService.instance != null) selectPermissionMode(!LinkService.instance.rootEnabled());
  }

  private void requestScreen() {
    if (LinkService.instance != null && LinkService.instance.privilegedScreenReady()) {
      LinkService.instance.setAllowed("screen", true);
      toast(Language.t("ADB / Root 串流已就绪，收到屏幕请求时自动开始"));
      return;
    }
    MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
    Intent request =
        Build.VERSION.SDK_INT >= 34
            ? manager.createScreenCaptureIntent(
                android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
            : manager.createScreenCaptureIntent();
    startActivityForResult(request, 10);
  }

  private void showAdvanced() {
    LinearLayout box = sheet(Language.t("高级设置"));
    box.addView(ui.text(Language.t("同组设备通常会自动连接；自动发现不可用时可输入电脑的局域网 IP。"), 13, Ui.MUTED));
    ui.gap(box, 16);
    EditText address = ui.edit(Language.t("例如 192.168.1.10"));
    address.setInputType(
        android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
    box.addView(address);
    ui.gap(box, 10);
    box.addView(
        ui.button(
            Language.t("连接设备"),
            true,
            () -> {
              String value = address.getText().toString().trim();
              if (value.isEmpty()) {
                address.setError(Language.t("请输入 IP 地址"));
                return;
              }
              run(() -> link().connect(value, 45831));
            }));
    ui.gap(box, 24);
    box.addView(ui.title(Language.t("ADB / Root 输入助手"), 16));
    ui.gap(box, 8);
    box.addView(ui.text(Language.t("支持系统键鼠注入。电脑端完成首次 ADB 授权后保存绑定，助手可自动重连；手机重启后需已信任的调试连接可用。"), 13, Ui.MUTED));
    ui.gap(box, 8);
    box.addView(ui.text(Language.t("没有 Root / ADB 时仍可查看已授权的屏幕，无法操作手机。"), 13, Ui.MUTED));
    ui.gap(box, 14);
    box.addView(
        ui.button(
            Language.t("显示 ADB 启动命令"),
            false,
            () ->
                run(
                    () -> {
                      String command = "adb shell \"" + link().shell.command() + "\"";
                      main.post(
                          () ->
                              new AlertDialog.Builder(this)
                                  .setTitle(Language.t("在已授权 ADB 的电脑执行"))
                                  .setMessage(command + Language.t("\n\n保持命令运行。服务重启后需使用新命令。"))
                                  .setPositiveButton(
                                      Language.t("复制命令"),
                                      (d, w) ->
                                          ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                                              .setPrimaryClip(
                                                  ClipData.newPlainText("ADB command", command)))
                                  .setNegativeButton(Language.t("关闭"), null)
                                  .show());
                    })));
    ui.gap(box, 10);
    box.addView(
        ui.button(
            LinkService.instance != null && LinkService.instance.rootActive()
                ? Language.t("已 Root 授权 · 关闭 Root 模式")
                : Language.t("开启 Root 模式"),
            false,
            this::toggleRootMode));
  }

  private void refreshPermissionNotice(LinkService s) {
    if (s != null) s.clearResolvedPermissionNotice();
    PermissionNotice.Request request =
        s == null ? null : s.permissionNotice.peek(System.currentTimeMillis());
    if (request == null || (s != null && s.consent.peek() != null)) {
      closePermissionDialog();
    } else if (resumed && alive && !isFinishing()) {
      showPermissionHelp();
    }
    String sig =
        request == null ? "none" : request.peer + request.needs.toString() + request.created;
    String controlled = s == null ? null : s.controlledBy();
    String channel = s == null ? "" : s.incomingInputTransport();
    sig += "|" + controlled + "|" + channel;
    if (sig.equals(noticeSignature)) return;
    noticeSignature = sig;
    noticeBox.removeAllViews();
    LinearLayout.LayoutParams noticeParams = new LinearLayout.LayoutParams(-1, -2);
    noticeParams.bottomMargin = controlled == null ? 0 : -ui.dp(14);
    noticeBox.setLayoutParams(noticeParams);
    if (controlled != null) {
      LinearLayout activeBanner = ui.row();
      activeBanner.setPadding(ui.dp(16), ui.dp(12), ui.dp(12), ui.dp(28));
      activeBanner.setBackground(ui.shape(Ui.LILAC,20));
      LinearLayout.LayoutParams bannerParams=new LinearLayout.LayoutParams(-1,-2);bannerParams.setMargins(0,ui.dp(8),0,0);activeBanner.setLayoutParams(bannerParams);
      LinearLayout labels = ui.column();
      TextView controlledText=ui.title(Language.t("● 正在被控制 / 共享屏幕"),14);controlledText.setTextColor(Ui.PURPLE);labels.addView(controlledText);
      ui.gap(labels, 5);
      TextView deviceName=ui.text(channel.isEmpty() ? controlled : controlled + " · " + Language.t("网络"),12,Ui.MUTED);
      deviceName.setSingleLine(true);
      deviceName.setEllipsize(android.text.TextUtils.TruncateAt.END);
      labels.addView(deviceName);
      LinearLayout.LayoutParams labelParams=new LinearLayout.LayoutParams(0,-2,1);
      labelParams.rightMargin=ui.dp(12);
      activeBanner.addView(labels,labelParams);
      Button stopButton=ui.button(
              Language.t("中止任务"),
              false,
              () -> {
                s.stopInbound();
                update();
              });
      stopButton.setTextSize(13);
      stopButton.setBackground(ui.touch(Ui.LILAC,14));
      activeBanner.addView(stopButton,new LinearLayout.LayoutParams(-2,ui.dp(48)));
      noticeBox.addView(activeBanner);
    }
    if (request == null) {
      if (s != null) s.cancelPermissionNotifications();
      return;
    }
  }

  private void closePermissionDialog() {
    Dialog previous = permissionDialog;
    permissionDialog = null;
    permissionDialogKey = "";
    if (previous != null) previous.dismiss();
  }

  private void showPermissionHelp() {
    if (!alive || !resumed || isFinishing()) return;
    LinkService s = LinkService.instance;
    PermissionNotice.Request request =
        s == null ? null : s.permissionNotice.peek(System.currentTimeMillis());
    if (request == null) {
      showOperationError("请求已结束，请让对方重新发起");
      return;
    }
    if (s.consent.peek() != null) {
      closePermissionDialog();
      if (page.equals("settings")) {
        int state = s != null && s.rootActive() ? 2 : s != null && s.rootEnabled() ? 1 : 0;
        if (rootUiState != state) {
          renderPage();
          return;
        }
      }
      if(page.equals("clipboard") && !clipboardHistorySignature.equals(clipboardHistoryKey())){renderPage();return;}
    refreshConsent(s);
      return;
    }
    String key = request.peer + "/" + request.needs.toString() + (request.explicit ? "/"+request.created : "");
    if (permissionDialog != null && key.equals(permissionDialogKey)) {
      refreshPermissionRows();
      return;
    }
    closePermissionDialog();
    LinearLayout box = sheet(request.needs.contains("adb") ? s.adbRevoked()?Language.t("恢复 ADB 授权"):Language.t("ADB 授权") : Language.t("开启协作权限"));
    Dialog dialog = (Dialog) box.getTag();
    permissionDialog = dialog;
    permissionDialogKey = key;
    View scroll = (View) box.getParent();
    scroll.setBackground(ui.shape(Ui.BG, 28));
    scroll.setClipToOutline(true);
    dialog.setCanceledOnTouchOutside(false);
    Window window = dialog.getWindow();
    if (window != null) {
      window.setGravity(Gravity.CENTER);
      window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
      window.setDimAmount(.32f);
      int width = Math.min(ui.dp(440), getResources().getDisplayMetrics().widthPixels - ui.dp(40));
      window.setLayout(width, -2);
      box.post(
          () -> {
            if (dialog.isShowing())
              window.setLayout(
                  width,
                  Math.min(
                      box.getHeight(),
                      (int) (getResources().getDisplayMetrics().heightPixels * .8f)));
          });
    }
    dialog.setOnDismissListener(
        d -> {
          sheets.remove(dialog);
          if (permissionDialog != dialog) return;
          permissionDialog = null;
          permissionDialogKey = "";
          PermissionNotice.Request current = s.permissionNotice.peek(System.currentTimeMillis());
          if (alive
              && !isChangingConfigurations()
              && current != null
              && current == request) s.dismissPermissionNotice();
        });
    box.addView(ui.title(request.name + Language.t(" 请求协作"), 16));
    ui.gap(box, 8);
    if (request.explicit) {
      box.addView(ui.text(Language.t("来自 ") + request.name + Language.t(" 的权限设置请求"), 14, Ui.INK));
      for (String need : request.needs)
        if (Arrays.asList(PermissionPolicy.VISIBLE).contains(need)) box.addView(ui.text(Language.t(PermissionPolicy.label(need)),14,Ui.INK));
      box.addView(ui.button(Language.t("开启本机权限并允许请求设备"), true, () -> run(() -> {
        if (s.permissionNotice.peek(System.currentTimeMillis()) != request) throw new java.io.IOException("请求已结束，请重新打开权限引导");
        for (String need : request.needs) if (Arrays.asList(PermissionPolicy.VISIBLE).contains(need)) {
          s.setAllowed(need, true);
          if (!request.peer.equals(s.deviceId)) s.setDevicePermission(request.peer, need, true);
        }
        main.post(this::update);
      })));
      ui.gap(box, 12);
    }
    if(!request.needs.contains("adb"))box.addView(ui.text(Language.t("开启所需权限后即可协作，已开启的项目会显示「已授权」。"), 14, Ui.MUTED));
    ui.gap(box, 18);
    if (request.needs.contains("adb")) {
      box.addView(ui.title(Language.t("允许电脑配置 ADB"), 18));
      ui.gap(box, 12);
      box.addView(ui.text(s.adbRevoked()?Language.t("你之前解除了本应用的 ADB 授权。允许后，已信任的电脑可通过数据线恢复键鼠与屏幕串流。设备控制权限仍由你单独决定。"):Language.t("本机尚未完成 ADB 授权。允许后，请连接电脑数据线，在电脑连接引导中完成配置。设备控制权限仍由你单独决定。"),14,Ui.MUTED));
      ui.gap(box, 18);
      box.addView(ui.button(Language.t("允许 ADB 授权"),true,()->{s.enableAdbAuthorization();s.dismissPermissionNotice();closePermissionDialog();update();}));
      ui.gap(box,10);
      box.addView(ui.button(Language.t("使用 Shizuku 授权"),false,()->{closePermissionDialog();showShizukuAuthorization();}));
      ui.gap(box,10);
      box.addView(ui.button(Language.t("暂不允许"),false,dialog::dismiss));
      return;
    } else if (s.rootEnabled() && (request.needs.contains("input") || request.needs.contains("screen"))
        && !request.needs.contains("consent")) {
      box.addView(ui.text(Language.t("Root 助手或系统操作暂不可用，请确认 Root 管理器仍允许 LanLink。"), 14, Ui.MUTED));
      if (s.shell.lastInputError != null)
        box.addView(ui.text(s.shell.lastInputError, 13, Ui.MUTED));
      box.addView(
          ui.button(
              Language.t("通过 Root 恢复权限"),
              true,
              () ->
                  run(
                      () -> {
                        s.setRootMode(true);
                        main.post(this::update);
                      })));
    } else {
      if (request.needs.contains("input")) {
        box.addView(
            ui.title(
                s.shell.ready() && s.shell.lastInputError == null
                    ? Language.t("Root / ADB 增强输入 · 已授权")
                    : Language.t("需要开启系统输入权限"),
                15));
        if (s.shell.lastInputError != null)
          box.addView(ui.text(s.shell.lastInputError, 13, Ui.MUTED));
        box.addView(ui.text(Language.t("在电脑端完成一次 ADB 键鼠授权并记住此电脑。应用重启后助手会重连；手机重启后需已信任的调试连接可用。"), 13, Ui.MUTED));
        ui.gap(box, 12);
        permissionAction(
            box,
            Language.t("允许远程输入"),
            () -> s.allowed("input"),
            () -> {
              s.setAllowed("input", true);
              update();
            });
        permissionAction(
            box,
            Language.t("打开开发者选项"),
            () -> s.shell.ready() && s.shell.lastInputError == null,
            this::openAdbSettings);
      }
      if (request.needs.contains("screen")) {
        ui.gap(box, 16);
        box.addView(ui.text(Language.t("ADB 助手就绪时直接串流；未连接助手时可使用系统屏幕共享。"), 13, Ui.MUTED));
        permissionAction(
            box, Language.t("授权本次屏幕共享"), () -> s.allowed("screen") && s.screenReady(), this::requestScreen);
      }
      if (request.needs.contains("clipboard"))
        permissionAction(
            box,
            Language.t("允许剪贴板与文件共享"),
            () -> s.allowed("clipboard"),
            () -> {
              s.setAllowed("clipboard", true);
              update();
            });
    }
    ui.gap(box, 12);
    box.addView(ui.text(Language.t("权限就绪后，等待中的远程窗口会自动重试。"), 12, Ui.MUTED));
    ui.gap(box, 16);
    box.addView(
        ui.button(
            Language.t("完成设置"),
            false,
            () -> {
              boolean ready =
                  (!request.needs.contains("input")
                          || s.allowed("input")
                              && s.capabilities().optBoolean("input")
                              && s.shell.lastInputError == null)
                      && (!request.needs.contains("screen")
                          || s.allowed("screen") && s.screenReady())
                      && (!request.needs.contains("clipboard") || s.allowed("clipboard"));
              if (request.explicit) for (String need : request.needs)
                if (Arrays.asList(PermissionPolicy.VISIBLE).contains(need) && !request.peer.equals(s.deviceId)) ready &= s.consent.allowed(request.peer, need);
              if (!ready) {
                toast(Language.t("仍有权限未开启，请完成上方设置"));
                return;
              }
              s.dismissPermissionNotice();
              ((Dialog) box.getTag()).dismiss();
              update();
            }));
    ui.gap(box, 10);
    box.addView(ui.button(Language.t("暂不设置"), false, dialog::dismiss));
    refreshPermissionRows();
  }

  private void permissionAction(
      LinearLayout box, String title, java.util.function.BooleanSupplier granted, Runnable action) {
    Button b = ui.button(title, true, action);
    b.setTag(box.getTag());
    permissionRows.put(b, granted);
    permissionTitles.put(b, title);
    ui.gap(box, 12);
    box.addView(b);
  }

  private void refreshPermissionRows() {
    for (Button b : new ArrayList<>(permissionRows.keySet())) {
      if (!((Dialog) b.getTag()).isShowing()) {
        permissionRows.remove(b);
        permissionTitles.remove(b);
        continue;
      }
      boolean granted = permissionRows.get(b).getAsBoolean();
      b.setText(permissionTitles.get(b) + (granted ? Language.t(" · 已授权") : ""));
      b.setEnabled(!granted);
      b.setTextColor(granted ? Ui.GREEN : Ui.dark ? 0xff141b27 : Color.WHITE);
      b.setBackground(ui.touch(granted ? Ui.MINT : Ui.PURPLE, 16));
    }
  }

  private void refreshConsent(LinkService service) {
    if (service == null || service.consent == null) return;
    DeviceConsent.Request request = service.consent.peek();
    if (consentDialog != null && (request == null || !request.requestId.equals(consentRequestId))) {
      consentDialog.dismiss();
      consentDialog = null;
    }
    if (request == null || consentDialog != null || !resumed) return;
    consentRequestId = request.requestId;
    LinearLayout box = sheet(Language.t("设备授权确认"));
    Dialog dialog = (Dialog) box.getTag();
    consentDialog = dialog;
    box.addView(ui.text(request.name + Language.t(" 希望控制这台手机。仅修改下方列出的权限。"), 15, Ui.INK));
    Map<String, CheckBox> choices = new LinkedHashMap<>();
    LinearLayout advanced = ui.column(); advanced.setVisibility(View.VISIBLE);
    box.addView(ui.button(Language.t("高级选项"), false, () -> advanced.setVisibility(advanced.getVisibility()==View.VISIBLE?View.GONE:View.VISIBLE)));
    box.addView(advanced);
    String[] labels = {Language.t("键鼠标操作"), Language.t("屏幕共享"), Language.t("剪贴板文件共享")};
    for (int i = 0; i < DeviceConsent.KEYS.length; i++) {
      if (!request.keys.contains(DeviceConsent.KEYS[i])) continue;
      CheckBox check = new CheckBox(this);
      check.setText(labels[i]);
      check.setTextColor(Ui.INK);
      check.setChecked(true);
      check.setPadding(0, ui.dp(10), 0, ui.dp(10));
      choices.put(DeviceConsent.KEYS[i], check);
      advanced.addView(check);
    }
    boolean[] decided = {false};
    ui.gap(box, 12);
    box.addView(
        ui.button(
            Language.t("同意并记住"),
            true,
            () -> {
              JSONObject permissions = new JSONObject();
              try {
                for (String key : choices.keySet())
                  permissions.put(key, choices.get(key).isChecked());
                service.decideConsent(request, true, permissions);
                decided[0] = true;
                dialog.dismiss();
                update();
                // The retried operation requests only the system permissions it actually needs.
              } catch (Exception e) {
                toast(e.getMessage());
              }
            }));
    ui.gap(box, 10);
    box.addView(ui.button(Language.t("暂不允许"), false, dialog::dismiss));
    dialog.setOnDismissListener(
        d -> {
          sheets.remove(dialog);
          if (consentDialog == dialog) consentDialog = null;
          if (!decided[0] && !isChangingConfigurations()) {
            try {
              service.decideConsent(request, false, new JSONObject());
            } catch (Exception ignored) {
            }
          }
        });
  }

  private String signature = "";

  private void update() {
    if (ui == null) return;
    if (page.equals("layout") && groupLayoutPanel != null) groupLayoutPanel.refresh();
    LinkService s = LinkService.instance;
    if (page.equals("settings") && remoteAutoLockSwitch != null) {
      syncingRemoteAutoLock = true;
      try {
        remoteAutoLockSwitch.setEnabled(s != null);
        remoteAutoLockSwitch.setChecked(s != null && s.preventRemoteAutoLock());
      } finally { syncingRemoteAutoLock = false; }
    }
    if (page.equals("settings") && !settingsSignature.equals(settingsState(s))) {
      renderPage();
      return;
    }
    if(page.equals("clipboard") && !clipboardHistorySignature.equals(clipboardHistoryKey())){renderPage();return;}
    if(page.equals("center")&&!centerSignature.equals(centerKey()))refreshCenter();
    refreshConsent(s);
    refreshPermissionRows();
    if(status!=null)status.setText(s == null ? Language.t("服务正在启动…") : Language.t(s.status));
    if (mode != null) {
      String inputStatus = localInputReady(s)
          ? Language.t("输入助手已连接 · ADB / Root") : Language.t("输入助手待连接 · 可在电脑端恢复");
      mode.setText(inputStatus);
    }
    if (s != null) {
      if (s.backgroundRecovery != null) s.backgroundRecovery.foreground(resumed);
      s.uiVisible = resumed && pairDialog == null && viewer == null;
    }
    updateDevices(s);
    refreshPermissionNotice(s);
    refreshBackgroundGuide(s);
  }

  private void refreshBackgroundGuide(LinkService service) {
    if (service == null || service.backgroundRecovery == null) return;
    if ("permissions".equals(page)) {
      for (Map.Entry<String,TextView> entry:peerKeepAliveRows.entrySet()) {
        TextView row=entry.getValue();
        row.setText(peerKeepAlive(service,entry.getKey(),String.valueOf(row.getTag())));
      }
    }
    if (backgroundGuideStatus != null) {
      backgroundGuideStatus.setText(backgroundStatus());
      syncKeepAlive(service);
    }
    if (!resumed || !alive || isFinishing() || !hasWindowFocus() || backgroundGuide != null
        || permissionDialog != null || consentDialog != null || pairDialog != null || viewer != null
        || !sheets.isEmpty() || service.consent.peek() != null
        || service.permissionNotice.peek(System.currentTimeMillis()) != null) return;
    JSONObject pending = service.backgroundRecovery.pendingGuide();
    if (pending != null) showBackgroundGuide(pending);
  }

  private String peerKeepAlive(LinkService service,String id,String platform) {
    Wire peer=service.peers.get(id);
    if (peer!=null && peer.info!=null) platform=peer.info.optString("platform",platform);
    return Language.t(KeepAlive.peerStatus(platform,peer!=null && peer.connected?service.peerAccess.get(id):null));
  }

  private String keepAliveStatus(LinkService service) {
    return KeepAlivePolicy.status("android",service==null || service.keepAlive==null?null:service.keepAlive.localChecks());
  }

  private void syncKeepAlive(LinkService service) {
    if (service.keepAlive==null) return;
    syncingKeepAlive=true;
    try {
      for (Map.Entry<String,Switch> entry:keepAliveSwitches.entrySet()) {
        String key=entry.getKey();
        Switch toggle=entry.getValue();
        toggle.setEnabled(KeepAlive.ENABLED.equals(key) || service.keepAlive.choice(KeepAlive.ENABLED));
        toggle.setChecked(service.keepAlive.choice(key));
      }
    } finally { syncingKeepAlive=false; }
  }

  private void keepAliveSwitch(LinearLayout box,String key,String label) {
    LinearLayout row=ui.row();
    row.addView(ui.text(label,14,Ui.INK),new LinearLayout.LayoutParams(0,-2,1));
    Switch toggle=new Switch(this);
    toggle.setContentDescription(label);
    keepAliveSwitches.put(key,toggle);
    toggle.setOnCheckedChangeListener((button,on)->{
      LinkService s=LinkService.instance;
      if (syncingKeepAlive || s==null || s.keepAlive==null) return;
      s.keepAlive.change(key,on);
      syncKeepAlive(s);
      if (backgroundGuideStatus!=null) backgroundGuideStatus.setText(backgroundStatus());
    });
    row.addView(toggle);
    box.addView(row);
  }

  private String backgroundStatus() {
    LinkService s=LinkService.instance;
    if (s==null || s.keepAlive==null) return Language.t("服务正在启动…");
    Map<String,Boolean> checks=s.keepAlive.localChecks();
    StringBuilder status=new StringBuilder(Language.t(KeepAlivePolicy.status("android",checks)));
    for (String key:PermissionPolicy.KEEP_ALIVE) {
      if ("enabled".equals(key)) continue;
      boolean ready=Boolean.TRUE.equals(checks.get(key));
      String label;
      switch(key){
        case "foreground": label="前台服务"; break;
        case "notification": label="常驻通知"; break;
        case "battery": label="省电白名单"; break;
        case "background": label="后台运行无限制"; break;
        case "recovery": label="异常退出自动恢复"; break;
        case "channel": label=ready?"授权通道已连接":"等待授权通道连接"; break;
        default: continue;
      }
      status.append(ready?"\n✓  ":"\n○  ").append(Language.t(label));
    }
    return status.toString();
  }

  private void showBackgroundGuide(JSONObject recovery) {
    if (!alive || isFinishing() || backgroundGuide != null) return;
    LinkService service = LinkService.instance;
    if (recovery == null && service != null && service.backgroundRecovery != null)
      recovery = service.backgroundRecovery.pendingGuide();
    LinearLayout box = sheet(Language.t("增强保活"));
    Dialog dialog = (Dialog) box.getTag();
    backgroundGuide = dialog;
    dialog.setCanceledOnTouchOutside(false);
    dialog.setOnDismissListener(ignored -> {
      sheets.remove(dialog);
      if (backgroundGuide == dialog) { backgroundGuide = null; backgroundGuideStatus = null; keepAliveSwitches.clear(); }
    });
    if (recovery != null) {
      String message;
      switch (recovery.optString("reason")) {
        case "restricted": message = "上次 LanLink 停止时，系统限制了后台运行。请按下方说明将电池使用设为「不受限制」。"; break;
        case "low-memory": message = "系统因内存不足停止了后台运行的 LanLink。你可以在下方检查电池和后台运行限制。"; break;
        default: message = "LanLink 上次在后台意外停止，系统未提供明确原因。请按下方说明检查电池和后台运行限制。";
      }
      box.addView(ui.text(Language.t(message), 14, Ui.INK));
      ui.gap(box, 14);
    }
    if (service!=null && service.keepAlive!=null) {
      keepAliveSwitch(box,KeepAlive.ENABLED,Language.t("增强保活"));
      keepAliveSwitch(box,KeepAlive.RECOVERY,Language.t("异常退出自动恢复"));
      syncKeepAlive(service);
      box.addView(ui.text(Language.t("系统回收后尝试恢复协作服务。主动停止后不会自动重启，也不会恢复控制或录屏会话。"),12,Ui.MUTED));
      ui.gap(box,12);
    }
    box.addView(ui.title(Build.MANUFACTURER + " · " + Build.MODEL, 16));
    ui.gap(box, 10);
    box.addView(ui.text(BackgroundRecovery.guidance(), 14, Ui.MUTED));
    ui.gap(box, 16);
    backgroundGuideStatus = ui.text(backgroundStatus(), 13, Ui.MUTED);
    box.addView(backgroundGuideStatus);
    ui.gap(box, 16);
    box.addView(ui.button(Language.t("设置常驻通知"),false,()->{
      try { startActivity(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
          .putExtra(Settings.EXTRA_APP_PACKAGE,getPackageName()).putExtra(Settings.EXTRA_CHANNEL_ID,"lanlink")); }
      catch (RuntimeException unavailable) { toast(Language.t("无法打开系统设置，请手动进入 LanLink 应用信息进行设置")); }
    }));
    ui.gap(box,10);
    box.addView(ui.button(Language.t("设置电池使用限制"), true, () -> {
      if (!BackgroundRecovery.openBatterySettings(this)) toast(Language.t("无法打开系统设置，请手动进入 LanLink 应用信息进行设置"));
    }));
    ui.gap(box, 10);
    box.addView(ui.text(Language.t("设置后返回即可。系统仍可能停止后台应用。"), 12, Ui.MUTED));
    ui.gap(box, 14);
    box.addView(ui.button(Language.t("完成 / 稍后设置"), false, dialog::dismiss));
    if (recovery != null && service != null && service.backgroundRecovery != null)
      service.backgroundRecovery.guideShown(recovery.optString("id"));
  }

  protected void onSaveInstanceState(Bundle state) {
    super.onSaveInstanceState(state);
    state.putString("page", page); state.putString("popupParent", popupParent);if(pendingShareUris!=null)state.putParcelableArrayList("pendingShareUris",pendingShareUris);
    state.putString("selected", selected);state.putString("savingStage",savingStage);state.putString("centerSelection",centerSelection);
    if (pendingLogExport != null) state.putString("pendingLogExport", pendingLogExport.getName());
    state.putBoolean("incompleteLogs", incompleteLogs);
  }

  @Override
  public void onConfigurationChanged(android.content.res.Configuration configuration) {
    super.onConfigurationChanged(configuration);
    Language.refresh(this);
    updateWindowLayout();
    for (Runnable fit : new ArrayList<>(floatingLayouts.values())) main.post(fit);
    if (viewer == null) {
      if (popupDialog != null) {
        String target = page; dismissPopupPage();
        page = popupParent; renderPage(); page = target;
      }
      renderPage();
    }
    else if (viewer.getWindow() != null) {
      viewer.getWindow().setLayout(-1, -1);
      viewer.getWindow().getDecorView().requestApplyInsets();
    }
  }

  protected void onResume() {
    super.onResume();
    resumed = true;
    if(appUpdater!=null){appUpdater.attach(this);appUpdater.automatic();}
    if (Language.refresh(this)) renderPage();
    if(awaitingEdgeGlowPermission){awaitingEdgeGlowPermission=false;if(Settings.canDrawOverlays(this))getSharedPreferences("identity",0).edit().putBoolean("edge_glow",true).apply();if("settings".equals(page))renderPage();}
    if (LinkService.instance != null){
      LinkService.instance.uiVisible=true;
      LinkService.instance.groupClipboard.poll();
    }
    if (LinkService.instance != null && LinkService.instance.backgroundRecovery != null)
      LinkService.instance.backgroundRecovery.sample(true);
    update();
  }

  protected void onNewIntent(Intent i) {
    super.onNewIntent(i);
    handleIntent(i);
  }

  private void handleIntent(Intent i) {
    if (i == null) return;
    if("com.lanlink.app.FILES".equals(i.getAction()))main.postDelayed(()->{page="center";centerSelection="files";renderPage();},300);
    if ("com.lanlink.app.PERMISSIONS".equals(i.getAction()))
      main.postDelayed(this::showPermissionHelp, 300);
    if (Intent.ACTION_VIEW.equals(i.getAction())
        && i.getData() != null
        && "lanlink".equals(i.getData().getScheme())) {
      String value = i.getData().getQueryParameter("code");
      if (value != null && value.matches("[0-9]{8}"))
        showPairingDialog(value, i.getData().getQueryParameter("id"));
    }
    if (Intent.ACTION_SEND.equals(i.getAction())||Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
      java.util.ArrayList<android.net.Uri> uris=Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())?i.getParcelableArrayListExtra(Intent.EXTRA_STREAM):new java.util.ArrayList<>();if(uris==null)uris=new java.util.ArrayList<>();android.net.Uri uri=Intent.ACTION_SEND.equals(i.getAction())?i.getParcelableExtra(Intent.EXTRA_STREAM):null;if(uri!=null)uris.add(uri);if(uris.isEmpty()&&i.getClipData()!=null)for(int n=0;n<i.getClipData().getItemCount();n++)if(i.getClipData().getItemAt(n).getUri()!=null)uris.add(i.getClipData().getItemAt(n).getUri());
      if(!uris.isEmpty()){final java.util.List<android.net.Uri> selectedUris=new java.util.ArrayList<>(uris);main.postDelayed(()->chooseShareDevices(selectedUris),1000);}
      else {
        String value = i.getStringExtra(Intent.EXTRA_TEXT);
        if (value != null) main.postDelayed(() -> run(() -> link().publishText(value)), 1500);
      }
    }
  }

  private void openViewer(Wire p) {
    if (viewer != null) viewer.dismiss();
    try {
      link().beginViewing(p.id);
    } catch (Exception blocked) {
      toast(blocked.getMessage());
      return;
    }
    viewing = p.id;
    viewer = new Dialog(this, Ui.dialogTheme());
    final Dialog session = viewer;
    final long openedAt = System.currentTimeMillis();
    final java.util.concurrent.atomic.AtomicBoolean freshRequest =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    LinearLayout outer = ui.column();
    outer.setBackgroundColor(Ui.BG);
    LinearLayout box = ui.column();
    box.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(12));
    outer.addView(box, new LinearLayout.LayoutParams(-1, -1));
    LinearLayout title = ui.row();
    title.addView(
        ui.iconButton("back", Language.t("关闭并释放控制"), session::dismiss),
        new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    TextView name = ui.title(p.info.optString("name"), 18);
    name.setMaxLines(1);
    name.setEllipsize(android.text.TextUtils.TruncateAt.END);
    name.setPadding(ui.dp(12), 0, 0, 0);
    title.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
    box.addView(title);
    ui.gap(box, 12);
    TextView frameStatus = ui.text(Language.t("正在连接画面…"), 12, Ui.MUTED);
    box.addView(frameStatus);
    java.util.concurrent.atomic.AtomicBoolean autoControl =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    Button control = ui.button(Language.t("请求中"), false, () -> {});
    control.setTextSize(12);
    control.setOnClickListener(
        v ->
            run(
                () -> {
                  autoControl.set(true);
                  freshRequest.set(true);
                  link().control(p.id, freshRequest.get());
                  freshRequest.set(false);
                  main.post(() -> control.setText(Language.t("已控制")));
                }));
    title.addView(control, new LinearLayout.LayoutParams(ui.dp(100), ui.dp(44)));
    ui.gap(box, 12);
    image = new ImageView(this);
    image.setFocusableInTouchMode(true);
    boolean phone = "android".equals(p.info.optString("platform"));
    TextureView videoTexture = new TextureView(this);
    VideoViewport videoBox = new VideoViewport(this, videoTexture, image, !phone);
    final RemoteFullscreen[] fullscreen = new RemoteFullscreen[1];
    videoBox.followCursor = getPreferences(0).getBoolean("follow_remote_cursor", true);
    videoBox.setBackground(ui.shape(0xff202637, 22));
    videoBox.setClipToOutline(true);
    FrameLayout videoStage = new FrameLayout(this);
    videoStage.addView(videoBox, new FrameLayout.LayoutParams(-1, -1));
    box.addView(videoStage, new LinearLayout.LayoutParams(-1, 0, 1));
    final VideoPlayer player = new VideoPlayer(p, videoTexture, image, frameStatus);
    player.viewport = videoBox;
    if (!phone) {
      LinearLayout viewportTools = ui.row();
      viewportTools.addView(
          ui.text(Language.t("拖动画面 · 双指缩放"), 11, Ui.MUTED), new LinearLayout.LayoutParams(0, -2, 1));
      Button reset = ui.button(Language.t("复位画面"), false, videoBox::reset);
      reset.setTextSize(11);
      viewportTools.addView(reset, new LinearLayout.LayoutParams(ui.dp(100), ui.dp(40)));
      box.addView(viewportTools);
      android.widget.Switch follow = new android.widget.Switch(this);
      follow.setText(Language.t("缩放画面跟随鼠标"));
      follow.setTextSize(12);
      follow.setChecked(videoBox.followCursor);
      follow.setOnCheckedChangeListener(
          (button, checked) -> {
            videoBox.followCursor = checked;
            getPreferences(0).edit().putBoolean("follow_remote_cursor", checked).apply();
          });
      box.addView(follow);
    }
    if (phone)
      videoBox.setOnTouchListener(
          (v, e) -> {
            if (fullscreen[0] != null && fullscreen[0].isActive()) return false;
            if (!"android".equals(p.info.optString("platform"))) return true;
            LinkService s = LinkService.instance;
            if (s == null || !p.id.equals(s.active)) return true;
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_MOVE && actions.getQueue().size() > 1) return true;
            if (action == MotionEvent.ACTION_DOWN) image.requestFocus();
            if (player.width < 1 || player.height < 1) return true;
            float scale =
                Math.min(
                    (float) videoBox.getWidth() / player.width,
                    (float) videoBox.getHeight() / player.height);
            float left = (videoBox.getWidth() - player.width * scale) / 2,
                top = (videoBox.getHeight() - player.height * scale) / 2;
            if (action == MotionEvent.ACTION_DOWN
                && (e.getX() < left
                    || e.getY() < top
                    || e.getX() > videoBox.getWidth() - left
                    || e.getY() > videoBox.getHeight() - top)) return true;
            float x = Math.max(0, Math.min(1, (e.getX() - left) / (player.width * scale))),
                y = Math.max(0, Math.min(1, (e.getY() - top) / (player.height * scale)));
            run(
                () -> {
                  s.remoteInput(obj("kind", "move", "x", x, "y", y));
                  if (action == MotionEvent.ACTION_DOWN
                      || action == MotionEvent.ACTION_UP
                      || action == MotionEvent.ACTION_CANCEL)
                    s.remoteInput(
                        obj(
                            "kind",
                            "button",
                            "button",
                            0,
                            "down",
                            action == MotionEvent.ACTION_DOWN));
                });
            return true;
          });
    ui.gap(box, 12);
    java.util.function.Consumer<JSONObject> previewPointer = event -> {
      if (phone) return;
      main.post(() -> {
        LinkService service = LinkService.instance;
        if (viewer == session && alive && !player.closed && service != null && p.id.equals(service.active))
          videoBox.predict(event);
      });
    };
    final TouchpadView touchpad =
        new TouchpadView(
            this,
            event -> {
              LinkService service = link();
              previewPointer.accept(event);
              service.remoteInput(p.id, event);
            },
            error ->
                main.post(
                    () -> {
                      if (viewer == session) {
                        frameStatus.setText(displayError(error.getMessage()));
                        control.setText(Language.t("重新请求"));
                      }
                    }));
    if (!phone) box.addView(touchpad, new LinearLayout.LayoutParams(-1, 0, 0.9f));
    else {
      LinearLayout keys = ui.row();
      for (String[] key :
          new String[][] {{"back", Language.t("◁ 返回")}, {"home", Language.t("○ 主页")}, {"recents", Language.t("□ 最近任务")}})
        keys.addView(
            ui.button(
                key[1],
                false,
                () -> run(() -> link().remoteInput(obj("kind", "navigation", "action", key[0])))),
            new LinearLayout.LayoutParams(0, -2, 1));
      box.addView(keys);
    }
    final RemoteKeyboardView keyboard =
        new RemoteKeyboardView(
            this,
            new RemoteKeyboardView.Sender() {
              public void text(String text) {
                run(
                    () -> {
                      if (p.id.equals(link().active)) p.request("text", obj("text", text));
                    });
              }

              public void key(String code, boolean down) {
                run(
                    () -> {
                      if (p.id.equals(link().active))
                        link().remoteInput(obj("kind", "key", "code", code, "down", down));
                    });
              }
            });
    box.addView(keyboard, new LinearLayout.LayoutParams(1, 1));
    LinearLayout shortcuts = ui.column();
    shortcuts.setVisibility(View.GONE);
    for (String[] row :
        new String[][] {
          {"Escape", "Tab", "Enter", "Backspace"},
          {"ArrowLeft", "ArrowUp", "ArrowDown", "ArrowRight"},
          {"Ctrl+A", "Ctrl+C", "Ctrl+V", "ContextMenu"}
        }) {
      LinearLayout keys = ui.row();
      for (String code : row) {
        String label =
            code.replace("ArrowLeft", "←")
                .replace("ArrowRight", "→")
                .replace("ArrowUp", "↑")
                .replace("ArrowDown", "↓")
                .replace("Backspace", "⌫")
                .replace("Escape", "Esc")
                .replace("Enter", Language.t("回车"))
                .replace("ContextMenu", Language.t("右键"));
        Button shortcut =
            ui.button(
                label,
                false,
                () ->
                    run(
                        () -> {
                          LinkService service = link();
                          if (code.equals("ContextMenu")) {
                            service.remoteInput(obj("kind", "button", "button", 2, "down", true));
                            service.remoteInput(obj("kind", "button", "button", 2, "down", false));
                          } else if (code.equals("Ctrl+V")) service.pasteRemote();
                          else {
                            boolean modifier = code.startsWith("Ctrl+");
                            String actual = modifier ? "Key" + code.substring(5) : code,
                                mod =
                                    p.info.optString("platform").equals("darwin")
                                        ? "MetaLeft"
                                        : "ControlLeft";
                            if (modifier)
                              service.remoteInput(obj("kind", "key", "code", mod, "down", true));
                            try {
                              service.remoteInput(obj("kind", "key", "code", actual, "down", true));
                              service.remoteInput(
                                  obj("kind", "key", "code", actual, "down", false));
                            } finally {
                              if (modifier)
                                service.remoteInput(obj("kind", "key", "code", mod, "down", false));
                            }
                          }
                        }));
        LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(0, -2, 1);
        spacing.setMargins(ui.dp(3), ui.dp(3), ui.dp(3), ui.dp(3));
        keys.addView(shortcut, spacing);
      }
      shortcuts.addView(keys);
    }
    box.addView(shortcuts);
    ui.gap(box, 8);
    LinearLayout footer = ui.row();
    final boolean[] keyboardShown = {false};
    android.view.inputmethod.InputMethodManager ime =
        (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
    footer.addView(
        ui.button(
            Language.t("键盘"),
            false,
            () -> {
              shortcuts.setVisibility(View.GONE);
              keyboardShown[0] = !keyboardShown[0];
              if (keyboardShown[0]) {
                keyboard.requestFocus();
                ime.showSoftInput(
                    keyboard, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
              } else ime.hideSoftInputFromWindow(keyboard.getWindowToken(), 0);
            }),
        new LinearLayout.LayoutParams(0, -2, 1));
    footer.addView(
        ui.button(
            Language.t("功能键"),
            false,
            () -> {
              ime.hideSoftInputFromWindow(keyboard.getWindowToken(), 0);
              keyboardShown[0] = false;
              shortcuts.setVisibility(
                  shortcuts.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            }),
        new LinearLayout.LayoutParams(0, -2, 1));
    footer.addView(
        ui.button(Language.t("粘贴"), false, () -> run(() -> link().pasteRemote())),
        new LinearLayout.LayoutParams(0, -2, 1));
    footer.addView(
        ui.button(Language.t("全屏"), false, () -> { keyboardShown[0] = false; fullscreen[0].enter(); }),
        new LinearLayout.LayoutParams(0, -2, 1));
    for (int i = 0; i < footer.getChildCount(); i++) {
      LinearLayout.LayoutParams spacing =
          (LinearLayout.LayoutParams) footer.getChildAt(i).getLayoutParams();
      spacing.setMargins(ui.dp(3), 0, ui.dp(3), 0);
    }
    box.addView(footer);
    JSONObject remoteCapabilities = p.info.optJSONObject("capabilities");
    touchpad.combinedClicks = !phone && remoteCapabilities != null && remoteCapabilities.optInt("pointerClick") == 1;
    fullscreen[0] = new RemoteFullscreen(this, session, outer, box, videoStage, videoBox,
        keyboard, touchpad, remoteCapabilities != null && remoteCapabilities.optBoolean("relativeInput"),
        event -> {
          LinkService service = link();
          previewPointer.accept(event);
          try { service.remoteInput(p.id, event); }
          catch (Exception error) {
            // A failed button release must also end the lease, even under temporary queue pressure.
            if ("button".equals(event.optString("kind")) && !event.optBoolean("down")
                && p.id.equals(service.active)) service.releaseControl();
            throw error;
          }
        },
        error -> main.post(() -> {
          if (viewer == session) {
            frameStatus.setText(displayError(error.getMessage()));
            control.setText(Language.t("重新请求"));
          }
        }),
        () -> applyInsets(outer, session.getWindow()));
    frameStatus.addTextChangedListener(new android.text.TextWatcher() {
      public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
      public void onTextChanged(CharSequence s,int start,int before,int count) { fullscreen[0].connectionStatus(s); }
      public void afterTextChanged(android.text.Editable text) {}
    });
    fullscreen[0].setExitAction(session::dismiss);
    fullscreen[0].connectionStatus(frameStatus.getText());
    viewer.setContentView(outer);
    viewer.setOnDismissListener(
        d -> {
          fullscreen[0].close();
          touchpad.close();
          player.close();
          autoControl.set(false);
          viewing = null;
          if (viewer == session) viewer = null;
          if (LinkService.instance != null) {
            LinkService.instance.releaseControl();
            LinkService.instance.endViewing(p.id);
          }
        });
    viewer.show();
    viewer.getWindow().setLayout(-1, -1);
    viewer.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    applyInsets(outer, viewer.getWindow());
    if (getResources().getConfiguration().orientation
        == android.content.res.Configuration.ORIENTATION_LANDSCAPE) fullscreen[0].enter();
    player.requireControl = true;
    player.start();
    if (!phone)
      main.post(
          new Runnable() {
            JSONObject last;

            public void run() {
              if (viewer != session || !alive) return;
              LinkService service = LinkService.instance;
              if (service == null || !p.id.equals(service.active)) videoBox.displayPointer(0);
              if (service != null
                  && p.id.equals(service.active)
                  && p.id.equals(service.cursorPeer)) {
                JSONObject cursor = service.remoteCursor;
                if (cursor != null && cursor != last) {
                  last = cursor;
                  videoBox.cursor((float) cursor.optDouble("x"), (float) cursor.optDouble("y"));
                }
              }
              videoBox.postOnAnimation(this);
            }
          });
    frames.execute(
        () -> {
          while (p.id.equals(viewing) && viewer == session && alive) {
            try {
              LinkService targetService = link();
              if (p.id.equals(targetService.endedPeer) && targetService.endedAt >= openedAt) {
                player.close();
                autoControl.set(false);
                main.post(
                    () -> {
                      if (viewer == session) {
                        session.dismiss();
                        toast(Language.t("对方已结束控制"));
                      }
                    });
                return;
              }
              if (autoControl.get() && resumed && !p.id.equals(link().active)) {
                try {
                  link().control(p.id, freshRequest.get());
                  freshRequest.set(false);
                  if (viewer != session || !resumed) {
                    link().releaseControl();
                    return;
                  }
                  main.post(() -> control.setText(Language.t("已控制")));
                } catch (Exception denied) {
                  String reason = denied.getMessage() == null ? Language.t("控制连接失败") : denied.getMessage();
                  if (reason.startsWith("CONSENT_") || reason.startsWith("PERMISSION_"))
                    freshRequest.set(false);
                  if (reason.startsWith("CONSENT_DENIED:")
                      || reason.startsWith("CONTROL_ENDED:")
                      || reason.startsWith("CONTROL_CONFLICT:") && !reason.contains("上次控制请求尚未结束"))
                    autoControl.set(false);
                  main.post(
                      () -> {
                        if (viewer == session) {
                          control.setText(
                              autoControl.get()
                                  ? (reason.startsWith("CONSENT_")
                                          || reason.startsWith("PERMISSION_")
                                      ? Language.t("等待授权")
                                      : Language.t("重新连接"))
                                  : Language.t("重新请求"));
                          frameStatus.setText(displayError(reason));
                        }
                      });
                }
              }
              Thread.sleep(500);
            } catch (Exception e) {
              main.post(
                  () -> {
                    if (viewer == session)
                      frameStatus.setText(
                          e.getMessage() == null ? Language.t("画面暂不可用") : displayError(e.getMessage()));
                  });
              try {
                Thread.sleep(2000);
              } catch (InterruptedException stop) {
                return;
              }
            }
          }
        });
  }

  private void decodeQr(Bitmap bitmap) throws Exception {
    if (bitmap == null) throw new Exception(Language.t("未取得二维码图片"));
    int w = bitmap.getWidth(), h = bitmap.getHeight();
    int[] pixels = new int[w * h];
    bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
    com.google.zxing.BinaryBitmap input =
        new com.google.zxing.BinaryBitmap(
            new com.google.zxing.common.HybridBinarizer(
                new com.google.zxing.RGBLuminanceSource(w, h, pixels)));
    Map<com.google.zxing.DecodeHintType, Object> hints =
        new EnumMap<>(com.google.zxing.DecodeHintType.class);
    hints.put(com.google.zxing.DecodeHintType.TRY_HARDER, true);
    String value = new com.google.zxing.MultiFormatReader().decode(input, hints).getText();
    openPairingLink(value);
  }

  private void openPairingLink(String value) throws Exception {
    if (value == null || !value.startsWith("lanlink://pair?"))
      throw new Exception(Language.t("不是 LanLink 配对二维码"));
    android.net.Uri uri = android.net.Uri.parse(value);
    String pairing = uri.getQueryParameter("code"), id = uri.getQueryParameter("id");
    if (pairing == null
        || !pairing.matches("[0-9]{8}")
        || id == null
        || !id.matches("[a-f0-9]{32}")) throw new Exception(Language.t("请在新版设备中重新显示二维码"));
    main.post(() -> showPairingDialog(pairing, id));
  }

  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if(request==PICK_STAGE_FILES){
      if(result==RESULT_OK&&data!=null){
        Set<android.net.Uri> files=new LinkedHashSet<>();
        if(data.getData()!=null)files.add(data.getData());
        ClipData clips=data.getClipData();
        if(clips!=null)for(int i=0;i<clips.getItemCount();i++)files.add(clips.getItemAt(i).getUri());
        files.removeIf(uri->uri==null||!"content".equals(uri.getScheme()));
        if(!files.isEmpty())chooseShareDevices(new ArrayList<>(files));
      }
      return;
    }
    if (request == SAVE_LOGS) {
      File prepared = pendingLogExport;
      pendingLogExport = null;
      if (prepared == null) return;
      if (result != RESULT_OK || data == null || data.getData() == null) { prepared.delete(); return; }
      boolean incomplete = incompleteLogs;
      run(() -> {
        try (OutputStream output = getContentResolver().openOutputStream(data.getData(), "wt")) {
          if (output == null) throw new IOException(Language.t("操作失败"));
          Files.copy(prepared.toPath(), output);
        } finally { prepared.delete(); }
        main.post(() -> toast(Language.t(incomplete ? "日志已保存，部分设备的日志未能收集" : "日志已保存"), incomplete));
      });
      return;
    }
    if(request==42||request==43){String id=savingStage;savingStage=null;if(result==RESULT_OK&&data!=null&&data.getData()!=null&&id!=null)run(()->{if(request==42)link().staging.saveFile(id,data.getData());else link().staging.saveFolder(id,data.getData());main.post(()->{toast(Language.t("已保存，文件已移出暂存区"));if(page.equals("center"))refreshCenter();});});return;}
    if (request == 31 || request == 32) {
      if (result != RESULT_OK || data == null) {
        showPairingDialog(null, null);
        return;
      }
      if (request == 32) {
        try {
          openPairingLink(data.getStringExtra("pairingLink"));
        } catch (Exception e) {
          showPairingDialog(null, null);
          toast(e.getMessage());
        }
        return;
      }
    }
    if (result != RESULT_OK || data == null) return;
    if (request == 10 && LinkService.instance != null)
      try {
        LinkService.instance.startProjection(result, data);
      } catch (Exception e) {
        toast(e.getMessage());
      }
    if (request == 30) run(() -> decodeQr(data.getParcelableExtra("data")));
    if (request == 31 && data.getData() != null)
      run(
          () -> {
            ImageDecoder.Source source =
                ImageDecoder.createSource(getContentResolver(), data.getData());
            Bitmap bitmap =
                ImageDecoder.decodeBitmap(
                    source,
                    (decoder, info, s) -> {
                      decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                      int max = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                      if (max > 1600) decoder.setTargetSampleSize((max + 1599) / 1600);
                    });
            try {
              decodeQr(bitmap);
            } catch (Exception error) {
              main.post(() -> showPairingDialog(null, null));
              throw error;
            } finally {
              bitmap.recycle();
            }
          });
  }

  protected void onPause() {
    timedToast.dismiss();
    if (appUpdater != null) appUpdater.detach(this);
    super.onPause();
    resumed = false;
    if (LinkService.instance != null && LinkService.instance.backgroundRecovery != null)
      LinkService.instance.backgroundRecovery.foreground(false);
    if (LinkService.instance != null) LinkService.instance.uiVisible = false;
    if (pairDialog != null) pairDialog.dismiss();
    if (LinkService.instance != null) LinkService.instance.releaseControl();
    if (viewer != null) viewer.dismiss();
  }

  protected void onDestroy() {

    if (operationError != null) operationError.dismiss();
    alive = false;
    closePermissionDialog();
    viewing = null;
    main.removeCallbacks(refresh);
    if (viewer != null) viewer.dismiss();
    if (pairDialog != null) pairDialog.dismiss();
    dismissPopupPage();
    for (Dialog dialog : new ArrayList<>(floatingLayouts.keySet())) dialog.dismiss();
    floatingLayouts.clear();
    for (Dialog dialog : new ArrayList<>(sheets)) dialog.dismiss();
    actions.shutdownNow();
    frames.shutdownNow();
    super.onDestroy();
  }
}
