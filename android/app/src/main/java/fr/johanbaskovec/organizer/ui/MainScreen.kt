package fr.johanbaskovec.organizer.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fr.johanbaskovec.organizer.R
import fr.johanbaskovec.organizer.data.SyncState
import fr.johanbaskovec.organizer.data.SyncStatus
import fr.johanbaskovec.organizer.data.Todos
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Logged in: the todos, the calendar and the notes, one tab each. */
@Composable
fun MainScreen(model: MainViewModel, todos: Todos, username: String, allowNotifications: (banner: Boolean) -> Unit) {
    val tab by model.tab.collectAsStateWithLifecycle()
    val status by model.status.collectAsStateWithLifecycle()
    var confirmLogout by rememberSaveable { mutableStateOf(false) }
    val account = AccountActions(
        username, status,
        onSync = { model.sync() },
        onLogout = { if (status.pending > 0) confirmLogout = true else model.logout() },
    )

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        bottomBar = {
            NavigationBar {
                for (t in Tab.entries) {
                    NavigationBarItem(
                        tab == t, { model.openTab(t) },
                        icon = { Icon(painterResource(t.icon), null) },
                        label = { Text(t.label) },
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
            title = { Text("Log out?") },
            text = { Text("${status.pending} change(s) haven't reached the server yet and will be lost.") },
            confirmButton = { TextButton({ confirmLogout = false; model.logout() }) { Text("Log out") } },
            dismissButton = { TextButton({ confirmLogout = false }) { Text("Cancel") } },
        )
    }
}

private val Tab.icon get() = when (this) {
    Tab.TODOS -> R.drawable.ic_todos
    Tab.CALENDAR -> R.drawable.ic_calendar
    Tab.NOTES -> R.drawable.ic_notes
}

/** What every tab's menu ends with: sync and log out (for the three apps at once). */
class AccountActions(val username: String, val status: SyncStatus, val onSync: () -> Unit, val onLogout: () -> Unit)

/** The last items of a tab's menu; [close] closes the menu. */
@Composable
fun AccountMenuItems(account: AccountActions, close: () -> Unit) {
    HorizontalDivider()
    DropdownMenuItem({
        Column {
            Text("Sync now")
            Text(account.status.long(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, { close(); account.onSync() })
    DropdownMenuItem({ Text("Log out ${account.username}") }, { close(); account.onLogout() })
}

/** For the top bar: only when something's wrong. */
fun SyncStatus.short() = when (state) {
    SyncState.OFFLINE -> if (pending > 0) "Offline · $pending to sync" else "Offline"
    SyncState.ERROR -> "Sync error"
    else -> ""
}

fun SyncStatus.long(): String = when {
    state == SyncState.ERROR -> "Sync failed: $error"
    state == SyncState.OFFLINE -> "Offline: changes are saved on this phone."
    lastSync != null -> "Last synced ${clock(lastSync)}"
    else -> "Not synced yet"
}

private fun clock(at: Instant) = at.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
