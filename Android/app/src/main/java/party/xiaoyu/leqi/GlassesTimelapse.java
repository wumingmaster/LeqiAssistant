package party.xiaoyu.leqi;

import android.app.*;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

final class GlassesTimelapse {
  interface Host {
    void status(String message);

    boolean send(String command);
  }

  private enum Phase {
    IDLE,
    SHOOTING,
    IMPORTING,
    EXPORTING
  }

  private final Activity activity;
  private final CameraTransfer camera;
  private final Host host;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private final SharedPreferences prefs;
  private final ArrayList<Long> shots = new ArrayList<>();
  private JSONArray imported = new JSONArray();
  private Phase phase = Phase.IDLE;
  private boolean stopping, finishImport, waiting, closed, cleaning;
  private int requested, missed, interval, duration, index;
  private long deadline;
  private String device = "", mark = "", deleteId = "";
  private File output;
  private TimelapseVideoEncoder encoder;

  GlassesTimelapse(Activity activity, CameraTransfer camera, Host host) {
    this.activity = activity;
    this.camera = camera;
    this.host = host;
    prefs = activity.getSharedPreferences("timelapse", 0);
  }

  boolean isActive() {
    return phase != Phase.IDLE;
  }

  String lastSummary() {
    return prefs.getString("summary", "暂无上次拍摄记录");
  }

  void start(int interval, int duration, boolean watermark) {
    if (isActive() || cleaning) return;
    if (interval < 3 || interval > 3600 || duration < interval || duration > 86400) {
      host.status("间隔需为 3–3600 秒，总时长需至少一个间隔且不超过 24 小时");
      return;
    }
    try {
      output = File.createTempFile("leqi-timelapse-", ".mp4", activity.getCacheDir());
      encoder = new TimelapseVideoEncoder(output, watermark);
    } catch (Exception e) {
      host.status("无法准备延时摄影");
      return;
    }
    this.interval = interval;
    this.duration = duration;
    shots.clear();
    imported = new JSONArray();
    index = requested = missed = 0;
    stopping = finishImport = waiting = false;
    device = "";
    mark = id();
    host.send("PHOTO_TIMELAPSE_MARK:" + mark);
    phase = Phase.SHOOTING;
    deadline = SystemClock.uptimeMillis() + duration * 1000L;
    tick.run();
  }

  private static String id() {
    return UUID.randomUUID().toString().replace("-", "");
  }

  private final Runnable tick =
      new Runnable() {
        public void run() {
          if (phase != Phase.SHOOTING || stopping) return;
          long now = SystemClock.uptimeMillis();
          if (now >= deadline) {
            stop();
            return;
          }
          if (waiting) missed++;
          else {
            waiting = true;
            requested++;
            camera.shutterForTimelapse(
                photo -> {
                  waiting = false;
                  if (photo > 0) shots.add(photo);
                  else missed++;
                  host.status("延时摄影 · 眼镜已写入 " + shots.size() + " 张");
                  if (stopping) beginImport();
                });
          }
          main.postAtTime(this, Math.min(deadline, now + interval * 1000L));
        }
      };

  void stop() {
    if (phase == Phase.IMPORTING) {
      finishImport = true;
      host.status("正在用已导入的照片成片");
      return;
    }
    if (phase != Phase.SHOOTING) return;
    stopping = true;
    main.removeCallbacks(tick);
    host.status("拍摄已结束，正在准备导入");
    if (!waiting) beginImport();
  }

  private void beginImport() {
    if (phase != Phase.SHOOTING) return;
    phase = Phase.IMPORTING;
    camera.stop();
    next();
  }

  private void next() {
    if (phase != Phase.IMPORTING) return;
    if (index >= shots.size() || finishImport || closed) {
      finish();
      return;
    }
    final long photo = shots.get(index++);
    host.status("正在导入眼镜原片 " + index + "/" + shots.size());
    camera.readOriginal(
        photo,
        new CameraTransfer.PhotoCallback() {
          public void onPhoto(byte[] jpeg) {
            worker.execute(
                () -> {
                  try {
                    encoder.append(jpeg);
                    imported.put(
                        new JSONObject().put("id", photo).put("digest", MediaFiles.digest(jpeg)));
                  } catch (Exception e) {
                    finishImport = true;
                  }
                  main.post(GlassesTimelapse.this::next);
                });
          }

          public void onError(String reason) {
            main.post(
                () -> {
                  finishImport = true;
                  host.status(reason);
                  next();
                });
          }
        });
  }

