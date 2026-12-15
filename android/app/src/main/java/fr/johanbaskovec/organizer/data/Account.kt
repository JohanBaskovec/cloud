package fr.johanbaskovec.organizer.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The data of one of the apps (todos, calendar, notes) kept on this phone for the logged-in account. */
interface AccountData {
    /** [userId] logged in: another account's copy is forgotten; unsent changes of the same account are kept. */
    suspend fun loggedIn(userId: Long)

    /** Forget this phone's copy; with [keepUnsent], unless some changes haven't reached the server. */
    suspend fun loggedOut(keepUnsent: Boolean)
}

/**
 * The login, shared by the three apps as on the websites: one session (a
 * cookie the servers of all three accept) and one data key.
 */
class Account(
    private val api: Api,
    private val sessions: SessionStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session.asStateFlow()

    /** Why the user was logged out, for the login screen. */
    private val _loggedOutNotice = MutableStateFlow("")
    val loggedOutNotice: StateFlow<String> = _loggedOutNotice.asStateFlow()

    private val data = mutableListOf<AccountData>()
    private val lock = Mutex()
    private var opened = false

    /** Called after logging in or out, for the reminders. */
    var onChange: suspend () -> Unit = {}

    fun register(store: AccountData) {
        data += store
    }

    /** Load the stored session, once per process. */
    suspend fun open() = withContext(io) {
        lock.withLock {
            if (opened) return@withContext
            _session.value = sessions.load()
            opened = true
        }
    }

    suspend fun login(username: String, password: String) {
        if (username.isBlank() || password.isEmpty()) throw UserError("Please enter a username and a password.")
        open()
        val session = withContext(Dispatchers.Default) { api.login(username.trim(), password) }
        withContext(io) {
            lock.withLock {
                for (store in data) store.loggedIn(session.userId)
                sessions.save(session)
                _loggedOutNotice.value = ""
                _session.value = session
            }
        }
        onChange()
    }

    /** Forgets this phone's copies, including changes the server doesn't have yet. */
    suspend fun logout() {
        val session = _session.value ?: return
        withContext(io) {
            runCatching { api.logout(session.token) } // offline: the session expires by itself
            end(keepUnsent = false)
        }
    }

    /** The server no longer accepts the session (logged out in another app, or expired). */
    suspend fun sessionEnded(session: Session) {
        if (_session.value !== session) return // already handled
        _loggedOutNotice.value = "You've been logged out. Please log in again."
        withContext(io) { end(keepUnsent = true) }
    }

    private suspend fun end(keepUnsent: Boolean) {
        lock.withLock {
            // First: syncs under way see it and drop what they got.
            _session.value = null
            sessions.clear()
            for (store in data) store.loggedOut(keepUnsent)
        }
        onChange()
    }
}
