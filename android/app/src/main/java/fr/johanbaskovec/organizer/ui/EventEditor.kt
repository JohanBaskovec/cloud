package fr.johanbaskovec.organizer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import fr.johanbaskovec.organizer.R
import fr.johanbaskovec.organizer.data.CalendarEvent
import fr.johanbaskovec.organizer.data.Draft
import fr.johanbaskovec.organizer.data.EVENT_REMINDERS
import fr.johanbaskovec.organizer.data.MAX_EVENT_NOTES
import fr.johanbaskovec.organizer.data.MAX_EVENT_TITLE
import fr.johanbaskovec.organizer.data.Repeat
import fr.johanbaskovec.organizer.data.Texts
import fr.johanbaskovec.organizer.data.jsDay
import fr.johanbaskovec.organizer.data.range
import fr.johanbaskovec.organizer.data.reminderName
import fr.johanbaskovec.organizer.data.timeName
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * [event]: an event, or an occurrence of a repeating one (then it has
 * [CalendarEvent.occurrence]); null for a new one starting at [start].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EventEditor(
    event: CalendarEvent?, start: ZonedDateTime, error: String,
    onClose: () -> Unit, onSave: (Draft) -> Unit, onDelete: () -> Unit,
) {
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        EventForm(event, start, error, onSave, onDelete)
    }
}

