package fr.johanbaskovec.organizer.data

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.UUID

// Events and repeating events, with the same rules as the website:
// calendar/static/views.js (dates), recurrence.js (expanding a series into
// occurrences) and series.js ("this event", "this and following", "all
// events"). Everything is in the phone's time zone: a 10:00 event stays at
// 10:00 across summer/winter time. An occurrence is identified by its date.

/** [start, end) of an event, in the phone's time zone. All-day events span whole days. */
class EventRange(val start: ZonedDateTime, val end: ZonedDateTime)

fun CalendarEvent.range(zone: ZoneId = ZoneId.systemDefault()): EventRange =
    if (allDay) EventRange(LocalDate.parse(start).atStartOfDay(zone), LocalDate.parse(end).atStartOfDay(zone))
    else EventRange(OffsetDateTime.parse(start).atZoneSameInstant(zone), OffsetDateTime.parse(end).atZoneSameInstant(zone))

/** Like the browser's toISOString(): "2026-12-14T09:30:00.000Z". */
private val ISO = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

/** Stored form of a local time: a date for all-day events, else UTC. */
fun stored(time: ZonedDateTime, allDay: Boolean): String =
    if (allDay) time.toLocalDate().toString() else ISO.format(time.toInstant().truncatedTo(ChronoUnit.MILLIS))

fun mondayOf(day: LocalDate): LocalDate = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/** The browser's day numbers: 0 = Sunday … 6 = Saturday. */
val LocalDate.jsDay: Int get() = dayOfWeek.value % 7

/** Events overlapping [day], all-day ones first, then by start time. */
fun List<CalendarEvent>.on(day: LocalDate, zone: ZoneId = ZoneId.systemDefault()): List<CalendarEvent> {
    val dayStart = day.atStartOfDay(zone).toInstant()
    val dayEnd = day.plusDays(1).atStartOfDay(zone).toInstant()
    return map { it to it.range(zone) }
        .filter { (_, r) -> r.start.toInstant() < dayEnd && (r.end.toInstant() > dayStart || (r.start == r.end && r.start.toInstant() >= dayStart)) }
        .sortedWith(compareBy({ !it.first.allDay }, { it.second.start.toInstant() }))
        .map { it.first }
}

// ---- Expanding a series ----

private const val MAX_PERIODS = 100_000 // safety net against looping forever

/** Weekdays of a weekly rule, in week order (Monday first). */
private fun weekdays(rule: Repeat, first: LocalDate): List<Int> =
    (rule.days?.takeIf { it.isNotEmpty() } ?: listOf(first.jsDay)).sortedBy { (it + 6) % 7 }

/** The rule's dates in period number [k] (counted in rule units from [first]). */
private fun datesInPeriod(rule: Repeat, first: LocalDate, k: Long): List<LocalDate> = when (rule.freq) {
    Repeat.DAILY -> listOf(first.plusDays(k))
    Repeat.WEEKLY -> {
        val week = mondayOf(first).plusWeeks(k)
        weekdays(rule, first).map { week.plusDays(((it + 6) % 7).toLong()) }
    }
    // Same day of the month; months without it (e.g. the 31st) are skipped.
    Repeat.MONTHLY -> YearMonth.from(first).plusMonths(k).let { if (first.dayOfMonth <= it.lengthOfMonth()) listOf(it.atDay(first.dayOfMonth)) else emptyList() }
    // 29 February: leap years only.
    Repeat.YEARLY -> YearMonth.of(first.year + k.toInt(), first.month).let { if (first.dayOfMonth <= it.lengthOfMonth()) listOf(it.atDay(first.dayOfMonth)) else emptyList() }
    else -> emptyList()
}

/** Rule units (days, weeks, …) from [first] to [day]. */
private fun unitsBetween(freq: String, first: LocalDate, day: LocalDate): Long {
    val months = (day.year - first.year) * 12L + day.monthValue - first.monthValue
    return when (freq) {
        Repeat.DAILY -> ChronoUnit.DAYS.between(first, day)
        Repeat.WEEKLY -> Math.floorDiv(ChronoUnit.DAYS.between(mondayOf(first), day), 7L)
        Repeat.MONTHLY -> months
        Repeat.YEARLY -> Math.floorDiv(months, 12L)
        else -> 0
    }
}

/**
 * The series' dates, in order, from [first] on, skipped ones included (they
 * count towards `count`, as in iCalendar). [from]: dates before it aren't needed.
 */
