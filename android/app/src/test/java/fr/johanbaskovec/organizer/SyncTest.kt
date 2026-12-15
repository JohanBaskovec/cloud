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
        val repo = TodoRepository(db, Api(serverUrl!!, http), SessionStore(context, PlainVault, name))
        val todos get() = repo.data.value.todos
        fun todo(title: String) = todos.single { it.title == title }
        fun titles(list: String) = repo.data.value.let { d -> d.todos.inList(d.lists.single { it.name == list }.id, d.lists).sorted(Sort.MANUAL).map { it.title } }
    }

    private suspend fun phone(name: String) = Phone(name).also { it.repo.open(); it.repo.login(user, password); assertTrue(it.repo.sync()) }

    @Test fun `1 wrong password, no connection`() = runBlocking {
        val phone = Phone("x").apply { repo.open() }
        val wrong = runCatching { phone.repo.login(user, "not the password") }.exceptionOrNull()
        assertTrue("$wrong", wrong is UserError)
        phone.offline = true
        assertTrue(runCatching { phone.repo.login(user, password) }.exceptionOrNull() is OfflineError)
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
        val again = Phone("a").apply { offline = true; repo.open() }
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
        assertTrue(a.repo.loggedOutNotice.value.contains("logged out"))
        a.repo.login(user, password)
        assertTrue(a.repo.sync())
        assertEquals(0, a.repo.status.value.pending)
        assertTrue(a.todos.any { it.title == "Typed while logged out" })
        // Without unsent changes, nothing stays behind.
        a.repo.logout()
        assertEquals(0, a.db.todos().size)
        assertNull(Phone("c").also { it.repo.open() }.repo.session.value)
    }
}
