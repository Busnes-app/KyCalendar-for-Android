package org.kysecurity.calendar

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlin.concurrent.thread

/** After an update nothing else may start the app, and an older version may have had another schedule or none. */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Not exported, and only Android itself can send this action.
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val hosted = (context.applicationContext as? CalendarApp)?.hosted ?: return
        // Reads files. Android keeps the process until finish().
        val update = goAsync()
        thread {
            try {
                hosted.keepChecks()
                hosted.reminders.tick() // an update takes the alarm away
            } finally {
                update?.finish()
            }
        }
    }
}
