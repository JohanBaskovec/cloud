package fr.johanbaskovec.organizer.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * This device's copy of an app's data (decrypted, in the app's private
 * storage), and the changes not yet on the server. The app only reads and
 * writes this, so it works offline. One file per app: todo.db, calendar.db,
 * notes.db. All calls block: use them off the main thread.
 */
class LocalDb(context: Context, name: String? = "todo.db") : SQLiteOpenHelper(context, name, null, 1) {
    /** NOTE_CHANGE: a note's change waiting to be sent (notes don't use the outbox, see NotesRepository). */
    enum class Kind { TODO, LIST, EVENT, NOTE, NOTE_CHANGE, SHOPPING }

    /** A change to send; [updatedAt] tells whether the record was edited again meanwhile. */
    data class Pending(val kind: Kind, val id: String, val updatedAt: Long)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE records (kind TEXT, id TEXT, json TEXT NOT NULL, PRIMARY KEY (kind, id))")
        db.execSQL("CREATE TABLE outbox (kind TEXT, id TEXT, updated_at INTEGER NOT NULL, PRIMARY KEY (kind, id))")
        db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        // Reminders already shown: which due date, time and setting they were for.
        db.execSQL("CREATE TABLE notified (id TEXT PRIMARY KEY, reminder TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) = Unit

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
        // Deleted text is overwritten, not just unlinked.
        db.rawQuery("PRAGMA secure_delete = ON", null).use { it.moveToFirst() }
    }

    fun <T> transaction(block: () -> T): T {
        writableDatabase.beginTransaction()
        try {
            return block().also { writableDatabase.setTransactionSuccessful() }
        } finally {
            writableDatabase.endTransaction()
        }
    }

    // ---- Todos and lists ----

    fun todos(): List<Todo> = records(Kind.TODO).map { json.decodeFromString<Todo>(it) }
    fun lists(): List<TodoList> = records(Kind.LIST).map { json.decodeFromString<TodoList>(it) }
    fun todo(id: String): Todo? = record(Kind.TODO, id)?.let { json.decodeFromString<Todo>(it) }
    fun list(id: String): TodoList? = record(Kind.LIST, id)?.let { json.decodeFromString<TodoList>(it) }
    fun put(todo: Todo) = put(Kind.TODO, todo.id, json.encodeToString(todo))
    fun put(list: TodoList) = put(Kind.LIST, list.id, json.encodeToString(list))

    // ---- Shopping ----

    fun shoppingItems(): List<ShoppingItem> = records(Kind.SHOPPING).map { json.decodeFromString<ShoppingItem>(it) }
    fun shoppingItem(id: String): ShoppingItem? = record(Kind.SHOPPING, id)?.let { json.decodeFromString<ShoppingItem>(it) }
    fun put(item: ShoppingItem) = put(Kind.SHOPPING, item.id, json.encodeToString(item))

    // ---- Calendar ----

    fun events(): List<CalendarEvent> = records(Kind.EVENT).map { json.decodeFromString<CalendarEvent>(it) }
    fun event(id: String): CalendarEvent? = record(Kind.EVENT, id)?.let { json.decodeFromString<CalendarEvent>(it) }
    fun put(event: CalendarEvent) = put(Kind.EVENT, event.id, json.encodeToString(event))

    // ---- Any record, as JSON ----

    fun records(kind: Kind): List<String> =
        strings("SELECT json FROM records WHERE kind = ?", kind.name)

    fun record(kind: Kind, id: String): String? =
        strings("SELECT json FROM records WHERE kind = ? AND id = ?", kind.name, id).firstOrNull()

    fun put(kind: Kind, id: String, text: String) =
        replace("records", "kind" to kind.name, "id" to id, "json" to text)

    fun remove(kind: Kind, id: String) {
        writableDatabase.delete("records", "kind = ? AND id = ?", arrayOf(kind.name, id))
    }

    // ---- Outbox ----

    fun queue(change: Pending) =
        replace("outbox", "kind" to change.kind.name, "id" to change.id, "updated_at" to change.updatedAt.toString())

    fun pending(): List<Pending> =
        readableDatabase.rawQuery("SELECT kind, id, updated_at FROM outbox ORDER BY updated_at", null).use { c ->
            buildList { while (c.moveToNext()) add(Pending(Kind.valueOf(c.getString(0)), c.getString(1), c.getLong(2))) }
        }

    fun pendingCount(): Int = pending().size

    /** [change] is on the server; it stays queued if the record was edited again in the meantime. */
    fun sent(change: Pending) {
        writableDatabase.delete(
            "outbox", "kind = ? AND id = ? AND updated_at = ?",
            arrayOf(change.kind.name, change.id, change.updatedAt.toString()),
        )
    }

    // ---- Other state ----

    fun meta(key: String): String? = strings("SELECT value FROM meta WHERE key = ?", key).firstOrNull()
    fun setMeta(key: String, value: String) = replace("meta", "key" to key, "value" to value)

    fun notified(id: String): String? = strings("SELECT reminder FROM notified WHERE id = ?", id).firstOrNull()
    fun setNotified(id: String, reminder: String) = replace("notified", "id" to id, "reminder" to reminder)
    fun notifiedIds(): List<String> = strings("SELECT id FROM notified")
    fun forgetNotified(id: String) {
        writableDatabase.delete("notified", "id = ?", arrayOf(id))
    }

    /**
     * Keep only changes not yet sent to the server (and the account id so the
     * same account can send them when it logs back in); purge everything else.
     */
    fun purgeSynced() {
        transaction {
            writableDatabase.delete(
                "records",
                "kind != ? AND NOT EXISTS (SELECT 1 FROM outbox WHERE outbox.kind = records.kind AND outbox.id = records.id) " +
                    "AND NOT (kind = ? AND EXISTS (SELECT 1 FROM records c WHERE c.kind = ? AND c.id = records.id))",
                arrayOf(Kind.NOTE_CHANGE.name, Kind.NOTE.name, Kind.NOTE_CHANGE.name),
            )
            writableDatabase.delete("meta", "key != ?", arrayOf("user"))
            writableDatabase.delete("notified", null, null)
        }
        checkpoint()
    }

    /** Forget everything (logout, or another account logs in). */
    fun clear() {
        transaction {
            for (table in listOf("records", "outbox", "meta", "notified")) writableDatabase.delete(table, null, null)
        }
        checkpoint()
    }

    private fun checkpoint() {
        // The write-ahead log still has the old text: apply it and empty it.
        val busy = writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use {
            if (it.moveToFirst()) it.getInt(0) else 1
        }
        if (busy != 0) runCatching { writableDatabase.execSQL("VACUUM") }
    }

    private fun strings(sql: String, vararg args: String): List<String> =
        readableDatabase.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    private fun replace(table: String, vararg values: Pair<String, String>) {
        val row = ContentValues().apply { values.forEach { (k, v) -> put(k, v) } }
        writableDatabase.insertWithOnConflict(table, null, row, SQLiteDatabase.CONFLICT_REPLACE)
    }
}
