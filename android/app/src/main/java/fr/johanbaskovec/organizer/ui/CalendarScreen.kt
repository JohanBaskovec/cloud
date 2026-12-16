package fr.johanbaskovec.organizer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fr.johanbaskovec.organizer.R
import fr.johanbaskovec.organizer.data.CalendarEvent
import fr.johanbaskovec.organizer.data.Draft
import fr.johanbaskovec.organizer.data.Texts
import fr.johanbaskovec.organizer.data.deleteAll
import fr.johanbaskovec.organizer.data.deleteFollowing
import fr.johanbaskovec.organizer.data.deleteThis
import fr.johanbaskovec.organizer.data.editAll
import fr.johanbaskovec.organizer.data.editFollowing
import fr.johanbaskovec.organizer.data.editThis
import fr.johanbaskovec.organizer.data.expanded
import fr.johanbaskovec.organizer.data.fromDraft
import fr.johanbaskovec.organizer.data.mondayOf
import fr.johanbaskovec.organizer.data.newEventId
import fr.johanbaskovec.organizer.data.occurrences
import fr.johanbaskovec.organizer.data.on
import fr.johanbaskovec.organizer.data.range
import fr.johanbaskovec.organizer.data.sameRule
import fr.johanbaskovec.organizer.data.timeName
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.delay

/** "This event", "This and following events", "All events". */
enum class Scope { ONE, FOLLOWING, ALL }

/** A question asked before changing or deleting an occurrence of a repeating event. */
private class ScopeQuestion(val title: String, val one: Boolean, val answer: (Scope) -> Unit)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalendarScreen(model: MainViewModel, account: AccountActions, allowNotifications: (banner: Boolean) -> Unit) {
    val data by model.calendar.data.collectAsStateWithLifecycle()
    val day by model.day.collectAsStateWithLifecycle()
    val view by model.calendarView.collectAsStateWithLifecycle()
    val allowed by model.notificationsAllowed.collectAsStateWithLifecycle()
    // Today changes at midnight; the "now" of the agenda too.
    val today by produceState(LocalDate.now()) {
        while (true) { value = LocalDate.now(); delay(60_000) }
    }
    val zone = ZoneId.systemDefault()

    /** What the editor shows: "new@<start>", "<id>" or "<id>@<occurrence date>". */
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var question by remember { mutableStateOf<ScopeQuestion?>(null) }
    var confirmDelete by remember { mutableStateOf<CalendarEvent?>(null) }
    var error by remember { mutableStateOf("") }