fun ruleDates(rule: Repeat, first: LocalDate, from: LocalDate = first): Sequence<LocalDate> = sequence {
    val interval = maxOf(1, rule.interval).toLong()
    val until = rule.until?.let(LocalDate::parse)
    val count = rule.count?.takeIf { it > 0 }
    // Without a count, jump straight to the periods near `from`.
    var period = if (count != null) 0 else maxOf(0, Math.floorDiv(unitsBetween(rule.freq, first, from), interval) - 1)
    var n = 0
    repeat(MAX_PERIODS) {
        for (day in datesInPeriod(rule, first, period * interval)) {
            if (day < first) continue
            if ((until != null && day > until) || (count != null && n >= count)) return@sequence
            n++
            yield(day)
        }
        period++
    }
}

/** The occurrence of [series] on [day]: a copy with that occurrence's times, and [CalendarEvent.occurrence] set. */
private fun occurrenceOn(series: CalendarEvent, day: LocalDate, zone: ZoneId): CalendarEvent {
    val r = series.range(zone)
    val (start, end) = if (series.allDay) {
        day.atStartOfDay(zone) to day.plusDays(ChronoUnit.DAYS.between(r.start.toLocalDate(), r.end.toLocalDate())).atStartOfDay(zone)
    } else {
        // Same clock time; the length in real time.
        val s = ZonedDateTime.of(day, LocalTime.of(r.start.hour, r.start.minute), zone)
        s to s.plus(Duration.between(r.start, r.end))
    }
    return series.copy(start = stored(start, series.allDay), end = stored(end, series.allDay), occurrence = day.toString())
}

/** Occurrences of [series] overlapping [from, to), skipped dates left out. */
fun occurrences(series: CalendarEvent, from: Instant, to: Instant, zone: ZoneId = ZoneId.systemDefault()): List<CalendarEvent> {
    val rule = series.repeat ?: return emptyList()
    val r = series.range(zone)
    val excluded = series.exdates.toSet()
    // Occurrences that started before `from` may still be going on.
    val lookBack = from.minus(Duration.between(r.start, r.end)).minus(Duration.ofDays(1))
    val out = mutableListOf<CalendarEvent>()
    for (day in ruleDates(rule, r.start.toLocalDate(), lookBack.atZone(zone).toLocalDate())) {
        if (!day.atStartOfDay(zone).toInstant().isBefore(to)) break
        if (day.toString() in excluded) continue
        val occ = occurrenceOn(series, day, zone)
        val o = occ.range(zone)
        val os = o.start.toInstant()
        val oe = o.end.toInstant()
        if (os < to && (oe > from || (os == oe && os >= from))) out += occ
    }
    return out
}

/** All events to show in [from, to): series replaced by their occurrences. */
fun List<CalendarEvent>.expanded(from: Instant, to: Instant, zone: ZoneId = ZoneId.systemDefault()): List<CalendarEvent> =
    flatMap { if (it.isSeries) occurrences(it, from, to, zone) else listOf(it) }

/** The first date of the series (its first occurrence, unless skipped). */
fun firstDate(series: CalendarEvent, zone: ZoneId = ZoneId.systemDefault()): LocalDate? =
    ruleDates(series.repeat!!, series.range(zone).start.toLocalDate()).firstOrNull()

