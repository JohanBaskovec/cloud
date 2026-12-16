package fr.johanbaskovec.organizer.data

import fr.johanbaskovec.organizer.R
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit

// Due dates and reminder times, with the rules the website had (todo/static/dates.js).
// A due date is a local calendar day with an optional local time: "due Monday"
// stays Monday wherever the phone is.

/** Reminder choices: minutes before the due time. */
val REMINDERS: List<Int?> = listOf(null, 0, 15, 60, 1440, 10080)

/** "No reminder", "At due time" (or "At start time" for an [event]), "15 minutes before", "1 day before"… */
fun reminderName(minutes: Int?, event: Boolean = false): String = when {
    minutes == null -> Texts.get(R.string.no_reminder)
    minutes == 0 -> Texts.get(if (event) R.string.at_start_time else R.string.at_due_time)
    minutes % 10080 == 0 -> Texts.plural(R.plurals.weeks_before, minutes / 10080, minutes / 10080)
    minutes % 1440 == 0 -> Texts.plural(R.plurals.days_before, minutes / 1440, minutes / 1440)
    minutes % 60 == 0 -> Texts.plural(R.plurals.hours_before, minutes / 60, minutes / 60)
    else -> Texts.plural(R.plurals.minutes_before, minutes, minutes)
}

/** Todos due on a day without a time count from this hour for reminders. */
private val DAY_REMINDER_TIME: LocalTime = LocalTime.of(9, 0)

val Todo.dueDay: LocalDate? get() = due?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
val Todo.dueClock: LocalTime? get() = dueTime?.let { runCatching { LocalTime.parse(it) }.getOrNull() }

/** "14:30", as the website writes it. */
fun LocalTime.hhmm(): String = format(DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.ROOT))

/** The moment of the todo's reminder, in this phone's time zone, or null without one. */
fun Todo.reminderAt(zone: ZoneId = ZoneId.systemDefault()): Instant? {
    if (done || deleted || reminder == null) return null
    val day = dueDay ?: return null
    // Exact minutes before (like the website), not "same clock time the day before".
    return day.atTime(dueClock ?: DAY_REMINDER_TIME).atZone(zone).toInstant().minusSeconds(reminder * 60L)
}

/**
 * `remind_at` for the server, which notified the websites (it still stores
 * it, unencrypted: see README.md): null when there's nothing to send. A time already past is only kept if it didn't change (e.g.
 * renaming a todo whose reminder was sent), so setting a reminder for a moment
 * that has passed doesn't notify at once.
 */
fun Todo.remindAtForServer(previous: Long?, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): Long? {
    val at = reminderAt(zone) ?: return null
    return at.epochSecond.takeIf { !at.isBefore(now) || it == previous }
}

enum class DueState { OVERDUE, TODAY, LATER }
data class DueLabel(val text: String, val state: DueState)

fun dayName(day: LocalDate, today: LocalDate): String = when (ChronoUnit.DAYS.between(today, day)) {
    0L -> Texts.get(R.string.today)
    1L -> Texts.get(R.string.tomorrow)
    -1L -> Texts.get(R.string.yesterday)
    in 2..6 -> day.format(DateTimeFormatter.ofPattern("EEEE"))
    else -> day.format(DateTimeFormatter.ofPattern(if (day.year == today.year) "EEE d MMM" else "d MMM yyyy"))
}

fun timeName(time: LocalTime): String = time.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))

/** [grace]: how long after the due time it still isn't called overdue. */
fun Todo.dueLabel(now: ZonedDateTime = ZonedDateTime.now(), grace: Duration = Duration.ZERO): DueLabel? {
    val day = dueDay ?: return null
    val text = dayName(day, now.toLocalDate()) + (dueClock?.let { " " + timeName(it) } ?: "")
    // Without a time it's only overdue once the day is over.
    val moment = dueClock?.let { day.atTime(it) } ?: day.plusDays(1).atStartOfDay()
    return when {
        !done && !moment.atZone(now.zone).plus(grace).isAfter(now) -> DueLabel(Texts.get(R.string.overdue, text), DueState.OVERDUE)
        day == now.toLocalDate() -> DueLabel(text, DueState.TODAY)
        else -> DueLabel(text, DueState.LATER)
    }
}
