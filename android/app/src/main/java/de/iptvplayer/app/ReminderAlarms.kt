package de.iptvplayer.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import de.iptvplayer.core.Reminder

private const val CHANNEL = "reminders"
private const val LEAD_SECS = 180L

object ReminderAlarms {
    fun schedule(app: IptvApp) {
        Thread({ runCatching { scheduleNow(app) } }, "reminder-alarm").start()
    }

    internal fun scheduleNow(app: IptvApp) {
        val alarms = app.getSystemService(AlarmManager::class.java) ?: return
        val pending = PendingIntent.getBroadcast(
            app, 0, Intent(app, ReminderReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val next = app.playlistStore.reminders().minOfOrNull { it.start }
        if (next == null) {
            alarms.cancel(pending)
            return
        }
        val at = alarmTime(next, System.currentTimeMillis())
        if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
    }

    internal fun showDue(app: IptvApp) {
        val now = System.currentTimeMillis() / 1000
        app.playlistStore.takeDueReminders(now, (LEAD_SECS + 60).toUInt()).forEach {
            app.homeAssistant.publishReminder(it.title, it.channel, it.start)
            notify(app, it, now)
        }
    }

    private fun notify(app: IptvApp, r: Reminder, now: Long) {
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, str(R.string.reminders_channel), NotificationManager.IMPORTANCE_HIGH))
            Notification.Builder(app, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(app).setPriority(Notification.PRIORITY_HIGH)
        }
        val minutes = ((r.start - now) / 60).coerceAtLeast(0)
        val open = PendingIntent.getActivity(
            app, 1, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        builder.setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(str(R.string.reminder_title, if (minutes > 0) str(R.string.in_min, minutes) else str(R.string.now_word), r.channel))
            .setContentText(r.title)
            .setContentIntent(open)
            .setAutoCancel(true)
        manager.notify("${r.url}|${r.start}".hashCode(), builder.build())
    }
}

internal fun alarmTime(startUnix: Long, nowMs: Long): Long = maxOf((startUnix - LEAD_SECS) * 1000, nowMs + 1_000)

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as IptvApp
        if (app.visible) return
        val done = goAsync()
        Thread({
            try {
                runCatching {
                    if (intent.action == null) ReminderAlarms.showDue(app)
                    ReminderAlarms.scheduleNow(app)
                }
            } finally {
                done.finish()
            }
        }, "reminder-receiver").start()
    }
}
