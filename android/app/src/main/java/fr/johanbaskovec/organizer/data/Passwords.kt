package fr.johanbaskovec.organizer.data

import com.nulabinc.zxcvbn.Zxcvbn
import fr.johanbaskovec.organizer.R
import java.util.Locale

/**
 * The password protects the encrypted data even if the server's database is
 * stolen, so it must resist offline guessing: at least 16 characters, and an
 * estimated 10^10 guesses or more (zxcvbn's score 4).
 */
object Passwords {
    private val zxcvbn by lazy { Zxcvbn() }

    /** Throws a [UserError] saying why the password isn't strong enough. Slow the first time (word lists): off the main thread. */
    const val MIN_LENGTH = 16

    fun check(password: String, username: String) {
        if (password.codePointCount(0, password.length) < MIN_LENGTH) throw UserError(Texts.get(R.string.error_password_short))
        val strength = zxcvbn.measure(password, listOf(username, "johanbaskovec", "organizer", "todo", "calendar", "notes"))
        if (strength.score >= 4) return
        val feedback = strength.feedback
        val french = Texts.language == "fr"
        val advice = listOf(if (french) feedback.getWarning(Locale.FRENCH) else feedback.warning) +
            (if (french) feedback.getSuggestions(Locale.FRENCH) else feedback.suggestions)
        val sentences = advice.filter { !it.isNullOrBlank() }.joinToString(" ") { if (it.trim().last() in ".!?") it.trim() else it.trim() + "." }
        throw UserError(Texts.get(R.string.error_password_weak, sentences.ifEmpty { Texts.get(R.string.password_add_words) }))
    }
}
