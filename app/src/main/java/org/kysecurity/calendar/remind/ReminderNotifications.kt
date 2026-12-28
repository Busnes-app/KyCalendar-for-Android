package org.kysecurity.calendar.remind

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.text.format.DateFormat
import org.kysecurity.calendar.MainActivity
import org.kysecurity.calendar.R
import org.kysecurity.calendar.core.remind.ReminderPhone
import org.kysecurity.calendar.core.remind.Slot
import java.util.Date

/**
 * Reminders as Android shows them. They say when something starts and never what: titles can't be read
 * on a locked phone, and other apps may be allowed to read notifications.
 */
class ReminderNotifications(private val context: Context) : ReminderPhone {
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val alarms = context.getSystemService(AlarmManager::class.java)

    /** The person lets the app show reminders, and hasn't turned their channel off. */
    override val allowed: Boolean
        get() = notifications.areNotificationsEnabled() &&
            notifications.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    /** Android rings at the minute; otherwise it may be some minutes late. */
    val exact: Boolean get() = alarms.canScheduleExactAlarms()

    override fun shown(): Set<String> = notifications.activeNotifications.filter { it.id == ID }.mapNotNull { it.tag }.toSet()

    override fun show(slot: Slot, forMs: Long) {
        val title = context.getString(R.string.reminder_channel)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_HIGH))
        val text = if (slot.allDay) {
            context.getString(R.string.reminder_all_day)
        } else {
            context.getString(R.string.reminder_at, DateFormat.getTimeFormat(context).format(Date(slot.startMs)))
        }
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE,
        )
        fun base() = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_reminder)
            .setCategory(Notification.CATEGORY_EVENT)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setTimeoutAfter(forMs.coerceAtLeast(1))
        val public = base().setContentTitle(title).build()
        notifications.notify(slot.tag, ID, base().setContentTitle(text).setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public).build())
    }

    override fun cancel(tag: String) = notifications.cancel(tag, ID)

    override fun wakeAt(atMs: Long, exact: Boolean) = when {
        exact && this.exact -> alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, alarm())
        // Another look wakes the phone too: the reminders after it hang on it.
        else -> alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, alarm())
    }

    override fun clear() {
        alarms.cancel(alarm())
        notifications.cancelAll() // also one that isn't listed yet; the app has no others
    }

    /** Always the same one, so that setting it replaces the one before. */
    private fun alarm() = PendingIntent.getBroadcast(
        context, 0, Intent(context, ReminderReceiver::class.java).setAction(ReminderReceiver.DUE), PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        const val CHANNEL = "reminders"
        const val ID = 1

        fun settings(context: Context): Intent =
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    }
}
