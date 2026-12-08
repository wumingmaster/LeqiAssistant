package party.xiaoyu.leqi;

import android.app.*;
import android.content.*;
import android.media.AudioTrack;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.lang.reflect.Field;

/** Takes an ephemeral invite and drives the real room controls on the instrumentation device. */
public final class IntercomReplay extends Instrumentation {
  private Bundle args;
  private AudioStudio studio;

  @Override
  public void onCreate(Bundle extra) {
    args = extra;
    super.onCreate(extra);
    start();
  }

  private Object value(String name) throws Exception {
    Field f = AudioStudio.class.getDeclaredField(name);
    f.setAccessible(true);
    return f.get(studio);
  }

  private Button find(View v, String text) {
    if (v instanceof Button && ((Button) v).getText().toString().equals(text)) return (Button) v;
    if (v instanceof ViewGroup) {
      ViewGroup g = (ViewGroup) v;
      for (int i = 0; i < g.getChildCount(); i++) {
        Button b = find(g.getChildAt(i), text);
        if (b != null) return b;
      }
    }
    return null;
  }

  private void click(String text) {
    runOnMainSync(() -> find(studio.getWindow().getDecorView(), text).performClick());
  }

  private boolean waitFor(String field, Object expected, int seconds) throws Exception {
    for (int k = 0; k < seconds * 5; k++) {
      Object[] v = {null};
      runOnMainSync(
          () -> {
            try {
              v[0] = value(field);
            } catch (Exception ignored) {
            }
          });
      if (expected.equals(v[0])) return true;
      SystemClock.sleep(200);
    }
    return false;
  }

  @Override
  public void onStart() {
    Bundle report = new Bundle();
    try {
      studio =
          (AudioStudio)
              startActivitySync(
                  new Intent(getTargetContext(), AudioStudio.class)
                      .putExtra("mode", "眼镜对讲机")
                      .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
      EditText room = (EditText) value("room");
      runOnMainSync(() -> room.setText(args.getString("invite")));
      click("加入 / 退出房间");
      if (!waitFor("peers", 2, 20)) throw new Exception("未连接两名成员");
      click("轻点讲话 / 结束");
      if (!waitFor("floor", "self", 150)) throw new Exception("未获得发言权");
      SystemClock.sleep(2000);
      click("轻点讲话 / 结束");
      if (!waitFor("floor", "idle", 10)) throw new Exception("释放发言权失败");
      android.util.Log.i("LeqiTalkQA", "android-finished");
      if (!waitFor("floor", "other", 60)) throw new Exception("未收到对方发言权");
      for (int k = 0; k < 100; k++) {
        AudioTrack audio = (AudioTrack) value("speaker");
        if (audio != null && audio.getPlaybackHeadPosition() > 0) {
          report.putInt("played_frames", audio.getPlaybackHeadPosition());
          break;
        }
        SystemClock.sleep(80);
      }
      if (!report.containsKey("played_frames")) throw new Exception("未播出对方 PCM");
      click("加入 / 退出房间");
      report.putString("ok", "true");
    } catch (Throwable e) {
      report.putString("error", e.toString());
    }
    finish(report.containsKey("ok") ? -1 : 0, report);
  }
}
