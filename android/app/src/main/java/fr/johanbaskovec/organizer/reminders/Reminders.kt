package fr.johanbaskovec.organizer.reminders

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import fr.johanbaskovec.organizer.R
import fr.johanbaskovec.organizer.data.Todo
import fr.johanbaskovec.organizer.data.TodoRepository
import fr.johanbaskovec.organizer.data.dueLabel
import fr.johanbaskovec.organizer.data.reminderAt
import fr.johanbaskovec.organizer.ui.MainActivity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import java.time.Instant

/**
 * Reminders, entirely on the phone (no server needed). One alarm is set, for
 * the next reminder; when it rings, [update] shows what's due and sets the
 * following one. It also runs after every change and after a restart.
 */
class Reminders(private val context: Context) {
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val notifications = NotificationManagerCompat.from(context)
    private val lock = Mutex()

    init {
        val channel = NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH)
        channel.description = "When a todo is due"
        notifications.createNotificationChannel(channel)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ACCOUNT, "Account", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    /** Android 13+ asks the user first. */
    val allowed: Boolean get() = notifications.areNotificationsEnabled()

    /** Show the reminders that are due and set the alarm for the next one. */
    suspend fun update(repository: TodoRepository, now: Instant = Instant.now()) = lock.withLock {
        repository.open()
        val todos = if (repository.session.value == null) emptyList() else repository.data.value.todos
        val reminders = todos.mapNotNull { todo -> todo.reminderAt()?.let { Reminder(todo, it) } }

        val due = repository.withDb { db ->
            if (repository.session.value == null) return@withDb emptyList()
            // First run after logging in: what's past was already shown elsewhere.
            val first = db.meta(STARTED) == null
            if (first && db.meta("cursor") != null) db.setMeta(STARTED, "1")
            reminders.filter { it.at <= now && db.notified(it.todo.id) != it.key }.filter {
                db.setNotified(it.todo.id, it.key)
                // Late ones still count (phone off, no network), up to a point.
                !first && it.at > now - MAX_LATE
            }
        }
        due.forEach { show(it.todo) }

        // Done, deleted or moved to later on another device: no longer relevant.
        val current = reminders.filter { it.at <= now }.mapTo(HashSet()) { it.todo.id }
        for (shown in notifications.activeNotifications) {
            val id = shown.tag ?: continue
            if (shown.id == ID_REMINDER && id !in current) notifications.cancel(id, ID_REMINDER)
        }
        schedule(reminders.map { it.at }.filter { it > now }.minOrNull())
    }

    private class Reminder(val todo: Todo, val at: Instant) {
        /** Changes when the user sets another reminder, but not with the time zone. */
        val key get() = "${todo.due} ${todo.dueTime} ${todo.reminder}"
    }

    private fun schedule(next: Instant?) {
        val intent = PendingIntent.getBroadcast(
            context, 0, Intent(context, ReminderReceiver::class.java).setAction(ACTION_ALARM),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (next == null) return alarms.cancel(intent)
        if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.toEpochMilli(), intent)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.toEpochMilli(), intent)
        }
    }

    private fun show(todo: Todo) {
        val done = PendingIntent.getBroadcast(
            context, 0,
            Intent(context, ReminderReceiver::class.java).setAction(ACTION_DONE).setData(uri(todo.id)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        notify(
            todo.id, ID_REMINDER,
            NotificationCompat.Builder(context, CHANNEL)
                .setContentTitle(todo.title)
                .setContentText(todo.dueLabel(grace = Duration.ofMinutes(2))?.text)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(openApp(Intent.ACTION_VIEW, uri(todo.list)))
                .addAction(0, "Done", done),
        )
    }

    /** Without a login there are no reminders, so this must not go unnoticed. */
    fun showLoggedOut() = notify(
        null, ID_LOGGED_OUT,
        NotificationCompat.Builder(context, CHANNEL_ACCOUNT)
            .setContentTitle("You've been logged out")
            .setContentText("Log in again to get your reminders.")
            .setContentIntent(openApp(Intent.ACTION_MAIN, null)),
    )

    fun cancelLoggedOut() = notifications.cancel(ID_LOGGED_OUT)

    private fun openApp(action: String, data: Uri?) = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java).setAction(action).setData(data),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notify(tag: String?, id: Int, builder: NotificationCompat.Builder) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val notification = builder.setSmallIcon(R.drawable.ic_notification).setColor(0xFF2563EB.toInt()).setAutoCancel(true).build()
        notifications.notify(tag, id, notification)
    }

    fun cancel(todoId: String) = notifications.cancel(todoId, ID_REMINDER)

    companion object {
        const val ACTION_ALARM = "fr.johanbaskovec.organizer.ALARM"
        const val ACTION_DONE = "fr.johanbaskovec.organizer.DONE"
        private const val CHANNEL = "reminders"
        private const val CHANNEL_ACCOUNT = "account"
        private const val ID_REMINDER = 1
        private const val ID_LOGGED_OUT = 2
        private const val STARTED = "reminders-started"
        private val MAX_LATE: Duration = Duration.ofHours(24)

        /** Makes each todo's intents different; also says what to open. */
        private fun uri(id: String): Uri = Uri.fromParts("organizer", id, null)
    }
}
