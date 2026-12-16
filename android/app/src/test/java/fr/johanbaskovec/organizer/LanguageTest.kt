package fr.johanbaskovec.organizer

import androidx.test.ext.junit.runners.AndroidJUnit4
import fr.johanbaskovec.organizer.data.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZonedDateTime

/** The app speaks one language at a time: its texts and its dates together. */
@RunWith(AndroidJUnit4::class)
class LanguageTest {
    private val now = ZonedDateTime.of(2026, 12, 15, 13, 0, 0, 0, ZoneId.of("Europe/Paris")) // a Tuesday
    private fun label(due: String, time: String? = null) = Todo("a", "a", due = due, dueTime = time).dueLabel(now)!!.text

    @Test @Config(qualifiers = "fr-rFR")
    fun `a phone in French - everything in French`() {
        assertEquals("fr", Texts.language)
        assertEquals("Aujourd’hui 14:30", label("2026-12-15", "14:30"))
        assertEquals("En retard · Hier", label("2026-12-14"))
        assertEquals("vendredi", label("2026-12-18"))
        assertEquals("4 janv. 2027", label("2027-01-04"))
        assertEquals("1 jour avant", reminderName(1440))
        assertEquals("2 heures avant", reminderName(120))
        assertEquals("Au début", reminderName(0, event = true))
        assertEquals("À faire", listsInOrder(emptyList()).single().name)
        val error = runCatching { Passwords.check("motdepasse123456", "camille") }.exceptionOrNull()!!.message!!
        assertTrue(error, error.startsWith("Ce mot de passe est trop facile à deviner."))
        assertFalse(error, Regex("\\b(the|is|are|add|word)\\b", RegexOption.IGNORE_CASE).containsMatchIn(error))
    }

    @Test @Config(qualifiers = "en-rGB")
    fun `a phone in English - everything in English`() {
        assertEquals("en", Texts.language)
        assertEquals("Today 14:30", label("2026-12-15", "14:30"))
        assertEquals("Friday", label("2026-12-18"))
        assertEquals("1 day before", reminderName(1440))
        assertEquals("1 week before", reminderName(10080))
        assertEquals("45 minutes before", reminderName(45))
    }

    @Test @Config(qualifiers = "de-rDE")
    fun `a phone in a language the app doesn't have - English, dates too`() {
        assertEquals("en", Texts.language)
        assertEquals("Friday", label("2026-12-18")) // not "Freitag" next to "Today"
        assertEquals("Overdue · Yesterday", label("2026-12-14"))
    }
}
