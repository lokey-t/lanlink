package com.lanlink.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.view.*;
import android.widget.*;

/** Small native design system shared by the phone's pages and sheets. */
final class Ui {
  // Shared design tokens (AGENTS.md): PURPLE is the cross-platform accent, LILAC its soft tint.
  static int BG = 0xfff7f8fb,
      INK = 0xff202c43,
      MUTED = 0xff65748b,
      PURPLE = 0xff5b6bd5,
      LILAC = 0xffeceefc,
      ACCENT_LINE = 0xffc7cdf2,
      MASTER = 0xff7b70c5,
      MINT = 0xffe3f3ed,
      GREEN = 0xff2f8566,
      AMBER = 0xff9a6e1f,
      LINE = 0xffdfe5ef,
      RED = 0xffc04a5c;
  static int CARD = Color.WHITE;
  static int THUMB = Color.WHITE;
  static boolean dark;
  static String themeMode(Context context) {
    String value = context.getSharedPreferences("identity", 0).getString("theme", "system");
    return "dark".equals(value) || "light".equals(value) ? value : "system";
  }
  static void applyTheme(android.app.Activity activity) {
    Language.initialize(activity);
    Language.refresh(activity);
    String mode = themeMode(activity);
    dark = "dark".equals(mode) || "system".equals(mode) &&
        (activity.getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    BG = dark ? 0xff141b27 : 0xfff7f8fb;
    CARD = dark ? 0xff222c3c : Color.WHITE;
    INK = dark ? 0xffe4eaf4 : 0xff202c43;
    MUTED = dark ? 0xffa8b5ca : 0xff65748b;
    PURPLE = dark ? 0xffa9b4f5 : 0xff5b6bd5;
    LILAC = dark ? 0xff2e3456 : 0xffeceefc;
    ACCENT_LINE = dark ? 0xff4a5285 : 0xffc7cdf2;
    MASTER = dark ? 0xffb3a8f0 : 0xff7b70c5;
    MINT = dark ? 0xff203e36 : 0xffe3f3ed;
    GREEN = dark ? 0xff7ac6a6 : 0xff2f8566;
    AMBER = dark ? 0xffe0b865 : 0xff9a6e1f;
    LINE = dark ? 0xff3b4960 : 0xffdfe5ef;
    RED = dark ? 0xffef96a5 : 0xffc04a5c;
    THUMB = dark ? 0xffa8b5ca : Color.WHITE;
    activity.setTheme(dark ? R.style.AppThemeDark : R.style.AppTheme);
  }
  static int dialogTheme() { return dark ? R.style.AppThemeDark : R.style.AppTheme; }
  final Context context;

  Ui(Context context) {
    this.context = context;
  }

  int dp(float n) {
    return Math.round(n * context.getResources().getDisplayMetrics().density);
  }

  GradientDrawable shape(int color, int radius) {
    GradientDrawable d = new GradientDrawable();
    d.setColor(color);
    d.setCornerRadius(dp(radius));
    return d;
  }

  GradientDrawable outlinedShape(int color, int radius, int border) {
    GradientDrawable drawable = shape(color, radius);
    drawable.setStroke(dp(1), border);
    return drawable;
  }

  GradientDrawable sidebarSurface() {
    return new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
        new int[] {BG, LILAC});
  }

  static ColorStateList ripple() {
    return ColorStateList.valueOf((PURPLE & 0x00ffffff) | 0x26000000);
  }

  android.graphics.drawable.Drawable touch(int color, int radius) {
    return new RippleDrawable(ripple(), shape(color, radius), shape(-1, radius));
  }

  LinearLayout column() {
    LinearLayout v = new LinearLayout(context);
    v.setOrientation(LinearLayout.VERTICAL);
    return v;
  }

  LinearLayout row() {
    LinearLayout v = new LinearLayout(context);
    v.setGravity(Gravity.CENTER_VERTICAL);
    return v;
  }

  TextView text(String value, int size, int color) {
    TextView t = new TextView(context);
    t.setText(value);
    t.setTextSize(size);
    t.setTextColor(color);
    t.setFontFeatureSettings("kern");
    t.setIncludeFontPadding(false);
    t.setLineSpacing(dp(3), 1);
    return t;
  }

  TextView title(String value, int size) {
    TextView t = text(value, size, INK);
    t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    return t;
  }

