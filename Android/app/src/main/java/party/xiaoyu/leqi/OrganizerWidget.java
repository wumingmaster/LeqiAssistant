package party.xiaoyu.leqi;

import android.Manifest;
import android.app.PendingIntent;
import android.appwidget.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CalendarContract.Instances;
import android.widget.RemoteViews;
import java.text.DateFormat;
import java.util.Date;

public class OrganizerWidget extends AppWidgetProvider {
  public static final class Schedule extends OrganizerWidget {}

  static void updateAll(Context c) {
    AppWidgetManager m = AppWidgetManager.getInstance(c);
    for (Class<?> type : new Class<?>[] {OrganizerWidget.class, Schedule.class})
      update(c, m, m.getAppWidgetIds(new ComponentName(c, type)), type == Schedule.class);
    WidgetCalendarJob.schedule(c, false);
  }

  @Override
  public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
    update(c, m, ids, this instanceof Schedule);
    if (this instanceof Schedule) WidgetCalendarJob.schedule(c, false);
  }

  @Override
  public void onDisabled(Context c) {
    if (this instanceof Schedule) WidgetCalendarJob.schedule(c, false);
  }

  static void store(Context c, String text) {
    int split = text.indexOf("\n眼镜日程\n");
    if (!text.startsWith("眼镜便签\n") || split < 0) return;
    c.getSharedPreferences("organizer", 0)
        .edit()
        .putString("memos", text.substring(5, split).trim())
        .putString("schedule", text.substring(split + 6).trim())
        .apply();
    updateAll(c);
  }

  private static void update(Context c, AppWidgetManager m, int[] ids, boolean schedule) {
    if (ids.length == 0) return;
    String key = schedule ? "schedule" : "memos", title = schedule ? "眼镜日程" : "眼镜便签";
    String text = c.getSharedPreferences("organizer", 0).getString(key, "打开乐奇助手同步");
    if (schedule
        && c.checkSelfPermission(Manifest.permission.READ_CALENDAR)
            == PackageManager.PERMISSION_GRANTED) {
      long now = System.currentTimeMillis();
      try (Cursor events =
          Instances.query(
              c.getContentResolver(),
              new String[] {Instances.TITLE, Instances.BEGIN},
              now,
              now + 30L * 86400000)) {
        if (events != null) {
          StringBuilder b = new StringBuilder();
          while (b.length() < 240 && events.moveToNext())
            b.append(DateFormat.getDateTimeInstance(3, 3).format(new Date(events.getLong(1))))
                .append("  ")
                .append(events.getString(0))
                .append("\n");
          text = b.length() == 0 ? "最近 30 天暂无系统日程" : b.toString().trim();
        }
      } catch (RuntimeException ignored) {
      }
    }
    for (int id : ids) {
      RemoteViews view = new RemoteViews(c.getPackageName(), R.layout.organizer_widget);
      view.setTextViewText(R.id.title, title);
      view.setTextViewText(R.id.summary, text);
      Intent intent =
          new Intent(
              Intent.ACTION_VIEW, Uri.parse("leqiassistant://" + key), c, MainActivity.class);
      view.setOnClickPendingIntent(
          R.id.widget,
          PendingIntent.getActivity(
              c, id, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
      m.updateAppWidget(id, view);
    }
  }
}