    fun open(ev: CalendarEvent) {
        error = ""
        editing = if (ev.occurrence != null) "${ev.id}@${ev.occurrence}" else ev.id
    }
    fun shift(months: Long) { model.day.value = day.plusMonths(months) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        day.format(DateTimeFormatter.ofPattern("LLLL yyyy")).replaceFirstChar { it.titlecase() },
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold,
                    )
                },
                navigationIcon = {
                    Row {
                        IconButton({ shift(-1) }) { Icon(painterResource(R.drawable.ic_prev), stringResource(R.string.previous_month)) }
                        IconButton({ shift(1) }) { Icon(painterResource(R.drawable.ic_next), stringResource(R.string.next_month)) }
                    }
                },
                actions = {
                    Text(account.status.short(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton({ model.day.value = LocalDate.now() }) { Text(stringResource(R.string.today)) }
                    CalendarMenu(account, view, model::setCalendarView)
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton({ error = ""; editing = "new@" + defaultStart(day).toLocalDateTime() }) {
                Icon(painterResource(R.drawable.ic_add), stringResource(R.string.new_event))
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (!allowed && data.events.any { it.reminder != null }) NotificationsBanner { allowNotifications(true) }
            when (view) {
                CalendarView.MONTH -> MonthView(data.events, day, today, zone, onSelect = { model.day.value = it }, onOpen = ::open, onSwipe = ::shift)
                CalendarView.AGENDA -> Agenda(data.events, day, today, zone, onOpen = ::open)
            }
        }
    }

    // ---- The editor ----

    val target = editing
    if (target != null) {
        val (event, start) = when {
            target.startsWith("new@") -> null to LocalDateTime.parse(target.removePrefix("new@")).atZone(zone)
            "@" in target -> {
                val (id, date) = target.split("@")
                val series = data.events.find { it.id == id && it.isSeries }
                val d = LocalDate.parse(date)
                val occ = series?.let { occurrences(it, d.atStartOfDay(zone).toInstant(), d.plusDays(1).atStartOfDay(zone).toInstant(), zone) }
                    ?.find { it.occurrence == date }
                occ to null
            }
            else -> data.events.find { it.id == target } to null
        }
        if (event == null && start == null) {
            editing = null // deleted on another device meanwhile
        } else {
            EventEditor(
                event, start ?: event!!.range(zone).start, error,
                onClose = { editing = null },
                onSave = save@{ draft ->
                    fun saved(changes: List<CalendarEvent>) {
                        model.saveEvents(changes)
                        editing = null
                        if (draft.reminder != null && !allowed) allowNotifications(false)
                    }
                    if (event == null) return@save saved(listOf(fromDraft(CalendarEvent(newEventId()), draft, zone)))
                    if (event.occurrence == null) return@save saved(listOf(fromDraft(event, draft, zone)))
                    val (series, overrides) = model.calendar.seriesOf(event)
                        ?: return@save run { error = Texts.get(R.string.event_deleted_elsewhere) }
                    // A different rule can't apply to just one event.
                    question = ScopeQuestion(Texts.get(R.string.change_repeating_event), sameRule(draft.repeat, series.repeat)) { scope ->
                        saved(when (scope) {
                            Scope.ONE -> editThis(series, event, draft, zone)
                            Scope.FOLLOWING -> editFollowing(series, event, draft, overrides, zone)
                            Scope.ALL -> editAll(series, event, draft, zone)
                        })
                    }
                },
                onDelete = del@{
                    if (event == null) return@del
                    if (event.occurrence == null) return@del run { confirmDelete = event }
                    val (series, overrides) = model.calendar.seriesOf(event)
                        ?: return@del run { error = Texts.get(R.string.event_deleted_elsewhere) }
                    question = ScopeQuestion(Texts.get(R.string.delete_repeating_event), true) { scope ->
                        model.saveEvents(when (scope) {
                            Scope.ONE -> deleteThis(series, event)
                            Scope.FOLLOWING -> deleteFollowing(series, event, overrides, zone)
                            Scope.ALL -> deleteAll(series, overrides)
                        })
                        editing = null
                    }
                },
            )
        }
    }

    question?.let { q ->
        AlertDialog(
            onDismissRequest = { question = null },
            title = { Text(q.title) },
            text = {
                Column {
                    if (q.one) TextButton({ question = null; q.answer(Scope.ONE) }) { Text(stringResource(R.string.this_event)) }
                    TextButton({ question = null; q.answer(Scope.FOLLOWING) }) { Text(stringResource(R.string.this_and_following)) }
                    TextButton({ question = null; q.answer(Scope.ALL) }) { Text(stringResource(R.string.all_events)) }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton({ question = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    confirmDelete?.let { ev ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(stringResource(R.string.delete_list_question, ev.title.take(60))) },
            confirmButton = {
                TextButton({ confirmDelete = null; editing = null; model.deleteEvent(ev.id) }) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton({ confirmDelete = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** A new event: in an hour today, else at 9:00. */
private fun defaultStart(day: LocalDate): ZonedDateTime {
    val now = ZonedDateTime.now()
    return if (day == now.toLocalDate()) now.plusHours(1).truncatedTo(ChronoUnit.HOURS) else day.atTime(9, 0).atZone(now.zone)
}

@Composable
private fun CalendarMenu(account: AccountActions, view: CalendarView, onView: (CalendarView) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more), stringResource(R.string.menu)) }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem(
                { Text(stringResource(if (view == CalendarView.MONTH) R.string.show_as_list else R.string.show_month)) },
                { open = false; onView(if (view == CalendarView.MONTH) CalendarView.AGENDA else CalendarView.MONTH) },
            )
            AccountMenuItems(account) { open = false }
        }
    }
}

@Composable
private fun NotificationsBanner(allow: () -> Unit) {
    Surface(Modifier.padding(16.dp, 8.dp), color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium) {
        Row(Modifier.padding(16.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.notifications_off), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(allow) { Text(stringResource(R.string.allow)) }
        }
    }
}

// ---- Month: a grid of 6 weeks, and the selected day's events below ----

@Composable
private fun MonthView(
    events: List<CalendarEvent>, selected: LocalDate, today: LocalDate, zone: ZoneId,
    onSelect: (LocalDate) -> Unit, onOpen: (CalendarEvent) -> Unit, onSwipe: (Long) -> Unit,
) {
    val first = mondayOf(selected.withDayOfMonth(1))
    // Repeating events: their occurrences on the days shown.
    val shown = remember(events, first, zone) {
        events.expanded(first.atStartOfDay(zone).toInstant(), first.plusDays(42).atStartOfDay(zone).toInstant(), zone)
    }
    val colors = MaterialTheme.colorScheme
    var drag = 0f
    Column(
        Modifier.pointerInput(selected) {
            detectHorizontalDragGestures(
                onDragStart = { drag = 0f },
                onDragEnd = { if (drag < -120) onSwipe(1) else if (drag > 120) onSwipe(-1) },
            ) { _, amount -> drag += amount }
        },
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
            for (i in 0..6) {
                Text(
                    first.plusDays(i.toLong()).dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault()),
                    Modifier.weight(1f), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                )
            }
        }
        for (week in 0 until 6) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                for (d in 0 until 7) {
                    val date = first.plusDays(week * 7L + d)
                    DayCell(date, shown.on(date, zone), date == selected, date == today, date.month == selected.month, Modifier.weight(1f)) { onSelect(date) }
                }
            }
        }
        HorizontalDivider(Modifier.padding(top = 4.dp))
        DayList(selected, shown.on(selected, zone), today, zone, onOpen)
    }
}

@Composable
private fun DayCell(date: LocalDate, events: List<CalendarEvent>, selected: Boolean, today: Boolean, inMonth: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = date.format(DateTimeFormatter.ofPattern("EEEE d MMMM")) + if (events.isEmpty()) "" else ", " + Texts.plural(R.plurals.events_count, events.size, events.size)
    Column(
        modifier.height(56.dp).clip(MaterialTheme.shapes.small)
            .background(if (selected) colors.primaryContainer else colors.surface)
            .clickable(onClick = onClick).semantics(mergeDescendants = true) { contentDescription = label }
            .padding(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(22.dp).clip(CircleShape).background(if (today) colors.primary else colors.surface.copy(alpha = 0f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "${date.dayOfMonth}", style = MaterialTheme.typography.labelMedium,
                color = when {
                    today -> colors.onPrimary
                    !inMonth -> colors.outline
                    else -> colors.onSurface
                },
                fontWeight = if (today || selected) FontWeight.Bold else null,
            )
        }
        val max = if (events.size > 2) 1 else 2
        for (ev in events.take(max)) {
            Text(
                ev.title, Modifier.fillMaxWidth().padding(top = 1.dp).clip(MaterialTheme.shapes.extraSmall)
                    .background(if (ev.allDay) colors.primary else colors.primaryContainer).padding(horizontal = 2.dp),
                style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Clip,
                color = if (ev.allDay) colors.onPrimary else colors.onPrimaryContainer,
            )
        }
        if (events.size > max) Text("+${events.size - max}", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun DayList(day: LocalDate, events: List<CalendarEvent>, today: LocalDate, zone: ZoneId, onOpen: (CalendarEvent) -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
        item { DayHeader(day, today) }
        if (events.isEmpty()) {
            item { Text(stringResource(R.string.no_events), Modifier.padding(16.dp, 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        items(events, key = { it.id + (it.occurrence ?: "") }) { EventRow(it, day, zone, onOpen) }
    }
}

@Composable
private fun DayHeader(day: LocalDate, today: LocalDate) {
    val relative = when (ChronoUnit.DAYS.between(today, day)) {
        0L -> stringResource(R.string.today)
        1L -> stringResource(R.string.tomorrow)
        -1L -> stringResource(R.string.yesterday)
        else -> null
    }
    val date = day.format(DateTimeFormatter.ofPattern(if (day.year == today.year) "EEEE d MMMM" else "EEEE d MMMM yyyy"))
    Text(
        listOfNotNull(relative, date).joinToString(" · "),
        Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp),
        style = MaterialTheme.typography.titleSmall,
        color = if (day == today) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
    )
}

/** An event on [day]: its times as seen from that day. */
@Composable
private fun EventRow(ev: CalendarEvent, day: LocalDate, zone: ZoneId, onOpen: (CalendarEvent) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val r = ev.range(zone)
    val starts = r.start.toLocalDate() == day
    val ends = r.end.toLocalDate() == day
    val time = when {
        ev.allDay -> stringResource(R.string.all_day)
        starts && ends -> "${timeName(r.start.toLocalTime())} – ${timeName(r.end.toLocalTime())}"
        starts -> "${timeName(r.start.toLocalTime())} →"
        ends -> "→ ${timeName(r.end.toLocalTime())}"
        else -> stringResource(R.string.all_day)
    }
    Row(
        Modifier.fillMaxWidth().clickable(onClickLabel = stringResource(R.string.edit)) { onOpen(ev) }.padding(16.dp, 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.width(4.dp).height(36.dp).clip(MaterialTheme.shapes.extraSmall).background(if (ev.allDay) colors.primary else colors.primaryContainer))
        Column(Modifier.weight(1f)) {
            Text(ev.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(time, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (ev.isSeries) Icon(painterResource(R.drawable.ic_repeat), stringResource(R.string.repeats), Modifier.size(16.dp), tint = colors.outline)
        if (ev.reminder != null) Icon(painterResource(R.drawable.ic_bell), stringResource(R.string.reminder_set), Modifier.size(16.dp), tint = colors.outline)
    }
    HorizontalDivider(Modifier.padding(start = 32.dp), color = colors.outlineVariant)
}

// ---- Agenda: the coming days that have events ----

private const val AGENDA_DAYS = 92L

@Composable
private fun Agenda(events: List<CalendarEvent>, from: LocalDate, today: LocalDate, zone: ZoneId, onOpen: (CalendarEvent) -> Unit) {
    val days = remember(events, from, zone) {
        val shown = events.expanded(from.atStartOfDay(zone).toInstant(), from.plusDays(AGENDA_DAYS).atStartOfDay(zone).toInstant(), zone)
        (0 until AGENDA_DAYS).map { from.plusDays(it) }.map { it to shown.on(it, zone) }.filter { it.second.isNotEmpty() }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
        if (days.isEmpty()) {
            item { Text(stringResource(R.string.nothing_three_months), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        for ((day, list) in days) {
            item(key = day.toString()) { DayHeader(day, today) }
            items(list, key = { "$day/${it.id}/${it.occurrence ?: ""}" }) { EventRow(it, day, zone, onOpen) }
        }
    }
}

/** For the editor: a [Draft] from what's in the form. */
internal fun draftOf(title: String, notes: String, allDay: Boolean, start: ZonedDateTime, end: ZonedDateTime, reminder: Int?, repeat: fr.johanbaskovec.organizer.data.Repeat?) =
    Draft(
        title, notes, allDay,
        fr.johanbaskovec.organizer.data.stored(start, allDay),
        fr.johanbaskovec.organizer.data.stored(if (allDay) end.plusDays(1) else end, allDay), // all-day: stored exclusive
        reminder, repeat,
    )
