package fr.johanbaskovec.organizer.reminders

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import fr.johanbaskovec.organizer.App
import kotlinx.coroutines.launch

/** The alarm rang, "Done" was tapped, or something cleared or shifted the alarm (restart, update, clock or time zone change). */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as App
        val result = goAsync()
        app.scope.launch {
            try {
                app.repository.open()
                val id = intent.data?.schemeSpecificPart
                if (intent.action == Reminders.ACTION_DONE && id != null) {
                    app.reminders.cancel(id)
                    app.repository.editTodo(id) { it.copy(done = true) }
                } else {
                    app.updateReminders()
                }
            } finally {
                result.finish()
            }
        }
    }
}
