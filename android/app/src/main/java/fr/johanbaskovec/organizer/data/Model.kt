package fr.johanbaskovec.organizer.data

import fr.johanbaskovec.organizer.R
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Every account has this list; todos made before lists existed belong to it. */
const val DEFAULT_LIST = "00000000-0000-0000-0000-000000000000"
const val MAX_TITLE = 500
const val MAX_LIST_NAME = 100

// encodeDefaults + explicit nulls: every field is there, as the websites wrote them (older versions of this app expect that).
val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** A todo, decrypted, as kept on this device. Same fields as the website's (todo/static/store.js). */
@Serializable
data class Todo(
    val id: String,
    val title: String = "",
    val done: Boolean = false,
    val list: String = DEFAULT_LIST,
    /** Todos are ordered by this, smallest first. */
    val position: Double = 0.0,
    /** Local calendar day, "2026-12-14". */
    val due: String? = null,
    /** Local time, "14:30"; only with [due]. */
    @SerialName("due_time") val dueTime: String? = null,
    /** Minutes before the due time; null: no reminder. */
    val reminder: Int? = null,
    /** The reminder time for the server (unix seconds), which notified the websites. This app works out its own (see [reminderAt]). */
    @SerialName("remind_at") val remindAt: Long? = null,
    @SerialName("updated_at") val updatedAt: Long = 0,
    val deleted: Boolean = false,
    val unreadable: Boolean = false,
)

@Serializable
data class TodoList(
    val id: String,
    val name: String = "",
    val created: Long = 0,
    @SerialName("updated_at") val updatedAt: Long = 0,
    val deleted: Boolean = false,
)

// ---- What's inside the encrypted part ----

/** Todos from before lists and due dates only have title and done. */
@Serializable
data class TodoSecret(
    val title: String,
    val done: Boolean = false,
    val list: String = DEFAULT_LIST,
    val position: Double? = null,
    val due: String? = null,
    @SerialName("due_time") val dueTime: String? = null,
    val reminder: Int? = null,
)

@Serializable
data class ListSecret(val name: String, val created: Long = 0)

// ---- POST /api/sync ----

@Serializable
data class WireTodo(
    val id: String,
    val data: String = "",
    @SerialName("remind_at") val remindAt: Long? = null,
    val deleted: Boolean = false,
    @SerialName("updated_at") val updatedAt: Long,
)

@Serializable
data class WireList(
    val id: String,
    val data: String = "",
    val deleted: Boolean = false,
    @SerialName("updated_at") val updatedAt: Long,
)

@Serializable
data class SyncRequest(val cursor: Long, val todos: List<WireTodo>, val lists: List<WireList>)

@Serializable
data class SyncReply(val cursor: Long, val todos: List<WireTodo>, val lists: List<WireList>)

// The same contexts as the website, so both can decrypt.
private fun todoContext(id: String) = "todo:$id"
private fun listContext(id: String) = "todo-list:$id"

fun Todo.encrypted(key: ByteArray): WireTodo {
    if (deleted) return WireTodo(id, deleted = true, updatedAt = updatedAt)
    val secret = TodoSecret(title, done, list, position, due, dueTime, reminder)
    return WireTodo(id, E2ee.encrypt(key, json.encodeToString(secret), todoContext(id)), remindAt, false, updatedAt)
}

/** [old]: the previous data keys, after a new password ([Session.oldKeys]). */
fun WireTodo.decrypted(key: ByteArray, old: List<ByteArray> = emptyList()): Todo {
    if (deleted) return Todo(id, deleted = true, updatedAt = updatedAt)
    // Without a position: newest first, like the old app showed them.
    val oldPosition = -updatedAt / 1000.0
    return try {
        val s = json.decodeFromString<TodoSecret>(E2ee.decrypt(listOf(key) + old, data, todoContext(id)))
        Todo(id, s.title, s.done, s.list, s.position ?: oldPosition, s.due, s.dueTime, s.reminder, remindAt, updatedAt)
    } catch (_: Exception) {
        // Shown as unreadable (it can still be deleted) rather than silently dropped.
        Todo(id, Texts.get(R.string.cant_decrypt_todo), position = oldPosition, updatedAt = updatedAt, unreadable = true)
    }
}

fun TodoList.encrypted(key: ByteArray): WireList =
    if (deleted) WireList(id, deleted = true, updatedAt = updatedAt)
    else WireList(id, E2ee.encrypt(key, json.encodeToString(ListSecret(name, created)), listContext(id)), false, updatedAt)

/** null if it can't be decrypted: its todos then show up in the default list. */
fun WireList.decrypted(key: ByteArray, old: List<ByteArray> = emptyList()): TodoList? {
    if (deleted) return TodoList(id, deleted = true, updatedAt = updatedAt)
    return runCatching { json.decodeFromString<ListSecret>(E2ee.decrypt(listOf(key) + old, data, listContext(id))) }
        .map { TodoList(id, it.name, it.created, updatedAt) }.getOrNull()
}
