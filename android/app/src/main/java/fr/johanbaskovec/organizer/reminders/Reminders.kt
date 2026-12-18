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
import fr.johanbaskovec.organizer.data.CalendarEvent
import fr.johanbaskovec.organizer.data.CalendarRepository
import fr.johanbaskovec.organizer.data.LocalDb
import fr.johanbaskovec.organizer.data.Texts
import fr.johanbaskovec.organizer.data.Todo
import fr.johanbaskovec.organizer.data.TodoRepository
import fr.johanbaskovec.organizer.data.dayName
import fr.johanbaskovec.organizer.data.dueLabel
import fr.johanbaskovec.organizer.data.expanded
import fr.johanbaskovec.organizer.data.range
import fr.johanbaskovec.organizer.data.reminderAt
import fr.johanbaskovec.organizer.data.timeName
import fr.johanbaskovec.organizer.ui.MainActivity
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
        val channel = NotificationChannel(CHANNEL, Texts.get(R.string.channel_reminders), NotificationManager.IMPORTANCE_HIGH)
        channel.description = Texts.get(R.string.channel_reminders_description)
        channel.lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        notifications.createNotificationChannel(channel)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ACCOUNT, Texts.get(R.string.channel_account), NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    /** Android 13+ asks the user first. */
    val allowed: Boolean get() = notifications.areNotificationsEnabled()

    /** Show the reminders that are due and set the alarm for the next one. */
    suspend fun update(todos: TodoRepository, calendar: CalendarRepository, now: Instant = Instant.now()) = lock.withLock {
        todos.open()
        calendar.open()
        val loggedIn = todos.session.value != null
        val todoReminders = if (!loggedIn) emptyList() else todos.data.value.todos.mapNotNull { todo ->
            todo.reminderAt()?.let { Reminder(todo.id, "${todo.due} ${todo.dueTime} ${todo.reminder}", it, ID_REMINDER) { show(todo) } }
        }
        val eventReminders = if (!loggedIn) emptyList() else eventReminders(calendar.data.value.events, now)

        val due = todos.withDb { db -> dueNow(db, todoReminders, now, loggedIn) } +
            calendar.withDb { db ->
                dueNow(db, eventReminders, now, loggedIn).also {
                    // Occurrences long past are no longer looked at: forget them.
                    val looked = eventReminders.mapTo(HashSet()) { r -> r.tag }
                    for (id in db.notifiedIds()) if (id !in looked) db.forgetNotified(id)
                }
            }
        due.forEach { it.show() }

        // Done, deleted or moved to later on another device: no longer relevant.
        val current = (todoReminders + eventReminders).filter { it.at <= now }.mapTo(HashSet()) { it.kind to it.tag }
        for (shown in notifications.activeNotifications) {
            val tag = shown.tag ?: continue
            if (shown.id in listOf(ID_REMINDER, ID_EVENT) && (shown.id to tag) !in current) notifications.cancel(tag, shown.id)
        }
        schedule((todoReminders + eventReminders).map { it.at }.filter { it > now }.minOrNull())
    }

    /** The reminders that are due and weren't shown yet; marks them as shown. */
    private fun dueNow(db: LocalDb, reminders: List<Reminder>, now: Instant, loggedIn: Boolean): List<Reminder> {
        if (!loggedIn) return emptyList()
        // First run after logging in: what's past was already shown elsewhere.
        val first = db.meta(STARTED) == null
        if (first && db.meta("cursor") != null) db.setMeta(STARTED, "1")
        return reminders.filter { it.at <= now && db.notified(it.tag) != it.key }.filter {
            db.setNotified(it.tag, it.key)
            // Late ones still count (phone off, no network), up to a point.
            !first && it.at > now - MAX_LATE
        }
    }

    /**
     * Events and the occurrences of repeating ones whose reminder is from a
     * day ago (late ones still count) to a year ahead (for the next alarm).
     */
    private fun eventReminders(events: List<CalendarEvent>, now: Instant): List<Reminder> {
        val from = now - MAX_LATE - Duration.ofDays(8) // reminders come up to a week before
        val to = now + Duration.ofDays(366)
        return events.filter { it.reminder != null }.expanded(from, to).mapNotNull { ev ->
            val at = ev.reminderAt() ?: return@mapNotNull null
            if (at < now - MAX_LATE - Duration.ofHours(1) || at > to) return@mapNotNull null
            // An occurrence: one per series and date.
            val tag = if (ev.occurrence != null) "${ev.id}/${ev.occurrence}" else ev.id
            Reminder(tag, "${ev.start} ${ev.allDay} ${ev.reminder}", at, ID_EVENT) { show(ev) }
        }
    }

    /** [key] changes when the user sets another reminder, but not with the time zone. */
    private class Reminder(val tag: String, val key: String, val at: Instant, val kind: Int, val show: () -> Unit)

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

    private fun publicReminder() = NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setColor(0xFF2563EB.toInt())
        .setContentTitle(Texts.get(R.string.reminder))
        .setCategory(NotificationCompat.CATEGORY_REMINDER)
        .build()

    private fun show(todo: Todo) {
        val done = PendingIntent.getBroadcast(
            context, 0,
            Intent(context, ReminderReceiver::class.java).setAction(ACTION_DONE).setData(uri(todo.id)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val doneAction = NotificationCompat.Action.Builder(0, Texts.get(R.string.done), done)
            .setAuthenticationRequired(true)
            .build()
        notify(
            todo.id, ID_REMINDER,
            NotificationCompat.Builder(context, CHANNEL)
                .setContentTitle(todo.title)
                .setContentText(todo.dueLabel(grace = Duration.ofMinutes(2))?.text)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicReminder())
                .setContentIntent(openApp(Intent.ACTION_VIEW, uri(todo.list)))
                .addAction(doneAction),
        )
    }

    private fun show(event: CalendarEvent) {
        val start = event.range().start
        val today = LocalDate.now()
        val text = dayName(start.toLocalDate(), today) + if (event.allDay) "" else " " + timeName(start.toLocalTime())
        notify(
            event.occurrence?.let { "${event.id}/$it" } ?: event.id, ID_EVENT,
            NotificationCompat.Builder(context, CHANNEL)
                .setContentTitle(event.title)
                .setContentText(text)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicReminder())
                .setContentIntent(openApp(Intent.ACTION_VIEW, Uri.fromParts(DAY_SCHEME, start.toLocalDate().toString(), null))),
        )
    }

    /** Without a login there are no reminders, so this must not go unnoticed. */
    fun showLoggedOut() = notify(
        null, ID_LOGGED_OUT,
        NotificationCompat.Builder(context, CHANNEL_ACCOUNT)
            .setContentTitle(Texts.get(R.string.logged_out_title))
            .setContentText(Texts.get(R.string.logged_out_text))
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
        private const val ID_EVENT = 3
        /** Opens the calendar on that day. */
        const val DAY_SCHEME = "organizer-day"
        private const val STARTED = "reminders-started"
        private val MAX_LATE: Duration = Duration.ofHours(24)

        /** Makes each todo's intents different; also says what to open. */
        private fun uri(id: String): Uri = Uri.fromParts("organizer", id, null)
    }
}
