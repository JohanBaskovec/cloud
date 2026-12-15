package fr.johanbaskovec.organizer.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fr.johanbaskovec.organizer.R
import fr.johanbaskovec.organizer.data.DEFAULT_LIST
import fr.johanbaskovec.organizer.data.DueState
import fr.johanbaskovec.organizer.data.MAX_LIST_NAME
import fr.johanbaskovec.organizer.data.MAX_TITLE
import fr.johanbaskovec.organizer.data.Sort
import fr.johanbaskovec.organizer.data.SyncState
import fr.johanbaskovec.organizer.data.SyncStatus
import fr.johanbaskovec.organizer.data.Todo
import fr.johanbaskovec.organizer.data.TodoList
import fr.johanbaskovec.organizer.data.Todos
import fr.johanbaskovec.organizer.data.dueLabel
import fr.johanbaskovec.organizer.data.inList
import fr.johanbaskovec.organizer.data.reminderAt
import fr.johanbaskovec.organizer.data.sorted
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TodoScreen(model: MainViewModel, data: Todos, username: String, allowNotifications: (banner: Boolean) -> Unit) {
    val listId by model.listId.collectAsStateWithLifecycle()
    val sort by model.sort.collectAsStateWithLifecycle()
    val status by model.repository.status.collectAsStateWithLifecycle()
    val allowed by model.notificationsAllowed.collectAsStateWithLifecycle()
    // "Today 14:00" becomes overdue as time passes.
    val now by produceState(ZonedDateTime.now(), data) {
        while (true) { value = ZonedDateTime.now(); delay(30_000) }
    }

    val list = data.lists.find { it.id == listId } ?: data.lists.first()
    val todos = remember(data, list.id, sort) { data.todos.inList(list.id, data.lists).sorted(sort) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var listDialog by rememberSaveable { mutableStateOf<ListDialog?>(null) }
    var confirmLogout by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    fun delete(todo: Todo) {
        model.delete(todo.id)
        if (todo.unreadable) return // nothing to bring back
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val answer = snackbar.showSnackbar("Deleted “${todo.title.take(40)}”", "Undo", duration = SnackbarDuration.Long)
            if (answer == SnackbarResult.ActionPerformed) model.restore(todo)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(list.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold) },
                actions = {
                    Text(status.short(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Menu(
                        username, status, sort,
                        onSort = model::setSort, onRename = { listDialog = ListDialog.RENAME },
                        onSync = { model.sync() },
                        onLogout = { if (status.pending > 0) confirmLogout = true else model.logout() },
                    )
                },
            )
        },
        bottomBar = { AddBar { model.add(it, list.id) } },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            ListTabs(
                data, list, now,
                onOpen = { if (it == list.id) listDialog = ListDialog.RENAME else model.openList(it) },
                onNew = { listDialog = ListDialog.NEW },
            )
            if (!allowed && data.todos.any { it.reminderAt()?.isAfter(now.toInstant()) == true }) NotificationsOff { allowNotifications(true) }
            if (todos.isEmpty()) {
                Text("Nothing to do here. Add something below.", Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TodoItems(
                todos, movable = sort == Sort.MANUAL, now = now,
                onDone = { todo, done -> model.change(todo.id) { it.copy(done = done) } },
                onOpen = { editing = it.id },
                onMove = { ids, moved -> model.move(ids, moved) },
            )
        }
    }

    val edited = data.todos.find { it.id == editing }
    if (edited != null) {
        TodoEditor(
            edited, data.lists,
            onClose = { editing = null },
            onDelete = { editing = null; delete(edited) },
            onSave = { changed ->
                editing = null
                model.change(changed.id) {
                    // Only what the editor shows: the rest may have changed meanwhile.
                    it.copy(title = changed.title, due = changed.due, dueTime = changed.dueTime, reminder = changed.reminder, list = changed.list)
                }
                if (changed.reminder != null && !allowed) allowNotifications(false)
            },
        )
    }
    listDialog?.let { dialog ->
        ListNameDialog(
            dialog, list, todoCount = todos.size,
            onClose = { listDialog = null },
            onSave = { name -> if (dialog == ListDialog.NEW) model.addList(name) else model.renameList(list.id, name) },
            onDelete = { model.deleteList(list.id) },
        )
    }
    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("Log out?") },
            text = { Text("${status.pending} change(s) haven't reached the server yet and will be lost.") },
            confirmButton = { TextButton({ confirmLogout = false; model.logout() }) { Text("Log out") } },
            dismissButton = { TextButton({ confirmLogout = false }) { Text("Cancel") } },
        )
    }
}

