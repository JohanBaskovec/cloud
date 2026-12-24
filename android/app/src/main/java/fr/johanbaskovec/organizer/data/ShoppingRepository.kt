package fr.johanbaskovec.organizer.data

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Plaintext shopping list: reads and edits go to this device's database so it
 * works offline (e.g. in a supermarket); [sync] exchanges changes with
 * `POST /api/shopping/sync` on the todo server.
 */
class ShoppingRepository(
    private val db: LocalDb,
    private val api: Api,
    private val account: Account,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val onChange: suspend (edited: Boolean) -> Unit = {},
) : AccountData {
    private val _data = MutableStateFlow(ShoppingData())
    val data: StateFlow<ShoppingData> = _data.asStateFlow()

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
            account.session.value?.let { if (db.meta(USER) != it.userId.toString()) loggedInAs(it.userId) }
            refresh()
            opened = true
        }
    }

    private fun refresh() {
        _data.value = ShoppingData(
            loaded = true,
            items = db.shoppingItems().filter { !it.deleted },
        )
        _status.update { it.copy(pending = db.pendingCount()) }
    }

    // ---- Session ----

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

    /** Shopping items are intentionally plaintext, so a data-key rotation has nothing to re-encrypt. */
    override suspend fun encryptAgain(session: Session, first: Boolean): Boolean = true

    // ---- Edits ----

    private fun stamp(previous: Long?) = maxOf(System.currentTimeMillis(), (previous ?: 0) + 1)

    private suspend fun edit(block: () -> Unit) {
        withContext(io) {
            dbLock.withLock {
                if (account.session.value == null) return@withContext
                db.transaction(block)
                refresh()
            }
            onChange(true)
        }
    }

    private fun save(item: ShoppingItem) {
        val old = db.shoppingItem(item.id)
        val saved = item.copy(updatedAt = stamp(old?.updatedAt ?: item.updatedAt))
        db.put(saved)
        db.queue(LocalDb.Pending(LocalDb.Kind.SHOPPING, saved.id, saved.updatedAt))
    }

    suspend fun addItem(title: String, category: String = DEFAULT_SHOPPING_CATEGORY) = edit {
        val clean = title.replace('\n', ' ').replace('\r', ' ').trim().take(MAX_TITLE)
        if (clean.isEmpty()) return@edit
        val pos = db.shoppingItems().filter { !it.deleted }.topShoppingPosition()
        save(ShoppingItem(UUID.randomUUID().toString(), clean, category.ifBlank { DEFAULT_SHOPPING_CATEGORY }, position = pos))
    }

    suspend fun editItem(id: String, change: (ShoppingItem) -> ShoppingItem) = edit {
        val old = db.shoppingItem(id)?.takeIf { !it.deleted } ?: return@edit
        val new = change(old)
        if (new != old) save(new)
    }

    suspend fun deleteItem(id: String) = edit {
        db.shoppingItem(id)?.let { save(it.copy(deleted = true)) }
    }

    suspend fun restoreItem(item: ShoppingItem) = edit {
        save(item.copy(deleted = false))
    }

    suspend fun clearDone() = edit {
        for (item in db.shoppingItems()) if (!item.deleted && item.done) save(item.copy(deleted = true))
    }

    // ---- API token (for Antigravity / AI assistant) ----

    suspend fun tokenStatus(): ShoppingTokenStatus = withSession { api.shoppingTokenStatus(it.token) }
    suspend fun createToken(): ShoppingTokenCreated = withSession { api.createShoppingToken(it.token) }
    suspend fun deleteToken() = withSession { api.deleteShoppingToken(it.token) }

    private suspend fun <T> withSession(block: (Session) -> T): T = withContext(io) {
        val session = account.session.value ?: throw UserError(Texts.get(fr.johanbaskovec.organizer.R.string.error_logged_out))
        try {
            block(session)
        } catch (e: AuthRequired) {
            account.sessionEnded(session)
            throw UserError(e.message ?: Texts.get(fr.johanbaskovec.organizer.R.string.error_logged_out))
        }
    }

    // ---- Sync ----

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

    private suspend fun syncOnce(session: Session): Boolean {
        lateinit var sent: List<LocalDb.Pending>
        lateinit var items: List<ShoppingItem>
        var cursor = 0L
        dbLock.withLock {
            cursor = db.meta(CURSOR)?.toLong() ?: 0
            sent = db.pending().take(BATCH)
            items = sent.filter { it.kind == LocalDb.Kind.SHOPPING }.mapNotNull { db.shoppingItem(it.id) }
        }
        val reply = api.shoppingSync(ShoppingSyncRequest(cursor, items), session.token)

        val more = dbLock.withLock {
            if (account.session.value !== session) return false
            db.transaction {
                val local = db.pending().associateBy { it.kind to it.id }
                fun newer(id: String, updatedAt: Long) = (local[LocalDb.Kind.SHOPPING to id]?.updatedAt ?: 0) > updatedAt
                for (item in reply.items) if (!newer(item.id, item.updatedAt)) {
                    if (item.deleted) db.remove(LocalDb.Kind.SHOPPING, item.id) else db.put(item)
                }
                sent.forEach(db::sent)
                db.setMeta(CURSOR, reply.cursor.toString())
            }
            refresh()
            db.pendingCount() > 0
        }
        if (reply.items.isNotEmpty()) onChange(false)
        return more
    }

    private companion object {
        const val USER = "user"
        const val CURSOR = "cursor"
        const val BATCH = 500
        const val MAX_ROUNDS = 20
    }
}