private const val NEVER = "never"
private const val UNTIL = "until"
private const val COUNT = "count"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EventForm(event: CalendarEvent?, initialStart: ZonedDateTime, outerError: String, onSave: (Draft) -> Unit, onDelete: () -> Unit) {
    val zone = ZoneId.systemDefault()
    val key = event?.let { it.id + it.occurrence } ?: initialStart.toString()
    val r = event?.range(zone)
    val s0 = r?.start ?: initialStart
    // All-day ends are shown inclusive.
    val e0 = r?.let { if (event.allDay) it.end.minusDays(1) else it.end } ?: initialStart.plusHours(1)
    val rule = event?.repeat

    var title by rememberSaveable(key) { mutableStateOf(event?.title ?: "") }
    var notes by rememberSaveable(key) { mutableStateOf(event?.notes ?: "") }
    var allDay by rememberSaveable(key) { mutableStateOf(event?.allDay ?: false) }
    var startDate by rememberSaveable(key) { mutableStateOf(s0.toLocalDate()) }
    var startTime by rememberSaveable(key) { mutableStateOf(s0.toLocalTime().withSecond(0).withNano(0)) }
    var endDate by rememberSaveable(key) { mutableStateOf(e0.toLocalDate()) }
    var endTime by rememberSaveable(key) { mutableStateOf(e0.toLocalTime().withSecond(0).withNano(0)) }
    var reminder by rememberSaveable(key) { mutableStateOf(event?.reminder) }
    var freq by rememberSaveable(key) { mutableStateOf(rule?.freq ?: "") }
    var interval by rememberSaveable(key) { mutableStateOf("${rule?.interval ?: 1}") }
    var days by rememberSaveable(key) { mutableStateOf(if (rule?.freq == Repeat.WEEKLY) rule.days ?: emptyList() else listOf(s0.toLocalDate().jsDay)) }
    var ends by rememberSaveable(key) { mutableStateOf(if (rule?.until != null) UNTIL else if (rule?.count != null) COUNT else NEVER) }
    var until by rememberSaveable(key) { mutableStateOf(rule?.until?.let(LocalDate::parse)) }
    var count by rememberSaveable(key) { mutableStateOf("${rule?.count ?: 10}") }
    var formError by rememberSaveable(key) { mutableStateOf("") }
    var picking by rememberSaveable { mutableStateOf<String?>(null) }

    /** Moving the start moves the end too, keeping the duration; a weekly repeat's day follows. */
    fun moveStart(date: LocalDate, time: LocalTime) {
        val old = startDate.atTime(startTime)
        val new = date.atTime(time)
        val end = endDate.atTime(endTime).plus(Duration.between(old, new))
        if (days == listOf(startDate.jsDay)) days = listOf(date.jsDay)
        startDate = date; startTime = time
        endDate = end.toLocalDate(); endTime = end.toLocalTime()
    }

    /** The form as a draft, or null after showing what's wrong (the messages the website had). */
    fun draft(): Draft? {
        fun fail(message: String): Draft? { formError = message; return null }
        val t = title.trim()
        if (t.isEmpty()) return fail(Texts.get(R.string.error_event_title))
        val start: ZonedDateTime
        val end: ZonedDateTime
        if (allDay) {
            if (endDate < startDate) return fail(Texts.get(R.string.error_end_before_start))
            start = startDate.atStartOfDay(zone)
            end = endDate.atStartOfDay(zone)
        } else {
            start = startDate.atTime(startTime).atZone(zone)
            end = endDate.atTime(endTime).atZone(zone)
            if (end < start) return fail(Texts.get(R.string.error_end_before_start))
        }
        var repeat: Repeat? = null
        if (freq.isNotEmpty() && event?.seriesId == null) {
            fun int(text: String, max: Int) = (text.trim().toDoubleOrNull()?.let { Math.round(it).toInt() }?.takeIf { it != 0 } ?: 1).coerceIn(1, max)
            repeat = Repeat(freq, int(interval, 99))
            if (freq == Repeat.WEEKLY) {
                if (days.isEmpty()) return fail(Texts.get(R.string.error_pick_days))
                repeat = repeat.copy(days = days)
            }
            if (ends == UNTIL) {
                val last = until ?: return fail(Texts.get(R.string.error_pick_until))
                if (last < startDate) return fail(Texts.get(R.string.error_until_before_start))
                repeat = repeat.copy(until = last.toString())
            }
            if (ends == COUNT) repeat = repeat.copy(count = int(count, 999))
        }
        formError = ""
        return draftOf(t, notes, allDay, start, end, reminder, repeat)
    }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
        Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(if (event == null) R.string.new_event else R.string.edit_event), style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(
            title, { title = it.replace('\n', ' ').take(MAX_EVENT_TITLE) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.title)) },
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            val allDayText = stringResource(R.string.all_day)
            Text(allDayText, Modifier.weight(1f))
            Switch(allDay, { allDay = it }, Modifier.semantics { contentDescription = allDayText })
        }
        Label(stringResource(R.string.starts))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ picking = "start-date" }) { Text(dateLabel(startDate)) }
            if (!allDay) OutlinedButton({ picking = "start-time" }) { Text(timeName(startTime)) }
        }
        Label(stringResource(R.string.ends))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ picking = "end-date" }) { Text(dateLabel(endDate)) }
            if (!allDay) OutlinedButton({ picking = "end-time" }) { Text(timeName(endTime)) }
        }

        Label(stringResource(R.string.reminder))
        val choices = (EVENT_REMINDERS + listOfNotNull(reminder?.takeIf { it !in EVENT_REMINDERS })).map { it to reminderName(it, event = true) }
        Choice(choices, reminder) { reminder = it }
        if (reminder != null && allDay) {
            Text(stringResource(R.string.event_reminder_from_9), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        // A changed occurrence of a series is one event: it doesn't repeat itself.
        if (event?.seriesId == null) {
            Label(stringResource(R.string.repeat))
            Choice(repeatOptions(startDate), freq) { freq = it }
            if (freq.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(if (freq == Repeat.WEEKLY) R.string.every_week else R.string.every))
                    OutlinedTextField(
                        interval, { interval = it.filter(Char::isDigit).take(2) }, Modifier.width(72.dp), singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    Text(pluralStringResource(UNITS.getValue(freq), interval.toIntOrNull() ?: 1))
                }
                if (freq == Repeat.WEEKLY) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (day in listOf(1, 2, 3, 4, 5, 6, 0)) {
                            val dow = DayOfWeek.of(if (day == 0) 7 else day)
                            FilterChip(
                                day in days, { days = if (day in days) days - day else days + day },
                                { Text(dow.getDisplayName(TextStyle.NARROW, Locale.getDefault())) },
                                Modifier.semantics { contentDescription = dow.getDisplayName(TextStyle.FULL, Locale.getDefault()) },
                            )
                        }
                    }
                }
                Choice(listOf(NEVER to stringResource(R.string.never_ends), UNTIL to stringResource(R.string.ends_on), COUNT to stringResource(R.string.ends_after)), ends) {
                    ends = it
                    // A sensible first guess: three months after the start.
                    if (it == UNTIL && until == null) until = startDate.plusMonths(3)
                }
                if (ends == UNTIL) OutlinedButton({ picking = "until" }) { Text(until?.let(::dateLabel) ?: stringResource(R.string.pick_date)) }
                if (ends == COUNT) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            count, { count = it.filter(Char::isDigit).take(3) }, Modifier.width(88.dp), singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                        Text(pluralStringResource(R.plurals.unit_times, count.toIntOrNull() ?: 1))
                    }
                }
            }
        }

        OutlinedTextField(
            notes, { notes = it.take(MAX_EVENT_NOTES) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.notes_field)) }, minLines = 3,
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
        )
        val shownError = formError.ifEmpty { outerError }
        if (shownError.isNotEmpty()) Text(shownError, color = MaterialTheme.colorScheme.error)

        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (event != null) TextButton(onDelete) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            Spacer(Modifier.weight(1f))
            Button({ draft()?.let(onSave) }) { Text(stringResource(R.string.save)) }
        }
    }

    when (picking) {
        "start-date" -> DateDialog(startDate, { picking = null }) { moveStart(it, startTime) }
        "start-time" -> TimeDialog(startTime, { picking = null }) { moveStart(startDate, it) }
        "end-date" -> DateDialog(endDate, { picking = null }) { endDate = it }
        "end-time" -> TimeDialog(endTime, { picking = null }) { endTime = it }
        "until" -> DateDialog(until ?: startDate, { picking = null }) { until = it }
    }
}

private val UNITS = mapOf(
    Repeat.DAILY to R.plurals.unit_day, Repeat.WEEKLY to R.plurals.unit_week,
    Repeat.MONTHLY to R.plurals.unit_month, Repeat.YEARLY to R.plurals.unit_year,
)

/** The labels follow the start date ("Monthly on day 15"). */
private fun repeatOptions(start: LocalDate) = listOf(
    "" to Texts.get(R.string.does_not_repeat),
    Repeat.DAILY to Texts.get(R.string.daily),
    Repeat.WEEKLY to Texts.get(R.string.weekly),
    Repeat.MONTHLY to Texts.get(R.string.monthly_on, start.dayOfMonth),
    Repeat.YEARLY to Texts.get(R.string.yearly_on, start.format(DateTimeFormatter.ofPattern("d MMMM"))),
)

private fun dateLabel(day: LocalDate): String = day.format(DateTimeFormatter.ofPattern("EEE d MMM yyyy"))
