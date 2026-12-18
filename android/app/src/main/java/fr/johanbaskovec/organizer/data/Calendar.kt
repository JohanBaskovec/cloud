package fr.johanbaskovec.organizer.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Calendar events, with the same fields and encrypted format as the website
// (calendar/static/store.js, now removed). Times stay readable for the server
// (it sent the websites' reminders, and will tell when its owner is busy); the
// rest is encrypted. The encrypted part also has a copy of the times, so that
// the server can't move an event unseen.

const val MAX_EVENT_TITLE = 500
const val MAX_EVENT_NOTES = 10_000

/**
 * A repeat rule, as in calendar/static/recurrence.js: every [interval]
 * days/weeks/months/years; [days] for weekly ones (0 = Sunday); ending on
 * [until] (a date, inclusive) or after [count] times, or never.
 */
@Serializable
data class Repeat(
    val freq: String,
    val interval: Int = 1,
    val days: List<Int>? = null,
    val until: String? = null,
    val count: Int? = null,
) {
    companion object {
        const val DAILY = "daily"
        const val WEEKLY = "weekly"
        const val MONTHLY = "monthly"
        const val YEARLY = "yearly"
    }
}

/**
 * An event, decrypted, as kept on this device. A series (an event with
 * [repeat]) also has [exdates]: the dates of occurrences that were deleted or
 * changed ("this event"). A changed occurrence is an event of its own with
 * [seriesId]. Timed events have UTC times ("2026-12-14T09:30:00.000Z"),
 * all-day events dates, [end] exclusive.
 */
@Serializable
data class CalendarEvent(
    val id: String,
    val title: String = "",
    val notes: String = "",
    @SerialName("all_day") val allDay: Boolean = false,
    val start: String = "",
    val end: String = "",
    /** Minutes before the start; null: no reminder. All-day events count from 9:00. */
    val reminder: Int? = null,
    val repeat: Repeat? = null,
    val exdates: List<String> = emptyList(),
    /** The reminder time for the server (unix seconds), which notified the websites. Not set for series. */
    @SerialName("remind_at") val remindAt: Long? = null,
    @SerialName("series_id") val seriesId: String? = null,
    val deleted: Boolean = false,
    @SerialName("updated_at") val updatedAt: Long = 0,
    /** Only on an occurrence of a series, as shown: its date. Never stored or sent. */
    val occurrence: String? = null,
) {
    val isSeries get() = repeat != null
}

/** Reminder choices: minutes before the start (see [reminderName]). */
val EVENT_REMINDERS: List<Int?> = listOf(null, 0, 5, 10, 15, 30, 60, 120, 1440, 2880, 10080)

// ---- What's inside the encrypted part: {title, notes, reminder}, plus {repeat, exdates} for a series ----
// ---- and {start, end, all_day, series_id}: the readable ones, as this device sent them ----

@Serializable
private data class EventSecret(
    val title: String,
    val notes: String = "",
    val reminder: Int? = null,
    val repeat: Repeat? = null,
    val exdates: List<String>? = null,
    /**
     * Copies of the readable fields: those count, whatever the server says.
     * Missing (null [start]) in events saved before, by the website or an older
     * app, which leave them out when they save: the readable ones count then.
     */
    val start: String? = null,
    val end: String? = null,
    @SerialName("all_day") val allDay: Boolean? = null,
    @SerialName("series_id") val seriesId: String? = null,
)

/** Like JSON.stringify in the browser: fields that aren't set are left out. */
private val secretJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

// ---- POST /api/sync on the calendar's server ----

@Serializable
data class WireEvent(
    val id: String,
    val data: String = "",
    @SerialName("all_day") val allDay: Boolean,
    val start: String,
    val end: String,
    @SerialName("remind_at") val remindAt: Long? = null,
    @SerialName("series_id") val seriesId: String? = null,
    val deleted: Boolean = false,
    @SerialName("updated_at") val updatedAt: Long,
)

@Serializable
data class CalendarSyncRequest(val cursor: Long, val changes: List<WireEvent>)

@Serializable
data class CalendarSyncReply(val cursor: Long, val events: List<WireEvent>)

// The same context as the website, so both can decrypt.
private fun eventContext(id: String) = "calendar-event:$id"

fun CalendarEvent.encrypted(key: ByteArray): WireEvent {
    if (deleted) return WireEvent(id, "", allDay, start, end, null, seriesId, true, updatedAt)
    val secret = EventSecret(
        title, notes, reminder, repeat, exdates.takeIf { repeat != null },
        start = start, end = end, allDay = allDay, seriesId = seriesId,
    )
    val data = E2ee.encrypt(key, secretJson.encodeToString(secret), eventContext(id))
    return WireEvent(id, data, allDay, start, end, remindAt, seriesId, false, updatedAt)
}

/** null if it can't be decrypted or has invalid dates/recurrence: skipped, as on the website. [old]: as for todos. */
fun WireEvent.decrypted(key: ByteArray, old: List<ByteArray> = emptyList()): CalendarEvent? {
    if (deleted) return CalendarEvent(id, allDay = allDay, start = start, end = end, seriesId = seriesId, deleted = true, updatedAt = updatedAt)
    return runCatching { secretJson.decodeFromString<EventSecret>(E2ee.decrypt(listOf(key) + old, data, eventContext(id))) }.mapCatching {
        // With the copies, the server's version of the times doesn't matter.
        val copied = it.start != null
        val event = CalendarEvent(
            id, it.title, it.notes,
            allDay = if (copied) it.allDay ?: false else allDay,
            start = if (copied) it.start!! else start,
            end = if (copied) it.end ?: end else end,
            reminder = it.reminder, repeat = it.repeat, exdates = it.exdates ?: emptyList(), remindAt = remindAt,
            seriesId = if (copied) it.seriesId else seriesId,
            deleted = false, updatedAt = updatedAt,
        )
        validateEvent(event)
        event
    }.getOrNull()
}

private val VALID_FREQS = setOf(Repeat.DAILY, Repeat.WEEKLY, Repeat.MONTHLY, Repeat.YEARLY)

private fun validateEvent(event: CalendarEvent) {
    val r = event.range()
    require(if (event.allDay) r.start < r.end else r.start <= r.end) { "invalid event range" }
    for (ex in event.exdates) java.time.LocalDate.parse(ex)
    event.repeat?.let { rule ->
        require(rule.freq in VALID_FREQS) { "invalid repeat freq" }
        require(rule.interval in 1..1000) { "invalid repeat interval" }
        rule.days?.let { days -> require(days.all { it in 0..6 }) { "invalid repeat days" } }
        rule.until?.let { java.time.LocalDate.parse(it) }
        rule.count?.let { require(it in 1..100_000) { "invalid repeat count" } }
    }
}