  private void finish() {
    phase = Phase.EXPORTING;
    final File completedOutput = output;
    worker.execute(
        () -> {
          int count = (int) encoder.frameCount();
          try {
            try {
              encoder.finish();
            } finally {
              encoder.close();
            }
            Uri video;
            String hash;
            try (InputStream in = new FileInputStream(completedOutput)) {
              hash = MediaFiles.digest(in);
            }
            try (InputStream in = new FileInputStream(completedOutput)) {
              video =
                  MediaFiles.save(
                      activity, in, "乐奇延时摄影-" + System.currentTimeMillis() + ".mp4", "video/mp4");
            }
            String summary =
                "间隔 "
                    + interval
                    + " 秒 · 计划 "
                    + duration
                    + " 秒 · 发出 "
                    + requested
                    + " 次快门 · 眼镜写入 "
                    + shots.size()
                    + " 张 · 成片 "
                    + count
                    + " 帧 · 错过 "
                    + missed
                    + " 个时点";
            if (!prefs
                .edit()
                .putString("video", video.toString())
                .putString("hash", hash)
                .putString("summary", summary)
                .putString("device", device)
                .putString("photos", imported.toString())
                .commit()) throw new IOException();
            main.post(() -> done("已保存延时视频。" + summary));
          } catch (Exception e) {
            main.post(() -> done("未能完成延时视频，原片仍在眼镜上"));
          } finally {
            completedOutput.delete();
          }
        });
  }

  private void done(String message) {
    phase = Phase.IDLE;
    if (!closed) host.status(message);
    else worker.shutdown();
  }

  void open(boolean share) {
    String value = prefs.getString("video", "");
    if (value.isEmpty()) {
      host.status("还没有最近的视频");
      return;
    }
    MediaFiles.open(activity, Uri.parse(value), "video/mp4", share);
  }

  void confirmCleanup() {
    if (isActive() || cleaning) return;
    try {
      JSONArray photos = new JSONArray(prefs.getString("photos", "[]"));
      if (photos.length() == 0 || prefs.getString("device", "").isEmpty()) {
        host.status("没有可核对并清理的本次原片");
        return;
      }
      new AlertDialog.Builder(activity)
          .setMessage("删除这次已成片的 " + photos.length() + " 张眼镜原片？手机相册的视频会保留。")
          .setNegativeButton("取消", null)
          .setPositiveButton("删除本次原片", (d, b) -> verifyVideo())
          .show();
    } catch (JSONException e) {
      host.status("拍摄记录无法读取");
    }
  }

  private void verifyVideo() {
    if (cleaning || isActive()) return;
    cleaning = true;
    host.status("正在核对相册视频…");
    worker.execute(
        () -> {
          try (InputStream in =
              activity
                  .getContentResolver()
                  .openInputStream(Uri.parse(prefs.getString("video", "")))) {
            if (in == null || !MediaFiles.digest(in).equals(prefs.getString("hash", "")))
              throw new IOException();
            main.post(
                () -> {
                  if (cleaning && !closed) deleteNext();
                });
          } catch (Exception e) {
            main.post(() -> endCleanup("未找到匹配的成片，已保留眼镜原片"));
          }
        });
  }

  private void deleteNext() {
    try {
      JSONArray remaining = new JSONArray(prefs.getString("photos", "[]"));
      if (remaining.length() == 0) {
        endCleanup("本次已成片的眼镜原片已清理");
        return;
      }
      JSONObject photo = remaining.getJSONObject(0);
      deleteId = id();
      String request = deleteId;
      if (!host.send(
          "PHOTO_TIMELAPSE_DELETE:"
              + request
              + ":"
              + prefs.getString("device", "")
              + ":"
              + photo.getLong("id")
              + ":"
              + photo.getString("digest"))) {
        endCleanup("眼镜未连接，稍后可以继续清理");
        return;
      }
      main.postDelayed(
          () -> {
            if (cleaning && deleteId.equals(request)) endCleanup("眼镜未确认，稍后可以继续清理");
          },
          6000);
    } catch (JSONException e) {
      endCleanup("清理记录无法读取");
    }
  }

  private void endCleanup(String text) {
    cleaning = false;
    deleteId = "";
    if (!closed) host.status(text);
  }

  void event(String message) {
    if (!mark.isEmpty() && message.startsWith("TIMELAPSE_MARK_OK:" + mark + ":")) {
      int at = message.lastIndexOf('|');
      if (at >= 0 && message.substring(at + 1).matches("[a-f0-9]{32}"))
        device = message.substring(at + 1);
    }
    if (!cleaning
        || deleteId.isEmpty()
        || !message.startsWith("TIMELAPSE_DELETE_RESULT:" + deleteId + ":")) return;
    String result = message.substring(message.lastIndexOf(':') + 1);
    if (!result.equals("deleted") && !result.equals("absent") && !result.equals("missing")) {
      endCleanup("眼镜未删除此原片（" + result + "），可以稍后继续");
      return;
    }
    try {
      JSONArray remaining = new JSONArray(prefs.getString("photos", "[]"));
      remaining.remove(0);
      if (!prefs.edit().putString("photos", remaining.toString()).commit())
        throw new JSONException("write");
      deleteNext();
    } catch (JSONException e) {
      endCleanup("无法更新清理记录");
    }
  }

  void background() {
    if (phase == Phase.SHOOTING) stop();
  }

  void disconnect() {
    if (cleaning) endCleanup("眼镜已断开，清理已停止");
    if (phase == Phase.SHOOTING) {
      stopping = true;
      main.removeCallbacks(tick);
      if (!waiting) beginImport();
    }
  }

  void close() {
    closed = true;
    cleaning = false;
    if (phase == Phase.IDLE) worker.shutdown();
    else {
      finishImport = true;
      stop();
    }
  }
}
