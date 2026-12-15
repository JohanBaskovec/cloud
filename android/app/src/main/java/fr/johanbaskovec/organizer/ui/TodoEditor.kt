package fr.johanbaskovec.organizer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import fr.johanbaskovec.organizer.R
import fr.johanbaskovec.organizer.data.DEFAULT_LIST
import fr.johanbaskovec.organizer.data.MAX_TITLE
import fr.johanbaskovec.organizer.data.REMINDERS
import fr.johanbaskovec.organizer.data.Todo
import fr.johanbaskovec.organizer.data.TodoList
import fr.johanbaskovec.organizer.data.dayName
import fr.johanbaskovec.organizer.data.dueClock
import fr.johanbaskovec.organizer.data.dueDay
import fr.johanbaskovec.organizer.data.hhmm
import fr.johanbaskovec.organizer.data.timeName
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TodoEditor(todo: Todo, lists: List<TodoList>, onClose: () -> Unit, onDelete: () -> Unit, onSave: (Todo) -> Unit) {
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        TodoForm(todo, lists, onDelete, onSave)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TodoForm(todo: Todo, lists: List<TodoList>, onDelete: () -> Unit, onSave: (Todo) -> Unit) {
    if (todo.unreadable) {
        Column(Modifier.padding(24.dp), Arrangement.spacedBy(12.dp)) {
            Text("This todo can't be decrypted, so it can't be changed. You can delete it.")
            TextButton(onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
        }
        return
    }
    var title by rememberSaveable(todo.id) { mutableStateOf(todo.title) }
    var due by rememberSaveable(todo.id) { mutableStateOf(todo.dueDay) }
    var time by rememberSaveable(todo.id) { mutableStateOf(todo.dueClock) }
    var reminder by rememberSaveable(todo.id) { mutableStateOf(todo.reminder) }
    var list by rememberSaveable(todo.id) { mutableStateOf(todo.list.takeIf { id -> lists.any { it.id == id } } ?: DEFAULT_LIST) }
    var pickDate by rememberSaveable { mutableStateOf(false) }
    var pickTime by rememberSaveable { mutableStateOf(false) }
    val today = LocalDate.now()

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
        Arrangement.spacedBy(12.dp),
    ) {
        OutlinedTextField(
            title, { title = it.replace('\n', ' ').take(MAX_TITLE) }, Modifier.fillMaxWidth(), label = { Text("Title") },
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
        )

        Label("Due")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(due == today, { due = today }, { Text("Today") })
            FilterChip(due == today.plusDays(1), { due = today.plusDays(1) }, { Text("Tomorrow") })
            val other = due?.takeIf { it != today && it != today.plusDays(1) }
            FilterChip(other != null, { pickDate = true }, { Text(other?.let { dayName(it, today) } ?: "Pick a date") })
            if (due != null) {
                FilterChip(time != null, { pickTime = true }, { Text(time?.let(::timeName) ?: "Add a time") })
                TextButton({ if (time != null) time = null else { due = null; reminder = null } }) {
                    Text(if (time != null) "Remove time" else "Remove date")
                }
            }
        }

        if (due != null) {
            Label("Reminder")
            // A value set elsewhere that isn't one of the choices is kept and shown.
            val choices = REMINDERS + listOfNotNull(reminder?.takeIf { r -> REMINDERS.none { it.first == r } }?.let { it to "$it minutes before" })
            Choice(choices, reminder) { reminder = it }
            if (reminder != null && time == null) {
                Text("Without a time, reminders count from 9:00 on the due day.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        if (lists.size > 1) {
            Label("List")
            Choice(lists.map { it.id to it.name }, list) { list = it }
        }

        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            Spacer(Modifier.weight(1f))
            Button(
                {
                    onSave(
                        todo.copy(
                            title = title.trim(), due = due?.toString(), dueTime = if (due == null) null else time?.hhmm(),
                            reminder = if (due == null) null else reminder, list = list,
                        )
                    )
                },
                enabled = title.isNotBlank(),
            ) { Text("Save") }
        }
    }

    if (pickDate) DateDialog(due ?: today, { pickDate = false }) { due = it }
    if (pickTime) TimeDialog(time ?: LocalTime.of(9, 0), { pickTime = false }) { time = it }
}

@Composable
internal fun Label(text: String) =
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
internal fun <T> Choice(choices: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        OutlinedButton({ open = true }, Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small) {
            Text(choices.find { it.first == selected }?.second ?: "", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface)
            Icon(painterResource(R.drawable.ic_expand), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(open, { open = false }) {
            for ((value, label) in choices) DropdownMenuItem({ Text(label) }, { open = false; onSelect(value) })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DateDialog(initial: LocalDate, onClose: () -> Unit, onPick: (LocalDate) -> Unit) {
    // The picker counts in UTC days.
    val state = rememberDatePickerState(initial.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
    DatePickerDialog(
        onClose,
        confirmButton = {
            TextButton({
                state.selectedDateMillis?.let { onPick(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) }
                onClose()
            }) { Text("OK") }
        },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    ) { DatePicker(state) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TimeDialog(initial: LocalTime, onClose: () -> Unit, onPick: (LocalTime) -> Unit) {
    val state = rememberTimePickerState(initial.hour, initial.minute)
    AlertDialog(
        onClose,
        text = { TimePicker(state) },
        confirmButton = { TextButton({ onPick(LocalTime.of(state.hour, state.minute)); onClose() }) { Text("OK") } },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    )
}
