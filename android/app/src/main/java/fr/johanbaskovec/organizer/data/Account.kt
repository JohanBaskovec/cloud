package fr.johanbaskovec.organizer.data

import fr.johanbaskovec.organizer.R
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
 * The login, shared by the three apps: one session (a cookie the servers of
 * all three accept) and one data key.
 */
class Account(
    private val api: Api,
    private val sessions: SessionStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session.asStateFlow()

    /** May this account invite people? null: not known yet (the menu offers it; the server decides). */
    private val _admin = MutableStateFlow<Boolean?>(null)
    val admin: StateFlow<Boolean?> = _admin.asStateFlow()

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
            _admin.value = sessions.admin
            opened = true
        }
    }

    suspend fun login(username: String, password: String) {
        if (username.isBlank() || password.isEmpty()) throw UserError(Texts.get(R.string.error_fill_username_password))
        open()
        val device = withContext(io) { sessions.device(username) }
        start(withContext(Dispatchers.Default) { api.login(username.trim(), password, device) })
    }

    /**
     * A new account. [showRecoveryKey] gets its recovery key before the
     * account opens, to show it once: it's kept nowhere.
     */
    suspend fun register(username: String, password: String, invitation: String, showRecoveryKey: (String) -> Unit) {
        if (username.isBlank() || password.isEmpty()) throw UserError(Texts.get(R.string.error_fill_username_password))
        open()
        val (session, recoveryKey) = withContext(Dispatchers.Default) {
            Passwords.check(password, username.trim())
            api.register(username.trim(), password, invitation.trim())
        }
        showRecoveryKey(recoveryKey)
        start(session)
    }

    /** Forgotten password: a new one, with the recovery key. The data stays as it is. */
    suspend fun recover(username: String, recoveryKey: String, newPassword: String) {
        if (username.isBlank() || recoveryKey.isBlank() || newPassword.isEmpty()) throw UserError(Texts.get(R.string.error_fill_all))
        open()
        start(withContext(Dispatchers.Default) {
            if (E2ee.parseRecoveryKey(recoveryKey) == null) throw UserError(Texts.get(R.string.error_not_a_recovery_key))
            Passwords.check(newPassword, username.trim())
            api.recover(username.trim(), recoveryKey, newPassword)
        })
    }

    /**
     * A new password, with the [current] one. This phone stays logged in; the
     * other devices are logged out and log in again with the new password.
     */
    suspend fun changePassword(current: String, newPassword: String) {
        val session = _session.value ?: throw UserError(Texts.get(R.string.error_logged_out))
        if (current.isEmpty() || newPassword.isEmpty()) throw UserError(Texts.get(R.string.error_fill_all))
        withContext(Dispatchers.Default) {
            Passwords.check(newPassword, session.username)
            try {
                val device = api.changePassword(session, current, newPassword)
                if (device != null) withContext(io) { sessions.saveDevice(session.username, device) }
            } catch (e: AuthRequired) {
                sessionEnded(session)
                throw UserError(e.message ?: "")
            }
        }
    }

    /**
     * A new invitation, for an administrator. The answer also tells whether
     * this account is one: the menu item stays only for them.
     */
    suspend fun invite(): Api.Invitation {
        val session = _session.value ?: throw UserError(Texts.get(R.string.error_logged_out))
        return withContext(io) {
            try {
                api.createInvitation(session.token).also { remember(session, admin = true) }
            } catch (e: UserError) {
                if (e.message == Texts.get(R.string.error_not_admin)) remember(session, admin = false)
                throw e
            } catch (e: AuthRequired) {
                sessionEnded(session)
                throw UserError(e.message ?: "")
            }
        }
    }

    private suspend fun remember(session: Session, admin: Boolean) {
        lock.withLock {
            if (_session.value !== session || _admin.value == admin) return
            sessions.admin = admin
            _admin.value = admin
        }
    }

    private suspend fun start(session: Session) {
        withContext(io) {
            lock.withLock {
                for (store in data) store.loggedIn(session.userId)
                sessions.save(session)
                session.device?.let { sessions.saveDevice(session.username, it) }
                sessions.admin = session.admin
                _admin.value = session.admin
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
        _loggedOutNotice.value = Texts.get(R.string.logged_out_notice)
        withContext(io) { end(keepUnsent = true) }
    }

    private suspend fun end(keepUnsent: Boolean) {
        lock.withLock {
            // First: syncs under way see it and drop what they got.
            _session.value = null
            _admin.value = null
            sessions.clear()
            for (store in data) store.loggedOut(keepUnsent)
        }
        onChange()
    }
}
