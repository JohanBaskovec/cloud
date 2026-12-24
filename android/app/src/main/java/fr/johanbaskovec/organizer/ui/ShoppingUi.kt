package fr.johanbaskovec.organizer.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import fr.johanbaskovec.organizer.BuildConfig
import fr.johanbaskovec.organizer.R
import fr.johanbaskovec.organizer.data.DEFAULT_SHOPPING_CATEGORY
import fr.johanbaskovec.organizer.data.MAX_TITLE
import fr.johanbaskovec.organizer.data.ShoppingCategory
import fr.johanbaskovec.organizer.data.ShoppingItem
import fr.johanbaskovec.organizer.data.Texts
import fr.johanbaskovec.organizer.data.doneItems
import fr.johanbaskovec.organizer.data.groupedOpen
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.launch

@Composable
internal fun ShoppingItems(
    items: List<ShoppingItem>,
    onDone: (ShoppingItem, Boolean) -> Unit,
    onOpen: (ShoppingItem) -> Unit,
    onClearDone: () -> Unit,
) {
    val grouped = remember(items) { items.groupedOpen() }
    val done = remember(items) { items.doneItems() }
    if (grouped.isEmpty() && done.isEmpty()) {
        Text(stringResource(R.string.shopping_empty), Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        for ((category, section) in grouped) {
            item(key = "cat:$category") {
                Text(
                    ShoppingCategory.label(category),
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 4.dp),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            items(section, key = { it.id }) { item ->
                ShoppingRow(item, onDone = { onDone(item, it) }, onOpen = { onOpen(item) })
            }
        }
        if (done.isNotEmpty()) {
            item(key = "done:header") {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 16.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.checked_items, done.size),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClearDone) { Text(stringResource(R.string.clear_checked)) }
                }
            }
            items(done, key = { it.id }) { item ->
                ShoppingRow(item, onDone = { onDone(item, it) }, onOpen = { onOpen(item) })
            }
        }
    }
}

@Composable
private fun ShoppingRow(item: ShoppingItem, onDone: (Boolean) -> Unit, onOpen: () -> Unit) {
    Column {
        Row(
            Modifier.fillMaxWidth().clickable(onClickLabel = stringResource(R.string.edit), onClick = onOpen).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                item.done,
                onDone,
                modifier = Modifier.semantics { contentDescription = Texts.get(R.string.done_todo, item.title) },
            )
            Text(
                item.title,
                Modifier.weight(1f).padding(vertical = 12.dp, horizontal = 4.dp).alpha(if (item.done) 0.55f else 1f),
                style = MaterialTheme.typography.bodyLarge,
                textDecoration = if (item.done) TextDecoration.LineThrough else null,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

/** Bottom bar for adding a shopping item with an aisle selector. */
@Composable
internal fun ShoppingAddBar(onAdd: (title: String, category: String) -> Unit) {
    var title by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf(DEFAULT_SHOPPING_CATEGORY) }
    var pickCategory by remember { mutableStateOf(false) }
    val add = {
        if (title.isNotBlank()) {
            onAdd(title, category)
            title = ""
        }
    }
    Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 8.dp) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Box {
                FilterChip(
                    selected = category != DEFAULT_SHOPPING_CATEGORY,
                    onClick = { pickCategory = true },
                    label = { Text("${stringResource(R.string.aisle)}: ${ShoppingCategory.label(category)}") },
                    trailingIcon = { Icon(painterResource(R.drawable.ic_expand), null, Modifier.size(18.dp)) },
                )
                DropdownMenu(pickCategory, { pickCategory = false }) {
                    for (cat in ShoppingCategory.entries) {
                        DropdownMenuItem(
                            { Text(stringResource(cat.label)) },
                            { category = cat.id; pickCategory = false },
                        )
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    title, { title = it.take(MAX_TITLE) }, Modifier.weight(1f),
                    placeholder = { Text(stringResource(R.string.shopping_add_hint)) },
                    singleLine = true,
                    shape = MaterialTheme.shapes.extraLarge,
                    keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { add() }),
                )
                FilledIconButton(add, Modifier.size(48.dp)) {
                    Icon(painterResource(R.drawable.ic_add), stringResource(R.string.add))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShoppingItemEditor(
    item: ShoppingItem,
    onClose: () -> Unit,
    onDelete: () -> Unit,
    onSave: (ShoppingItem) -> Unit,
) {
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        var title by rememberSaveable(item.id) { mutableStateOf(item.title) }
        var category by rememberSaveable(item.id) { mutableStateOf(item.category.ifBlank { DEFAULT_SHOPPING_CATEGORY }) }
        val known = ShoppingCategory.entries.map { it.id to Texts.get(it.label) }
        val choices = if (known.any { it.first == category }) known else known + (category to ShoppingCategory.label(category))

        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
            Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                title, { title = it.replace('\n', ' ').take(MAX_TITLE) }, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.title)) },
                keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
            )
            Label(stringResource(R.string.aisle))
            Choice(choices, category) { category = it }

            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onDelete) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
                Spacer(Modifier.weight(1f))
                Button(
                    { onSave(item.copy(title = title.trim(), category = category)) },
                    enabled = title.isNotBlank(),
                ) { Text(stringResource(R.string.save)) }
            }
        }
    }
}

@Composable
internal fun ShoppingTokenDialog(
    state: ShoppingTokenState,
    onCreate: () -> Unit,
    onDelete: () -> Unit,
    onClose: () -> Unit,
) {
    if (state is ShoppingTokenState.Created) SecureWindowEffect()
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember(state) { mutableStateOf(false) }
    val endpoint = "${BuildConfig.TODO_URL}/api/shopping"

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.shopping_api_access)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.shopping_api_explained), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.shopping_api_endpoint, endpoint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                )
                when (state) {
                    ShoppingTokenState.Loading -> Text(stringResource(R.string.shopping_api_loading))
                    is ShoppingTokenState.Failed -> Text(state.message, color = MaterialTheme.colorScheme.error)
                    is ShoppingTokenState.Status -> {
                        val statusText = if (state.hasToken && state.createdAt != null) {
                            val date = Instant.ofEpochSecond(state.createdAt).atZone(ZoneId.systemDefault())
                                .format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
                            stringResource(R.string.shopping_api_active, date)
                        } else {
                            stringResource(R.string.shopping_api_none)
                        }
                        Text(statusText, fontWeight = FontWeight.Medium)
                        if (state.error.isNotEmpty()) Text(state.error, color = MaterialTheme.colorScheme.error)
                        if (state.hasToken) {
                            TextButton(onDelete, enabled = !state.busy) {
                                Text(stringResource(R.string.shopping_api_revoke), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    is ShoppingTokenState.Created -> {
                        Text(stringResource(R.string.shopping_api_created_notice), fontWeight = FontWeight.Medium)
                        SelectionContainer {
                            Text(state.token, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        },
        confirmButton = {
            when (state) {
                is ShoppingTokenState.Status -> TextButton(onCreate, enabled = !state.busy) {
                    Text(stringResource(if (state.hasToken) R.string.shopping_api_regenerate else R.string.shopping_api_create))
                }
                is ShoppingTokenState.Created -> TextButton({
                    scope.launch {
                        clipboard.setClipEntry(ClipEntry(recoveryKeyClip(state.token)))
                        copied = true
                    }
                }) { Text(stringResource(if (copied) R.string.copied else R.string.copy)) }
                else -> Unit
            }
        },
        dismissButton = {
            TextButton(onClose, enabled = (state as? ShoppingTokenState.Status)?.busy != true) {
                Text(stringResource(R.string.close))
            }
        },
    )
}
