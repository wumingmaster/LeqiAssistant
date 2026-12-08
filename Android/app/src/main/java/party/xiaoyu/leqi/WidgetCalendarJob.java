package party.xiaoyu.leqi;

import android.Manifest;
import android.app.job.*;
import android.appwidget.AppWidgetManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.provider.CalendarContract;

/**
 * Refresh calendar widgets when the calendar provider changes, including while the UI is closed.
 */
public final class WidgetCalendarJob extends JobService {
  private static final int JOB = 42806;

  static void schedule(Context context, boolean replace) {
    JobScheduler scheduler = context.getSystemService(JobScheduler.class);
    boolean needed =
        context.checkSelfPermission(Manifest.permission.READ_CALENDAR)
                == PackageManager.PERMISSION_GRANTED
            && AppWidgetManager.getInstance(context)
                    .getAppWidgetIds(new ComponentName(context, OrganizerWidget.Schedule.class))
                    .length
                > 0;
    if (!needed) {
      scheduler.cancel(JOB);
      return;
    }
    if (!replace && scheduler.getPendingJob(JOB) != null) return;
    scheduler.schedule(
        new JobInfo.Builder(JOB, new ComponentName(context, WidgetCalendarJob.class))
            .addTriggerContentUri(
                new JobInfo.TriggerContentUri(
                    CalendarContract.CONTENT_URI,
                    JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
            .setTriggerContentUpdateDelay(700)
            .setTriggerContentMaxDelay(2500)
            .build());
  }

  @Override
  public boolean onStartJob(JobParameters p) {
    OrganizerWidget.updateAll(this);
    schedule(this, true);
    return false;
  }

  @Override
  public boolean onStopJob(JobParameters p) {
    return true;
  }
}
