package fr.johanbaskovec.organizer.data

import fr.johanbaskovec.organizer.R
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
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** What the notes screens show. [pending]: ids of notes with changes the server doesn't have yet. */
data class NotesData(val loaded: Boolean = false, val notes: List<Note> = emptyList(), val pending: Set<String> = emptySet())

/** A change to a note waiting to be sent: an edit ([stamp] +1 each time), or a deletion of [version]. */
@Serializable
data class NoteChange(val id: String, val stamp: Long = 0, val delete: Boolean = false, val version: Long = 0, val at: Long)

/** What's changed in an edit: only the fields given. */
data class NotePatch(val body: String? = null, val pinned: Boolean? = null, val tags: List<String>? = null)

/**
 * Notes: reads and edits go to this device's database; [sync] sends the
 * edits with the server's REST API and fetches what changed elsewhere, as the
 * website does (notes/static/store.js). Each save carries the version it's
 * based on: if the note changed on another device meanwhile, the two
 * versions are merged, or both kept until the user chooses.
 */
class NotesRepository(
    private val db: LocalDb,
    private val api: Api,
    private val account: Account,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Called after a note was changed here, to send it soon. */
    private val onChange: suspend () -> Unit = {},
) : AccountData {
    private val _data = MutableStateFlow(NotesData())
    val data: StateFlow<NotesData> = _data.asStateFlow()

    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    /** Something the user should know (e.g. a deleted note came back); cleared once shown. */
    val notice = MutableStateFlow("")

    private val dbLock = Mutex()
    private val syncLock = Mutex()
    private var opened = false
    /** Another round is needed (something changed during this one). */
    @Volatile private var again = false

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

    // ---- This device's copy ----

    private fun notes() = db.records(LocalDb.Kind.NOTE).map { json.decodeFromString<Note>(it) }
    private fun note(id: String) = db.record(LocalDb.Kind.NOTE, id)?.let { json.decodeFromString<Note>(it) }
    private fun put(note: Note) = db.put(LocalDb.Kind.NOTE, note.id, json.encodeToString(note))
    private fun changes() = db.records(LocalDb.Kind.NOTE_CHANGE).map { json.decodeFromString<NoteChange>(it) }
    private fun change(id: String) = db.record(LocalDb.Kind.NOTE_CHANGE, id)?.let { json.decodeFromString<NoteChange>(it) }
    private fun queue(change: NoteChange) = db.put(LocalDb.Kind.NOTE_CHANGE, change.id, json.encodeToString(change))
    private fun unqueue(id: String) = db.remove(LocalDb.Kind.NOTE_CHANGE, id)

    private fun refresh() {
        val pending = changes().mapTo(HashSet()) { it.id }
        _data.value = NotesData(loaded = true, notes = notes(), pending = pending)
        _status.update { it.copy(pending = pending.size) }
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
            if (!keepUnsent || changes().isEmpty()) db.clear() else db.purgeSynced()
            refresh()
            _status.value = SyncStatus(pending = _data.value.pending.size)
        }
    }

    private suspend fun <T> locked(block: () -> T): T = withContext(io) { dbLock.withLock { db.transaction(block) } }

    // ---- Changes made on this device ----

    /**
     * Save an edit of note [id] made here; [generation]: the one the editor
     * showed. Text typed into a note that was replaced meanwhile (by another
     * device's version) is a conflict: both are kept, the user chooses.
     */
    suspend fun save(id: String, generation: Int, patch: NotePatch): Note? {
        val now = isoNow()
        val saved = locked {
            if (account.session.value == null) return@locked null
            val stored = note(id)
            val queued = change(id)
            if (queued?.delete == true || stored?.unreadable == true) return@locked null // deleted meanwhile, or read-only
            var record = stored ?: Note(id, createdAt = now, updatedAt = now)
            // First change since the last sync: remember what it's based on, for merging.
            if (queued == null && record.version > 0) record = record.copy(base = record.content)
            if (patch.body != null && stored != null && stored.generation != generation && patch.body != stored.body && stored.conflict == null) {
                record = record.copy(conflict = NoteConflict(stored.body, stored.pinned, stored.tags, stored.version, stored.updatedAt, local = queued != null))
            }
            record = record.copy(
                body = patch.body ?: record.body, pinned = patch.pinned ?: record.pinned,
                tags = patch.tags ?: record.tags, updatedAt = now,
            )
            put(record)
            // A new note that's still empty isn't worth sending.
            if (record.version == 0L && record.isEmpty) unqueue(id)
            else queue(NoteChange(id, stamp = (queued?.stamp ?: 0) + 1, at = System.currentTimeMillis()))
            record
        }
        refreshNow()
        if (saved != null) onChange()
        return saved
    }

    suspend fun delete(id: String) {
        val deleted = locked {
            if (account.session.value == null) return@locked false
            val record = note(id) ?: return@locked false
            db.remove(LocalDb.Kind.NOTE, id)
            // With the version seen here: if it changed elsewhere meanwhile, the server keeps it (409).
            val version = record.conflict?.version ?: record.version
            if (version > 0) queue(NoteChange(id, delete = true, version = version, at = System.currentTimeMillis()))
            else unqueue(id) // never reached the server
            true
        }
        refreshNow()
        if (deleted) onChange()
    }

    /**
     * The user's answer to a conflict: keep their version as a separate note
     * ([keepMine]), or discard it. Either way the note becomes the other
     * device's version. Returns the copy's id, if any.
     */
    suspend fun resolveConflict(id: String, keepMine: Boolean): String? {
        val now = isoNow()
        var resolved = false
        val copy = locked {
            if (account.session.value == null) return@locked null
            val record = note(id) ?: return@locked null
            val theirs = record.conflict ?: return@locked null
            resolved = true
            put(record.with(theirs.content).copy(
                version = theirs.version, updatedAt = theirs.updatedAt, generation = record.generation + 1, conflict = null, base = null,
            ))
            // Their version is on the server, unless the conflict was found here, against unsent changes.
            if (theirs.local) queue(NoteChange(id, stamp = System.currentTimeMillis(), at = System.currentTimeMillis()))
            else unqueue(id)
            if (!keepMine) return@locked null
            val copy = Note(UUID.randomUUID().toString(), createdAt = now, updatedAt = now).with(record.content)
            put(copy)
            queue(NoteChange(copy.id, stamp = 1, at = System.currentTimeMillis()))
            copy.id
        }
        refreshNow()
        if (resolved) onChange()
        return copy
    }

    private suspend fun refreshNow() = withContext(io) { dbLock.withLock { refresh() } }

    // ---- Sync ----

    /** Returns false if it should be tried again later (no connection, server error). */
    suspend fun sync(): Boolean = withContext(io) {
        syncLock.withLock {
            val session = account.session.value ?: return@withContext true
            _status.update { it.copy(state = SyncState.SYNCING) }
            try {
                var errors = mutableListOf<String>()
                var rounds = 0
                do {
                    again = false
                    errors = mutableListOf()
                    push(session, errors)
                    pull(session)
                } while (again && ++rounds < 5)
                refreshNow()
                if (errors.isNotEmpty()) {
                    _status.update { it.copy(state = SyncState.ERROR, error = errors.first()) }
                    false
                } else if (again) {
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
                refreshNow()
                _status.update { it.copy(state = SyncState.OFFLINE) }
                false
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _status.update { it.copy(state = SyncState.ERROR, error = e.message ?: e.toString()) }
                false
            }
        }
    }

    @Serializable
    private data class Row(
        val id: String, val data: String, val version: Long,
        @SerialName("created_at") val createdAt: String = "", @SerialName("updated_at") val updatedAt: String = "",
    )

    @Serializable
    private data class ConflictReply(val note: Row? = null)

    private fun context(id: String) = "note:$id"

    /** A note from the server, decrypted (with a previous data key if need be: [Session.oldKeys]). */
    private fun open(row: Row, session: Session): Note {
        val note = Note(row.id, version = row.version, createdAt = row.createdAt, updatedAt = row.updatedAt)
        val keys = listOf(session.dataKey) + session.oldKeys
        return runCatching { note.with(json.decodeFromString<NoteContent>(E2ee.decrypt(keys, row.data, context(row.id))).normalized()) }
            .getOrElse { note.copy(unreadable = true) }
    }

    /**
     * The server's notes still encrypted with a previous data key are sent
     * again, encrypted with the new one, as they are: they keep their date.
     * Returns true when there were none left.
     */
    override suspend fun encryptAgain(session: Session, first: Boolean): Boolean = withContext(io) {
        syncLock.withLock {
            if (account.session.value !== session) return@withContext false
            val reply = api.notes(session.token, null)
            if (!reply.ok) throw UserError(Texts.get(R.string.error_loading_notes, reply.code))
            var none = true
            for (row in json.decodeFromString<List<Row>>(reply.body)) {
                if (runCatching { E2ee.decrypt(session.dataKey, row.data, context(row.id)) }.isSuccess) continue
                // Opened by no key: nothing to do about it.
                val plain = runCatching { E2ee.decrypt(session.oldKeys, row.data, context(row.id)) }.getOrNull() ?: continue
                none = false
                // Changed meanwhile (409): then with the new key (checked next time). The next sync gets the new version.
                val updated = api.updateNote(row.id, E2ee.encrypt(session.dataKey, plain, context(row.id)), row.version, session.token, sameNote = true)
                if (!updated.ok && updated.code != 409 && updated.code != 404) {
                    throw UserError(if (updated.body.isEmpty()) Texts.get(R.string.error_saving_note, updated.code) else api.errorMessage(updated))
                }
            }
            none
        }
    }

    private fun conflictRow(reply: Api.Reply): Row? =
        if (reply.code == 409) runCatching { json.decodeFromString<ConflictReply>(reply.body).note }.getOrNull() else null

    // ---- Sending this device's changes, oldest first ----

    private suspend fun push(session: Session, errors: MutableList<String>) {
        val queue = locked { changes() }.sortedBy { it.at }
        for (entry in queue) {
            if (account.session.value !== session) return
            try {
                if (entry.delete) pushDelete(entry, session) else pushSave(entry, session)
            } catch (e: UserError) {
                errors += e.message ?: "" // this note only; try the others
            }
        }
    }

    private suspend fun pushSave(entry: NoteChange, session: Session) {
        val note = locked { note(entry.id) } ?: return
        if (note.conflict != null || note.unreadable) return // a conflict waits for the user
        val isNew = note.version == 0L
        val data = E2ee.encrypt(session.dataKey, json.encodeToString(note.content), context(note.id))
        val reply = if (isNew) api.createNote(note.id, data, session.token) else api.updateNote(note.id, data, note.version, session.token)
        val conflict = conflictRow(reply)
        when {
            reply.ok -> sent(entry, note, json.decodeFromString(reply.body), session)
            conflict != null -> outdated(note, open(conflict, session), isNew, session)
            reply.code == 404 && !isNew -> recreate(note.id, session) // deleted on another device
            else -> throw UserError(if (reply.body.isEmpty()) Texts.get(R.string.error_saving_note, reply.code) else api.errorMessage(reply))
        }
    }

    /** Saved on the server: this device's copy is now based on the new version. */
    private suspend fun sent(entry: NoteChange, note: Note, row: Row, session: Session) = locked {
        if (account.session.value !== session) return@locked
        val current = note(note.id)
        val queued = change(note.id)
        if (current == null) {
            // Deleted here meanwhile: delete the version that was just saved.
            if (queued?.delete == true) queue(queued.copy(version = row.version))
            return@locked
        }
        if (queued?.stamp == entry.stamp && !queued.delete) {
            unqueue(note.id)
            put(current.copy(version = row.version, createdAt = row.createdAt, base = null, updatedAt = row.updatedAt))
        } else {
            put(current.copy(version = row.version, createdAt = row.createdAt, base = note.content)) // edited again meanwhile: goes next time
            again = true
        }
    }

    /** The server has a newer version (409): merge if possible, else keep both until the user chooses. */
    private suspend fun outdated(note: Note, theirs: Note, isNew: Boolean, session: Session) {
        if (theirs.unreadable) throw UserError(Texts.get(R.string.error_their_note_unreadable))
        // A new note that already exists: this device's earlier upload, whose answer was lost.
        val base = if (isNew) theirs.content.takeIf { theirs.version == 1L } else note.base
        locked {
            if (account.session.value !== session) return@locked
            val current = note(note.id) ?: return@locked
            val queued = change(note.id)
            if (queued == null || queued.delete) return@locked // deleted here meanwhile: its own change handles it
            val merged = if (sameContent(current.content, theirs.content)) theirs.content else mergeEdits(base, current.content, theirs.content)
            if (merged == null) {
                put(current.copy(conflict = NoteConflict(theirs.body, theirs.pinned, theirs.tags, theirs.version, theirs.updatedAt)))
                return@locked
            }
            var updated = current.with(merged).copy(
                version = theirs.version, base = theirs.content,
                generation = current.generation + if (merged.body != current.body) 1 else 0,
            )
            if (sameContent(merged, theirs.content)) {
                unqueue(note.id) // nothing left to send
                updated = updated.copy(base = null, updatedAt = theirs.updatedAt)
            } else {
                queue(queued.copy(stamp = queued.stamp + 1))
                again = true // send the merged version
            }
            put(updated)
        }
    }

    /** Edited here, deleted on another device: the edit wins, the note is created again. */
    private suspend fun recreate(id: String, session: Session) = locked {
        if (account.session.value !== session) return@locked
        note(id)?.let { put(it.copy(version = 0, base = null)) }
        again = true
    }

    private suspend fun pushDelete(entry: NoteChange, session: Session) {
        val reply = api.deleteNote(entry.id, entry.version, session.token)
        val conflict = conflictRow(reply)
        // Changed on another device meanwhile: that version is kept.
        val restored = conflict?.let { open(it, session).copy(generation = 0) }
        if (restored == null && !reply.ok && reply.code != 404) {
            throw UserError(if (reply.body.isEmpty()) Texts.get(R.string.error_deleting_note, reply.code) else api.errorMessage(reply))
        }
        val kept = locked {
            if (account.session.value !== session) return@locked false
            if (change(entry.id)?.delete != true) return@locked false // created again meanwhile
            unqueue(entry.id)
            restored?.let(::put)
            restored != null
        }
        if (kept) notice.value = Texts.get(R.string.deleted_note_kept)
    }

    // ---- Getting the other devices' changes ----

    /** [id, version] of every note as this device believes the server has it, sorted by id. */
    private fun serverVersions(): List<Pair<String, Long>> {
        val versions = HashMap<String, Long>()
        for (n in notes()) {
            val version = n.conflict?.version ?: n.version
            if (version > 0) versions[n.id] = version
        }
        for (c in changes()) if (c.delete) versions[c.id] = c.version
        return versions.toList().sortedBy { it.first }
    }

    private suspend fun pull(session: Session) {
        val versions = locked { serverVersions() }
        val reply = api.notes(session.token, fingerprint(versions))
        if (reply.code == 304) return // nothing changed
        if (!reply.ok) throw UserError(Texts.get(R.string.error_loading_notes, reply.code))
        val rows = json.decodeFromString<List<Row>>(reply.body)
        val known = versions.toMap()
        val fresh = rows.filter { known[it.id] != it.version }.map { open(it, session) }
        val onServer = rows.mapTo(HashSet()) { it.id }
        locked {
            if (account.session.value !== session) return@locked
            for (theirs in fresh) {
                // Changed or deleted here too: its own request sorts it out (merge or conflict).
                if (change(theirs.id) != null) continue
                val local = note(theirs.id)
                put(theirs.copy(generation = (local?.generation ?: 0) + if (local?.body == theirs.body) 0 else 1))
            }
            for (local in notes()) {
                if (local.version == 0L || local.id in onServer) continue
                if (change(local.id) != null) {
                    // Deleted on another device, changed here: created again with this device's version.
                    put(local.copy(version = 0, base = null, conflict = null))
                    again = true
                } else {
                    db.remove(LocalDb.Kind.NOTE, local.id) // deleted on another device
                }
            }
        }
        refreshNow()
    }

    companion object {
        private const val USER = "user"

        /**
         * FNV-1a (64 bits) of "id:version\n" for every note, sorted by id: the
         * server computes the same (notes/src/notes.rs) and answers 304 if they match.
         */
        fun fingerprint(versions: List<Pair<String, Long>>): String {
            var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
            for (byte in versions.joinToString("") { (id, v) -> "$id:$v\n" }.toByteArray()) {
                hash = (hash xor (byte.toLong() and 0xff)) * 0x100000001b3L
            }
            return "\"" + java.lang.Long.toHexString(hash).padStart(16, '0') + "\""
        }
    }
}
