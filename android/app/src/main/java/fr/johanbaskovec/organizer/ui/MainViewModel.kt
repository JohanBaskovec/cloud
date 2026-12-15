package fr.johanbaskovec.organizer.ui

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import fr.johanbaskovec.organizer.App
import fr.johanbaskovec.organizer.data.CalendarEvent
import fr.johanbaskovec.organizer.data.DEFAULT_LIST
import fr.johanbaskovec.organizer.data.NotePatch
import fr.johanbaskovec.organizer.data.OfflineError
import fr.johanbaskovec.organizer.data.Sort
import fr.johanbaskovec.organizer.data.SyncState
import fr.johanbaskovec.organizer.data.SyncStatus
import fr.johanbaskovec.organizer.data.Todo
import fr.johanbaskovec.organizer.data.UserError
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate

data class LoginState(val busy: Boolean = false, val error: String = "")

/** The three apps, as tabs at the bottom of the screen. */
enum class Tab(val label: String) { TODOS("Todos"), CALENDAR("Calendar"), NOTES("Notes") }

/** How the calendar shows the days. */
enum class CalendarView { MONTH, AGENDA }

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val app = app as App
    val account = this.app.account
    val repository = this.app.repository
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

    /** The three apps' sync, as one: the worst state, all the changes still to send. */
    val status: StateFlow<SyncStatus> = combine(repository.status, calendar.status, notes.status) { a, b, c ->
        val all = listOf(a, b, c)
        val state = listOf(SyncState.ERROR, SyncState.OFFLINE, SyncState.SYNCING, SyncState.SYNCED, SyncState.IDLE).first { s -> all.any { it.state == s } }
        SyncStatus(
            state, all.sumOf { it.pending },
            lastSync = all.mapNotNull { it.lastSync }.takeIf { it.size == 3 }?.min(),
            error = all.firstOrNull { it.state == SyncState.ERROR }?.error ?: "",
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SyncStatus())

    init {
        viewModelScope.launch {
            repository.open()
            calendar.open()
            notes.open()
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
        prefs.edit { putString("sort", value.name.lowercase()) }
    }

    fun setCalendarView(value: CalendarView) {
        calendarView.value = value
        prefs.edit { putString("calendar-view", value.name.lowercase()) }
    }

    fun login(username: String, password: String) {
        if (login.value.busy) return
        login.value = LoginState(busy = true)
        viewModelScope.launch {
            login.value = try {
                account.login(username, password)
                app.reminders.cancelLoggedOut()
                sync()
                LoginState()
            } catch (e: Exception) {
                val known = e is UserError || e is OfflineError
                LoginState(error = if (known) e.message!! else "Something went wrong: ${e.message ?: e}")
            }
        }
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

    // ---- Calendar ----

    /** A series and the events split from it are saved together. */
    fun saveEvents(events: List<CalendarEvent>) = edit { calendar.save(events) }
    fun deleteEvent(id: String) = edit { calendar.delete(id) }

    // ---- Notes ----

    /** Typing: saved at once, in order. */
    fun editNote(id: String, generation: Int, patch: NotePatch) = app.inOrder { notes.save(id, generation, patch) }

    fun deleteNote(id: String) = app.inOrder { notes.delete(id) }

    fun resolveConflict(id: String, keepMine: Boolean) = app.inOrder {
        if (notes.resolveConflict(id, keepMine) != null) notes.notice.value = "Your version was saved as a separate note."
    }

    fun refreshPermission() {
        notificationsAllowed.value = app.reminders.allowed
    }
}