/** How many of the series' dates come before [day] (skipped ones included). */
fun countBefore(series: CalendarEvent, day: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Int =
    ruleDates(series.repeat!!, series.range(zone).start.toLocalDate()).takeWhile { it < day }.count()

// ---- Reminders ----

/** When to remind (unix seconds), [reminder] minutes before [start]. All-day events count from 9:00 on their first day. */
fun remindAt(allDay: Boolean, start: ZonedDateTime, reminder: Int?): Long? {
    if (reminder == null) return null
    val base = if (allDay) start.toLocalDate().atTime(9, 0).atZone(start.zone) else start
    return Math.floorDiv(base.toInstant().toEpochMilli() - reminder * 60_000L, 1000L)
}

/** The reminder of an event or occurrence, as a moment; null without one. */
fun CalendarEvent.reminderAt(zone: ZoneId = ZoneId.systemDefault()): Instant? =
    remindAt(allDay, range(zone).start, reminder)?.let(Instant::ofEpochSecond)

/** How far ahead devices compute a series' reminders for the server. */
const val REMINDER_HORIZON_DAYS = 60L
private const val MAX_REMINDERS = 150 // the server accepts 200

/**
 * The reminders of the series' occurrences from an hour ago (the server still
 * sends reminders up to an hour late) to the horizon: what the server needs to
 * send them to the browsers.
 */
fun upcomingReminders(series: CalendarEvent, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): List<OccurrenceReminder> {
    val reminder = series.reminder ?: return emptyList()
    val earliest = now.epochSecond - 3600
    val latest = now.epochSecond + REMINDER_HORIZON_DAYS * 86_400
    // Reminders come up to `reminder` minutes before the occurrence (all-day
    // ones: from 9:00 that day): look at a wider range, then filter exactly.
    val margin = Duration.ofMinutes(reminder + 24L * 60)
    val from = Instant.ofEpochSecond(earliest).minus(Duration.ofDays(1))
    val to = Instant.ofEpochSecond(latest).plus(margin)
    return occurrences(series, from, to, zone)
        .map { OccurrenceReminder(remindAt(it.allDay, it.range(zone).start, it.reminder)!!, it.start, it.end) }
        .filter { it.remindAt in earliest..latest }
        .take(MAX_REMINDERS)
}

// ---- Saving from the editor; "this event", "this and following", "all events" (series.js) ----

/** What the editor form says. [start]/[end] stored as for an event (end exclusive for all-day ones). */
data class Draft(
    val title: String,
    val notes: String,
    val allDay: Boolean,
    val start: String,
    val end: String,
    val reminder: Int?,
    val repeat: Repeat?,
) {
    fun range(zone: ZoneId = ZoneId.systemDefault()) = CalendarEvent("", allDay = allDay, start = start, end = end).range(zone)
}

fun newEventId(): String = UUID.randomUUID().toString()

/** Whether two repeat rules are the same (null: doesn't repeat). */
fun sameRule(a: Repeat?, b: Repeat?): Boolean = ruleKey(a) == ruleKey(b)

private fun ruleKey(r: Repeat?): List<Any?> {
    if (r == null) return listOf("none")
    val days = if (r.freq == Repeat.WEEKLY) (r.days ?: emptyList()).sorted() else emptyList()
    return listOf(r.freq, maxOf(1, r.interval), days, r.until, r.count)
}

/** The event [base] (or a new one: just an id) with the draft applied. */
fun fromDraft(base: CalendarEvent, draft: Draft, zone: ZoneId = ZoneId.systemDefault()): CalendarEvent {
    val ev = base.copy(
        title = draft.title, notes = draft.notes, allDay = draft.allDay, start = draft.start, end = draft.end,
        reminder = draft.reminder, repeat = draft.repeat, deleted = false, occurrence = null, // never save an occurrence as such
    )
    // A series' reminders go to the server as a schedule.
    return if (draft.repeat != null) ev.copy(remindAt = null)
    else ev.copy(remindAt = remindAt(draft.allDay, draft.range(zone).start, draft.reminder), exdates = emptyList())
}

private fun daysBetween(a: ZonedDateTime, b: ZonedDateTime) = ChronoUnit.DAYS.between(a.toLocalDate(), b.toLocalDate())
private fun shiftDates(dates: List<String>, days: Long) = if (days == 0L) dates else dates.map { LocalDate.parse(it).plusDays(days).toString() }
private fun startsOnOrAfter(ev: CalendarEvent, date: String, zone: ZoneId) = ev.range(zone).start.toLocalDate().toString() >= date

/** Skip the occurrence on [date] (deleted, or replaced by its own event). */
private fun withoutDate(series: CalendarEvent, date: String) =
    series.copy(exdates = if (date in series.exdates) series.exdates else series.exdates + date)

/** The series cut short: its last occurrence is the one before [date]. */
private fun endBefore(series: CalendarEvent, date: String) = series.copy(
    repeat = series.repeat!!.copy(count = null, until = LocalDate.parse(date).minusDays(1).toString()),
    exdates = series.exdates.filter { it < date },
)

private fun isFirst(series: CalendarEvent, occ: CalendarEvent, zone: ZoneId) =
    (firstDate(series, zone) ?: LocalDate.of(1970, 1, 1)).toString() == occ.occurrence

/**
 * "This event": the occurrence becomes an event of its own, linked to the
 * series (so deleting the series deletes it), and the series skips that date.
 */
fun editThis(series: CalendarEvent, occ: CalendarEvent, draft: Draft, zone: ZoneId = ZoneId.systemDefault()): List<CalendarEvent> = listOf(
    withoutDate(series, occ.occurrence!!),
    fromDraft(CalendarEvent(newEventId(), seriesId = series.id), draft.copy(repeat = null), zone),
)

/** "All events": the change applies to the series. A changed time or date moves every occurrence the same way. */
fun editAll(series: CalendarEvent, occ: CalendarEvent, draft: Draft, zone: ZoneId = ZoneId.systemDefault()): List<CalendarEvent> {
    if (draft.repeat == null) return listOf(fromDraft(series, draft, zone)) // no longer repeats: just this event
    val days = daysBetween(occ.range(zone).start, draft.range(zone).start)
    val (start, end) = movedBy(series, draft, days, zone)
    return listOf(fromDraft(
        series.copy(exdates = shiftDates(series.exdates, days)),
        draft.copy(start = start, end = end, repeat = shiftWeekdays(draft.repeat, series.repeat!!, days)),
        zone,
    ))
}

/** Moving a weekly event's day moves its weekdays too (Mon+Wed a day later: Tue+Thu), unless they were changed as well. */
private fun shiftWeekdays(rule: Repeat, oldRule: Repeat, days: Long): Repeat {
    if (rule.freq != Repeat.WEEKLY || oldRule.freq != Repeat.WEEKLY || days % 7 == 0L) return rule
    if ((rule.days ?: emptyList()).sorted() != (oldRule.days ?: emptyList()).sorted()) return rule
    return rule.copy(days = rule.days?.map { Math.floorMod(it + days, 7L).toInt() })
}

/** The series' first start and end, moved by [days], at the draft's time of day and with its length. */
private fun movedBy(series: CalendarEvent, draft: Draft, days: Long, zone: ZoneId): Pair<String, String> {
    val d = draft.range(zone)
    val day = series.range(zone).start.toLocalDate().plusDays(days)
    val start = if (draft.allDay) day.atStartOfDay(zone) else ZonedDateTime.of(day, LocalTime.of(d.start.hour, d.start.minute), zone)
    val end = if (draft.allDay) day.plusDays(daysBetween(d.start, d.end)).atStartOfDay(zone) else start.plus(Duration.between(d.start, d.end))
    return stored(start, draft.allDay) to stored(end, draft.allDay)
}

/**
 * "This and following": the series ends before this occurrence, and a new
 * series (with the change) starts with it. Later skipped dates and changed
 * occurrences move to the new series.
 */
fun editFollowing(
    series: CalendarEvent, occ: CalendarEvent, draft: Draft, overrides: List<CalendarEvent>, zone: ZoneId = ZoneId.systemDefault(),
): List<CalendarEvent> {
    if (isFirst(series, occ, zone)) return editAll(series, occ, draft, zone)
    val date = occ.occurrence!!
    val head = endBefore(series, date)
    if (draft.repeat == null) return listOf(head, fromDraft(CalendarEvent(newEventId()), draft, zone))

    val days = daysBetween(occ.range(zone).start, draft.range(zone).start)
    var repeat = shiftWeekdays(draft.repeat, series.repeat!!, days)
    if (repeat.count != null && repeat.count == series.repeat.count) {
        // "After 10 times" still means 10 in all, not 10 more.
        repeat = repeat.copy(count = maxOf(1, repeat.count - countBefore(series, LocalDate.parse(date), zone)))
    }
    val later = series.exdates.filter { it >= date }
    val tail = fromDraft(CalendarEvent(newEventId(), exdates = shiftDates(later, days)), draft.copy(repeat = repeat), zone)
    val moved = overrides.filter { startsOnOrAfter(it, date, zone) }.map { it.copy(seriesId = tail.id) }
    return listOf(head, tail) + moved
}

fun deleteThis(series: CalendarEvent, occ: CalendarEvent): List<CalendarEvent> = listOf(withoutDate(series, occ.occurrence!!))

/** The series and its changed occurrences. */
fun deleteAll(series: CalendarEvent, overrides: List<CalendarEvent>): List<CalendarEvent> =
    (listOf(series) + overrides).map { it.copy(deleted = true) }

fun deleteFollowing(series: CalendarEvent, occ: CalendarEvent, overrides: List<CalendarEvent>, zone: ZoneId = ZoneId.systemDefault()): List<CalendarEvent> {
    if (isFirst(series, occ, zone)) return deleteAll(series, overrides)
    val date = occ.occurrence!!
    return listOf(endBefore(series, date)) + overrides.filter { startsOnOrAfter(it, date, zone) }.map { it.copy(deleted = true) }
}
