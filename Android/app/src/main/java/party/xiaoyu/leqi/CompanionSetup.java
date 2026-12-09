package party.xiaoyu.leqi;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.util.Base64;
import com.rokid.cxr.link.CXRLink;
import com.rokid.cxr.link.callbacks.IGlassAppCbk;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.regex.*;
import org.json.JSONArray;
import org.json.JSONObject;

final class CompanionSetup {
  enum Stage {
    IDLE,
    QUERY,
    INSTALL,
    CONFIRM,
    OPEN,
    VERIFY,
    READY,
    FAILED
  }

  interface Host {
    void status(String message);

    boolean send(String command);

    void ready();
  }

  static final String PACKAGE = "party.xiaoyu.glasses.wakeprobe";
  private static final Pattern VERSION =
      Pattern.compile("小米同学\\s*·\\s*v(\\d+)\\.(\\d+)(?:\\.(\\d+))?");
  private final Handler timer = new Handler(android.os.Looper.getMainLooper());
  private final Activity activity;
  private final Host host;
  private final CXRLink link;
  private Stage stage = Stage.IDLE;
  private boolean alive = true;
  private File installing;

  private void discardInstallFile() {
    if (installing != null) {
      installing.delete();
      installing = null;
    }
  }

  CompanionSetup(Activity activity, CXRLink link, Host host) {
    this.activity = activity;
    this.link = link;
    this.host = host;
  }

  boolean ready() {
    return stage == Stage.READY;
  }

  boolean idle() {
    return stage == Stage.IDLE;
  }

  void close() {
    alive = false;
    timer.removeCallbacksAndMessages(null);
    discardInstallFile();
  }

  private void enter(Stage next, String message, int seconds) {
    timer.removeCallbacksAndMessages(null);
    stage = next;
    host.status(message);
    if (seconds > 0)
      timer.postDelayed(
          () -> {
            if (alive && stage == Stage.INSTALL && next == Stage.INSTALL) {
              confirmInstalled();
              return;
            }
            if (alive && stage == next) fail("眼镜未在规定时间内回应，请检查眼镜提示，再点「连接并设置眼镜」重试。");
          },
          seconds * 1000L);
  }

  private void fail(String message) {
    discardInstallFile();
    enter(Stage.FAILED, message, 0);
  }

  void begin() {
    if (!alive || !idle()) return;
    enter(Stage.QUERY, "正在检查眼镜配套…", 15);
    link.appIsInstalled(callback);
  }

  private final IGlassAppCbk callback =
      new IGlassAppCbk() {
        public void onQueryAppResult(boolean installed) {
          activity.runOnUiThread(
              () -> {
                if (!alive) return;
                if (stage == Stage.CONFIRM) {
                  if (installed) open();
                  else
                    timer.postDelayed(
                        () -> {
                          if (alive && stage == Stage.CONFIRM) link.appIsInstalled(callback);
                        },
                        1500);
                  return;
                }
                if (stage != Stage.QUERY) return;
                if (installed) open();
                else install();
              });
        }

        public void onInstallAppResult(boolean ok) {
          activity.runOnUiThread(
              () -> {
                if (!alive || stage != Stage.INSTALL) return;
                confirmInstalled();
              });
        }

        public void onOpenAppResult(boolean ok) {
          activity.runOnUiThread(
              () -> {
                if (!alive || stage != Stage.OPEN) return;
                if (!ok) {
                  fail("眼镜配套没有打开，请重新连接。");
                  return;
                }
                verify();
              });
        }

        public void onStopAppResult(boolean ok) {}

        public void onUnInstallAppResult(boolean ok) {}

        public void onGlassAppResume(boolean ok) {}
      };

  private void confirmInstalled() {
    enter(Stage.CONFIRM, "正在核对眼镜上的安装结果…", 25);
    link.appIsInstalled(callback);
  }

  private void open() {
    discardInstallFile();
    enter(Stage.OPEN, "正在打开眼镜配套…", 15);
    link.appStart(PACKAGE + ".MainActivity", callback);
    // Some firmware opens the Activity before delivering its callback.
    timer.postDelayed(
        () -> {
          if (alive && stage == Stage.OPEN) verify();
        },
        1600);
  }

