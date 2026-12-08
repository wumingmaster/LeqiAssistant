package party.xiaoyu.leqi;

import android.app.*;
import android.content.*;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.widget.*;
import java.io.File;
import java.lang.reflect.Field;
import java.util.Arrays;

/** Run with gallery fixtures under cache/port-qa after installing the debug build. */
public final class CameraLabReplay extends Instrumentation {
  private Bundle options;

  @Override
  public void onCreate(Bundle args) {
    options = args;
    super.onCreate(args);
    start();
  }

  private Object get(CameraLab app, String field) throws Exception {
    Field f = CameraLab.class.getDeclaredField(field);
    f.setAccessible(true);
    return f.get(app);
  }

  @Override
  public void onStart() {
    Bundle result = new Bundle();
    CameraLab app = null;
    try {
      int mode = Integer.parseInt(options.getString("mode", "0"));
      Context context = getTargetContext();
      File[] files =
          new File(context.getCacheDir(), "port-qa")
              .listFiles(
                  (dir, name) ->
                      mode == 3
                          ? name.equals("slow.mp4")
                          : name.startsWith(mode == 2 ? "circle-" : "stack-"));
      if (files == null || files.length == 0) throw new Exception("未找到测试素材");
      Arrays.sort(files);
      app =
          (CameraLab)
              startActivitySync(
                  new Intent(context, CameraLab.class)
                      .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                      .putExtra("mode", mode));
      CameraLab screen = app;
      Intent selected = new Intent().setData(Uri.fromFile(files[0]));
      if (files.length > 1) {
        ClipData clip = ClipData.newRawUri("照片", Uri.fromFile(files[0]));
        for (int i = 1; i < files.length; i++)
          clip.addItem(new ClipData.Item(Uri.fromFile(files[i])));
        selected.setClipData(clip);
      }
      runOnMainSync(() -> screen.onActivityResult(14, Activity.RESULT_OK, selected));
      if (mode == 2) {
        getUiAutomation().waitForIdle(200, 3000);
        android.view.accessibility.AccessibilityNodeInfo root =
            getUiAutomation().getRootInActiveWindow();
        if (root == null) throw new Exception("未显示顺序确认");
        boolean clicked = false;
        for (android.view.accessibility.AccessibilityNodeInfo node :
            root.findAccessibilityNodeInfosByText("开始合成"))
          clicked |=
              node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK);
        if (!clicked) throw new Exception("无法确认照片顺序");
      }
      long end = SystemClock.elapsedRealtime() + 60000;
      while (SystemClock.elapsedRealtime() < end && !((Button) get(app, "save")).isEnabled())
        SystemClock.sleep(200);
      if (!((Button) get(app, "save")).isEnabled())
        throw new Exception(((TextView) get(app, "message")).getText().toString());
      File f = (File) get(app, "output");
      if (mode == 3) {
        try (MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
          reader.setDataSource(f.getAbsolutePath());
          long ms =
              Long.parseLong(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
          if (ms < 3800
              || ms > 4200
              || reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == null)
            throw new Exception("慢动作时长或音轨不符");
          result.putLong("duration_ms", ms);
        }
      } else {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), bounds);
        if (bounds.outWidth < 100 || bounds.outHeight < 50) throw new Exception("成片尺寸不符");
        result.putString("dimensions", bounds.outWidth + "x" + bounds.outHeight);
      }
      runOnMainSync(
          () -> {
            try {
              ((Button) get(screen, "save")).performClick();
            } catch (Exception e) {
              throw new RuntimeException(e);
            }
          });
      for (int i = 0; i < 60 && get(app, "saved") == null; i++) SystemClock.sleep(100);
      Uri uri = (Uri) get(app, "saved");
      if (uri == null) throw new Exception("相册没有返回文件");
      try (java.io.InputStream in = context.getContentResolver().openInputStream(uri);
          java.io.InputStream expected = new java.io.FileInputStream(f)) {
        if (!MediaFiles.digest(in).equals(MediaFiles.digest(expected)))
          throw new Exception("相册文件与成片不符");
      } finally {
        context.getContentResolver().delete(uri, null, null);
      }
      result.putString("result", "成片和相册校验通过");
      finish(Activity.RESULT_OK, result);
    } catch (Exception e) {
      result.putString("error", e.toString());
      finish(Activity.RESULT_CANCELED, result);
    }
  }
}
