package fr.johanbaskovec.organizer.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.Collator
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

// Notes, with the same rules as the website (notes/static/model.js and
// editor.js): what a note contains, tags, search, order, merging.
// The encrypted part of a note is {body, pinned, tags}; notes saved before
// pins and tags only have {body}.

const val MAX_TAG_LENGTH = 40

/** The encrypted fields of a note. */
@Serializable
data class NoteContent(val body: String = "", val pinned: Boolean = false, val tags: List<String> = emptyList()) {
    /** With the tags cleaned up, as the website reads them. */
    fun normalized() = copy(tags = uniqueTags(tags))
}

/** The other device's version, kept until the user chooses "Keep both" or "Discard my changes". */
@Serializable
data class NoteConflict(
    val body: String = "",
    val pinned: Boolean = false,
    val tags: List<String> = emptyList(),
    val version: Long,
    @SerialName("updated_at") val updatedAt: String,
    /** Found here, against changes not sent yet: their version still has to go to the server. */
    val local: Boolean = false,
) {
    val content get() = NoteContent(body, pinned, tags)
}

/**
 * A note as kept on this device, decrypted (see notes/static/store.js):
 * [version] is the server version this copy is based on (0: never sent);
 * [generation] goes up each time the text is replaced by something not typed
 * here (another device's version, a merge, a conflict choice); [base] is what
 * a queued change started from, for merging.
 */
@Serializable
data class Note(
    val id: String,
    val body: String = "",
    val pinned: Boolean = false,
    val tags: List<String> = emptyList(),
    val version: Long = 0,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
    val generation: Int = 0,
    val base: NoteContent? = null,
    val conflict: NoteConflict? = null,
    val unreadable: Boolean = false,
) {
    val content get() = NoteContent(body, pinned, tags).normalized()
    val isEmpty get() = body.isBlank() && tags.isEmpty()
    fun with(c: NoteContent) = copy(body = c.body, pinned = c.pinned, tags = c.tags)
}

/** Like the browser's toISOString(), the format of the notes' dates. */
fun isoNow(): String = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
    .format(Instant.now().truncatedTo(ChronoUnit.MILLIS))

fun sameContent(a: NoteContent, b: NoteContent): Boolean =
    a.body == b.body && a.pinned == b.pinned && a.tags.size == b.tags.size && a.tags.all { hasTag(b.tags, it) }

// ---- Tags: kept as typed, compared without case ----

// The browser's \s: Unicode spaces too.
private val SPACES = Regex("[\\s\\p{Z}\\uFEFF]+")
private val SEPARATORS = Regex("[\\s\\p{Z}\\uFEFF,]+")

/** "  #Road trip " → "Road-trip"; "" if nothing is left. */
fun normalizeTag(text: String): String =
    text.trim().replace(Regex("^#+"), "").replace(SEPARATORS, "-").take(MAX_TAG_LENGTH)

private fun tagKey(tag: String) = tag.lowercase()

fun hasTag(tags: List<String>, tag: String): Boolean = tags.any { tagKey(it) == tagKey(tag) }

fun uniqueTags(tags: List<String>): List<String> {
    val out = mutableListOf<String>()
    for (tag in tags.map(::normalizeTag)) if (tag.isNotEmpty() && !hasTag(out, tag)) out += tag
    return out
}

/** Every tag used, once, sorted alphabetically. */
fun allTags(notes: List<Note>): List<String> {
    val collator = Collator.getInstance().apply { strength = Collator.PRIMARY }
    return uniqueTags(notes.flatMap { it.tags }).sortedWith(collator)
}

// ---- List: search and order ----

/** Every word must appear in the text or a tag; a word starting with # only matches tags (by their beginning). */
fun Note.matches(query: String): Boolean {
    val words = query.lowercase().split(SPACES).filter { it.isNotEmpty() }
    val text = body.lowercase()
    val keys = tags.map(::tagKey)
    return words.all { word ->
        if (word.startsWith("#")) keys.any { it.startsWith(word.drop(1)) }
        else text.contains(word) || keys.any { it.contains(word) }
    }
}

/** Pinned notes first, then the most recently changed. */
val byPinnedThenRecent: Comparator<Note> = compareByDescending<Note> { it.pinned }.thenByDescending { it.updatedAt }

// ---- Merging edits made on two devices ----

/**
 * Three-way merge of a note changed here ([mine]) and on another device
 * ([theirs]), both from [base] (null if unknown). Pin and tags always merge;
 * the text only if one side left it unchanged. null if both changed the text.
 */
fun mergeEdits(base: NoteContent?, mine: NoteContent, theirs: NoteContent): NoteContent? {
    val b = base?.normalized()
    val m = mine.normalized()
    val t = theirs.normalized()
    var body = t.body
    if (m.body != t.body && (b == null || m.body != b.body)) {
        if (b != null && t.body == b.body) body = m.body else return null
    }
    val pinned = if (b != null && m.pinned == b.pinned) t.pinned else m.pinned
    val baseTags = b?.tags ?: emptyList()
    val added = m.tags.filter { !hasTag(baseTags, it) }
    val removed = baseTags.filter { !hasTag(m.tags, it) }
    val tags = uniqueTags(t.tags + added).filter { !hasTag(removed, it) }
    return NoteContent(body, pinned, tags)
}

// ---- Titles for the list ----

private val MARKERS = Regex("""^\s*(#{1,6}\s+|>\s*|[-*+]\s+(\[[ xX]\]\s+)?|\d+[.)]\s+)""")
private val LINK = Regex("""\[([^\]]*)\]\([^)]*\)""")

/** First non-empty line without Markdown markers, and a snippet of what follows. */
fun summary(text: String): Pair<String, String> {
    val lines = text.split("\n").map { l ->
        l.replace(MARKERS, "").replace(Regex("[*_`~]"), "").replace(LINK, "$1").trim()
    }.filter { it.isNotEmpty() }
    return (lines.firstOrNull() ?: "") to lines.drop(1).take(2).joinToString(" ")
}

// ---- Checklists: ticking a box in the preview edits the text ----

private val TASK = Regex("""^(\s*(?:[-*+]|\d+[.)])\s+)\[([ xX])\]""")
private val FENCE = Regex("""^\s*(`{3,}|~{3,})""")

/** Toggle the [n]-th "- [ ]" item of the text (fenced code blocks don't count, as in the preview). */
fun toggleTask(text: String, n: Int): String {
    val lines = text.split("\n").toMutableList()
    var fence: Char? = null
    var count = 0
    for (i in lines.indices) {
        val f = FENCE.find(lines[i])
        if (f != null) {
            val mark = f.groupValues[1][0]
            if (fence == null) fence = mark else if (mark == fence) fence = null
            continue
        }
        if (fence != null) continue
        val m = TASK.find(lines[i]) ?: continue
        if (count++ == n) {
            val box = if (m.groupValues[2] == " ") "x" else " "
            lines[i] = m.groupValues[1] + "[$box]" + lines[i].substring(m.value.length)
            return lines.joinToString("\n")
        }
    }
    return text
}
