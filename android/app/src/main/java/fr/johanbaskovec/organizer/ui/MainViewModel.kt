package fr.johanbaskovec.organizer.ui

import android.app.Application
import android.content.Context
import androidx.annotation.StringRes
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import fr.johanbaskovec.organizer.App
import fr.johanbaskovec.organizer.R
import fr.johanbaskovec.organizer.data.Api
import fr.johanbaskovec.organizer.data.CalendarEvent
import fr.johanbaskovec.organizer.data.DEFAULT_LIST
import fr.johanbaskovec.organizer.data.NotePatch
import fr.johanbaskovec.organizer.data.OfflineError
import fr.johanbaskovec.organizer.data.ShoppingItem
import fr.johanbaskovec.organizer.data.Sort
import fr.johanbaskovec.organizer.data.SyncState
import fr.johanbaskovec.organizer.data.SyncStatus
import fr.johanbaskovec.organizer.data.Texts
import fr.johanbaskovec.organizer.data.Todo
import fr.johanbaskovec.organizer.data.UserError
import java.time.LocalDate
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The screens before the account is open. */
enum class AuthScreen { LOGIN, REGISTER, RECOVER }

data class LoginState(val busy: Boolean = false, val error: String = "", val screen: AuthScreen = AuthScreen.LOGIN)

/** The three apps, as tabs at the bottom of the screen. */
enum class Tab(@param:StringRes val label: Int) { TODOS(R.string.tab_todos), CALENDAR(R.string.tab_calendar), NOTES(R.string.tab_notes) }

/** How the calendar shows the days. */
enum class CalendarView { MONTH, AGENDA }

/** The invitation dialog, while it's open. */
sealed interface InviteState {
    data object Creating : InviteState
    data class Ready(val invitation: Api.Invitation) : InviteState
    data class Failed(val message: String) : InviteState
}

/** The shopping list API key dialog, while it's open. */
sealed interface ShoppingTokenState {
    data object Loading : ShoppingTokenState
    data class Status(val hasToken: Boolean, val createdAt: Long? = null, val busy: Boolean = false, val error: String = "") : ShoppingTokenState
    data class Created(val token: String, val createdAt: Long) : ShoppingTokenState
    data class Failed(val message: String) : ShoppingTokenState
}

/** The password change page, while it's open. */
sealed interface PasswordChange {
    data class Editing(val busy: Boolean = false, val error: String = "") : PasswordChange
    data object Done : PasswordChange
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val app = app as App
    val account = this.app.account
    val repository = this.app.repository
    val shopping = this.app.shopping
    val calendar = this.app.calendar
    val notes = this.app.notes
    private val prefs = app.getSharedPreferences("ui", Context.MODE_PRIVATE)

    val login = MutableStateFlow(LoginState())
    val tab = MutableStateFlow(prefs.getString("tab", null)?.let { name -> Tab.entries.find { it.name == name } } ?: Tab.TODOS)
    val listId = MutableStateFlow(prefs.getString("list", null) ?: DEFAULT_LIST)
    val sort = MutableStateFlow(if (prefs.getString("sort", null) == "due") Sort.DUE else Sort.MANUAL)
    val notificationsAllowed = MutableStateFlow(this.app.reminders.allowed)

    /** The calendar's selected day (and so the month shown). */
    val day = MutableStateFlow(LocalDate.now())
    val calendarView = MutableStateFlow(if (prefs.getString("calendar-view", null) == "agenda") CalendarView.AGENDA else CalendarView.MONTH)

    /** The note open in the notes tab, if any. */
    val openNote = MutableStateFlow<String?>(null)

    /** The invitation dialog (administrators), while it's open. */
    val invitation = MutableStateFlow<InviteState?>(null)

    /** The shopping API token dialog, while it's open. */
    val shoppingToken = MutableStateFlow<ShoppingTokenState?>(null)

    /** The password change page, while it's open. */
    val passwordChange = MutableStateFlow<PasswordChange?>(null)

