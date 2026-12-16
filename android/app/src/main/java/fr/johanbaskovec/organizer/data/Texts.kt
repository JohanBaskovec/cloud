package fr.johanbaskovec.organizer.data

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import fr.johanbaskovec.organizer.R
import java.util.Locale

/**
 * The app's texts, for the code outside the screens (errors, reminders, dates),
 * in the same language as the screens: English, or French if the phone (or the
 * app's own setting) is in French.
 */
object Texts {
    @Volatile private var resources: Resources? = null

    /**
     * Called when the app starts and when its language changes. Also makes the
     * dates follow the texts: written in the app's language, so a phone in
     * German shows "Monday" next to "Today", not "Montag". The region (first
     * day of the week, 24-hour clock) stays the phone's.
     */
    fun use(resources: Resources) {
        this.resources = resources
        Locale.setDefault(appLocale(resources))
    }

    /**
     * The screens in the app's language, also the parts that come with Android
     * and its libraries (date picker, clock, "Copy"/"Paste"…): a phone in German
     * would otherwise show them in German around English texts.
     */
    fun wrap(context: Context): Context {
        val locale = appLocale(context.resources)
        if (context.resources.configuration.locales[0] == locale) return context
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        return context.createConfigurationContext(config)
    }

    private fun appLocale(resources: Resources): Locale {
        val language = resources.getString(R.string.language)
        val phone = resources.configuration.locales[0]
        return if (phone.language == language) phone else Locale.Builder().setLanguage(language).setRegion(phone.country).build()
    }

    fun get(@StringRes id: Int, vararg args: Any): String = res().getString(id, *args)
    fun plural(@PluralsRes id: Int, count: Int, vararg args: Any): String = res().getQuantityString(id, count, *args)

    /** The language the texts are in: "en" or "fr". */
    val language: String get() = res().getString(R.string.language)

    private fun res() = resources ?: error("Texts.use() wasn't called")
}
