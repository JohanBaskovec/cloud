package fr.johanbaskovec.organizer

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import fr.johanbaskovec.organizer.data.*
import fr.johanbaskovec.organizer.ui.MainActivity
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.time.LocalDate

/** Uses the app's screens like a user; run by e2e/test_android.py (needs its server). */
@RunWith(AndroidJUnit4::class)
class ScreensTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as TestApp
    private val todos get() = app.repository.data.value.todos

    @Before fun needsServer() = assumeNotNull(serverUrl)

    private fun waitFor(what: String, seconds: Long = 15, condition: () -> Boolean) = try {
        ui.waitUntil(what, seconds * 1000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    } catch (e: Throwable) {
        println(ui.onAllNodes(isRoot()).printToString(50))
        println("loaded ${app.repository.data.value.loaded}, session ${app.account.session.value}, ${app.repository.status.value}")
        throw e
    }
    private fun waitForText(text: String) = waitFor(text) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun shot(name: String) {
        val dir = System.getenv("SHOTS") ?: return
        ui.waitForIdle()
        val images = ui.onAllNodes(isRoot()).let { roots -> roots.fetchSemanticsNodes().indices.map { roots[it].captureToImage().asAndroid() } }
        images.forEachIndexed { i, image -> File(dir, "$name${if (i > 0) "-$i" else ""}.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }
    private fun androidx.compose.ui.graphics.ImageBitmap.asAndroid(): Bitmap {
        val pixels = IntArray(width * height).also { readPixels(it) }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun login() {
        waitFor("start") { app.repository.data.value.loaded }
        if (app.account.session.value != null) return
        waitForText("Username")
        ui.onNodeWithText("Username").performTextInput(System.getenv("E2E_USER")!!)
        ui.onNodeWithText("Password").performTextInput(System.getenv("E2E_PASSWORD")!!)
        shot("login")
        ui.onAllNodesWithText("Log in").filterToOne(hasClickAction()).performClick()
        waitFor("the todos", 60) { todos.isNotEmpty() }
        waitForText("First")
    }

    @Test fun `a day with the app`() {
        login()
        // Add, with a date and a reminder.
        ui.onNodeWithText("What needs doing?").performTextInput("Typed on the phone")
        ui.onNodeWithContentDescription("Add").performClick()
        waitForText("Typed on the phone")
        ui.onNodeWithText("Typed on the phone").performClick()
        waitForText("Title")
        ui.onNodeWithText("Tomorrow").performClick()
        ui.onNodeWithText("No reminder").performClick()
        ui.onNodeWithText("1 hour before").performClick()
        ui.onNodeWithText("Without a time, reminders count from 9:00 on the due day.").assertExists()
        shot("editor")
        ui.onNodeWithText("Save").performClick()
        waitFor("saved") { todos.single { it.title == "Typed on the phone" }.reminder == 60 }
        assertEquals(LocalDate.now().plusDays(1).toString(), todos.single { it.title == "Typed on the phone" }.due)

        // Tick, delete, undo.
        ui.onNodeWithContentDescription("Done: First").performClick()
        waitFor("ticked") { todos.single { it.title == "First" }.done }
        ui.onNodeWithText("From phone A").performClick()
        waitForText("Delete")
        ui.onNodeWithText("Delete").performClick()
        waitFor("deleted") { todos.none { it.title == "From phone A" } }
        waitForText("Undo")
        ui.onNodeWithText("Undo").performClick()
        waitFor("restored") { todos.any { it.title == "From phone A" } }
        shot("todos")

        // Reorder by dragging the handle.
        val before = todos.inList(DEFAULT_LIST, app.repository.data.value.lists).filter { !it.done }.sorted(Sort.MANUAL).map { it.title }
        ui.waitForIdle()
        val handle = ui.onNodeWithContentDescription("Move ${before[0]}", useUnmergedTree = true)
        handle.performTouchInput { down(center) }
        repeat(30) {
            handle.performTouchInput { moveBy(androidx.compose.ui.geometry.Offset(0f, 8f)) }
            ui.waitForIdle()
        }
        shot("dragging")
        handle.performTouchInput { up() }
        waitFor("moved") { todos.inList(DEFAULT_LIST, app.repository.data.value.lists).filter { !it.done }.sorted(Sort.MANUAL).first().title != before[0] }

        // Lists.
        ui.onNodeWithText("Boulot").performClick()
        waitForText("Réunion “équipe” 🚀")
        ui.onNodeWithContentDescription("Menu").performClick()
        waitForText("Rename list")
        shot("menu")
        ui.onNodeWithText("Sort by due date").performClick()
        // The list dialogs aren't tested here: with Robolectric, any dialog with a text field keeps Compose busy forever.
        val before2 = app.repository.status.value.lastSync
        ui.onNodeWithContentDescription("Menu").performClick()
        waitForText("Sort by my order")
        ui.onNodeWithText("Sync now").performClick()
        waitFor("synced again") { app.repository.status.value.lastSync != before2 }

        waitFor("everything sent") { app.repository.status.value.let { it.pending == 0 && it.state == SyncState.SYNCED } }

        // The calendar: the website's events and the other phone's, and a new one.
        val events = { app.calendar.data.value.events }
        ui.onAllNodesWithText("Calendar").filterToOne(hasClickAction()).performClick()
        ui.onNodeWithContentDescription("Menu").performClick()
        waitForText("Show as a list")
        ui.onNodeWithText("Show as a list").performClick()
        waitForText("Dentist 🦷 (moved)")
        shot("agenda")
        ui.onNodeWithContentDescription("New event").performClick()
        waitForText("Title")
        ui.onNodeWithText("Title").performTextInput("Typed in the calendar")
        ui.onNodeWithText("No reminder").performClick()
        ui.onNodeWithText("10 minutes before").performClick()
        shot("event-editor")
        ui.onNodeWithText("Save").performScrollTo().performClick()
        waitFor("event saved") { events().any { it.title == "Typed in the calendar" && it.reminder == 10 && it.remindAt != null } }
        ui.onNodeWithContentDescription("Menu").performClick()
        waitForText("Show the month")
        ui.onNodeWithText("Show the month").performClick()
        shot("month")

        // The notes: a new one, with a box ticked in the preview.
        val notes = { app.notes.data.value.notes }
        ui.onAllNodesWithText("Notes").filterToOne(hasClickAction()).performClick()
        waitForText("Recette")
        shot("notes")
        ui.onNodeWithContentDescription("New note").performClick()
        waitFor("the editor") { ui.onAllNodesWithContentDescription("Note text").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("Note text").performTextInput("Typed in the notes app\n- [ ] first")
        waitFor("note saved") { notes().any { it.body == "Typed in the notes app\n- [ ] first" } }
        ui.onNodeWithContentDescription("Preview").performClick()
        waitFor("the preview") { ui.onAllNodes(isToggleable() and hasText("first")).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(isToggleable() and hasText("first")).performClick()
        waitFor("ticked") { notes().any { it.body == "Typed in the notes app\n- [x] first" } }
        shot("note-preview")
        ui.onNodeWithContentDescription("Back to the list").performClick()
        waitForText("Typed in the notes app")

        waitFor("everything sent") {
            listOf(app.calendar.status.value, app.notes.status.value).all { it.pending == 0 && it.state == SyncState.SYNCED }
        }

        ui.onNodeWithContentDescription("Menu").performClick()
        ui.onNodeWithText("Log out", substring = true).performClick()
        waitForText("Username")
        assertEquals(0, todos.size)
        assertEquals(listOf(0, 0), listOf(app.calendar.data.value.events.size, app.notes.data.value.notes.size))
    }
}