private fun SyncStatus.short() = when (state) {
    SyncState.OFFLINE -> if (pending > 0) "Offline · $pending to sync" else "Offline"
    SyncState.ERROR -> "Sync error"
    else -> ""
}

private fun SyncStatus.long(): String = when {
    state == SyncState.ERROR -> "Sync failed: $error"
    state == SyncState.OFFLINE -> "Offline: changes are saved on this phone."
    lastSync != null -> "Last synced ${clock(lastSync)}"
    else -> "Not synced yet"
}

private fun clock(at: Instant) = at.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))

@Composable
private fun Menu(
    username: String, status: SyncStatus, sort: Sort,
    onSort: (Sort) -> Unit, onRename: () -> Unit, onSync: () -> Unit, onLogout: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    fun close(action: () -> Unit) = { open = false; action() }
    Box {
        IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more), "Menu") }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem(
                { Text(if (sort == Sort.DUE) "Sort by my order" else "Sort by due date") },
                close { onSort(if (sort == Sort.DUE) Sort.MANUAL else Sort.DUE) },
            )
            DropdownMenuItem({ Text("Rename list") }, close(onRename))
            HorizontalDivider()
            DropdownMenuItem({
                Column {
                    Text("Sync now")
                    Text(status.long(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }, close(onSync))
            DropdownMenuItem({ Text("Log out $username") }, close(onLogout))
        }
    }
}

@Composable
private fun ListTabs(data: Todos, current: TodoList, now: ZonedDateTime, onOpen: (String) -> Unit, onNew: () -> Unit) {
    LazyRow(
        Modifier.fillMaxWidth().padding(bottom = 4.dp), contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        items(data.lists, key = { it.id }) { list ->
            val open = data.todos.inList(list.id, data.lists).filter { !it.done }
            val overdue = open.any { it.dueLabel(now)?.state == DueState.OVERDUE }
            FilterChip(
                list.id == current.id, { onOpen(list.id) }, { Text(list.name, maxLines = 1) },
                trailingIcon = if (open.isEmpty()) null else ({
                    val colors = MaterialTheme.colorScheme
                    Badge(
                        Modifier.semantics { contentDescription = "${open.size} to do" + if (overdue) ", some overdue" else "" },
                        containerColor = if (overdue) colors.error else colors.surfaceContainerHighest,
                        contentColor = if (overdue) colors.onError else colors.onSurface,
                    ) { Text("${open.size}") }
                }),
            )
        }
        item { TextButton(onNew) { Text("+ New list") } }
    }
}

