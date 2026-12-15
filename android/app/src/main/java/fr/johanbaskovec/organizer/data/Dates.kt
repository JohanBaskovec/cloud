package fr.johanbaskovec.organizer.data

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit

// Due dates and reminder times, with the same rules as todo/static/dates.js.
// A due date is a local calendar day with an optional local time: "due Monday"
// stays Monday wherever the phone is.

/** Reminder choices: minutes before the due time. */
val REMINDERS: List<Pair<Int?, String>> = listOf(
    null to "No reminder", 0 to "At due time", 15 to "15 minutes before", 60 to "1 hour before",
    1440 to "1 day before", 10080 to "1 week before",
)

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
 * `remind_at` for the server, which notifies the browsers: null when there's
 * nothing to send. A time already past is only kept if it didn't change (e.g.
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
    0L -> "Today"
    1L -> "Tomorrow"
    -1L -> "Yesterday"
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
        !done && !moment.atZone(now.zone).plus(grace).isAfter(now) -> DueLabel("Overdue · $text", DueState.OVERDUE)
        day == now.toLocalDate() -> DueLabel(text, DueState.TODAY)
        else -> DueLabel(text, DueState.LATER)
    }
}
