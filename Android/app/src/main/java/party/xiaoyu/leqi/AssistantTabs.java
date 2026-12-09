package party.xiaoyu.leqi;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.util.EnumMap;

/** Keeps each page mounted so navigation preserves forms, scroll positions and live operations. */
final class AssistantTabs extends LinearLayout {
  enum Page {
    DEVICE("设备"),
    CAMERA("拍摄"),
    ALBUM("相册"),
    CREATE("创作"),
    AUDIO("音频"),
    LIFE("日常");
    final String label;

    Page(String label) {
      this.label = label;
    }
  }

  private static final int GREEN = 0xff195d47,
      INK = 0xff172d25,
      MUTED = 0xff4b6157,
      PAPER = 0xfff5f8f5;
  private final Activity activity;
  private final TextView status, connections, footer;
  private final Button update;
  private final HorizontalScrollView nav;
  private final EnumMap<Page, Button> buttons = new EnumMap<>(Page.class);
  private final EnumMap<Page, LinearLayout> pages = new EnumMap<>(Page.class);
  private final EnumMap<Page, ScrollView> scrolls = new EnumMap<>(Page.class);
  private Page selected;

  AssistantTabs(Activity activity, TextView status) {
    super(activity);
    this.activity = activity;
    this.status = status;
    setOrientation(VERTICAL);
    setFitsSystemWindows(true);
    setFocusableInTouchMode(true);
    setBackgroundColor(PAPER);
    connections = new TextView(activity);
    connections.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
    connections.setTextSize(12);
    connections.setTextColor(MUTED);
    connections.setPadding(dp(12), dp(3), dp(14), dp(2));
    addView(connections, new LayoutParams(-1, -2));
    connectionState(false, false, false);
    update = new Button(activity, null, android.R.attr.borderlessButtonStyle);
    update.setTextColor(GREEN);
    update.setMinHeight(dp(48));
    update.setVisibility(GONE);
    addView(update, new LayoutParams(-1, -2));
    nav = new HorizontalScrollView(activity);
    nav.setHorizontalScrollBarEnabled(false);
    nav.setFillViewport(true);
    LinearLayout bar = new LinearLayout(activity);
    bar.setPadding(dp(6), 0, dp(6), dp(3));
    nav.addView(bar);
    addView(nav);
    FrameLayout body = new FrameLayout(activity);
    addView(body, new LayoutParams(-1, 0, 1));
    for (Page page : Page.values()) {
      Button tab = new Button(activity, null, android.R.attr.borderlessButtonStyle);
      tab.setText(page.label);
      tab.setTextSize(15);
      tab.setSingleLine();
      tab.setAllCaps(false);
      tab.setMinWidth(dp(48));
      tab.setMinimumWidth(dp(48));
      tab.setMinHeight(dp(48));
      tab.setMinimumHeight(dp(48));
      tab.setPadding(dp(7), 0, dp(7), 0);
      tab.setOnClickListener(v -> select(page));
      bar.addView(tab, new LayoutParams(-2, -2, 1));
      buttons.put(page, tab);
      ScrollView scroll = new ScrollView(activity);
      scroll.setFillViewport(true);
      scroll.setClipToPadding(false);
      LinearLayout panel = new LinearLayout(activity);
      panel.setOrientation(VERTICAL);
      panel.setPadding(dp(16), dp(7), dp(16), dp(18));
      panel.setFocusableInTouchMode(true);
      scroll.addView(panel);
      body.addView(scroll);
      scroll.setVisibility(GONE);
      pages.put(page, panel);
      scrolls.put(page, scroll);
    }
    footer = new TextView(activity);
    footer.setText("乐奇助手  " + BuildConfig.VERSION_NAME);
    footer.setTextSize(12);
    footer.setTextColor(MUTED);
    footer.setPadding(dp(16), dp(3), dp(16), dp(7));
    addView(footer);
    status.setTextSize(14);
    status.setTextColor(MUTED);
    status.setPadding(0, dp(4), 0, dp(10));
  }

  void updateAvailable(String version, Runnable open) {
    update.setVisibility(version == null ? GONE : VISIBLE);
    if (version != null) {
      update.setText("发现新版 " + version + "  ·  查看更新");
      update.setOnClickListener(v -> open.run());
    }
  }

