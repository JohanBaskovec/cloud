package fr.johanbaskovec.organizer

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import fr.johanbaskovec.organizer.data.*
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.time.Instant
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class RemindersTest {
    companion object {
        @JvmStatic @BeforeClass fun login() { TestApp.loggedInAs = Session(1, "me", "token", ByteArray(32)) }
        @JvmStatic @AfterClass fun logout() { TestApp.loggedInAs = null }
    }

    private val app = ApplicationProvider.getApplicationContext<TestApp>()
    private val repo get() = app.repository
    private val alarms = shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
    private val shown get() = shadowOf(app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        .allNotifications.map { it.extras.getString(Notification.EXTRA_TITLE) }
    private val nextAlarm get() = alarms.scheduledAlarms.singleOrNull()?.triggerAtMs?.let(Instant::ofEpochMilli)
    private val noon = Instant.now().atZone(ZoneId.systemDefault()).plusDays(3).withHour(12).withMinute(0).withSecond(0).withNano(0)

    @Before fun start() = runBlocking {
        app.offline = true
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        repo.open()
        app.calendar.open()
        repo.withDb { it.setMeta("cursor", "1"); it.setMeta("reminders-started", "1") }
        app.calendar.withDb { it.setMeta("cursor", "1"); it.setMeta("reminders-started", "1") }
    }

    private suspend fun todo(title: String, daysLater: Long = 0, time: String = "12:00", reminder: Int? = 0): String {
        repo.addTodo(title, DEFAULT_LIST)
        val id = repo.data.value.todos.single { it.title == title }.id
        repo.editTodo(id) { it.copy(due = noon.toLocalDate().plusDays(daysLater).toString(), dueTime = time, reminder = reminder) }
        return id
    }

    private suspend fun at(minutesAfterNoon: Long) = app.reminders.update(repo, app.calendar, noon.plusMinutes(minutesAfterNoon).toInstant())

    @Test fun `one alarm, for the next reminder, following the edits`() = runBlocking {
        assertNull(nextAlarm)
        val later = todo("later", reminder = 0)
        assertEquals(noon.toInstant(), nextAlarm)
        val sooner = todo("sooner", reminder = 15)
        assertEquals(noon.minusMinutes(15).toInstant(), nextAlarm)
        repo.editTodo(sooner) { it.copy(done = true) }
        assertEquals(noon.toInstant(), nextAlarm)
        repo.deleteTodo(later)
        assertNull(nextAlarm)
        assertEquals(emptyList<String>(), shown)
    }

    @Test fun `shown once, then the next alarm is set`() = runBlocking {
        todo("first"); todo("second", time = "13:00"); todo("no reminder", reminder = null)
        at(-1)
        assertEquals(emptyList<String>(), shown)
        at(0)
        assertEquals(listOf("first"), shown)
        assertEquals(noon.plusHours(1).toInstant(), nextAlarm)
        shadowOf(app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        app.getSystemService(NotificationManager::class.java).cancelAll() // the user swipes it away
        at(5)
        assertEquals("not shown again", emptyList<String>(), shown)
        at(70) // the phone was off at 13:00: late is better than never
        assertEquals(listOf("second"), shown)
    }

    @Test fun `moved to another time, it's shown again`() = runBlocking {
        val id = todo("moved")
        at(0)
        assertEquals(listOf("moved"), shown)
        repo.editTodo(id) { it.copy(dueTime = "15:00") }
        at(1)
        assertEquals("no longer due: the old one disappears", emptyList<String>(), shown)
        at(180)
        assertEquals(listOf("moved"), shown)
    }

    @Test fun `more than a day late, or from before the login, it isn't shown`() = runBlocking {
        todo("old")
        at(25 * 60)
        assertEquals(emptyList<String>(), shown)
        todo("already shown in the browser", daysLater = 2)
        repo.withDb { it.writableDatabase.execSQL("DELETE FROM meta WHERE key = 'reminders-started'") }
        at(2 * 24 * 60 + 5)
        assertEquals(emptyList<String>(), shown)
    }

    @Test fun `the Done button ticks the todo`() = runBlocking {
        val id = todo("tick me")
        at(0)
        val notification = shadowOf(app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).allNotifications.single()
        val intent: Intent = shadowOf(notification.actions.single().actionIntent).savedIntent
        app.sendBroadcast(intent)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        for (i in 1..50) { if (repo.data.value.todos.single { it.id == id }.done && shown.isEmpty()) break; Thread.sleep(50) }
        assertTrue(repo.data.value.todos.single { it.id == id }.done)
        assertEquals(emptyList<String>(), shown)
    }

    @Test fun `logging out cancels the alarm and the notifications`() = runBlocking {
        todo("now"); todo("tomorrow", daysLater = 1)
        at(0)
        assertNotNull(nextAlarm)
        app.account.logout()
        assertNull(nextAlarm)
        assertEquals(emptyList<String>(), shown)
    }

    @Test fun `events, and each occurrence of repeating ones`() = runBlocking {
        val dentist = CalendarEvent("e", "Dentist", start = stored(noon, false), end = stored(noon.plusHours(1), false), reminder = 10)
        val gym = CalendarEvent("s", "Gym", start = stored(noon.plusHours(1), false), end = stored(noon.plusHours(2), false),
            reminder = 0, repeat = Repeat(Repeat.DAILY))
        app.calendar.save(listOf(dentist, gym))
        assertEquals(noon.minusMinutes(10).toInstant(), nextAlarm)
        at(-10)
        assertEquals(listOf("Dentist"), shown)
        assertEquals(noon.plusHours(1).toInstant(), nextAlarm)
        at(60)
        assertEquals(setOf("Dentist", "Gym"), shown.toSet())
        assertEquals(noon.plusDays(1).plusHours(1).toInstant(), nextAlarm)
        // Tomorrow's is deleted ("this event"): the alarm moves to the day after.
        app.calendar.save(listOf(app.calendar.data.value.events.single { it.id == "s" }.copy(exdates = listOf(noon.plusDays(1).toLocalDate().toString()))))
        at(61)
        assertEquals(noon.plusDays(2).plusHours(1).toInstant(), nextAlarm)
        at(24 * 60 + 60)
        assertEquals("nothing for the deleted one", emptyList<String>(), shown)
        at(2 * 24 * 60 + 60)
        assertEquals(listOf("Gym"), shown)
    }
}
