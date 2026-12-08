package party.xiaoyu.leqi;

import android.app.Instrumentation;
import android.appwidget.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.provider.CalendarContract;
import android.widget.TextView;
import java.util.UUID;

/** Exercises actual RemoteViews delivery. Run on an isolated device with a calendar provider. */
public final class WidgetReplay extends Instrumentation {
  private AppWidgetHost host;
  private final AppWidgetHostView[] view = new AppWidgetHostView[2];
  private final int[] id = new int[2];
  private Context c;

  @Override
  public void onCreate(Bundle b) {
    super.onCreate(b);
    start();
  }

  private void waitText(int i, String text, boolean present) throws Exception {
    for (int k = 0; k < 120; k++) {
      boolean[] ok = {false};
      runOnMainSync(
          () -> {
            TextView v = view[i].findViewById(R.id.summary);
            ok[0] = v != null && v.getText().toString().contains(text) == present;
          });
      if (ok[0]) return;
      SystemClock.sleep(250);
    }
    throw new Exception("组件内容未刷新 " + i + " / " + text);
  }

  @Override
  public void onStart() {
    Bundle result = new Bundle();
    c = getTargetContext();
    android.content.SharedPreferences snapshots = c.getSharedPreferences("organizer", 0);
    String oldMemos = snapshots.getString("memos", null);
    String oldSchedule = snapshots.getString("schedule", null);
    Uri event = null, calendar = null;
    String note = "测试便签" + UUID.randomUUID(), title = "日程验证" + UUID.randomUUID();
    try {
      runOnMainSync(
          () -> {
            AppWidgetManager m = AppWidgetManager.getInstance(c);
            host = new AppWidgetHost(c, 9712);
            Class<?>[] cls = {OrganizerWidget.class, OrganizerWidget.Schedule.class};
            for (int i = 0; i < 2; i++) {
              id[i] = host.allocateAppWidgetId();
              ComponentName provider = new ComponentName(c, cls[i]);
              if (!m.bindAppWidgetIdIfAllowed(id[i], provider))
                throw new IllegalStateException("组件宿主未获绑定授权");
              view[i] = host.createView(c, id[i], m.getAppWidgetInfo(id[i]));
            }
            host.startListening();
            OrganizerWidget.store(c, "眼镜便签\n" + note + "\n眼镜日程\n第一条");
          });
      waitText(0, note, true);
      OrganizerWidget.store(c, "眼镜便签\n已修改" + note + "\n眼镜日程\n第二条");
      waitText(0, "已修改" + note, true);
      result.putString("memo", "已收到两次 RemoteViews 更新");
      String account = "leqi-qa-" + UUID.randomUUID();
      Uri calendarUri =
          CalendarContract.Calendars.CONTENT_URI
              .buildUpon()
              .appendQueryParameter("caller_is_syncadapter", "true")
              .appendQueryParameter("account_name", account)
              .appendQueryParameter("account_type", "LOCAL")
              .build();
      ContentValues cv = new ContentValues();
      cv.put("account_name", account);
      cv.put("account_type", "LOCAL");
      cv.put("name", account);
      cv.put("calendar_displayName", "QA");
      cv.put("ownerAccount", account);
      cv.put("calendar_access_level", 700);
      cv.put("visible", 1);
      cv.put("sync_events", 1);
      cv.put("calendar_timezone", "UTC");
      calendar = c.getContentResolver().insert(calendarUri, cv);
      if (calendar == null) throw new Exception("日历未创建");
      cv.clear();
      long start = System.currentTimeMillis() + 3600000;
      cv.put("calendar_id", ContentUris.parseId(calendar));
      cv.put("title", title);
      cv.put("dtstart", start);
      cv.put("dtend", start + 60000);
      cv.put("eventTimezone", "UTC");
      event = c.getContentResolver().insert(CalendarContract.Events.CONTENT_URI, cv);
      if (event == null) throw new Exception("事件未创建");
      waitText(1, title, true);
      cv.clear();
      cv.put("title", "修改" + title);
      c.getContentResolver().update(event, cv, null, null);
      waitText(1, "修改" + title, true);
      c.getContentResolver().delete(event, null, null);
      event = null;
      waitText(1, title, false);
      result.putString("schedule", "新增、修改、删除分别触发桌面刷新");
      result.putString("ok", "true");
    } catch (Throwable e) {
      result.putString("error", e.toString());
    } finally {
      android.content.SharedPreferences.Editor restore = snapshots.edit();
      if (snapshots.getString("memos", "").contains(note)) restore.putString("memos", oldMemos);
      String lastSchedule = snapshots.getString("schedule", "");
      if (lastSchedule.equals("第一条") || lastSchedule.equals("第二条"))
        restore.putString("schedule", oldSchedule);
      restore.apply();
      OrganizerWidget.updateAll(c);
      if (event != null) c.getContentResolver().delete(event, null, null);
      if (calendar != null) c.getContentResolver().delete(calendar, null, null);
      if (host != null)
        runOnMainSync(
            () -> {
              host.stopListening();
              host.deleteHost();
            });
      finish(result.containsKey("ok") ? -1 : 0, result);
    }
  }
}
