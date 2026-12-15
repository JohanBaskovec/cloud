package fr.johanbaskovec.organizer.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Calendar events, with the same fields and encrypted format as the website
// (calendar/static/store.js). Times stay readable for the server, so it can
// send reminders to the browsers; the rest is encrypted.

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
    /** When the server notifies the browsers (unix seconds). Not for series: they send schedules. */
    @SerialName("remind_at") val remindAt: Long? = null,
    @SerialName("series_id") val seriesId: String? = null,
    val deleted: Boolean = false,
    @SerialName("updated_at") val updatedAt: Long = 0,
    /** Only on an occurrence of a series, as shown: its date. Never stored or sent. */
    val occurrence: String? = null,
) {
    val isSeries get() = repeat != null
}

/** Reminder choices: minutes before the start, as on the website. */
val EVENT_REMINDERS: List<Pair<Int?, String>> = listOf(
    null to "No reminder", 0 to "At start time", 5 to "5 minutes before", 10 to "10 minutes before",
    15 to "15 minutes before", 30 to "30 minutes before", 60 to "1 hour before", 120 to "2 hours before",
    1440 to "1 day before", 2880 to "2 days before", 10080 to "1 week before",
)

// ---- What's inside the encrypted part: {title, notes, reminder}, plus {repeat, exdates} for a series ----

@Serializable
private data class EventSecret(
    val title: String,
    val notes: String = "",
    val reminder: Int? = null,
    val repeat: Repeat? = null,
    val exdates: List<String>? = null,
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

/** A series' upcoming reminders, for the server to send to the browsers. */
@Serializable
data class Schedule(val id: String, @SerialName("updated_at") val updatedAt: Long, val reminders: List<OccurrenceReminder>)

@Serializable
data class OccurrenceReminder(@SerialName("remind_at") val remindAt: Long, val start: String, val end: String)

@Serializable
data class CalendarSyncRequest(val cursor: Long, val changes: List<WireEvent>, val schedules: List<Schedule>)

@Serializable
data class CalendarSyncReply(val cursor: Long, val events: List<WireEvent>)

// The same context as the website, so both can decrypt.
private fun eventContext(id: String) = "calendar-event:$id"

fun CalendarEvent.encrypted(key: ByteArray): WireEvent {
    if (deleted) return WireEvent(id, "", allDay, start, end, null, seriesId, true, updatedAt)
    val secret = if (repeat != null) EventSecret(title, notes, reminder, repeat, exdates) else EventSecret(title, notes, reminder)
    val data = E2ee.encrypt(key, secretJson.encodeToString(secret), eventContext(id))
    return WireEvent(id, data, allDay, start, end, remindAt, seriesId, false, updatedAt)
}

/** null if it can't be decrypted: skipped, as on the website. */
fun WireEvent.decrypted(key: ByteArray): CalendarEvent? {
    if (deleted) return CalendarEvent(id, allDay = allDay, start = start, end = end, seriesId = seriesId, deleted = true, updatedAt = updatedAt)
    return runCatching { secretJson.decodeFromString<EventSecret>(E2ee.decrypt(key, data, eventContext(id))) }.map {
        CalendarEvent(id, it.title, it.notes, allDay, start, end, it.reminder, it.repeat, it.exdates ?: emptyList(), remindAt, seriesId, false, updatedAt)
    }.getOrNull()
}
