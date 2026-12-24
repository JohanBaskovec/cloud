package fr.johanbaskovec.organizer

import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.os.Looper
import android.view.WindowManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import fr.johanbaskovec.organizer.data.*
import fr.johanbaskovec.organizer.ui.MainActivity
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.time.LocalDate

/** Uses the app's screens like a user; run by e2e/test_android.py (needs its servers), after SyncTest and its data. */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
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
    private fun waitForText(text: String, substring: Boolean = false) =
        waitFor(text) { ui.onAllNodesWithText(text, substring).fetchSemanticsNodes().isNotEmpty() }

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

    private val user get() = System.getenv("E2E_USER")!!
    /** SyncTest changed it with the recovery key. */
    private val password get() = System.getenv("E2E_NEW_PASSWORD")!!
    private fun click(text: String) = ui.onAllNodesWithText(text).filterToOne(hasClickAction()).performScrollTo().performClick()

    @Test fun `0 creates an account`() {
        waitFor("start") { app.repository.data.value.loaded }
        waitForText("Username")
        click("I have an invitation")
        waitForText("I already have an account")
        val name = "e2e-android-new-${(1000..9999).random()}"
        ui.onNodeWithText("Username").performTextInput(name)
        ui.onNodeWithText("Password").performTextInput("abcdefghijklmnop")
        ui.onNodeWithText("Confirm the password").performTextInput("abcdefghijklmnop")
        click("Create an account")
        waitForText("This password is too easy to guess.", substring = true)
        ui.onNodeWithText("Password").performTextClearance()
        ui.onNodeWithText("Password").performTextInput("$password, mais pas le même")
        click("Create an account")
        waitForText("The two passwords aren’t the same.") // the second one is still the old one
        ui.onNodeWithText("Confirm the password").performTextClearance()
        ui.onNodeWithText("Confirm the password").performTextInput("$password, mais pas le même")
        click("Create an account")
        waitForText("You need an invitation to create an account", substring = true)
        // SyncTest's administrator made it.
        ui.onNodeWithText("Invitation code").performTextInput(File(System.getenv("E2E_INVITATION_FILE")!!).readText())
        shot("register")
        click("Create an account")
        waitFor("the recovery key", 60) { app.account.session.value != null }
        waitForText("Your recovery key")
        val key = SemanticsMatcher("a recovery key") { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { Regex("([0-9A-Z]{4}-){6}[0-9A-Z]{2}").matches(it.text) }
        }
        ui.onNode(key).assertExists()
        shot("recovery-key")
        // Not in screenshots or the list of recent apps while it's shown; copied as sensitive.
        fun secure() = ui.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        assertTrue(secure())
        ui.onNodeWithText("Copy").performClick()
        waitForText("Copied")
        val copied = ui.activity.getSystemService(ClipboardManager::class.java).primaryClip!!
        assertTrue(Regex("([0-9A-Z]{4}-){6}[0-9A-Z]{2}").matches(copied.getItemAt(0).text))
        assertTrue(copied.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        ui.onNodeWithText("Continue").assertIsNotEnabled()
        ui.onNodeWithText("I have saved my recovery key").performClick()
        ui.onNodeWithText("Continue").assertIsEnabled().performClick()
        waitForText("Nothing to do here. Add something below.")
        assertFalse(secure())
        assertEquals(name, app.account.session.value!!.username)
        // A new password, with the current one.
        ui.onNodeWithContentDescription("Menu").performClick()
        ui.onNodeWithText("Change the password").performClick()
        waitForText("Current password")
        ui.onNodeWithText("Current password").performTextInput("$password, pas celui-là")
        ui.onNodeWithText("New password").performTextInput("$password, encore un autre")
        ui.onNodeWithText("Confirm the new password").performTextInput("$password, encore un autre")
        shot("change-password")
        ui.onNodeWithText("Change").performClick()
        waitFor("the answer", 60) { ui.onAllNodesWithText("The current password is wrong.").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(name, app.account.session.value!!.username) // still logged in
        ui.onNodeWithText("Current password").performTextClearance()
        ui.onNodeWithText("Current password").performTextInput("$password, mais pas le même")
        ui.onNodeWithText("Change").performClick()
        // A new data key, and so a new recovery key, shown once.
        waitFor("the new recovery key", 60) { ui.onAllNodesWithText("Your recovery key").fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(key).assertExists()
        ui.onNodeWithText("I have saved my recovery key").performClick()
        ui.onNodeWithText("Continue").assertIsEnabled().performClick()
        waitFor("the new password") { ui.onAllNodesWithText("The password has been changed.").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Close").performClick()
        ui.onNodeWithText("Nothing to do here. Add something below.").assertExists()

        ui.onNodeWithContentDescription("Menu").performClick()
        waitForText("Log out", substring = true)
        ui.onNodeWithText("Invite someone").assertDoesNotExist() // not an administrator
        ui.onNodeWithText("Log out", substring = true).performClick()
        waitForText("Username")
    }

    private fun login() {
        waitFor("start") { app.repository.data.value.loaded }
        if (app.account.session.value != null) return
        waitForText("Username")
        ui.onNodeWithText("Username").performTextInput(user)
        ui.onNodeWithText("Password").performTextInput(password)
        shot("login")
        ui.onAllNodesWithText("Log in").filterToOne(hasClickAction()).performClick()
        waitFor("the todos", 60) { todos.isNotEmpty() }
        waitForText("First")
    }

    @Test fun `1 a day with the app`() {
        login()
        // The administrator invites someone.
        ui.onNodeWithContentDescription("Menu").performClick()
        ui.onNodeWithText("Invite someone").performClick()
        val code = SemanticsMatcher("an invitation") { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { Regex("([0-9A-Z]{4}-){2}[0-9A-Z]{4}").matches(it.text) }
        }
        waitFor("the invitation", 30) { ui.onAllNodes(code).fetchSemanticsNodes().isNotEmpty() }
        waitForText("It works once", substring = true)
        shot("invitation")
        ui.onNodeWithText("Close").performClick()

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

        // Shopping list: add with an aisle, check off, clear checked, create an AI/API key.
        ui.onNodeWithText("Shopping").performClick()
        waitForText("Nothing on the shopping list", substring = true)
        ui.onNodeWithText("Aisle: Other").performClick()
        ui.onNodeWithText("Fruits & vegetables").performClick()
        ui.onNodeWithText("Add to shopping list…").performTextInput("Tomatoes")
        ui.onNodeWithContentDescription("Add").performClick()
        waitForText("Tomatoes")
        ui.onNodeWithText("Fruits & vegetables").assertExists()
        ui.onNodeWithContentDescription("Done: Tomatoes").performClick()
        waitForText("Checked (1)")
        ui.onNodeWithText("Clear checked").performClick()
        waitFor("shopping cleared") { app.shopping.data.value.items.isEmpty() }
        ui.onNodeWithContentDescription("Menu").performClick()
        ui.onNodeWithText("AI / API access").performClick()
        waitForText("No active access key.")
        ui.onNodeWithText("Create key").performClick()
        val shopKey = SemanticsMatcher("a shopping key") { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith("shop_") && it.text.length == 69 }
        }
        waitFor("shopping key", 15) { ui.onAllNodes(shopKey).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Copy").performClick()
        waitForText("Copied")
        val shopClip = ui.activity.getSystemService(ClipboardManager::class.java).primaryClip!!
        assertTrue(shopClip.getItemAt(0).text.startsWith("shop_"))
        assertTrue(shopClip.description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        ui.onNodeWithText("Close").performClick()

        // The calendar: the other phones' events, and a new one.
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
            listOf(app.shopping.status.value, app.calendar.status.value, app.notes.status.value).all { it.pending == 0 && it.state == SyncState.SYNCED }
        }

        ui.onNodeWithContentDescription("Menu").performClick()
        ui.onNodeWithText("Log out", substring = true).performClick()
        waitForText("Username")
        assertEquals(0, todos.size)
        assertEquals(0, app.shopping.data.value.items.size)
        assertEquals(listOf(0, 0), listOf(app.calendar.data.value.events.size, app.notes.data.value.notes.size))
    }

    @Test fun `2 forgotten password`() {
        waitFor("start") { app.repository.data.value.loaded }
        waitForText("Username")
        click("Forgot your password?")
        waitForText("Recovery key")
        ui.onNodeWithText("Username").performTextInput(user)
        ui.onNodeWithText("Recovery key").performTextInput(File(System.getenv("E2E_RECOVERY_FILE")!!).readText())
        ui.onNodeWithText("New password").performTextInput(password)
        ui.onNodeWithText("Confirm the new password").performTextInput(password)
        shot("recover")
        click("Set the new password")
        waitFor("the new recovery key", 60) { ui.onAllNodesWithText("Your recovery key").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("I have saved my recovery key").performClick()
        click("Continue")
        waitFor("the todos", 60) { todos.any { it.title == "Typed on the phone" } }
        assertEquals(user, app.account.session.value!!.username)
    }
}
