package org.kysecurity.calendar.remind

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.kysecurity.calendar.CalendarApp
import kotlin.concurrent.thread

/** The alarm, and what moves or loses one: a restart, another time or time zone, and leave to ring on time or to show at all. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in ACTIONS) return
        val app = context.applicationContext as? CalendarApp ?: return
        // Reads files. Android keeps the phone awake until finish().
        val look = goAsync()
        thread {
            try {
                app.replanReminders()
            } finally {
                look?.finish()
            }
        }
    }

    companion object {
        const val DUE = "org.kysecurity.calendar.REMINDER_DUE"
        private val ACTIONS = setOf(
            DUE, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
            NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED, NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED,
        )
    }
}
