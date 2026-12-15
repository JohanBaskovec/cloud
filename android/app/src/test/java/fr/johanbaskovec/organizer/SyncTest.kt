package fr.johanbaskovec.organizer

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import fr.johanbaskovec.organizer.data.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone

/**
 * With a real server and an account made in a browser by e2e/test_android.py,
 * which afterwards checks in the browser what these tests changed.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class SyncTest {
    private val user = System.getenv("E2E_USER")
    private val password = System.getenv("E2E_PASSWORD")

    @Before fun needsServer() = assumeNotNull(serverUrl)

    private class Phone(name: String) {
        var offline = false
        private val context = ApplicationProvider.getApplicationContext<TestApp>()
        private val http = OkHttpClient.Builder().addInterceptor { if (offline) throw IOException("offline") else it.proceed(it.request()) }.build()
        val db = LocalDb(context, "$name.db")
        val account = Account(Api(serverUrl!!, http), SessionStore(context, PlainVault, name))
        val repo = TodoRepository(db, Api(serverUrl!!, http), account)
        val calendar = CalendarRepository(LocalDb(context, "$name-calendar.db"), Api(calendarUrl!!, http), account)
        val notes = NotesRepository(LocalDb(context, "$name-notes.db"), Api(notesUrl!!, http), account)
        val todos get() = repo.data.value.todos
        fun todo(title: String) = todos.single { it.title == title }
        fun titles(list: String) = repo.data.value.let { d -> d.todos.inList(d.lists.single { it.name == list }.id, d.lists).sorted(Sort.MANUAL).map { it.title } }
        val events get() = calendar.data.value.events
        fun event(title: String) = events.single { it.title == title }
        val allNotes get() = notes.data.value.notes
        fun note(start: String) = allNotes.single { it.body.startsWith(start) }
        suspend fun open() { repo.open(); calendar.open(); notes.open() }
        suspend fun syncAll() = listOf(repo.sync(), calendar.sync(), notes.sync()).all { it }
    }

    private suspend fun phone(name: String) = Phone(name).also { it.open(); it.account.login(user, password); assertTrue(it.syncAll()) }

    @Test fun `1 wrong password, no connection`() = runBlocking {
        val phone = Phone("x").apply { open() }
        val wrong = runCatching { phone.account.login(user, "not the password") }.exceptionOrNull()
        assertTrue("$wrong", wrong is UserError)
        phone.offline = true
        assertTrue(runCatching { phone.account.login(user, password) }.exceptionOrNull() is OfflineError)
        assertNull(phone.repo.session.value)
    }

    @Test fun `2 reads what the website wrote`() = runBlocking {
        val phone = phone("a")
        assertEquals(listOf("Todo", "Courses"), phone.repo.data.value.lists.map { it.name })
        assertEquals(listOf("Third", "Second", "First", "Finished"), phone.titles("Todo"))
        assertEquals(listOf("Crème fraîche 🧀"), phone.titles("Courses"))
        val third = phone.todo("Third")
        assertEquals(listOf(LocalDate.now().plusDays(2).toString(), "14:30", 60), listOf(third.due, third.dueTime, third.reminder))
        assertEquals(third.reminderAt()!!.epochSecond, third.remindAt) // same reminder time as the browser worked out
        assertTrue(phone.todo("Finished").done)
        // A restarted app has it all without the server.
        val again = Phone("a").apply { offline = true; open() }
        assertEquals(user, again.repo.session.value!!.username)
        assertEquals(phone.todos.toSet(), again.todos.toSet())
    }

    @Test fun `3 two phones, offline edits, the latest wins`() = runBlocking {
        val a = phone("a"); val b = phone("b")
        a.offline = true
        a.repo.addTodo("From phone A", DEFAULT_LIST)
        a.repo.editTodo(a.todo("Second").id) { it.copy(title = "Second, from A") }
        assertFalse(a.repo.sync())
        assertEquals(SyncState.OFFLINE to 2, a.repo.status.value.let { it.state to it.pending })
        b.repo.editTodo(b.todo("Second").id) { it.copy(title = "Second, from B") } // later
        b.repo.deleteTodo(b.todo("Finished").id)
        assertTrue(b.repo.sync())
        a.offline = false
        assertTrue(a.repo.sync())
        assertEquals(0, a.repo.status.value.pending)
        assertTrue(b.repo.sync())
        assertEquals(listOf("From phone A", "Third", "Second, from B", "First"), a.titles("Todo"))
        assertEquals(a.todos.toSet(), b.todos.toSet())
        assertEquals("only todos on the server's side left", a.todos.size, a.db.todos().size)
    }

    @Test fun `4 what the website checks afterwards`() = runBlocking {
        val a = phone("a")
        val third = a.todo("Third"); val first = a.todo("First")
        a.repo.moveTodo(listOf(first.id) + a.todos.inList(DEFAULT_LIST, a.repo.data.value.lists).sorted(Sort.MANUAL).map { it.id }.filter { it != first.id }, first.id)
        a.repo.editTodo(third.id) { it.copy(done = true) }
        val work = a.repo.addList("Boulot")
        a.repo.renameList(DEFAULT_LIST, "À faire")
        a.repo.addTodo("Réunion “équipe” 🚀", work)
        val due = LocalDate.now().plusDays(1).toString()
        a.repo.editTodo(a.todo("Réunion “équipe” 🚀").id) { it.copy(due = due, dueTime = "08:05", reminder = 15) }
        a.repo.editTodo(a.todo("Crème fraîche 🧀").id) { it.copy(list = work) }
        a.repo.deleteList(a.repo.data.value.lists.single { it.name == "Courses" }.id)
        val gone = a.todo("From phone A")
        a.repo.deleteTodo(gone.id)
        assertTrue(a.repo.sync())
        a.repo.restoreTodo(gone) // undo after the deletion reached the server
        assertTrue(a.repo.sync())
        assertEquals(listOf("First", "From phone A", "Second, from B", "Third"), a.titles("À faire"))
    }

    @Test fun `5 logged out elsewhere - unsent changes are kept until the same account is back`() = runBlocking {
        val a = phone("c")
        a.offline = true
        a.repo.addTodo("Typed while logged out", DEFAULT_LIST)
        a.offline = false
        Api(serverUrl!!).logout(a.repo.session.value!!.token) // the session ends behind the app's back
        a.repo.sync()
        assertNull(a.repo.session.value)
        assertTrue(a.account.loggedOutNotice.value.contains("logged out"))
        a.account.login(user, password)
        assertTrue(a.repo.sync())
        assertEquals(0, a.repo.status.value.pending)
        assertTrue(a.todos.any { it.title == "Typed while logged out" })
        // Without unsent changes, nothing stays behind.
        a.account.logout()
        assertEquals(0, a.db.todos().size)
        assertNull(Phone("c").also { it.open() }.repo.session.value)
    }

    // ---- Calendar and notes: the same account, their own servers ----

    private val paris = ZoneId.of("Europe/Paris")
    /** Set by the script, the same days as in the browser: tomorrow, and the Monday after. */
    private val day get() = LocalDate.parse(System.getenv("E2E_DAY")!!)
    private val monday get() = LocalDate.parse(System.getenv("E2E_MONDAY")!!)
    private fun at(date: LocalDate, hour: Int, minute: Int = 0) = date.atTime(hour, minute).atZone(paris)
    private fun draft(title: String, start: ZonedDateTime, end: ZonedDateTime, reminder: Int? = null, repeat: Repeat? = null, notes: String = "") =
        Draft(title, notes, false, stored(start, false), stored(end, false), reminder, repeat)

    @Test fun `6 calendar - reads the website's events, changes them`() = runBlocking {
        TimeZone.setDefault(TimeZone.getTimeZone(paris)) // the browser's too
        val a = phone("cal-a")
        val dentist = a.event("Dentist 🦷")
        assertEquals(at(day, 9, 30).toInstant(), dentist.range(paris).start.toInstant())
        assertEquals(at(day, 10, 15).toInstant(), dentist.range(paris).end.toInstant())
        assertEquals(15 to "Bring the X-rays", dentist.reminder to dentist.notes)
        assertEquals(dentist.reminderAt(paris)!!.epochSecond, dentist.remindAt) // the same as the browser worked out
        val holiday = a.event("Holiday")
        assertEquals(listOf(true, day.plusDays(3).toString(), day.plusDays(6).toString()), listOf(holiday.allDay, holiday.start, holiday.end))
        val gym = a.event("Gym")
        assertEquals(Repeat(Repeat.WEEKLY, 1, listOf(1, 4), count = 6), gym.repeat)
        val month = occurrences(gym, at(monday, 0).toInstant(), at(monday.plusDays(40), 0).toInstant(), paris)
        assertEquals((0..2).flatMap { w -> listOf(monday.plusWeeks(w.toLong()), monday.plusWeeks(w.toLong()).plusDays(3)) }.map { it.toString() },
            month.map { it.occurrence })

        // Moved, one occurrence changed, deleted, a new repeating one.
        a.calendar.save(listOf(fromDraft(dentist, draft("Dentist 🦷 (moved)", at(day, 11), at(day, 11, 45), 15, notes = dentist.notes), paris)))
        a.calendar.save(editThis(gym, month[1], draft("Gym (late)", at(monday.plusDays(3), 19), at(monday.plusDays(3), 20)), paris))
        a.calendar.delete(holiday.id)
        a.calendar.save(listOf(fromDraft(CalendarEvent(newEventId()), draft("Réunion “équipe” 🚀", at(day.plusDays(2), 14), at(day.plusDays(2), 15), 60,
            Repeat(Repeat.DAILY, 1, count = 3)), paris)))
        assertTrue(a.calendar.sync())
        assertEquals(0, a.calendar.status.value.pending)

        val b = phone("cal-b")
        assertEquals(a.events.toSet(), b.events.toSet())
        assertEquals(setOf("Dentist 🦷 (moved)", "Gym", "Gym (late)", "Réunion “équipe” 🚀"), b.events.map { it.title }.toSet())
        assertEquals(listOf(month[1].occurrence), b.event("Gym").exdates)
    }

    @Test fun `7 notes - reads the website's notes, edits, merges, conflicts`() = runBlocking {
        val a = phone("notes-a")
        val b = phone("notes-b")
        val recipe = a.note("# Recette")
        assertEquals(listOf(true, listOf("cuisine")), listOf(recipe.pinned, recipe.tags))
        assertEquals("# Recette\n\n- [ ] œufs\n- [x] farine", recipe.body)
        assertEquals(setOf("# Recette", "Shared", "Delete me"), a.allNotes.map { it.body.lines().first() }.toSet())

        // Ticked in the preview, tagged; a new note; one deleted.
        a.notes.save(recipe.id, recipe.generation, NotePatch(body = toggleTask(recipe.body, 0)))
        a.notes.save(recipe.id, recipe.generation, NotePatch(tags = recipe.tags + "maison"))
        val new = java.util.UUID.randomUUID().toString()
        a.notes.save(new, 0, NotePatch(body = "Écrit sur le téléphone 📱"))
        a.notes.delete(a.note("Delete me").id)
        assertTrue(a.notes.sync())

        // Both phones change "Shared" offline: B's pin merges with A's text; then both texts: a conflict.
        val shared = b.note("Shared")
        b.offline = true
        b.notes.save(shared.id, shared.generation, NotePatch(pinned = true))
        a.note("Shared").let { a.notes.save(it.id, it.generation, NotePatch(body = "Shared\nfrom A")) }
        assertTrue(a.notes.sync())
        b.offline = false
        assertTrue(b.notes.sync())
        assertEquals(listOf("Shared\nfrom A", true), b.note("Shared").let { listOf(it.body, it.pinned) })
        assertTrue(a.notes.sync())
        assertTrue(a.note("Shared").pinned)

        a.note("Shared").let { a.notes.save(it.id, it.generation, NotePatch(body = "Shared\nfrom A, again")) }
        b.note("Shared").let { b.notes.save(it.id, it.generation, NotePatch(body = "Shared\nfrom B")) }
        assertTrue(a.notes.sync())
        assertTrue(b.notes.sync())
        val conflict = b.note("Shared").conflict
        assertEquals("Shared\nfrom A, again", conflict?.body)
        assertNotNull(b.notes.resolveConflict(shared.id, keepMine = true))
        assertTrue(b.notes.sync())
        assertTrue(a.notes.sync())
        for (phone in listOf(a, b)) {
            assertEquals(setOf("# Recette\n\n- [x] œufs\n- [x] farine", "Écrit sur le téléphone 📱", "Shared\nfrom A, again", "Shared\nfrom B"),
                phone.allNotes.map { it.body }.toSet())
            assertEquals(0, phone.notes.status.value.pending)
        }
        assertEquals(listOf("cuisine", "maison"), b.note("# Recette").tags)
    }
}