@Composable
private fun NotificationsOff(allow: () -> Unit) {
    Surface(Modifier.padding(16.dp, 8.dp), color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium) {
        Row(Modifier.padding(16.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Your reminders can't be shown: notifications are off.", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(allow) { Text("Allow") }
        }
    }
}

@Composable
private fun TodoItems(
    todos: List<Todo>, movable: Boolean, now: ZonedDateTime,
    onDone: (Todo, Boolean) -> Unit, onOpen: (Todo) -> Unit, onMove: (List<String>, String) -> Unit,
) {
    // The order on screen: follows the data, except during a drag.
    var shown by remember { mutableStateOf(todos) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(todos, dragging) { if (!dragging) shown = todos }

    val listState = rememberLazyListState()
    val reorder = rememberReorderableLazyListState(listState) { from, to ->
        // Done todos stay at the end.
        if (shown.getOrNull(to.index)?.done == false) shown = shown.toMutableList().apply { add(to.index, removeAt(from.index)) }
    }
    fun moveBy(todo: Todo, steps: Int): Boolean {
        val i = shown.indexOf(todo)
        if (shown.getOrNull(i + steps)?.done != false) return false
        shown = shown.toMutableList().apply { add(i + steps, removeAt(i)) }
        onMove(shown.map { it.id }, todo.id)
        return true
    }

    LazyColumn(Modifier.fillMaxSize(), listState) {
        items(shown, key = { it.id }) { todo ->
            ReorderableItem(reorder, key = todo.id) { lifted ->
                Surface(shadowElevation = if (lifted) 6.dp else 0.dp) {
                    Column {
                        Row(
                            Modifier.fillMaxWidth().clickable(onClickLabel = "Edit") { onOpen(todo) }.padding(start = 4.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                todo.done, { onDone(todo, it) }, enabled = !todo.unreadable,
                                modifier = Modifier.semantics { contentDescription = "Done: ${todo.title}" },
                            )
                            TodoText(todo, now, Modifier.weight(1f).padding(vertical = 12.dp))
                            if (movable && !todo.done && !todo.unreadable) {
                                Icon(
                                    painterResource(R.drawable.ic_drag), "Move ${todo.title}",
                                    Modifier
                                        .draggableHandle(
                                            onDragStarted = { dragging = true },
                                            onDragStopped = {
                                                if (shown.map { it.id } != todos.map { it.id }) onMove(shown.map { it.id }, todo.id)
                                                dragging = false
                                            },
                                        )
                                        .semantics {
                                            customActions = listOf(
                                                CustomAccessibilityAction("Move up") { moveBy(todo, -1) },
                                                CustomAccessibilityAction("Move down") { moveBy(todo, 1) },
                                            )
                                        }
                                        .size(48.dp).padding(12.dp),
                                    tint = MaterialTheme.colorScheme.outline,
                                )
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun TodoText(todo: Todo, now: ZonedDateTime, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.alpha(if (todo.done) 0.55f else 1f)) {
        Text(
            todo.title, style = MaterialTheme.typography.bodyLarge,
            color = if (todo.unreadable) colors.error else colors.onSurface,
            textDecoration = if (todo.done) TextDecoration.LineThrough else null,
        )
        todo.dueLabel(now)?.let { due ->
            val color = when (due.state) {
                DueState.OVERDUE -> colors.error
                DueState.TODAY -> colors.tertiary
                DueState.LATER -> colors.onSurfaceVariant
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(due.text, style = MaterialTheme.typography.bodySmall, color = color)
                if (todo.reminder != null && !todo.done) {
                    Icon(painterResource(R.drawable.ic_bell), "Reminder set", Modifier.size(14.dp), tint = color)
                }
            }
        }
    }
}

/** At the bottom, within reach of the thumb. Stays open to add several todos in a row. */
@Composable
private fun AddBar(onAdd: (String) -> Unit) {
    var title by rememberSaveable { mutableStateOf("") }
    val add = {
        if (title.isNotBlank()) {
            onAdd(title)
            title = ""
        }
    }
    Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 8.dp) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(12.dp, 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                title, { title = it.take(MAX_TITLE) }, Modifier.weight(1f),
                placeholder = { Text("What needs doing?") }, singleLine = true, shape = MaterialTheme.shapes.extraLarge,
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { add() }),
            )
            FilledIconButton(add, Modifier.size(48.dp)) { Icon(painterResource(R.drawable.ic_add), "Add") }
        }
    }
}

enum class ListDialog { NEW, RENAME }

@Composable
private fun ListNameDialog(
    dialog: ListDialog, list: TodoList, todoCount: Int,
    onClose: () -> Unit, onSave: (String) -> Unit, onDelete: () -> Unit,
) {
    val isNew = dialog == ListDialog.NEW
    var name by rememberSaveable(dialog) { mutableStateOf(if (isNew) "" else list.name) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    if (confirmDelete) {
        val what = if (todoCount > 0) " and its $todoCount todo${if (todoCount > 1) "s" else ""}" else ""
        AlertDialog(
            onDismissRequest = onClose,
            title = { Text("Delete “${list.name}”$what?") },
            confirmButton = { TextButton({ onClose(); onDelete() }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClose) { Text("Cancel") } },
        )
        return
    }
    val save = { if (name.isNotBlank()) { onClose(); onSave(name) } }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (isNew) "New list" else "Rename list") },
        text = {
            Column {
                OutlinedTextField(
                    name, { name = it.take(MAX_LIST_NAME) }, label = { Text("Name") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { save() }),
                )
                if (!isNew && list.id != DEFAULT_LIST) {
                    TextButton({ confirmDelete = true }) { Text("Delete list", color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = { TextButton(save, enabled = name.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(onClose) { Text("Cancel") } },
    )
}