  void connectionState(boolean glasses, boolean hotspot, boolean verified) {
    String network = !hotspot ? "热点未开启" : verified ? "热点已连接" : "热点已开启";
    connections.setText((glasses ? "眼镜已连接" : "眼镜未连接") + "  ·  " + network);
  }

  int dp(float n) {
    return Math.round(n * getResources().getDisplayMetrics().density);
  }

  LinearLayout page(Page p) {
    return pages.get(p);
  }

  void select(Page next) {
    if (next == selected) return;
    if (selected != null) {
      android.view.View focus = activity.getCurrentFocus();
      if (focus instanceof EditText) {
        activity
            .getSystemService(InputMethodManager.class)
            .hideSoftInputFromWindow(focus.getWindowToken(), 0);
        focus.clearFocus();
      }
      scrolls.get(selected).setVisibility(GONE);
      pages.get(selected).removeView(status);
    }
    selected = next;
    footer.setVisibility(next == Page.DEVICE ? VISIBLE : GONE);
    pages.get(next).addView(status, 0);
    for (Page p : Page.values()) {
      Button tab = buttons.get(p);
      boolean on = p == next;
      tab.setSelected(on);
      tab.setTextColor(on ? Color.WHITE : MUTED);
      tab.setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
      tab.setBackground(surface(on ? GREEN : PAPER, 0, 12));
    }
    scrolls.get(next).setVisibility(VISIBLE);
    Button tab = buttons.get(next);
    tab.post(() -> nav.smoothScrollTo(tab.getLeft() - (nav.getWidth() - tab.getWidth()) / 2, 0));
  }

  void restore(Bundle state) {
    if (state == null) {
      select(Page.DEVICE);
      return;
    }
    for (Page p : Page.values()) {
      int y = state.getInt("scroll_" + p.name());
      if (y > 0) scrolls.get(p).post(() -> scrolls.get(p).scrollTo(0, y));
    }
    select(Page.valueOf(state.getString("leqi_tab", Page.DEVICE.name())));
  }

  void save(Bundle state) {
    state.putString("leqi_tab", selected.name());
    for (Page p : Page.values()) state.putInt("scroll_" + p.name(), scrolls.get(p).getScrollY());
  }

  void heading(LinearLayout parent, String text) {
    TextView v = new TextView(activity);
    v.setText(text);
    v.setTextSize(18);
    v.setTextColor(INK);
    v.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
    v.setPadding(0, dp(12), 0, dp(5));
    v.setAccessibilityHeading(true);
    parent.addView(v);
  }

  Button action(LinearLayout parent, String text, Runnable onClick, boolean primary) {
    Button b = new Button(activity);
    b.setAllCaps(false);
    b.setText(text);
    b.setTextSize(16);
    b.setTextColor(primary ? Color.WHITE : INK);
    b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
    b.setMinHeight(dp(48));
    b.setMinimumHeight(dp(48));
    b.setPadding(dp(15), dp(8), dp(15), dp(8));
    b.setStateListAnimator(null);
    b.setBackground(surface(primary ? GREEN : Color.WHITE, primary ? 0 : 0xffd7e1da, 11));
    b.setOnClickListener(v -> onClick.run());
    LayoutParams lp = new LayoutParams(-1, -2);
    lp.topMargin = dp(4);
    parent.addView(b, lp);
    return b;
  }

  LinearLayout disclosure(LinearLayout parent, String label, String key, Bundle saved) {
    LinearLayout details = new LinearLayout(activity);
    details.setOrientation(VERTICAL);
    Button b = action(parent, label, () -> {}, false);
    Runnable render =
        () -> {
          boolean open = details.getVisibility() == VISIBLE;
          b.setText(label + (open ? "　▴" : "　▾"));
          b.setContentDescription(label + (open ? "，已展开" : "，已收起"));
        };
    details.setVisibility(saved != null && saved.getBoolean(key) ? VISIBLE : GONE);
    parent.addView(details);
    render.run();
    b.setOnClickListener(
        v -> {
          details.setVisibility(details.getVisibility() == VISIBLE ? GONE : VISIBLE);
          render.run();
        });
    return details;
  }

  private RippleDrawable surface(int color, int border, int radius) {
    GradientDrawable shape = new GradientDrawable();
    shape.setColor(color);
    shape.setCornerRadius(dp(radius));
    if (border != 0) shape.setStroke(dp(1), border);
    return new RippleDrawable(ColorStateList.valueOf(0x30318b67), shape, null);
  }
}