    /** All repositories' sync, as one: the worst state, all the changes still to send. */
    val status: StateFlow<SyncStatus> = combine(repository.status, shopping.status, calendar.status, notes.status) { a, b, c, d ->
        val all = listOf(a, b, c, d)
        val state = listOf(SyncState.ERROR, SyncState.OFFLINE, SyncState.SYNCING, SyncState.SYNCED, SyncState.IDLE).first { s -> all.any { it.state == s } }
        SyncStatus(
            state, all.sumOf { it.pending },
            lastSync = all.mapNotNull { it.lastSync }.takeIf { it.size == all.size }?.min(),
            error = all.firstOrNull { it.state == SyncState.ERROR }?.error ?: "",
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SyncStatus())

    init {
        viewModelScope.launch {
            repository.open()
            shopping.open()
            calendar.open()
            notes.open()
        }
        // Logged out: the invitation dialog, open note, list and password page belong to the account that left.
        viewModelScope.launch {
            account.session.collect {
                if (it == null) {
                    invitation.value = null
                    shoppingToken.value = null
                    passwordChange.value = null
                    openNote.value = null
                    recoveryKey.value = null
                    openList(DEFAULT_LIST)
                }
            }
        }
    }

    fun openTab(value: Tab) {
        tab.value = value
        prefs.edit { putString("tab", value.name) }
    }

    fun openList(id: String) {
        listId.value = id
        prefs.edit { putString("list", id) }
    }

    fun setSort(value: Sort) {
        sort.value = value
        prefs.edit { putString("sort", value.name.lowercase(java.util.Locale.ROOT)) }
    }

    fun setCalendarView(value: CalendarView) {
        calendarView.value = value
        prefs.edit { putString("calendar-view", value.name.lowercase(java.util.Locale.ROOT)) }
    }

    /** Shown once, right after creating the account or changing the password; kept nowhere else. */
    val recoveryKey = MutableStateFlow<String?>(null)

    fun showAuth(screen: AuthScreen) {
        if (!login.value.busy) login.value = LoginState(screen = screen)
    }

    fun login(username: String, password: String) = authenticate { account.login(username, password) }
    fun register(invitation: String, username: String, password: String, again: String) = authenticate {
        sameTwice(password, again)
        account.register(username, password, invitation) { recoveryKey.value = it }
    }
    fun recover(username: String, key: String, password: String, again: String) = authenticate {
        sameTwice(password, again)
        account.recover(username, key, password) { recoveryKey.value = it }
    }

    /** A new password is typed twice: a typo would lock the person out of their data. */
    private fun sameTwice(password: String, again: String) {
        if (password.isNotEmpty() && password != again) throw UserError(Texts.get(R.string.error_passwords_differ))
    }
    fun recoveryKeySaved() {
        recoveryKey.value = null
    }

    private fun authenticate(action: suspend () -> Unit) {
        val screen = login.value.screen
        if (login.value.busy) return
        login.value = LoginState(busy = true, screen = screen)
        viewModelScope.launch {
            login.value = try {
                action()
                app.reminders.cancelLoggedOut()
                sync()
                LoginState()
            } catch (e: Exception) {
                val known = e is UserError || e is OfflineError
                LoginState(error = if (known) e.message!! else Texts.get(R.string.error_unexpected, e.message ?: e.toString()), screen = screen)
            }
        }
    }

    fun invite() {
        if (invitation.value == InviteState.Creating) return
        invitation.value = InviteState.Creating
        viewModelScope.launch {
            invitation.value = try {
                InviteState.Ready(account.invite())
            } catch (e: Exception) {
                val known = e is UserError || e is OfflineError
                InviteState.Failed(if (known) e.message!! else Texts.get(R.string.error_unexpected, e.message ?: e.toString()))
            }
        }
    }

    fun closeInvitation() {
        invitation.value = null
    }

    fun openPasswordChange() {
        passwordChange.value = PasswordChange.Editing()
    }

    fun changePassword(current: String, password: String, again: String) {
        if ((passwordChange.value as? PasswordChange.Editing)?.busy != false) return
        passwordChange.value = PasswordChange.Editing(busy = true)
        viewModelScope.launch {
            val result = try {
                sameTwice(password, again)
                // A new recovery key: shown once, as for a new account.
                account.changePassword(current, password)?.let { recoveryKey.value = it }
                sync() // the data, encrypted again with the new key
                PasswordChange.Done
            } catch (e: Exception) {
                val known = e is UserError || e is OfflineError
                PasswordChange.Editing(error = if (known) e.message!! else Texts.get(R.string.error_unexpected, e.message ?: e.toString()))
            }
            // Closed meanwhile (logged out): stays closed.
            if (passwordChange.value != null) passwordChange.value = result
        }
    }

    fun closePasswordChange() {
        if ((passwordChange.value as? PasswordChange.Editing)?.busy != true) passwordChange.value = null
    }

    // Edits run in the app's scope, so they finish even if the screen closes.
    private fun edit(block: suspend () -> Unit): Job = app.scope.launch { block() }

    fun sync() = edit { app.syncAll() }
    fun logout() = edit {
        account.logout()
        openList(DEFAULT_LIST)
        openNote.value = null
    }

    // ---- Todos ----

    fun add(title: String, list: String) = edit { repository.addTodo(title, list) }
    fun change(id: String, change: (Todo) -> Todo) = edit { repository.editTodo(id, change) }
    fun delete(id: String) = edit { repository.deleteTodo(id) }
    fun restore(todo: Todo) = edit { repository.restoreTodo(todo) }
    fun move(ids: List<String>, movedId: String) = edit { repository.moveTodo(ids, movedId) }
    fun addList(name: String) = edit { openList(repository.addList(name)) }
    fun renameList(id: String, name: String) = edit { repository.renameList(id, name) }
    fun deleteList(id: String) = edit { repository.deleteList(id); openList(DEFAULT_LIST) }

    // ---- Shopping ----

    fun addShopping(title: String, category: String) = edit { shopping.addItem(title, category) }
    fun changeShopping(id: String, change: (ShoppingItem) -> ShoppingItem) = edit { shopping.editItem(id, change) }
    fun deleteShopping(id: String) = edit { shopping.deleteItem(id) }
    fun restoreShopping(item: ShoppingItem) = edit { shopping.restoreItem(item) }
    fun clearDoneShopping() = edit { shopping.clearDone() }

    fun openShoppingToken() {
        shoppingToken.value = ShoppingTokenState.Loading
        viewModelScope.launch {
            shoppingToken.value = try {
                val st = shopping.tokenStatus()
                ShoppingTokenState.Status(st.hasToken, st.createdAt)
            } catch (e: Exception) {
                val known = e is UserError || e is OfflineError
                ShoppingTokenState.Failed(if (known) e.message!! else Texts.get(R.string.error_unexpected, e.message ?: e.toString()))
            }
        }
    }

    fun createShoppingToken() {
        val current = shoppingToken.value as? ShoppingTokenState.Status
        if (current?.busy == true) return
        shoppingToken.value = current?.copy(busy = true, error = "") ?: ShoppingTokenState.Loading
        viewModelScope.launch {
            shoppingToken.value = try {
                val created = shopping.createToken()
                ShoppingTokenState.Created(created.token, created.createdAt)
            } catch (e: Exception) {
                val known = e is UserError || e is OfflineError
                val message = if (known) e.message!! else Texts.get(R.string.error_unexpected, e.message ?: e.toString())
                current?.copy(busy = false, error = message) ?: ShoppingTokenState.Failed(message)
            }
        }
    }

    fun deleteShoppingToken() {
        val current = shoppingToken.value as? ShoppingTokenState.Status
        if (current?.busy == true) return
        shoppingToken.value = current?.copy(busy = true, error = "") ?: ShoppingTokenState.Loading
        viewModelScope.launch {
            shoppingToken.value = try {
                shopping.deleteToken()
                ShoppingTokenState.Status(hasToken = false)
            } catch (e: Exception) {
                val known = e is UserError || e is OfflineError
                val message = if (known) e.message!! else Texts.get(R.string.error_unexpected, e.message ?: e.toString())
                current?.copy(busy = false, error = message) ?: ShoppingTokenState.Failed(message)
            }
        }
    }

    fun closeShoppingToken() {
        if ((shoppingToken.value as? ShoppingTokenState.Status)?.busy != true) shoppingToken.value = null
    }

    // ---- Calendar ----

    /** A series and the events split from it are saved together. */
    fun saveEvents(events: List<CalendarEvent>) = edit { calendar.save(events) }
    fun deleteEvent(id: String) = edit { calendar.delete(id) }

    // ---- Notes ----

    /** Typing: saved at once, in order. */
    fun editNote(id: String, generation: Int, patch: NotePatch) = app.inOrder { notes.save(id, generation, patch) }

    fun deleteNote(id: String) = app.inOrder { notes.delete(id) }

    fun resolveConflict(id: String, keepMine: Boolean) = app.inOrder {
        if (notes.resolveConflict(id, keepMine) != null) notes.notice.value = Texts.get(R.string.kept_as_separate)
    }

    fun refreshPermission() {
        notificationsAllowed.value = app.reminders.allowed
    }
}
