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
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone

/**
 * With real (local) servers started by e2e/test_android.py: one phone creates
 * the account and its data, others read and change them. In order: each test
 * goes on from the previous one's data, and ScreensTest from the last.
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
        val account = Account(testApi(serverUrl!!, http), SessionStore(context, PlainVault, name))
        val repo = TodoRepository(db, testApi(serverUrl!!, http), account)
        val calendar = CalendarRepository(LocalDb(context, "$name-calendar.db"), testApi(calendarUrl!!, http), account)
        val notes = NotesRepository(LocalDb(context, "$name-notes.db"), testApi(notesUrl!!, http), account)
        val todos get() = repo.data.value.todos
        fun todo(title: String) = todos.single { it.title == title }
        fun titles(list: String) = repo.data.value.let { d -> d.todos.inList(d.lists.single { it.name == list }.id, d.lists).sorted(Sort.MANUAL).map { it.title } }
        val events get() = calendar.data.value.events
        fun event(title: String) = events.single { it.title == title }
        val allNotes get() = notes.data.value.notes
        fun note(start: String) = allNotes.single { it.body.startsWith(start) }
        suspend fun open() { repo.open(); calendar.open(); notes.open() }
        suspend fun syncEach() = listOf(repo.sync(), calendar.sync(), notes.sync()).all { it }
        /** As the app: after a new password, also what's still encrypted with the previous key. */
        suspend fun syncAll() = syncEach() && account.finishKeyChange(::syncEach)
    }

    private suspend fun phone(name: String) = Phone(name).also { it.open(); it.account.login(user, password); assertTrue(it.syncAll()) }

    private val paris = ZoneId.of("Europe/Paris")
    /** Set by the script: tomorrow, and the Monday after. */
    private val day get() = LocalDate.parse(System.getenv("E2E_DAY")!!)
    private val monday get() = LocalDate.parse(System.getenv("E2E_MONDAY")!!)
    private fun at(date: LocalDate, hour: Int, minute: Int = 0) = date.atTime(hour, minute).atZone(paris)
    private fun draft(title: String, start: ZonedDateTime, end: ZonedDateTime, reminder: Int? = null, repeat: Repeat? = null, notes: String = "") =
        Draft(title, notes, false, stored(start, false), stored(end, false), reminder, repeat)

    @Test fun `0 creates an account, its lists, todos, events and notes`() = runBlocking {
        val w = Phone("w").apply { open() }
        suspend fun registerError(name: String, pw: String) =
            runCatching { w.account.register(name, pw, "") { fail("registered") } }.exceptionOrNull()?.message ?: "none"
        assertTrue(registerError(user, "short").contains("16 characters"))
        assertTrue(registerError(user, "${user}2026!!").contains("too easy to guess"))
        assertTrue(registerError("é", password).contains("3 to 32 characters")) // the server's rule
        var recoveryKey: String? = null
        w.account.register(user, password, "") { recoveryKey = it } // the server's first account: no invitation
        File(System.getenv("E2E_RECOVERY_FILE")!!).writeText(recoveryKey!!)
        assertEquals(user, w.account.session.value!!.username)
        assertEquals(true, w.account.admin.value)
        val w2 = Phone("w2").apply { open() }
        // Without an invitation, the server doesn't say whether the name is taken.
        assertTrue(runCatching { w2.account.register(user, password, "") {} }.exceptionOrNull()!!.message!!.startsWith("You need an invitation"))

        // The others: with an invitation of the administrator's.
        val member = "$user-family"
        suspend fun join(code: String) = runCatching { w2.account.register(member, password, code) {} }.exceptionOrNull()?.message ?: "joined"
        assertTrue(join("").startsWith("You need an invitation"))
        assertTrue(join("ABCD-EFGH-JKMN").startsWith("This invitation code isn’t valid"))
        val invitation = w.account.invite()
        assertTrue(invitation.code, Regex("[0-9A-Z]{4}-[0-9A-Z]{4}-[0-9A-Z]{4}").matches(invitation.code))
        assertTrue(runCatching { w2.account.register(user, password, invitation.code) {} }.exceptionOrNull()!!.message!!.contains("already taken"))
        assertEquals("joined", join(" ${invitation.code.lowercase()} "))
        assertEquals(false, w2.account.admin.value)
        assertTrue(runCatching { w2.account.invite() }.exceptionOrNull()!!.message!!.startsWith("Only an administrator"))
        assertTrue(Phone("w3").apply { open() }.account.let { runCatching { it.register("$member-2", password, invitation.code) {} } }
            .exceptionOrNull()!!.message!!.startsWith("This invitation code isn’t valid")) // used
        File(System.getenv("E2E_INVITATION_FILE")!!).writeText(w.account.invite().code) // for ScreensTest

        // As a person would, one after the other: the newest todo comes first.
        for (title in listOf("Finished", "First", "Second", "Third")) w.repo.addTodo(title, DEFAULT_LIST)
        w.repo.editTodo(w.todo("Finished").id) { it.copy(done = true) }
        w.repo.editTodo(w.todo("Third").id) { it.copy(due = LocalDate.now().plusDays(2).toString(), dueTime = "14:30", reminder = 60) }
        w.repo.addTodo("Crème fraîche 🧀", w.repo.addList("Courses"))
        w.calendar.save(listOf(
            fromDraft(CalendarEvent(newEventId()), draft("Dentist 🦷", at(day, 9, 30), at(day, 10, 15), 15, notes = "Bring the X-rays"), paris),
            fromDraft(CalendarEvent(newEventId()), Draft("Holiday", "", true, stored(at(day.plusDays(3), 0), true), stored(at(day.plusDays(6), 0), true), null, null), paris),
            fromDraft(CalendarEvent(newEventId()), draft("Gym", at(monday, 18), at(monday, 19), repeat = Repeat(Repeat.WEEKLY, 1, listOf(1, 4), count = 6)), paris),
        ))
        for ((body, tags, pinned) in listOf(Triple("# Recette\n\n- [ ] œufs\n- [x] farine", listOf("cuisine"), true), Triple("Shared", emptyList(), false), Triple("Delete me", emptyList(), false))) {
            w.notes.save(java.util.UUID.randomUUID().toString(), 0, NotePatch(body = body, tags = tags, pinned = pinned))
        }
        assertTrue(w.syncAll())
        assertEquals(listOf(0, 0, 0), listOf(w.repo.status.value.pending, w.calendar.status.value.pending, w.notes.status.value.pending))
    }

    @Test fun `1 wrong password, no connection`() = runBlocking {
        val phone = Phone("x").apply { open() }
        val wrong = runCatching { phone.account.login(user, "not the password") }.exceptionOrNull()
        assertTrue("$wrong", wrong is UserError)
        phone.offline = true
        assertTrue(runCatching { phone.account.login(user, password) }.exceptionOrNull() is OfflineError)
        assertNull(phone.repo.session.value)
    }

    @Test fun `2 reads what the other phone wrote`() = runBlocking {
        val phone = phone("a")
        assertEquals(listOf("Todo", "Courses"), phone.repo.data.value.lists.map { it.name })
        assertEquals(listOf("Third", "Second", "First", "Finished"), phone.titles("Todo"))
        assertEquals(listOf("Crème fraîche 🧀"), phone.titles("Courses"))
        val third = phone.todo("Third")
        assertEquals(listOf(LocalDate.now().plusDays(2).toString(), "14:30", 60), listOf(third.due, third.dueTime, third.reminder))
        assertEquals(third.reminderAt()!!.epochSecond, third.remindAt) // what the server rings by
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

    @Test fun `4 moves, ticks, lists, undo`() = runBlocking {
        val a = phone("a")
        val third = a.todo("Third"); val first = a.todo("First")
        a.repo.moveTodo(listOf(first.id) + a.todos.inList(DEFAULT_LIST, a.repo.data.value.lists).sorted(Sort.MANUAL).map { it.id }.filter { it != first.id }, first.id)
        a.repo.editTodo(third.id) { it.copy(done = true) }
        val work = a.repo.addList("Boulot")
        a.repo.renameList(DEFAULT_LIST, "À faire")
        a.repo.addTodo("Réunion “équipe” 🚀", work)
        val due = day.toString() // not LocalDate.now(): the phones change time zone below, and with it the date around midnight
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
        fun device() = SessionStore(ApplicationProvider.getApplicationContext(), PlainVault, "c").device(user)
        val device = device()
        assertNotNull("the server gave this phone a token for the account", device)
        a.offline = true
        a.repo.addTodo("Typed while logged out", DEFAULT_LIST)
        a.offline = false
        testApi(serverUrl!!).logout(a.repo.session.value!!.token) // the session ends behind the app's back
        a.repo.sync()
        assertNull(a.repo.session.value)
        assertTrue(a.account.loggedOutNotice.value.contains("logged out"))
        assertEquals(listOf("Typed while logged out"), a.db.todos().map { it.title })
        a.account.login(user, password)
        assertEquals("sent back: a known device", device, device())
        assertTrue(a.repo.sync())
        assertEquals(0, a.repo.status.value.pending)
        assertTrue(a.todos.any { it.title == "Typed while logged out" })
        // Without unsent changes, nothing stays behind.
        a.account.logout()
        assertEquals(0, a.db.todos().size)
        assertNull(Phone("c").also { it.open() }.repo.session.value)
        assertEquals("kept after logging out", device, device())
    }

    // ---- Calendar and notes: the same account, their own servers ----

    @Test fun `6 calendar - reads the other phone's events, changes them`() = runBlocking {
        TimeZone.setDefault(TimeZone.getTimeZone(paris)) // the other phone's too
        val a = phone("cal-a")
        val dentist = a.event("Dentist 🦷")
        assertEquals(at(day, 9, 30).toInstant(), dentist.range(paris).start.toInstant())
        assertEquals(at(day, 10, 15).toInstant(), dentist.range(paris).end.toInstant())
        assertEquals(15 to "Bring the X-rays", dentist.reminder to dentist.notes)
        assertEquals(dentist.reminderAt(paris)!!.epochSecond, dentist.remindAt) // what the server rings by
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

    @Test fun `7 notes - reads the other phone's notes, edits, merges, conflicts`() = runBlocking {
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

    @Test fun `8 a new phone gets it all, the servers can't read it`() = runBlocking {
        TimeZone.setDefault(TimeZone.getTimeZone(paris))
        val z = phone("z")
        assertEquals(listOf("À faire", "Boulot"), z.repo.data.value.lists.map { it.name })
        assertEquals(listOf("Typed while logged out", "First", "From phone A", "Second, from B", "Third"), z.titles("À faire"))
        assertTrue(z.todo("Third").done)
        assertEquals(listOf("Crème fraîche 🧀", "Réunion “équipe” 🚀"), z.titles("Boulot"))
        val meeting = z.todo("Réunion “équipe” 🚀")
        assertEquals(listOf(day.toString(), "08:05", 15), listOf(meeting.due, meeting.dueTime, meeting.reminder))

        val dentist = z.event("Dentist 🦷 (moved)")
        assertEquals(listOf(at(day, 11).toInstant(), at(day, 11, 45).toInstant(), 15, "Bring the X-rays"),
            listOf(dentist.range(paris).start.toInstant(), dentist.range(paris).end.toInstant(), dentist.reminder, dentist.notes))
        assertEquals(at(day, 10, 45).toEpochSecond(), dentist.remindAt)
        val gym = z.event("Gym")
        assertEquals(listOf(monday.plusDays(3).toString()) to 6, gym.exdates to gym.repeat!!.count)
        assertEquals(gym.id to at(monday.plusDays(3), 19).toInstant(), z.event("Gym (late)").let { it.seriesId to it.range(paris).start.toInstant() })
        assertEquals(Repeat.DAILY to 3, z.event("Réunion “équipe” 🚀").repeat!!.let { it.freq to it.count })

        val token = z.repo.session.value!!.token
        val json = kotlinx.serialization.json.Json { encodeDefaults = true }
        val todos = json.encodeToString(testApi(serverUrl!!).sync(SyncRequest(0, emptyList(), emptyList()), token))
        val events = json.encodeToString(testApi(calendarUrl!!).calendarSync(CalendarSyncRequest(0, emptyList()), token))
        val notes = testApi(notesUrl!!).notes(token, null).body
        assertTrue(todos.length > 1000 && events.length > 1000 && notes.length > 1000)
        // With a quote: three letters alone turn up by chance in encrypted data.
        for ((name, raw, secrets) in listOf(
            Triple("todos", todos, listOf("\"First", "Crème", "Boulot", "Réunion", "Typed")),
            Triple("calendar", events, listOf("Dentist", "\"Gym", "Réunion", "X-rays", "weekly")),
            Triple("notes", notes, listOf("Recette", "œufs", "cuisine", "téléphone", "Shared")),
        )) for (secret in secrets) assertFalse("the $name server can read $secret", raw.contains(secret))
    }

    @Test fun `9 forgotten password - the recovery key sets a new one, the data stays readable`() = runBlocking {
        val a = phone("a")
        val recoveryFile = File(System.getenv("E2E_RECOVERY_FILE")!!)
        val key = recoveryFile.readText()
        val r = Phone("r").apply { open() }
        val newPassword = System.getenv("E2E_NEW_PASSWORD")!!
        val oldKey = a.account.session.value!!.dataKey
        fun error(block: suspend () -> Unit) = runBlocking { runCatching { block() }.exceptionOrNull()?.message ?: "none" }
        assertTrue(error { r.account.recover(user, "not a key", newPassword) }.contains("doesn’t look like a recovery key"))
        assertTrue(error { r.account.recover(user, "0000-0000-0000-0000-0000-0000-00", newPassword) }.contains("Wrong username or recovery key"))
        assertTrue(error { r.account.recover(user, key, "short") }.contains("16 characters"))
        var newRecoveryKey: String? = null
        r.account.recover(user, key.lowercase().replace("-", " "), newPassword) { newRecoveryKey = it } // as typed by hand
        assertTrue(Regex("([0-9A-Z]{4}-){6}[0-9A-Z]{2}").matches(newRecoveryKey!!) && newRecoveryKey != key)
        assertFalse(r.account.session.value!!.dataKey.contentEquals(oldKey))
        assertTrue(r.syncAll())
        assertEquals(emptyList<ByteArray>(), r.account.session.value!!.oldKeys)
        assertNull(r.account.session.value!!.lockedOldKeys)
        assertEquals(a.todos.toSet(), r.todos.toSet())
        assertEquals(a.events.toSet(), r.events.toSet())
        assertEquals(a.allNotes.map { it.body }.toSet(), r.allNotes.map { it.body }.toSet())
        // The other phones are logged out, the old password and old recovery key no longer work, the new ones do.
        a.repo.sync()
        assertNull(a.repo.session.value)
        assertTrue(error { Phone("x2").apply { open() }.account.login(user, password) }.contains("Wrong username or password"))
        assertTrue(error { Phone("r2").apply { open() }.account.recover(user, key, newPassword) }.contains("Wrong username or recovery key"))
        Phone("n").apply { open(); account.login(user, newPassword); assertTrue(syncAll()); assertEquals(r.todos.toSet(), todos.toSet()) }
        recoveryFile.writeText(newRecoveryKey!!)
    }

    @Test fun `9b changes the password, logged in - new keys, this phone goes on, the others log in again`() = runBlocking {
        val current = System.getenv("E2E_NEW_PASSWORD")!!
        val other = "$current, puis un autre"
        val recoveryFile = File(System.getenv("E2E_RECOVERY_FILE")!!)
        val a = Phone("c").apply { open(); account.login(user, current); assertTrue(syncAll()) }
        val b = Phone("d").apply { open(); account.login(user, current); assertTrue(syncAll()) }
        fun error(block: suspend () -> Unit) = runBlocking { runCatching { block() }.exceptionOrNull()?.message ?: "none" }
        assertTrue(error { a.account.changePassword("$current!", other) }.contains("The current password is wrong"))
        assertNotNull(a.account.session.value) // a wrong password doesn't log out
        assertTrue(error { a.account.changePassword(current, "short") }.contains("16 characters"))
        // Written offline on the other phone before: it gets there later, with the new key.
        b.offline = true
        b.repo.addTodo("Written on D before the new password", DEFAULT_LIST)
        b.offline = false
        val oldToken = a.account.session.value!!.token
        val oldKey = a.account.session.value!!.dataKey
        val noteDates = a.allNotes.associate { it.id to it.updatedAt }
        val oldRecovery = recoveryFile.readText()

        val recovery = a.account.changePassword(current, other)!!
        // This phone goes on, with a new session token (a stolen copy of the previous one stops working, a
        // minute later: the servers' own test waits for it), a new data key and a new recovery key.
        val token = a.account.session.value!!.token
        assertTrue(Regex("[0-9a-f]{64}").matches(token) && token != oldToken)
        assertFalse(a.account.session.value!!.dataKey.contentEquals(oldKey))
        assertTrue(Regex("([0-9A-Z]{4}-){6}[0-9A-Z]{2}").matches(recovery) && recovery != oldRecovery)
        // A phone logging in meanwhile reads everything, with the previous key the server keeps for it.
        Phone("e").apply {
            open(); account.login(user, other); assertTrue(syncEach())
            assertEquals(1, account.session.value!!.oldKeys.size)
            assertEquals(a.todos.toSet(), todos.toSet())
            assertEquals(a.events.toSet(), events.toSet())
            assertEquals(a.allNotes.map { it.body }.toSet(), allNotes.map { it.body }.toSet())
        }
        // Everything is encrypted again with the new key; then the server forgets the previous one.
        assertTrue(a.syncAll())
        val newKey = a.account.session.value!!.dataKey
        assertEquals(emptyList<ByteArray>(), a.account.session.value!!.oldKeys)
        assertNull(a.account.session.value!!.lockedOldKeys)
        val raw = kotlinx.serialization.json.Json
        val reply = testApi(serverUrl!!).sync(SyncRequest(0, emptyList(), emptyList()), token)
        val stored = reply.todos.filter { !it.deleted }.map { it.data to "todo:${it.id}" } +
            reply.lists.filter { !it.deleted }.map { it.data to "todo-list:${it.id}" } +
            testApi(calendarUrl!!).calendarSync(CalendarSyncRequest(0, emptyList()), token).events.filter { !it.deleted }
                .map { it.data to "calendar-event:${it.id}" } +
            raw.parseToJsonElement(testApi(notesUrl!!).notes(token, null).body).let { it as kotlinx.serialization.json.JsonArray }
                .map { it as kotlinx.serialization.json.JsonObject }
                .map { it["data"].toString().trim('"') to "note:${it["id"].toString().trim('"')}" }
        assertEquals(setOf("todo", "todo-list", "calendar-event", "note"), stored.map { it.second.substringBefore(':') }.toSet())
        for ((data, context) in stored) {
            E2ee.decrypt(newKey, data, context)
            assertThrows("$context still opens with the previous key", Exception::class.java) { E2ee.decrypt(oldKey, data, context) }
        }
        // The notes kept their dates: nothing changed but the key.
        assertEquals(noteDates, a.allNotes.associate { it.id to it.updatedAt })
        // The other phone is logged out; the old password no longer works, the new one does, and what it had
        // written meanwhile gets there.
        b.repo.sync()
        assertNull(b.repo.session.value)
        assertTrue(error { Phone("x3").apply { open() }.account.login(user, current) }.contains("Wrong username or password"))
        b.account.login(user, other)
        assertTrue(b.syncAll())
        // A phone without the previous key reads it all.
        Phone("g").apply {
            open(); account.login(user, other); assertTrue(syncAll())
            assertEquals(emptyList<ByteArray>(), account.session.value!!.oldKeys)
            assertTrue(todos.any { it.title == "Written on D before the new password" })
            assertTrue(a.syncAll())
            assertEquals(a.todos.toSet(), todos.toSet())
            assertEquals(a.events.toSet(), events.toSet())
            assertEquals(a.allNotes.map { it.body }.toSet(), allNotes.map { it.body }.toSet())
            assertTrue(todos.none { it.unreadable } && allNotes.none { it.unreadable })
        }
        // The previous recovery key no longer opens anything.
        assertTrue(error { Phone("r3").apply { open() }.account.recover(user, oldRecovery, current) }.contains("Wrong username or recovery key"))
        // Back to the password the screen tests use (another new key), with the recovery key they use.
        recoveryFile.writeText(a.account.changePassword(other, current)!!)
        assertTrue(a.syncAll())
        assertEquals("none", error { Phone("f").apply { open() }.account.login(user, current) })
    }
}
