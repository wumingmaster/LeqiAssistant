package party.xiaoyu.leqi;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** An enlarged view of the existing stream. Opening it never replaces the camera session. */
final class FullscreenViewfinder extends Dialog {
  private final ImageView picture;
  private final TextView message;
  private final Button shutter;

  FullscreenViewfinder(Activity activity, Runnable takePhoto) {
    super(activity, android.R.style.Theme_Material_NoActionBar_Fullscreen);
    Window window = getWindow();
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    LinearLayout root = new LinearLayout(activity);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(Color.BLACK);
    root.setFitsSystemWindows(true);
    FrameLayout viewport = new FrameLayout(activity);
    root.addView(viewport, new LinearLayout.LayoutParams(-1, 0, 1));
    picture = new ImageView(activity);
    picture.setScaleType(ImageView.ScaleType.FIT_CENTER);
    picture.setContentDescription("眼镜实时画面");
    viewport.addView(picture, new FrameLayout.LayoutParams(-1, -1));
    message = new TextView(activity);
    message.setTextSize(14);
    message.setTextColor(Color.WHITE);
    message.setBackgroundColor(0xb3000000);
    message.setPadding(dp(12), dp(6), dp(12), dp(6));
    message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    viewport.addView(message, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));

    FrameLayout controls = new FrameLayout(activity);
    controls.setBackgroundColor(0xff141817);
    root.addView(controls, new LinearLayout.LayoutParams(-1, dp(80)));
    Button close = new Button(activity, null, android.R.attr.borderlessButtonStyle);
    close.setText("退出全屏");
    close.setTextColor(Color.WHITE);
    close.setOnClickListener(v -> dismiss());
    controls.addView(close, new FrameLayout.LayoutParams(-2, dp(56), Gravity.START | Gravity.CENTER_VERTICAL));
    shutter = new Button(activity);
    shutter.setText("拍照");
    shutter.setTextSize(16);
    shutter.setPadding(0, 0, 0, 0);
    shutter.setTextColor(0xff15392b);
    GradientDrawable surface = new GradientDrawable();
    surface.setShape(GradientDrawable.OVAL);
    surface.setColor(Color.WHITE);
    surface.setStroke(dp(3), 0xff75bf9e);
    shutter.setBackground(surface);
    shutter.setContentDescription("拍照并同步原片");
    shutter.setEnabled(false);
    shutter.setAlpha(0.5f);
    shutter.setOnClickListener(v -> takePhoto.run());
    controls.addView(shutter, new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER));
    setContentView(root);
    window.setLayout(-1, -1);
  }

  private int dp(int value) {
    return Math.round(value * getContext().getResources().getDisplayMetrics().density);
  }

  void status(String text) {
    message.setText(text);
    message.setVisibility(text.isEmpty() || "正在取景".equals(text) ? View.GONE : View.VISIBLE);
  }

  void frame(Bitmap bitmap) {
    picture.setImageBitmap(bitmap);
    if (!shutter.isEnabled()) {
      shutter.setEnabled(true);
      shutter.setAlpha(1f);
    }
  }
}
