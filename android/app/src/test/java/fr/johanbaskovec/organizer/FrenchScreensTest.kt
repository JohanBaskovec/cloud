package fr.johanbaskovec.organizer

import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import fr.johanbaskovec.organizer.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The screens on a phone in French, and in a language the app doesn't have. No server needed. */
@RunWith(AndroidJUnit4::class)
class FrenchScreensTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun waitForText(text: String, substring: Boolean = false) = ui.waitUntil(text, 15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        ui.onAllNodesWithText(text, substring).fetchSemanticsNodes().isNotEmpty()
    }
    private fun click(text: String) = ui.onAllNodesWithText(text).filterToOne(hasClickAction()).performScrollTo().performClick()
    private fun noText(text: String) = assertEquals(text, 0, ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size)

    @Test @Config(qualifiers = "fr-rFR")
    fun `in French`() {
        waitForText("Nom d’utilisateur")
        ui.onNodeWithText("Mot de passe").assertExists()
        ui.onNodeWithText("Mot de passe oublié ?").assertExists()
        for (english in listOf("Log in", "Username", "Password", "I have an")) noText(english)
        click("J’ai une invitation")
        waitForText("J’ai déjà un compte")
        ui.onNodeWithText("Code d’invitation").assertExists()
        ui.onNodeWithText("Donné par la personne qui vous invite.").assertExists()
        ui.onNodeWithText("Nom d’utilisateur").performTextInput("camille")
        ui.onNodeWithText("Mot de passe").performTextInput("camille2026")
        ui.onNodeWithText("Confirmez le mot de passe").performTextInput("camille2026")
        click("Créer un compte")
        waitForText("Utilisez au moins 16 caractères", substring = true)
        ui.onNodeWithText("Mot de passe").performTextClearance()
        ui.onNodeWithText("Mot de passe").performTextInput("motdepasse123456")
        click("Créer un compte")
        waitForText("Les deux mots de passe ne sont pas identiques.")
        ui.onNodeWithText("Confirmez le mot de passe").performTextClearance()
        ui.onNodeWithText("Confirmez le mot de passe").performTextInput("motdepasse123456")
        click("Créer un compte")
        waitForText("Ce mot de passe est trop facile à deviner.", substring = true)
        click("J’ai déjà un compte")
        waitForText("Se connecter")
    }

    @Test @Config(qualifiers = "de-rDE")
    fun `in a language the app doesn't have - English`() {
        waitForText("Username")
        ui.onNodeWithText("Forgot your password?").assertExists()
        noText("Benutzername")
    }
}