  private String versionProbe;
  private boolean autoJoin;

  boolean supportsAutoJoin() {
    return autoJoin;
  }

  private void verify() {
    versionProbe = java.util.UUID.randomUUID().toString().replace("-", "");
    enter(Stage.VERIFY, "正在等待眼镜配套回应…", 24);
    probe();
  }

  private void probe() {
    if (!alive || stage != Stage.VERIFY) return;
    host.send("LEQI_VERSION_GET:" + versionProbe);
    host.send("PREVIEW_START");
    timer.postDelayed(this::probe, 2200);
  }

  boolean preview(String encoded) {
    if (stage != Stage.VERIFY || !alive) return false;
    try {
      JSONArray fields =
          new JSONObject(new String(Base64.decode(encoded, Base64.DEFAULT), StandardCharsets.UTF_8))
              .getJSONArray("fields");
      for (int i = 0; i < fields.length(); i++) {
        Matcher match = VERSION.matcher(fields.getJSONObject(i).optString("text"));
        if (!match.find()) continue;
        acceptVersion(match.group(1), match.group(2));
        return true;
      }
    } catch (Exception ignored) {
    }
    return true;
  }

  void version(String reply) {
    if (!alive || stage != Stage.VERIFY || versionProbe == null) return;
    String prefix = "LEQI_VERSION:" + versionProbe + ":";
    if (!reply.startsWith(prefix)) return;
    Matcher version =
        Pattern.compile("(\\d{1,4})\\.(\\d{1,4})(?:\\.\\d{1,4})?")
            .matcher(reply.substring(prefix.length()));
    if (version.matches()) acceptVersion(version.group(1), version.group(2));
  }

  private void acceptVersion(String majorText, String minorText) {
    host.send("PREVIEW_STOP");
    int major = Integer.parseInt(majorText), minor = Integer.parseInt(minorText);
    String version = majorText + "." + minorText;
    autoJoin = major > 0 || minor >= 69;
    if (major > 0 || minor >= 70) {
      enter(Stage.READY, "设置完成 · 眼镜配套 " + version, 0);
      host.ready();
    } else {
      fail("配套 " + version + " 需要升级");
      new AlertDialog.Builder(activity)
          .setMessage("眼镜配套 " + version + " 可升级到 0.70，改善眼镜待机时连接取景热点的问题。现在升级？")
          .setPositiveButton(
              "升级",
              (d, b) -> {
                if (alive && stage == Stage.FAILED) install();
              })
          .setNegativeButton(
              "稍后",
              (d, b) -> {
                if (minor >= 68 && alive && stage == Stage.FAILED) {
                  enter(Stage.READY, "设置完成 · 眼镜配套 " + version + (autoJoin ? "" : "（手动联网）"), 0);
                  host.ready();
                }
              })
          .show();
    }
  }

  private void install() {
    enter(Stage.INSTALL, "正在安装眼镜配套，请留意眼镜提示…", 120);
    new Thread(
            () -> {
              try {
                File file = File.createTempFile("leqi-companion-", ".apk", activity.getCacheDir());
                try (InputStream in = activity.getAssets().open("leqi-glasses-companion.apk");
                    OutputStream out = new FileOutputStream(file)) {
                  byte[] buffer = new byte[65536];
                  int n;
                  while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                }
                activity.runOnUiThread(
                    () -> {
                      if (!alive || stage != Stage.INSTALL) {
                        file.delete();
                        return;
                      }
                      installing = file;
                      try {
                        link.appUploadAndInstall(file.getAbsolutePath(), callback);
                      } catch (Exception e) {
                        if (alive) fail("眼镜配套传输失败，请重新连接。");
                      }
                    });
              } catch (IOException e) {
                activity.runOnUiThread(
                    () -> {
                      if (alive) fail("无法读取内置眼镜配套。");
                    });
              }
            },
            "leqi-install")
        .start();
  }
}
