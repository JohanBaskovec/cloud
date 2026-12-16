package fr.johanbaskovec.organizer

import fr.johanbaskovec.organizer.data.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/** The rules shared with the website: encryption, dates, order. */
class RulesTest {
    private val paris = ZoneId.of("Europe/Paris")
    private fun todo(id: String, position: Double = 0.0, done: Boolean = false, due: String? = null, time: String? = null, reminder: Int? = null) =
        Todo(id, id, done, position = position, due = due, dueTime = time, reminder = reminder)

    @Test fun `the server can't ask for weak Argon2 parameters`() {
        assertEquals(Triple(65536, 3, 1), E2ee.argon2Params("argon2id-65536-3-1"))
        assertEquals(Triple(262144, 4, 2), E2ee.argon2Params("argon2id-262144-4-2")) // stronger is fine
        for (weak in listOf("argon2id-8-1-1", "argon2id-65535-3-1", "argon2id-65536-2-1", "argon2id-65536-3-0")) {
            val error = runCatching { E2ee.passwordKeys("a password", "c29tZXNhbHRzb21lc2FsdA", weak) }.exceptionOrNull()
            assertTrue("$weak: $error", error is UserError && error.message!!.contains("weaker protection"))
        }
        for (unknown in listOf("pbkdf2-sha256-600000", "argon2id-99999999999-3-1", "argon2id-65536-3")) {
            val error = runCatching { E2ee.argon2Params(unknown) }.exceptionOrNull()
            assertTrue("$unknown: $error", error is UserError && error.message!!.contains("out of date"))
        }
    }

    @Test fun `encryption round trip, bound to its record`() {
        val key = ByteArray(32) { it.toByte() }
        val sealed = E2ee.encrypt(key, "été 🏖", "todo:1")
        assertEquals("été 🏖", E2ee.decrypt(key, sealed, "todo:1"))
        assertThrows(Exception::class.java) { E2ee.decrypt(key, sealed, "todo:2") }
        assertNotEquals(sealed, E2ee.encrypt(key, "été 🏖", "todo:1"))
    }

    @Test fun `a todo that can't be decrypted is shown as such, an old one gets defaults`() {
        val key = ByteArray(32)
        val broken = WireTodo("a", "v1.AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", updatedAt = 5000).decrypted(key)
        assertTrue(broken.unreadable)
        val old = WireTodo("a", E2ee.encrypt(key, """{"title":"old","done":true}""", "todo:a"), updatedAt = 5000).decrypted(key)
        assertEquals(Todo("a", "old", done = true, position = -5.0, updatedAt = 5000), old)
    }

    @Test fun `reminder times`() {
        fun at(t: Todo, zone: ZoneId = paris) = t.reminderAt(zone)?.atZone(zone)?.toLocalDateTime()?.toString()
        assertEquals("2026-12-18T14:15", at(todo("a", due = "2026-12-18", time = "14:30", reminder = 15)))
        assertEquals("2026-12-17T09:00", at(todo("a", due = "2026-12-18", reminder = 1440)))
        assertEquals("2026-12-18T09:00", at(todo("a", due = "2026-12-18", reminder = 0), ZoneId.of("America/New_York")))
        // 1440 minutes before, across the change to summer time, like the website.
        assertEquals("2027-03-27T13:30", at(todo("a", due = "2027-03-28", time = "14:30", reminder = 1440)))
        assertNull(at(todo("a", due = "2026-12-18")))
        assertNull(at(todo("a", done = true, due = "2026-12-18", reminder = 0)))
        assertNull(at(todo("a", due = "nonsense", reminder = 0)))
    }

    @Test fun `the server only gets reminder times to come, or unchanged`() {
        val t = todo("a", due = "2026-12-18", time = "14:30", reminder = 0)
        val at = t.reminderAt(paris)!!
        assertEquals(at.epochSecond, t.remindAtForServer(null, at.minusSeconds(60), paris))
        assertNull(t.remindAtForServer(null, at.plusSeconds(60), paris))
        assertEquals(at.epochSecond, t.remindAtForServer(at.epochSecond, at.plusSeconds(60), paris))
    }

    @Test fun `due labels`() {
        Locale.setDefault(Locale.FRANCE)
        val now = ZonedDateTime.of(2026, 12, 15, 13, 0, 0, 0, paris) // a Tuesday
        fun label(due: String, time: String? = null, done: Boolean = false) = todo("a", due = due, time = time, done = done).dueLabel(now)
        assertEquals(DueLabel("Today 14:30", DueState.TODAY), label("2026-12-15", "14:30"))
        assertEquals(DueLabel("Overdue · Today 12:59", DueState.OVERDUE), label("2026-12-15", "12:59"))
        // A reminder that rings at the due time doesn't say "overdue".
        assertEquals("Today 12:59", todo("a", due = "2026-12-15", time = "12:59").dueLabel(now, Duration.ofMinutes(2))!!.text)
        assertEquals(DueLabel("Today", DueState.TODAY), label("2026-12-15"))
        assertEquals(DueLabel("Overdue · Yesterday", DueState.OVERDUE), label("2026-12-14"))
        assertEquals(DueLabel("Yesterday", DueState.LATER), label("2026-12-14", done = true))
        assertEquals("Tomorrow", label("2026-12-16")!!.text)
        assertEquals("vendredi", label("2026-12-18")!!.text)
        assertEquals("4 janv. 2027", label("2027-01-04")!!.text)
    }

    @Test fun `order, and moving a todo`() {
        val a = todo("a", 1.0); val b = todo("b", 2.0); val c = todo("c", 3.0); val d = todo("d", 0.0, done = true)
        assertEquals(listOf(a, b, c, d), listOf(d, c, b, a).sorted(Sort.MANUAL))
        val dated = listOf(a, todo("x", 9.0, due = "2026-12-18", time = "08:00"), todo("y", 8.0, due = "2026-12-18"), todo("z", 7.0, due = "2026-12-01"))
        assertEquals(listOf("z", "y", "x", "a"), dated.sorted(Sort.DUE).map { it.id })
        assertEquals(mapOf("c" to 1.5), positionsAfterMove(listOf(a, c, b, d), "c"))
        assertEquals(mapOf("c" to 0.0), positionsAfterMove(listOf(c, a, b, d), "c"))
        assertEquals(mapOf("a" to 4.0), positionsAfterMove(listOf(b, c, a, d), "a")) // a done todo isn't a neighbour
        // No number left between two neighbours: the list is renumbered.
        val e = todo("e", 1.0)
        assertEquals(mapOf("a" to 0.0, "e" to 2.0, "c" to 1.0), positionsAfterMove(listOf(a, c, e), "c"))
    }

    @Test fun `lists - default first, todos of unknown lists in it`() {
        val lists = listsInOrder(listOf(TodoList("2", "B", 2), TodoList("1", "A", 1)))
        assertEquals(listOf("Todo", "A", "B"), lists.map { it.name })
        val lost = todo("lost").copy(list = "gone")
        assertEquals(listOf(lost), listOf(lost).inList(DEFAULT_LIST, lists))
        assertEquals(emptyList<Todo>(), listOf(lost).inList("1", lists))
    }
}
