package fr.johanbaskovec.organizer.ui

import android.content.ClipData
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fr.johanbaskovec.organizer.BuildConfig
import fr.johanbaskovec.organizer.R
import fr.johanbaskovec.organizer.data.SyncState
import fr.johanbaskovec.organizer.data.SyncStatus
import fr.johanbaskovec.organizer.data.Texts
import fr.johanbaskovec.organizer.data.Todos
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.launch

/** Logged in: the todos, the calendar and the notes, one tab each. */
@Composable
fun MainScreen(model: MainViewModel, todos: Todos, username: String, allowNotifications: (banner: Boolean) -> Unit) {
    val tab by model.tab.collectAsStateWithLifecycle()
    val status by model.status.collectAsStateWithLifecycle()
    val admin by model.account.admin.collectAsStateWithLifecycle()
    val invitation by model.invitation.collectAsStateWithLifecycle()
    val passwordChange by model.passwordChange.collectAsStateWithLifecycle()
    var confirmLogout by rememberSaveable { mutableStateOf(false) }
    passwordChange?.let {
        ChangePasswordScreen(it, model::changePassword, model::closePasswordChange)
        return
    }
    val account = AccountActions(
        username, status,
        onSync = { model.sync() },
        onLogout = { if (status.pending > 0) confirmLogout = true else model.logout() },
        onInvite = if (admin != false) model::invite else null, // not known yet: the server says
        onChangePassword = model::openPasswordChange,
    )

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        bottomBar = {
            NavigationBar {
                for (t in Tab.entries) {
                    NavigationBarItem(
                        tab == t, { model.openTab(t) },
                        icon = { Icon(painterResource(t.icon), null) },
                        label = { Text(stringResource(t.label)) },
                    )
                }
            }
        },
    ) { padding ->
        // Each tab has its own top bar; the keyboard and the system bars are taken care of there.
        Box(Modifier.padding(padding).consumeWindowInsets(padding)) {
            when (tab) {
                Tab.TODOS -> TodoScreen(model, todos, account, allowNotifications)
                Tab.CALENDAR -> CalendarScreen(model, account, allowNotifications)
                Tab.NOTES -> NotesScreen(model, account)
            }
        }
    }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text(stringResource(R.string.log_out_question)) },
            text = { Text(pluralStringResource(R.plurals.unsent_changes_lost, status.pending, status.pending)) },
            confirmButton = { TextButton({ confirmLogout = false; model.logout() }) { Text(stringResource(R.string.log_out)) } },
            dismissButton = { TextButton({ confirmLogout = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    invitation?.let { InvitationDialog(it, model::closeInvitation) }
}

/** The code to give to the person invited: copy it, or share it with the app's address. */
@Composable
private fun InvitationDialog(state: InviteState, close: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    val ready = state as? InviteState.Ready
    val until = ready?.let {
        Instant.ofEpochSecond(it.invitation.expiresAt).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG))
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.invitation)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (state) {
                    InviteState.Creating -> Text(stringResource(R.string.invitation_creating))
                    is InviteState.Failed -> Text(state.message, color = MaterialTheme.colorScheme.error)
                    is InviteState.Ready -> {
                        SelectionContainer {
                            Text(state.invitation.code, style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace)
                        }
                        Text(stringResource(R.string.invitation_explained, until!!))
                    }
                }
            }
        },
        confirmButton = {
            if (ready != null) {
                TextButton({
                    val text = Texts.get(R.string.invitation_message, ready.invitation.code, DOWNLOAD_PAGE, until!!)
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                    context.startActivity(Intent.createChooser(send, null))
                }) { Text(stringResource(R.string.share)) }
            }
        },
        dismissButton = {
            Row {
                if (ready != null) {
                    TextButton({
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("", ready.invitation.code)))
                            copied = true
                        }
                    }) { Text(stringResource(if (copied) R.string.copied else R.string.copy)) }
                }
                TextButton(close) { Text(stringResource(R.string.close)) }
            }
        },
    )
}

/** The page that links to the app: where the servers are (BuildConfig.TODO_URL ends with /todo). */
private val DOWNLOAD_PAGE = BuildConfig.TODO_URL.removeSuffix("/todo")

private val Tab.icon get() = when (this) {
    Tab.TODOS -> R.drawable.ic_todos
    Tab.CALENDAR -> R.drawable.ic_calendar
    Tab.NOTES -> R.drawable.ic_notes
}

/** What every tab's menu ends with: sync, invite (administrators), password, log out (for the three apps at once). */
class AccountActions(
    val username: String, val status: SyncStatus, val onSync: () -> Unit, val onLogout: () -> Unit, val onInvite: (() -> Unit)? = null,
    val onChangePassword: (() -> Unit)? = null,
)

/** The last items of a tab's menu; [close] closes the menu. */
@Composable
fun AccountMenuItems(account: AccountActions, close: () -> Unit) {
    HorizontalDivider()
    DropdownMenuItem({
        Column {
            Text(stringResource(R.string.sync_now))
            Text(account.status.long(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, { close(); account.onSync() })
    account.onInvite?.let { invite -> DropdownMenuItem({ Text(stringResource(R.string.invite_someone)) }, { close(); invite() }) }
    account.onChangePassword?.let { change -> DropdownMenuItem({ Text(stringResource(R.string.change_password)) }, { close(); change() }) }
    DropdownMenuItem({ Text(stringResource(R.string.log_out_user, account.username)) }, { close(); account.onLogout() })
}

/** For the top bar: only when something's wrong. */
fun SyncStatus.short() = when (state) {
    SyncState.OFFLINE -> if (pending > 0) Texts.plural(R.plurals.offline_to_sync, pending, pending) else Texts.get(R.string.offline)
    SyncState.ERROR -> Texts.get(R.string.sync_error)
    else -> ""
}

fun SyncStatus.long(): String = when {
    state == SyncState.ERROR -> Texts.get(R.string.sync_failed, error)
    state == SyncState.OFFLINE -> Texts.get(R.string.offline_saved)
    lastSync != null -> Texts.get(R.string.last_synced, clock(lastSync))
    else -> Texts.get(R.string.not_synced)
}

private fun clock(at: Instant) = at.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
