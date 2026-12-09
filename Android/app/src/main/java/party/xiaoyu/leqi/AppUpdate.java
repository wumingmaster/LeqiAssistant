package party.xiaoyu.leqi;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.SystemClock;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** Reads the same public Android release that fir shows on the download page. */
final class AppUpdate {
  private static final String SHORT = "pgq5b2lw";
  private static final String PAGE = "https://fir.xcxwo.com/" + SHORT;
  private static final String FEED =
      "https://download.appmeta.cn/" + SHORT + "?referer=fir.xcxwo.com&visit_https=1";
  private final Activity activity;
  private final AssistantTabs tabs;
  private final SharedPreferences cache;
  private boolean checking;
  private long retryAfter;

  AppUpdate(Activity activity, AssistantTabs tabs) {
    this.activity = activity;
    this.tabs = tabs;
    cache = activity.getSharedPreferences("fir-update", Context.MODE_PRIVATE);
  }

  void check() {
    display(cache.getInt("build", 0), cache.getString("version", ""));
    long age = System.currentTimeMillis() - cache.getLong("checked", 0);
    if ((age >= 0 && age < 6 * 60 * 60_000L) || checking || SystemClock.elapsedRealtime() < retryAfter)
      return;
    checking = true;
    retryAfter = SystemClock.elapsedRealtime() + 5 * 60_000L;
    new Thread(() -> {
      try {
        JSONObject release = latest();
        int build = release.getInt("build");
        String version = release.getString("version");
        if (build <= 0 || version.isEmpty() || version.length() > 40) return;
        cache.edit().putInt("build", build).putString("version", version)
            .putLong("checked", System.currentTimeMillis()).apply();
        activity.runOnUiThread(() -> {
          if (!activity.isFinishing() && !activity.isDestroyed()) display(build, version);
        });
      } catch (Exception ignored) {
        // Outdoor use without internet must not interrupt the glasses connection.
      } finally {
        activity.runOnUiThread(() -> checking = false);
      }
    }, "fir-version-check").start();
  }

  private static JSONObject latest() throws Exception {
    HttpURLConnection c = (HttpURLConnection) new URL(FEED).openConnection();
    try {
      c.setConnectTimeout(5000);
      c.setReadTimeout(5000);
      c.setInstanceFollowRedirects(false);
      c.setUseCaches(false);
      if (c.getResponseCode() != 200) throw new java.io.IOException("unavailable");
      try (InputStream in = c.getInputStream(); ByteArrayOutputStream body = new ByteArrayOutputStream()) {
        byte[] block = new byte[4096];
        int count;
        while ((count = in.read(block)) != -1) {
          if (body.size() + count > 512 * 1024) throw new java.io.IOException("response too large");
          body.write(block, 0, count);
        }
        JSONObject app = new JSONObject(body.toString(StandardCharsets.UTF_8.name())).getJSONObject("app");
        if (!SHORT.equals(app.optString("short")) || !"android".equals(app.optString("type")))
          throw new java.io.IOException("unexpected application");
        return app.getJSONObject("releases").getJSONObject("master");
      }
    } finally {
      c.disconnect();
    }
  }

  private void display(int build, String version) {
    tabs.updateAvailable(build > BuildConfig.VERSION_CODE ? version : null, () -> {
      if (BuildConfig.DEBUG) {
        new AlertDialog.Builder(activity).setTitle("发现新版 " + version)
            .setMessage("此手机使用调试签名。请使用同签名安装包覆盖更新，以保留应用数据。")
            .setPositiveButton("知道了", null).show();
        return;
      }
      try {
        activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(PAGE)));
      } catch (ActivityNotFoundException e) {
        Toast.makeText(activity, "请用浏览器打开 " + PAGE, Toast.LENGTH_LONG).show();
      }
    });
  }
}
