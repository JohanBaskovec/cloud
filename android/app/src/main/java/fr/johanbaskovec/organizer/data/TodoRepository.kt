package fr.johanbaskovec.organizer.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

enum class SyncState { IDLE, SYNCING, SYNCED, OFFLINE, ERROR }
data class SyncStatus(val state: SyncState = SyncState.IDLE, val pending: Int = 0, val lastSync: Instant? = null, val error: String = "")

/** What the screens show. [lists] always has the default list first. */
data class Todos(
    val loaded: Boolean = false,
    val todos: List<Todo> = emptyList(),
    val lists: List<TodoList> = listsInOrder(emptyList()),
)

/**
 * Todos and lists: reads and edits go to this device's database; [sync] sends
 * the edits to the server and fetches what changed elsewhere, as the website
 * does (todo/static/store.js). The most recent edit of a todo wins.
 */
class TodoRepository(
    private val db: LocalDb,
    private val api: Api,
    private val sessions: SessionStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Called after the todos changed here, for the reminders. [edited]: by the user, so there's something to send. */
    private val onChange: suspend (edited: Boolean) -> Unit = {},
) {
    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session.asStateFlow()

    private val _data = MutableStateFlow(Todos())
    val data: StateFlow<Todos> = _data.asStateFlow()

    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    /** Why the user was logged out, for the login screen. */
    private val _loggedOutNotice = MutableStateFlow("")
    val loggedOutNotice: StateFlow<String> = _loggedOutNotice.asStateFlow()

    private val dbLock = Mutex() // reads and the writes based on them go together
    private val syncLock = Mutex() // one sync at a time
    private var opened = false

    /** Load the session and the todos, once per process. */
    suspend fun open() = withContext(io) {
        dbLock.withLock {
            if (opened) return@withContext
            _session.value = sessions.load()
            refresh()
            opened = true
        }
    }

    private fun refresh() {
        _data.value = Todos(
            loaded = true,
            todos = db.todos().filter { !it.deleted },
            lists = listsInOrder(db.lists().filter { !it.deleted }),
        )
        _status.update { it.copy(pending = db.pendingCount()) }
    }

    // ---- Session ----

    suspend fun login(username: String, password: String) {
        if (username.isBlank() || password.isEmpty()) throw UserError("Please enter a username and a password.")
        val session = withContext(Dispatchers.Default) { api.login(username.trim(), password) }
        withContext(io) {
            syncLock.withLock {
                dbLock.withLock {
                    // Another account's copy. Unsent changes of the same account are kept.
                    if (db.meta(USER) != session.userId.toString()) db.clear()
                    db.setMeta(USER, session.userId.toString())
                    sessions.save(session)
                    refresh()
                    _loggedOutNotice.value = ""
                    _session.value = session
                }
            }
        }
    }

    /** Forgets this device's copy, including changes the server doesn't have yet. */
    suspend fun logout() {
        val session = _session.value ?: return
        withContext(io) {
            runCatching { api.logout(session.token) } // offline: the session expires by itself
            endSession(keepUnsent = false)
        }
    }

    private suspend fun endSession(keepUnsent: Boolean) {
        dbLock.withLock {
            sessions.clear()
            _session.value = null
            if (!keepUnsent || db.pendingCount() == 0) db.clear()
            refresh()
            _status.value = SyncStatus(pending = db.pendingCount())
        }
        onChange(false)
    }

    // ---- Edits ----

    /** Newest edit wins on the server, so make sure this one counts as newer. */
    private fun stamp(previous: Long?) = maxOf(System.currentTimeMillis(), (previous ?: 0) + 1)

    private suspend fun edit(block: () -> Unit) {
        withContext(io) {
            dbLock.withLock {
                if (_session.value == null) return@withContext
                db.transaction(block)
                refresh()
            }
            onChange(true)
        }
    }

    private fun save(todo: Todo) {
        val old = db.todo(todo.id)
        val saved = todo.copy(remindAt = todo.remindAtForServer(old?.remindAt), updatedAt = stamp(old?.updatedAt ?: todo.updatedAt))
        db.put(saved)
        db.queue(LocalDb.Pending(LocalDb.Kind.TODO, saved.id, saved.updatedAt))
    }

    private fun save(list: TodoList) {
        val saved = list.copy(updatedAt = stamp(db.list(list.id)?.updatedAt ?: list.updatedAt))
        db.put(saved)
        db.queue(LocalDb.Pending(LocalDb.Kind.LIST, saved.id, saved.updatedAt))
    }

    private fun todosIn(listId: String) =
        db.todos().filter { !it.deleted }.inList(listId, listsInOrder(db.lists().filter { !it.deleted }))

    suspend fun addTodo(title: String, listId: String) = edit {
        save(Todo(UUID.randomUUID().toString(), title.trim().take(MAX_TITLE), list = listId, position = todosIn(listId).topPosition()))
    }

    /** Change a todo, starting from its latest version. */
    suspend fun editTodo(id: String, change: (Todo) -> Todo) = edit {
        val old = db.todo(id)?.takeIf { !it.deleted && !it.unreadable } ?: return@edit
        var new = change(old)
        if (new.list != old.list) new = new.copy(position = todosIn(new.list).topPosition())
        if (new != old) save(new)
    }

    suspend fun deleteTodo(id: String) = edit { db.todo(id)?.let { save(it.copy(deleted = true)) } }

    /** Undo of [deleteTodo]. */
    suspend fun restoreTodo(todo: Todo) = edit { save(todo) }

    /** [ids]: the open list's todos in their new order. */
    suspend fun moveTodo(ids: List<String>, movedId: String) = edit {
        val todos = ids.mapNotNull { db.todo(it) }.filter { !it.deleted }
        val byId = todos.associateBy { it.id }
        for ((id, position) in positionsAfterMove(todos, movedId)) save(byId.getValue(id).copy(position = position))
    }

    suspend fun addList(name: String): String {
        val id = UUID.randomUUID().toString()
        edit { save(TodoList(id, name.trim().take(MAX_LIST_NAME), System.currentTimeMillis())) }
        return id
    }

    suspend fun renameList(id: String, name: String) = edit {
        val old = db.list(id) ?: TodoList(id) // the default list has no record until it's renamed
        save(old.copy(name = name.trim().take(MAX_LIST_NAME)))
    }

    /** Deletes the list and its todos. */
    suspend fun deleteList(id: String) = edit {
        require(id != DEFAULT_LIST)
        for (todo in db.todos()) if (todo.list == id && !todo.deleted) save(todo.copy(deleted = true))
        db.list(id)?.let { save(it.copy(deleted = true)) }
    }

    // ---- Reminders already shown ----

    suspend fun <T> withDb(block: (LocalDb) -> T): T = withContext(io) { dbLock.withLock { block(db) } }

    // ---- Sync ----

    /** Returns false if it should be tried again later (no connection, server error). */
    suspend fun sync(): Boolean = withContext(io) {
        syncLock.withLock {
            val session = _session.value ?: return@withContext true
            _status.update { it.copy(state = SyncState.SYNCING) }
            try {
                do { val more = syncOnce(session) } while (more)
                _status.update { it.copy(state = SyncState.SYNCED, lastSync = Instant.now(), error = "") }
                true
            } catch (_: AuthRequired) {
                _loggedOutNotice.value = "You've been logged out. Please log in again."
                endSession(keepUnsent = true)
                true
            } catch (_: OfflineError) {
                _status.update { it.copy(state = SyncState.OFFLINE) }
                false
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _status.update { it.copy(state = SyncState.ERROR, error = e.message ?: e.toString()) }
                false
            }
        }
    }

    /** One exchange with the server; returns whether another one is needed. */
    private suspend fun syncOnce(session: Session): Boolean {
        val key = session.dataKey
        lateinit var sent: List<LocalDb.Pending>
        lateinit var todos: List<Todo>
        lateinit var lists: List<TodoList>
        var cursor = 0L
        dbLock.withLock {
            cursor = db.meta(CURSOR)?.toLong() ?: 0
            sent = db.pending().take(BATCH)
            todos = sent.filter { it.kind == LocalDb.Kind.TODO }.mapNotNull { db.todo(it.id) }
            lists = sent.filter { it.kind == LocalDb.Kind.LIST }.mapNotNull { db.list(it.id) }
        }
        val reply = api.sync(SyncRequest(cursor, todos.map { it.encrypted(key) }, lists.map { it.encrypted(key) }), session.token)
        val newTodos = reply.todos.map { it.decrypted(key) }
        val newLists = reply.lists.mapNotNull { it.decrypted(key) }

        val more = dbLock.withLock {
            if (_session.value !== session) return false // logged out meanwhile
            db.transaction {
                val local = db.pending().associateBy { it.kind to it.id }
                // Edited again on this device while syncing: keep that, it goes next time.
                fun newer(kind: LocalDb.Kind, id: String, updatedAt: Long) = (local[kind to id]?.updatedAt ?: 0) > updatedAt
                for (t in newTodos) if (!newer(LocalDb.Kind.TODO, t.id, t.updatedAt)) {
                    if (t.deleted) db.remove(LocalDb.Kind.TODO, t.id) else db.put(t)
                }
                for (l in newLists) if (!newer(LocalDb.Kind.LIST, l.id, l.updatedAt)) {
                    if (l.deleted) db.remove(LocalDb.Kind.LIST, l.id) else db.put(l)
                }
                sent.forEach(db::sent)
                db.setMeta(CURSOR, reply.cursor.toString())
            }
            refresh()
            db.pendingCount() > 0
        }
        if (newTodos.isNotEmpty() || newLists.isNotEmpty()) onChange(false)
        return more
    }

    private companion object {
        const val USER = "user"
        const val CURSOR = "cursor"
        const val BATCH = 500 // the server takes at most 1000 changes at once
    }
}
