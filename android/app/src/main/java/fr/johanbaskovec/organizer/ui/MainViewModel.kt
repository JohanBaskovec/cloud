package fr.johanbaskovec.organizer.ui

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import fr.johanbaskovec.organizer.App
import fr.johanbaskovec.organizer.data.DEFAULT_LIST
import fr.johanbaskovec.organizer.data.OfflineError
import fr.johanbaskovec.organizer.data.Sort
import fr.johanbaskovec.organizer.data.Todo
import fr.johanbaskovec.organizer.data.UserError
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

data class LoginState(val busy: Boolean = false, val error: String = "")

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val app = app as App
    val repository = this.app.repository
    private val prefs = app.getSharedPreferences("ui", Context.MODE_PRIVATE)

    val login = MutableStateFlow(LoginState())
    val listId = MutableStateFlow(prefs.getString("list", null) ?: DEFAULT_LIST)
    val sort = MutableStateFlow(if (prefs.getString("sort", null) == "due") Sort.DUE else Sort.MANUAL)
    val notificationsAllowed = MutableStateFlow(this.app.reminders.allowed)

    init {
        viewModelScope.launch { repository.open() }
    }

    fun openList(id: String) {
        listId.value = id
        prefs.edit { putString("list", id) }
    }

    fun setSort(value: Sort) {
        sort.value = value
        prefs.edit { putString("sort", value.name.lowercase()) }
    }

    fun login(username: String, password: String) {
        if (login.value.busy) return
        login.value = LoginState(busy = true)
        viewModelScope.launch {
            login.value = try {
                repository.login(username, password)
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

    fun sync() = edit { repository.sync() }
    fun logout() = edit { repository.logout(); openList(DEFAULT_LIST) }
    fun add(title: String, list: String) = edit { repository.addTodo(title, list) }
    fun change(id: String, change: (Todo) -> Todo) = edit { repository.editTodo(id, change) }
    fun delete(id: String) = edit { repository.deleteTodo(id) }
    fun restore(todo: Todo) = edit { repository.restoreTodo(todo) }
    fun move(ids: List<String>, movedId: String) = edit { repository.moveTodo(ids, movedId) }
    fun addList(name: String) = edit { openList(repository.addList(name)) }
    fun renameList(id: String, name: String) = edit { repository.renameList(id, name) }
    fun deleteList(id: String) = edit { repository.deleteList(id); openList(DEFAULT_LIST) }

    fun refreshPermission() {
        notificationsAllowed.value = app.reminders.allowed
    }
}
