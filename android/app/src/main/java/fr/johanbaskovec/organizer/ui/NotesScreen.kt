package fr.johanbaskovec.organizer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fr.johanbaskovec.organizer.R
import fr.johanbaskovec.organizer.data.MAX_TAG_LENGTH
import fr.johanbaskovec.organizer.data.Note
import fr.johanbaskovec.organizer.data.NotePatch
import fr.johanbaskovec.organizer.data.NotesData
import fr.johanbaskovec.organizer.data.SyncState
import fr.johanbaskovec.organizer.data.SyncStatus
import fr.johanbaskovec.organizer.data.Texts
import fr.johanbaskovec.organizer.data.allTags
import fr.johanbaskovec.organizer.data.byPinnedThenRecent
import fr.johanbaskovec.organizer.data.hasTag
import fr.johanbaskovec.organizer.data.isoNow
import fr.johanbaskovec.organizer.data.matches
import fr.johanbaskovec.organizer.data.normalizeTag
import fr.johanbaskovec.organizer.data.summary
import fr.johanbaskovec.organizer.data.toggleTask
import fr.johanbaskovec.organizer.data.uniqueTags
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.UUID

/** The notes tab: the list, or the note being read or written. */
@Composable
fun NotesScreen(model: MainViewModel, account: AccountActions) {
    val data by model.notes.data.collectAsStateWithLifecycle()
    val openId by model.openNote.collectAsStateWithLifecycle()
    val notice by model.notes.notice.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    // Messages from the sync ("This note was deleted on another device…").
    LaunchedEffect(notice) {
        if (notice.isEmpty()) return@LaunchedEffect
        snackbar.showSnackbar(notice)
        model.notes.notice.value = ""
    }
    var preview by rememberSaveable { mutableStateOf(false) }

    val id = openId
    if (id == null) {
        NotesList(data, account, snackbar, onOpen = { model.openNote.value = it }, onNew = {
            preview = false
            model.openNote.value = UUID.randomUUID().toString()
        })
    } else {
        NoteEditor(model, data, id, account.status, snackbar, preview, onPreview = { preview = it })
    }
}