  LinearLayout card() {
    LinearLayout c = column();
    c.setPadding(dp(20), dp(20), dp(20), dp(20));
    c.setBackground(shape(CARD, 24));
    return c;
  }

  LinearLayout emptyState(String glyph, String message, int minHeight) {
    LinearLayout box = card();
    box.setGravity(Gravity.CENTER);
    box.setMinimumHeight(dp(minHeight));
    FrameLayout badge = new FrameLayout(context);
    badge.setBackground(shape(LILAC, 28));
    badge.addView(icon(glyph, PURPLE), new FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER));
    box.addView(badge, new LinearLayout.LayoutParams(dp(56), dp(56)));
    gap(box, 16);
    TextView text = text(message, 14, MUTED);
    text.setGravity(Gravity.CENTER);
    box.addView(text, new LinearLayout.LayoutParams(-1, -2));
    return box;
  }

  void gap(LinearLayout parent, int height) {
    parent.addView(new View(context), new LinearLayout.LayoutParams(1, dp(height)));
  }

  void line(LinearLayout parent) {
    line(parent, 12);
  }

  void line(LinearLayout parent, int verticalMargin) {
    View v = new View(context);
    v.setBackgroundColor(LINE);
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, dp(1));
    p.setMargins(0, dp(verticalMargin), 0, dp(verticalMargin));
    parent.addView(v, p);
  }

  Button button(String label, boolean primary, Runnable action) {
    Button b = new Button(context);
    b.setText(label);
    b.setAllCaps(false);
    b.setTextSize(15);
    b.setTextColor(primary ? (dark ? 0xff141b27 : Color.WHITE) : PURPLE);
    b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    b.setBackgroundTintList(null);
    b.setBackground(touch(primary ? PURPLE : LILAC, 16));
    b.setMinHeight(dp(50));
    b.setMinimumHeight(dp(50));
    b.setMinWidth(0);
    b.setMinimumWidth(0);
    b.setPadding(dp(12), dp(10), dp(12), dp(10));
    b.setStateListAnimator(null);
    b.setOnClickListener(v -> action.run());
    return b;
  }

  EditText edit(String hint) {
    EditText e = new EditText(context);
    e.setTextSize(16);
    e.setTextColor(INK);
    e.setHintTextColor(MUTED);
    e.setHint(hint);
    e.setSingleLine(true);
    e.setPadding(dp(16), dp(14), dp(16), dp(14));
    e.setBackground(shape(BG, 14));
    e.setMinHeight(dp(52));
    return e;
  }

  LinearLayout item(String symbol, String label, String detail, String trailing, Runnable action) {
    LinearLayout row = row();
    row.setMinimumHeight(dp(66));
    row.setPadding(dp(4), dp(10), dp(4), dp(10));
    row.addView(icon(symbol, INK), new LinearLayout.LayoutParams(dp(24), dp(24)));
    LinearLayout labels = column();
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
    lp.setMargins(dp(14), 0, dp(8), 0);
    row.addView(labels, lp);
    labels.addView(title(label, 15));
    if (detail != null && !detail.isEmpty()) {
      gap(labels, 5);
      labels.addView(text(detail, 12, MUTED));
    }
    if (trailing != null) row.addView(text(trailing, 12, MUTED));
    if (action != null) {
      row.addView(icon("chevron", MUTED), new LinearLayout.LayoutParams(dp(24), dp(24)));
      row.setBackground(touch(Color.TRANSPARENT, 14));
      row.setOnClickListener(v -> action.run());
    }
    return row;
  }

  View icon(String name, int color) {
    return new Glyph(context, name, color);
  }

  View iconButton(String glyph, String description, Runnable action) {
    FrameLayout frame = new FrameLayout(context);
    frame.setContentDescription(description);
    frame.setBackground(touch(LILAC, 24));
    View image = icon(glyph, PURPLE);
    frame.addView(image, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
    frame.setOnClickListener(v -> action.run());
    return frame;
  }

  View controlTile(String glyph, String label, boolean selected, Runnable action) {
    return controlTile(glyph, label, selected, false, action);
  }

  View controlTile(String glyph, String label, boolean selected, boolean compact, Runnable action) {
    LinearLayout tile = compact ? row() : column();
    tile.setGravity(Gravity.CENTER);
    tile.setPadding(dp(compact ? 12 : 4), dp(compact ? 6 : 12), dp(compact ? 12 : 4), dp(compact ? 6 : 12));
    tile.setBackground(new RippleDrawable(ripple(),
        outlinedShape(selected ? LILAC : CARD, 22, selected ? PURPLE : LINE), shape(-1, 22)));
    FrameLayout badge = new FrameLayout(context);
    badge.setBackground(outlinedShape(selected ? CARD : BG, 15, selected ? PURPLE : LINE));
    badge.addView(icon(glyph, selected ? PURPLE : MUTED),
        new FrameLayout.LayoutParams(dp(27), dp(27), Gravity.CENTER));
    tile.addView(badge, new LinearLayout.LayoutParams(dp(compact ? 36 : 48), dp(compact ? 36 : 48)));
    if (compact) tile.addView(new View(context), new LinearLayout.LayoutParams(dp(10), 1));
    else gap(tile, 9);
    TextView title = text(label, 13, selected ? PURPLE : INK);
    title.setGravity(Gravity.CENTER);
    title.setSingleLine(true);
    title.setEllipsize(android.text.TextUtils.TruncateAt.END);
    tile.addView(title, new LinearLayout.LayoutParams(compact ? 0 : -1, -2, compact ? 1 : 0));
    tile.setTag("control-tile-" + glyph);
    tile.setSelected(selected);
    tile.setFocusable(true);
    tile.setContentDescription(label + (selected ? Language.t("，已选择") : ""));
    tile.setOnClickListener(v -> action.run());
    return tile;
  }

  View clipboardShortcuts(Runnable upload, Runnable download) {
    LinearLayout group=row();group.setBackground(shape(LILAC,16));group.setClipToOutline(true);
    group.setContentDescription(Language.t("快捷同步剪贴板"));
    for(int i=0;i<2;i++) {
      if(i==1){View divider=new View(context);divider.setBackgroundColor(LINE);group.addView(divider,new LinearLayout.LayoutParams(dp(1),dp(24)));}
      FrameLayout button=new FrameLayout(context);button.setContentDescription(i==0?Language.t("上传剪贴板"):Language.t("下载剪贴板"));button.setBackground(touch(Color.TRANSPARENT,0));
      button.addView(icon(i==0?"clipboard-upload":"clipboard-download",PURPLE),new FrameLayout.LayoutParams(dp(24),dp(24),Gravity.CENTER));
      Runnable action=i==0?upload:download;button.setOnClickListener(v->action.run());group.addView(button,new LinearLayout.LayoutParams(dp(48),dp(48)));
    }
    return group;
  }

  static final class Glyph extends View {
    final String name;
    final int color;
    final Paint p = new Paint(3);
    private final Path outline;

    Glyph(Context context, String name, int color) {
      super(context);
      this.name = name;
      this.color = color;
      outline = makeOutline(name);
      setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    private static Path makeOutline(String name) {
      Path path;
      switch (name) {
        case "files":
          path = new Path();
          path.moveTo(2,7); path.lineTo(2,5); path.quadTo(2,3,4,3); path.lineTo(10,3);
          path.lineTo(13,6); path.lineTo(20,6); path.quadTo(22,6,22,8); path.lineTo(22,19);
          path.quadTo(22,21,20,21); path.lineTo(4,21); path.quadTo(2,21,2,19); path.close();
          return path;
        case "clipboard-upload":
        case "clipboard-download":
          path = new Path();
          path.moveTo(8,5); path.lineTo(5,5); path.quadTo(3,5,3,7); path.lineTo(3,20);
          path.quadTo(3,22,5,22); path.lineTo(14,22); path.quadTo(16,22,16,20); path.lineTo(16,18);
          path.moveTo(7,2); path.lineTo(12,2); path.quadTo(13,2,13,3); path.lineTo(13,6);
          path.lineTo(6,6); path.lineTo(6,3); path.quadTo(6,2,7,2);
          return path;
        case "clipboard":
          path = new Path();
          path.moveTo(9,4); path.lineTo(7,4); path.quadTo(5,4,5,6); path.lineTo(5,20);
          path.quadTo(5,22,7,22); path.lineTo(17,22); path.quadTo(19,22,19,20);
          path.lineTo(19,6); path.quadTo(19,4,17,4); path.lineTo(15,4);
          return path;
        case "eye":
          path = new Path();
          path.moveTo(2,12);
          path.cubicTo(7,3,17,3,22,12);
          path.cubicTo(17,21,7,21,2,12);
          return path;
        default: return null;
      }
    }

    void line(Canvas c, float x, float y, float a, float b) {
      c.drawLine(x, y, a, b, p);
    }

    void rect(Canvas c, float x, float y, float a, float b, float r) {
      c.drawRoundRect(x, y, a, b, r, r, p);
    }

    protected void onDraw(Canvas canvas) {
      super.onDraw(canvas);
      Canvas c = canvas;
      c.save();
      float s = Math.min(getWidth(), getHeight()) / 24f;
      c.translate((getWidth() - 24 * s) / 2, (getHeight() - 24 * s) / 2);
      c.scale(s, s);
      p.setColor(color);
      p.setStrokeWidth(1.6f);
      p.setStrokeCap(Paint.Cap.ROUND);
      p.setStrokeJoin(Paint.Join.ROUND);
      p.setStyle(Paint.Style.STROKE);
      if (outline != null) c.drawPath(outline, p);
      switch (name) {
        case "phone":
          rect(c, 6, 2, 18, 22, 2.4f);
          line(c, 10, 19, 14, 19);
          break;
        case "phone-not-ready":
          rect(c, 4, 2, 16, 22, 2.4f);
          line(c, 8, 19, 12, 19);
          line(c, 18, 17, 23, 22);
          line(c, 23, 17, 18, 22);
          break;
        case "laptop":
          rect(c, 4, 4, 20, 17, 1.5f);
          line(c, 2, 20, 22, 20);
          line(c, 4, 17, 2, 20);
          line(c, 20, 17, 22, 20);
          break;
        case "bluetooth":
          line(c, 5, 6, 18, 17);
          line(c, 18, 17, 12, 22);
          line(c, 12, 22, 12, 2);
          line(c, 12, 2, 18, 7);
          line(c, 18, 7, 5, 18);
          break;
        case "monitor":
          rect(c, 2, 3, 22, 17, 1.8f);
          line(c, 12, 17, 12, 21);
          line(c, 7, 21, 17, 21);
          break;
        case "center":
          rect(c,2,3,22,10,2);rect(c,2,14,11,22,2);rect(c,15,14,22,22,2);line(c,6,6.5f,18,6.5f);break;
        case "files":
          line(c,7,12,17,12);line(c,7,16,14,16);break;
        case "upload":
          line(c,4,16,4,21);line(c,4,21,20,21);line(c,20,21,20,16);line(c,12,16,12,3);line(c,7,8,12,3);line(c,12,3,17,8);break;
        case "download":
          line(c,4,16,4,21);line(c,4,21,20,21);line(c,20,21,20,16);line(c,12,3,12,16);line(c,7,11,12,16);line(c,12,16,17,11);break;
        case "clipboard-upload":
        case "clipboard-download":
          line(c,6,11,11,11);line(c,6,15,10,15);line(c,19,4,19,15);boolean up=name.equals("clipboard-upload");line(c,15,up?8:11,19,up?4:15);line(c,19,up?4:15,23,up?8:11);break;
        case "plus":
          line(c, 12, 5, 12, 19);
          line(c, 5, 12, 19, 12);
          break;
        case "back":
          line(c, 19, 12, 5, 12);
          line(c, 5, 12, 11, 6);
          line(c, 5, 12, 11, 18);
          break;
        case "chevron":
          line(c, 10, 7, 15, 12);
          line(c, 15, 12, 10, 17);
          break;
        case "close":
          line(c, 6, 6, 18, 18);
          line(c, 18, 6, 6, 18);
          break;
        case "info":
          c.drawCircle(12, 12, 9, p);
          line(c, 12, 11, 12, 16);
          c.drawPoint(12, 8, p);
          break;
        case "refresh":
          c.drawArc(4, 4, 20, 20, -150, 150, false, p);
          line(c, 16, 8, 20, 12);
          line(c, 20, 12, 23, 8);
          c.drawArc(4, 4, 20, 20, 30, 150, false, p);
          line(c, 1, 16, 4, 12);
          line(c, 4, 12, 8, 16);
          break;
        case "layers":
          line(c, 3, 8, 12, 3);
          line(c, 12, 3, 21, 8);
          line(c, 21, 8, 12, 13);
          line(c, 12, 13, 3, 8);
          line(c, 3, 12, 12, 17);
          line(c, 12, 17, 21, 12);
          line(c, 3, 16, 12, 21);
          line(c, 12, 21, 21, 16);
          break;
        case "settings":
          for (int i = 0; i < 3; i++) {
            int y = 5 + i * 7;
            float knob = i == 1 ? 15 : 8;
            line(c, 3, y, knob - 2.6f, y);
            line(c, knob + 2.6f, y, 21, y);
            c.drawCircle(knob, y, 2.6f, p);
          }
          break;
        case "clipboard":
          rect(c, 9, 2, 15, 6, 1);
          line(c, 8, 11, 16, 11);
          line(c, 8, 15, 14, 15);
          break;
        case "audio":
          line(c,2,10,2,14);line(c,6,6,6,18);line(c,10,3,10,21);
          line(c,14,7,14,17);line(c,18,5,18,19);line(c,22,10,22,14);
          break;
        case "touchpad":
          rect(c, 2, 3, 22, 21, 4);
          line(c, 3, 16, 21, 16);
          line(c, 12, 16, 12, 20);
          c.drawCircle(12, 9, 2.2f, p);
          line(c, 8, 12, 8, 10);
          line(c, 16, 12, 16, 10);
          break;
        case "keyboard":
          rect(c, 2, 5, 22, 19, 2);
          for (int y = 9; y <= 12; y += 3)
            for (int x = 6; x <= 18; x += 4) line(c, x, y, x + .3f, y);
          line(c, 7, 16, 17, 16);
          break;
        case "mouse-left":
        case "mouse-right":
          boolean left = name.equals("mouse-left");
          p.setStyle(Paint.Style.FILL);
          c.drawRoundRect(left ? 5 : 13, 3, left ? 11 : 19, 11, 2, 2, p);
          p.setStyle(Paint.Style.STROKE);
          rect(c, 4, 2, 20, 22, 7);
          line(c, 12, 3, 12, 11);
          line(c, 5, 11, 19, 11);
          break;
        case "eye":
          c.drawCircle(12, 12, 3, p);
          break;
        case "access":
          c.drawCircle(12, 4, 2, p);
          line(c, 3, 9, 21, 9);
          line(c, 12, 7, 12, 15);
          line(c, 12, 15, 7, 22);
          line(c, 12, 15, 17, 22);
          break;
        case "power":
          line(c, 12, 2, 12, 12);
          c.drawArc(3, 4, 21, 22, -50, 280, false, p);
          break;
        case "scan":
          c.drawLine(3, 8, 3, 3, p); c.drawLine(3, 3, 8, 3, p);
          c.drawLine(16, 3, 21, 3, p); c.drawLine(21, 3, 21, 8, p);
          c.drawLine(3, 16, 3, 21, p); c.drawLine(3, 21, 8, 21, p);
          c.drawLine(16, 21, 21, 21, p); c.drawLine(21, 21, 21, 16, p);
          c.drawRect(7, 7, 10, 10, p); c.drawRect(14, 7, 17, 10, p);
          c.drawRect(7, 14, 10, 17, p); c.drawLine(14, 15, 17, 15, p);
          break;
        case "camera":
          rect(c, 2, 6, 22, 21, 3);
          line(c, 7, 6, 9, 3);
          line(c, 9, 3, 15, 3);
          line(c, 15, 3, 17, 6);
          c.drawCircle(12, 13, 4, p);
          break;
        case "picture":
          rect(c, 3, 3, 21, 21, 3);
          c.drawCircle(15, 8, 2, p);
          line(c, 4, 17, 9, 11);
          line(c, 9, 11, 16, 20);
          break;
        case "check":
          line(c, 5, 12, 10, 17);
          line(c, 10, 17, 20, 6);
          break;
        case "more":
          p.setStyle(Paint.Style.FILL);
          for (int x = 5; x <= 19; x += 7) c.drawCircle(x, 12, 1.6f, p);
          break;
        default:
          c.drawCircle(9, 12, 6, p);
          c.drawCircle(16, 12, 6, p);
          break;
      }
      c.restore();
    }
  }
}
