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
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId

/** What the calendar screens show: the events and series, not their occurrences. */
data class Events(val loaded: Boolean = false, val events: List<CalendarEvent> = emptyList())

/**
 * The calendar: reads and edits go to this device's database; [sync] sends
 * the edits to the server and fetches what changed elsewhere. The most recent
 * edit of an event wins.
 */
class CalendarRepository(
    private val db: LocalDb,
    private val api: Api,
    private val account: Account,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Called after the events changed here; [edited]: by the user, so there's something to send. */
    private val onChange: suspend (edited: Boolean) -> Unit = {},
) : AccountData {
    private val _data = MutableStateFlow(Events())
    val data: StateFlow<Events> = _data.asStateFlow()

    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private val dbLock = Mutex()
    private val syncLock = Mutex()
    private var opened = false

    init {
        account.register(this)
    }

    suspend fun open() = withContext(io) {
        account.open()
        dbLock.withLock {
            if (opened) return@withContext
            // Logged in while this copy wasn't listening (an older version of the app): another account's?
            account.session.value?.let { if (db.meta(USER) != it.userId.toString()) loggedInAs(it.userId) }
            refresh()
            opened = true
        }
    }

    private fun refresh() {
        _data.value = Events(loaded = true, events = db.events().filter { !it.deleted })
        _status.update { it.copy(pending = db.pendingCount()) }
    }

    override suspend fun loggedIn(userId: Long) = withContext(io) {
        dbLock.withLock {
            loggedInAs(userId)
            refresh()
        }
    }

    private fun loggedInAs(userId: Long) {
        if (db.meta(USER) != userId.toString()) db.clear()
        db.setMeta(USER, userId.toString())
    }

    override suspend fun loggedOut(keepUnsent: Boolean) = withContext(io) {
        dbLock.withLock {
            if (!keepUnsent || db.pendingCount() == 0) db.clear() else db.purgeSynced()
            refresh()
            _status.value = SyncStatus(pending = db.pendingCount())
        }
    }

    // ---- Edits ----

    /**
     * Create or update events and queue them for the server. Several at once
     * (e.g. a series and its changed occurrence) are saved together.
     */
    suspend fun save(events: List<CalendarEvent>) {
        withContext(io) {
            dbLock.withLock {
                if (account.session.value == null) return@withContext
                saveLocked(events)
            }
            onChange(true)
        }
    }

    private fun saveLocked(events: List<CalendarEvent>) {
        db.transaction {
            for (event in events) {
                // Newest edit wins on the server, so make sure this one counts as newer.
                val stamp = maxOf(System.currentTimeMillis(), (db.event(event.id)?.updatedAt ?: event.updatedAt) + 1)
                val saved = event.copy(updatedAt = stamp, occurrence = null)
                db.put(saved)
                db.queue(LocalDb.Pending(LocalDb.Kind.EVENT, saved.id, saved.updatedAt))
            }
        }
        refresh()
    }

    suspend fun delete(id: String) {
        val deleted = withContext(io) {
            dbLock.withLock {
                if (account.session.value == null) return@withContext false
                val event = db.event(id) ?: return@withContext false
                saveLocked(listOf(event.copy(deleted = true)))
                true
            }
        }
        if (deleted) onChange(true)
    }

    /** The current version of an occurrence's series, and the series' changed occurrences; null if it's gone. */
    fun seriesOf(occurrence: CalendarEvent): Pair<CalendarEvent, List<CalendarEvent>>? {
        val events = _data.value.events
        val series = events.find { it.id == occurrence.id && it.isSeries } ?: return null
        return series to events.filter { it.seriesId == series.id }
    }

    /** Every event goes again, as it is (the same version: it only changes key). */
    override suspend fun encryptAgain(session: Session, first: Boolean): Boolean = withContext(io) {
        dbLock.withLock {
            if (first) db.transaction {
                val queued = db.pending().mapTo(HashSet()) { it.id }
                for (e in db.events()) if (!e.deleted && e.id !in queued) db.queue(LocalDb.Pending(LocalDb.Kind.EVENT, e.id, e.updatedAt))
            }
            refresh()
            db.pendingCount() == 0
        }
    }

    suspend fun <T> withDb(block: (LocalDb) -> T): T = withContext(io) { dbLock.withLock { block(db) } }

    // ---- Sync ----

    /** Returns false if it should be tried again later (no connection, server error). */
    suspend fun sync(): Boolean = withContext(io) {
        syncLock.withLock {
            val session = account.session.value ?: return@withContext true
            _status.update { it.copy(state = SyncState.SYNCING) }
            try {
                var rounds = 0
                var more: Boolean
                do { more = syncOnce(session) } while (more && ++rounds < MAX_ROUNDS)
                if (more) {
                    _status.update { it.copy(state = SyncState.IDLE, error = "") }
                    false
                } else {
                    _status.update { it.copy(state = SyncState.SYNCED, lastSync = Instant.now(), error = "") }
                    true
                }
            } catch (_: AuthRequired) {
                account.sessionEnded(session)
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
        lateinit var events: List<CalendarEvent>
        var cursor = 0L
        dbLock.withLock {
            cursor = db.meta(CURSOR)?.toLong() ?: 0
            sent = db.pending().take(BATCH)
            events = sent.mapNotNull { db.event(it.id) }
        }
        val reply = api.calendarSync(CalendarSyncRequest(cursor, events.map { it.encrypted(key) }), session.token)
        val incoming = reply.events.mapNotNull { it.decrypted(key, session.oldKeys) }

        val more = dbLock.withLock {
            if (account.session.value !== session) return false // logged out meanwhile
            db.transaction {
                val local = db.pending().associateBy { it.id }
                for (e in incoming) {
                    // Edited again on this device while syncing: keep that, it goes next time.
                    if ((local[e.id]?.updatedAt ?: 0) > e.updatedAt) continue
                    if (e.deleted) db.remove(LocalDb.Kind.EVENT, e.id) else db.put(e)
                }
                sent.forEach(db::sent)
                db.setMeta(CURSOR, reply.cursor.toString())
            }
            refresh()
            db.pendingCount() > 0 // more to send
        }
        if (incoming.isNotEmpty()) onChange(false)
        return more
    }

    private companion object {
        const val USER = "user"
        const val CURSOR = "cursor"
        const val BATCH = 500 // the server takes at most 1000 changes at once
        const val MAX_ROUNDS = 20 // the rest goes with the next sync
    }
}