// ---- The list ----

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NotesList(data: NotesData, account: AccountActions, snackbar: SnackbarHostState, onOpen: (String) -> Unit, onNew: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var activeTag by rememberSaveable { mutableStateOf<String?>(null) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val tags = allTags(data.notes)
    if (activeTag != null && !hasTag(tags, activeTag!!)) activeTag = null // its last note lost it
    val shown = data.notes
        .filter { !(it.version == 0L && it.isEmpty) } // empty new notes aren't kept
        .filter { tag -> activeTag?.let { hasTag(tag.tags, it) } ?: true }
        .filter { query.isBlank() || it.matches(query.trim()) }
        .sortedWith(byPinnedThenRecent)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    if (searching) {
                        TextField(
                            query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                            placeholder = { Text(stringResource(R.string.search_notes)) },
                            colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent),
                        )
                    } else Text(stringResource(R.string.tab_notes), fontWeight = FontWeight.Bold)
                },
                actions = {
                    if (!searching) Text(account.status.short(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (searching) IconButton({ searching = false; query = "" }) { Icon(painterResource(R.drawable.ic_close), stringResource(R.string.close_search)) }
                    else IconButton({ searching = true }) { Icon(painterResource(R.drawable.ic_search), stringResource(R.string.search)) }
                    IconButton({ menu = true }) { Icon(painterResource(R.drawable.ic_more), stringResource(R.string.menu)) }
                    DropdownMenu(menu, { menu = false }) { AccountMenuItems(account) { menu = false } }
                },
            )
        },
        floatingActionButton = { FloatingActionButton(onNew) { Icon(painterResource(R.drawable.ic_add), stringResource(R.string.new_note)) } },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (tags.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (tag in tags) {
                        val active = activeTag?.let { hasTag(listOf(it), tag) } == true
                        FilterChip(active, { activeTag = if (active) null else tag }, { Text("#$tag") })
                    }
                }
            }
            if (data.loaded && shown.isEmpty()) {
                Text(
                    stringResource(if (query.isNotBlank() || activeTag != null) R.string.no_matching_notes else R.string.no_notes),
                    Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LazyColumn(Modifier.fillMaxSize()) {
                items(shown, key = { it.id }) { note ->
                    NoteRow(note, activeTag, onClick = { onOpen(note.id) }, onTag = { tag ->
                        activeTag = if (activeTag?.let { hasTag(listOf(it), tag) } == true) null else tag
                    })
                    HorizontalDivider()
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteRow(note: Note, activeTag: String?, onClick: () -> Unit, onTag: (String) -> Unit) {
    val (title, snippet) = if (note.unreadable) stringResource(R.string.cant_decrypt_note) to "" else summary(note.body)
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val conflict = stringResource(R.string.conflict)
            if (note.conflict != null) Text("⚠ ", Modifier.semantics { contentDescription = conflict }, color = MaterialTheme.colorScheme.error)
            if (note.pinned) Icon(painterResource(R.drawable.ic_pin), stringResource(R.string.pinned), Modifier.size(16.dp).padding(end = 4.dp), tint = MaterialTheme.colorScheme.primary)
            Text(
                title.ifEmpty { stringResource(R.string.new_note) }, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold,
                fontStyle = if (note.unreadable) FontStyle.Italic else null,
            )
        }
        Text(
            listOf(shortDate(note.updatedAt), snippet).filter { it.isNotEmpty() }.joinToString("  "),
            maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (note.tags.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (tag in note.tags) {
                    val active = activeTag?.let { hasTag(listOf(it), tag) } == true
                    Text(
                        "#$tag",
                        Modifier.clickable { onTag(tag) }.padding(vertical = 4.dp, horizontal = 2.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = if (active) FontWeight.Bold else null,
                    )
                }
            }
        }
    }
}

/** The time today, the date otherwise. */
private fun shortDate(iso: String): String {
    val at = runCatching { Instant.parse(iso).atZone(ZoneId.systemDefault()) }.getOrNull() ?: return ""
    return if (at.toLocalDate() == LocalDate.now()) at.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
    else at.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
}

// ---- A note ----

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun NoteEditor(
    model: MainViewModel, data: NotesData, id: String, status: SyncStatus, snackbar: SnackbarHostState,
    preview: Boolean, onPreview: (Boolean) -> Unit,
) {
    val stored = data.notes.find { it.id == id }
    // A new note is only stored once something is typed.
    val newNote = rememberSaveable(id) { isoNow() }
    val note = stored ?: Note(id, createdAt = newNote, updatedAt = newNote)
    var seen by rememberSaveable(id) { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var tagText by rememberSaveable(id) { mutableStateOf("") }

    fun close() {
        // A new note left empty isn't kept.
        if (stored != null && stored.version == 0L && stored.isEmpty) model.deleteNote(id)
        model.openNote.value = null
    }
    BackHandler(onBack = ::close)
    if (stored != null) seen = true
    else if (seen) { // deleted on another device
        LaunchedEffect(id) { model.openNote.value = null }
        return
    }

    // The text being typed is ahead of what's stored: it's only replaced when
    // the note changes elsewhere (a new generation) or a conflict shows up.
    var text by rememberSaveable(id, note.generation, note.conflict?.updatedAt, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(note.body))
    }
    val generation = note.generation
    fun edit(patch: NotePatch) { if (!note.unreadable) model.editNote(id, generation, patch) }
    fun type(value: TextFieldValue) {
        val next = continueList(text, value) ?: value
        val changed = next.text != text.text
        text = next
        if (changed) edit(NotePatch(body = next.text))
    }
    fun addTags(input: String) {
        val added = input.split(",").map(::normalizeTag).filter { it.isNotEmpty() && !hasTag(note.tags, it) }
        if (added.isNotEmpty()) edit(NotePatch(tags = uniqueTags(note.tags + added)))
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val (label, error) = saveStatus(note, id in data.pending, status)
                    Text(label, style = MaterialTheme.typography.labelLarge, color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                },
                navigationIcon = { IconButton(::close) { Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back_to_list)) } },
                actions = {
                    IconButton({ onPreview(!preview) }) {
                        if (preview) Icon(painterResource(R.drawable.ic_edit), stringResource(R.string.edit))
                        else Icon(painterResource(R.drawable.ic_preview), stringResource(R.string.preview))
                    }
                    IconToggleButton(note.pinned, { edit(NotePatch(pinned = it)) }, enabled = !note.unreadable) {
                        Icon(
                            painterResource(R.drawable.ic_pin), stringResource(if (note.pinned) R.string.unpin else R.string.pin),
                            tint = if (note.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton({ confirmDelete = true }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().imePadding()) {
            if (note.conflict != null) {
                Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(stringResource(R.string.note_changed_elsewhere), color = MaterialTheme.colorScheme.onErrorContainer)
                        Row {
                            TextButton({ model.resolveConflict(id, keepMine = true) }) { Text(stringResource(R.string.keep_both)) }
                            TextButton({ confirmDiscard = true }) { Text(stringResource(R.string.discard_mine)) }
                        }
                    }
                }
            }
            // Tags: tap × to remove one; a comma or Done adds what's typed.
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.Center,
            ) {
                for (tag in note.tags) {
                    InputChip(
                        false, { edit(NotePatch(tags = note.tags.filter { it != tag })) }, { Text("#$tag") },
                        Modifier.align(Alignment.CenterVertically), enabled = !note.unreadable,
                        trailingIcon = { Icon(painterResource(R.drawable.ic_close), stringResource(R.string.remove_tag, tag), Modifier.size(16.dp)) },
                    )
                }
                if (!note.unreadable) {
                    TextField(
                        tagText,
                        { value ->
                            val comma = value.lastIndexOf(',')
                            if (comma == -1) tagText = value.take(MAX_TAG_LENGTH)
                            else { addTags(value.substring(0, comma)); tagText = value.substring(comma + 1) }
                        },
                        Modifier.widthIn(min = 120.dp, max = 200.dp), singleLine = true,
                        placeholder = { Text(stringResource(R.string.add_tag)) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { addTags(tagText); tagText = "" }),
                        colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent),
                    )
                }
            }
            HorizontalDivider()
            when {
                note.unreadable -> Text(stringResource(R.string.note_unreadable), Modifier.padding(16.dp), fontStyle = FontStyle.Italic)
                preview -> MarkdownView(
                    text.text,
                    onToggle = { n -> toggleTask(text.text, n).takeIf { it != text.text }?.let { type(text.copy(text = it)) } },
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                )
                else -> {
                    Toolbar { change -> type(change(text)) }
                    val noteText = stringResource(R.string.note_text)
                    TextField(
                        // The space on top: the copy/paste menu opens above the first line without covering the buttons.
                        text, ::type, Modifier.fillMaxSize().padding(top = 48.dp).semantics { contentDescription = noteText },
                        placeholder = { Text(stringResource(R.string.write_markdown)) },
                        keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                        ),
                    )
                }
            }
        }
    }

    if (confirmDelete) {
        val title = summary(note.body).first
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.delete_list_question, title.ifEmpty { stringResource(R.string.this_note) })) },
            confirmButton = {
                TextButton({
                    confirmDelete = false
                    model.openNote.value = null
                    if (stored != null) model.deleteNote(id) // works offline: sent with the next sync
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton({ confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.discard_question)) },
            text = { Text(stringResource(R.string.discard_explained)) },
            confirmButton = { TextButton({ confirmDiscard = false; model.resolveConflict(id, keepMine = false) }) { Text(stringResource(R.string.discard)) } },
            dismissButton = { TextButton({ confirmDiscard = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** "Saved" only once the server has it; otherwise it's on this phone. The flag: shown as an error. */
private fun saveStatus(note: Note, pending: Boolean, status: SyncStatus): Pair<String, Boolean> = when {
    note.unreadable -> Texts.get(R.string.cant_decrypt_note) to false
    note.conflict != null -> Texts.get(R.string.not_saved) to true
    pending -> when (status.state) {
        SyncState.OFFLINE -> Texts.get(R.string.offline_saved_here) to false
        SyncState.ERROR -> Texts.get(R.string.saved_here_only) to true
        else -> Texts.get(R.string.saving) to false
    }
    note.version > 0 -> Texts.get(R.string.saved) to false
    else -> "" to false
}

/** Formatting buttons; each changes the text field's value. */
@Composable
private fun Toolbar(apply: ((TextFieldValue) -> TextFieldValue) -> Unit) {
    val buttons: List<Triple<String, String, (TextFieldValue) -> TextFieldValue>> = listOf(
        Triple("B", Texts.get(R.string.bold)) { it.wrap("**", "**", Texts.get(R.string.bold_text)) },
        Triple("I", Texts.get(R.string.italic)) { it.wrap("*", "*", Texts.get(R.string.italic_text)) },
        Triple("H", Texts.get(R.string.heading)) { it.toggleLinePrefix("## ") },
        Triple("•", Texts.get(R.string.list)) { it.toggleLinePrefix("- ") },
        Triple("☑", Texts.get(R.string.checklist)) { it.toggleLinePrefix("- [ ] ") },
        Triple("❝", Texts.get(R.string.quote)) { it.toggleLinePrefix("> ") },
        Triple("</>", Texts.get(R.string.code)) { v ->
            if ('\n' in v.text.substring(v.selection.min, v.selection.max)) v.wrap("```\n", "\n```", "code") else v.wrap("`", "`", "code")
        },
        Triple("🔗", Texts.get(R.string.link)) { it.wrap("[", "](https://)", Texts.get(R.string.link_text)) },
    )
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp)) {
        for ((label, description, change) in buttons) {
            TextButton({ apply(change) }, Modifier.semantics { contentDescription = description }) {
                Text(
                    label,
                    fontWeight = if (label == "B") FontWeight.Bold else null,
                    fontStyle = if (label == "I") FontStyle.Italic else null,
                    fontFamily = if (label == "</>") FontFamily.Monospace else null,
                )
            }
        }
    }
}
