package fr.johanbaskovec.organizer

import androidx.test.ext.junit.runners.AndroidJUnit4
import fr.johanbaskovec.organizer.data.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** The rules the website had too (its data stays readable): encryption, dates, order. In English; see LanguageTest. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "en-rGB") // a 24-hour clock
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
        // Nor ask for more than a phone can do (it would crash at every login).
        for (huge in listOf("argon2id-2000000000-3-1", "argon2id-262145-3-1", "argon2id-65536-17-1", "argon2id-65536-3-17")) {
            val error = runCatching { E2ee.passwordKeys("a password", "c29tZXNhbHRzb21lc2FsdA", huge) }.exceptionOrNull()
            assertTrue("$huge: $error", error is UserError && error.message!!.contains("this phone can’t compute"))
        }
        for (unknown in listOf("pbkdf2-sha256-600000", "argon2id-99999999999-3-1", "argon2id-65536-3")) {
            val error = runCatching { E2ee.argon2Params(unknown) }.exceptionOrNull()
            assertTrue("$unknown: $error", error is UserError && error.message!!.contains("out of date"))
        }
    }

    @Test fun `recovery keys - written and typed as on the website`() {
        val bytes = ByteArray(16) { (it * 17).toByte() }
        val key = E2ee.recoveryKey(bytes)
        assertTrue(key.text, Regex("([0-9A-Z]{4}-){6}[0-9A-Z]{2}").matches(key.text))
        assertArrayEquals(bytes, E2ee.parseRecoveryKey(key.text))
        assertArrayEquals(bytes, E2ee.parseRecoveryKey(" " + key.text.lowercase().replace("-", " ") + "\n"))
        assertNull(E2ee.parseRecoveryKey(key.text.dropLast(1)))
        assertNull(E2ee.parseRecoveryKey(key.text.dropLast(1) + "U"))
        // Read as the website read it: O is 0, I and L are 1. Expected values from common/static/e2ee.js.
        assertArrayEquals(
            intArrayOf(0, 68, 50, 20, 199, 66, 84, 182, 53, 207, 132, 101, 58, 86, 215, 198).map { it.toByte() }.toByteArray(),
            E2ee.parseRecoveryKey("O123-4567-89ab-cdef-ghjk-mnpq-rs"),
        )
        assertNotEquals(key.text, E2ee.newRecoveryKey().text)
    }

    @Test fun `a recovery key made on the website still unlocks the data`() {
        // From common/static/e2ee.js: recoveryKeys(), and wrapDataKey() of a data key of 32 sevens.
        val keys = E2ee.recoveryKeys(ByteArray(16) { (it * 17).toByte() })
        assertEquals("V0VREC0MKJd_X3Y_JNOIn72b6PBlbeM44D7oj4-zE30", keys.authKey)
        val wrapped = "5VM_ydt7P_uSMUCxkFyb6gg2RzhZnm6ree6VkLVzUGr0zOUhkmBRCh4Shh1cbJ-CgTvH-XP1UqxAuNmx"
        assertArrayEquals(ByteArray(32) { 7 }, E2ee.unwrapDataKey(keys.unlockKey, wrapped))
        // And the other way round.
        val dataKey = E2ee.newDataKey()
        assertArrayEquals(dataKey, E2ee.unwrapDataKey(keys.unlockKey, E2ee.wrapDataKey(keys.unlockKey, dataKey)))
        assertThrows(Exception::class.java) { E2ee.unwrapDataKey(E2ee.recoveryKeys(ByteArray(16)).unlockKey, wrapped) }
    }

    @Test fun `passwords - long and hard to guess`() {
        fun error(password: String) = runCatching { Passwords.check(password, "camille") }.exceptionOrNull()?.message
        assertTrue(error("short")!!.contains("16 characters"))
        assertTrue(error("camille1234567890")!!.contains("too easy to guess"))
        assertTrue(error("passwordpassword")!!.contains("too easy to guess"))
        assertNull(error("correct horse battery staple"))
    }

    @Test fun `encryption round trip, bound to its record`() {
        val key = ByteArray(32) { it.toByte() }
        val sealed = E2ee.encrypt(key, "été 🏖", "todo:1")
        assertEquals("été 🏖", E2ee.decrypt(key, sealed, "todo:1"))
        assertThrows(Exception::class.java) { E2ee.decrypt(key, sealed, "todo:2") }
        assertNotEquals(sealed, E2ee.encrypt(key, "été 🏖", "todo:1"))
    }

    @Test fun `after a new data key, the previous ones go along, locked by it, and still open what they encrypted`() {
        val (k1, k2, k3) = List(3) { E2ee.newDataKey() }
        val locked = E2ee.lockOldKeys(k3, listOf(k2, k1))
        assertTrue(locked.startsWith("v1."))
        assertEquals(listOf(k2, k1).map { it.toList() }, E2ee.unlockOldKeys(k3, locked).map { it.toList() })
        assertThrows(Exception::class.java) { E2ee.unlockOldKeys(k2, locked) }
        // A value encrypted with a data key isn't a list of keys, even with the same key.
        assertThrows(Exception::class.java) { E2ee.unlockOldKeys(k3, E2ee.encrypt(k3, "x".repeat(32), "todo:1")) }
        val old = WireTodo("a", E2ee.encrypt(k1, """{"title":"before"}""", "todo:a"), updatedAt = 5000)
        assertTrue(old.decrypted(k3).unreadable)
        assertEquals("before", old.decrypted(k3, listOf(k2, k1)).title)
        val event = CalendarEvent("e", "Dentist", start = "2026-12-18T10:00:00Z", end = "2026-12-18T11:00:00Z", updatedAt = 1)
        assertNull(event.encrypted(k1).decrypted(k3))
        assertEquals(event, event.encrypted(k1).decrypted(k3, listOf(k1)))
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
        assertEquals("Friday", label("2026-12-18")!!.text)
        assertEquals("4 Jan 2027", label("2027-01-04")!!.text)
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
