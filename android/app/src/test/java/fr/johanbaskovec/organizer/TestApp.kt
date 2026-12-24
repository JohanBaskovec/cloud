package fr.johanbaskovec.organizer

import androidx.work.testing.WorkManagerTestInitHelper
import fr.johanbaskovec.organizer.data.Account
import fr.johanbaskovec.organizer.data.Api
import fr.johanbaskovec.organizer.data.CalendarRepository
import fr.johanbaskovec.organizer.data.LocalDb
import fr.johanbaskovec.organizer.data.NotesRepository
import fr.johanbaskovec.organizer.data.Session
import fr.johanbaskovec.organizer.data.SessionStore
import fr.johanbaskovec.organizer.data.ShoppingRepository
import fr.johanbaskovec.organizer.data.TodoRepository
import fr.johanbaskovec.organizer.data.Vault
import okhttp3.OkHttpClient
import java.io.IOException

/** The tests' computer has no Android Keystore. */
object PlainVault : Vault {
    override fun seal(plain: ByteArray) = plain
    override fun open(sealed: ByteArray) = sealed
}

/** Set by e2e/test_android.py: local servers (one accounts database); SyncTest makes the account. */
val serverUrl: String? = System.getenv("TODO_URL")
val calendarUrl: String? = System.getenv("CALENDAR_URL")
val notesUrl: String? = System.getenv("NOTES_URL")
/** The session cookie's name: e2e/test_android.py uses the dev one, which the dev nginx lets through. */
val cookieName: String = System.getenv("COOKIE_NAME") ?: BuildConfig.COOKIE_NAME

fun testApi(url: String, http: OkHttpClient = OkHttpClient()) = Api(url, http, cookieName)

class TestApp : App() {
    companion object {
        /** Start already logged in, without a server. Set it before the app starts (@BeforeClass). */
        var loggedInAs: Session? = null
    }

    @Volatile var offline = false
    val http = OkHttpClient.Builder().addInterceptor { chain ->
        if (offline) throw IOException("airplane mode") else chain.proceed(chain.request())
    }.build()

    private fun api(url: String?) = testApi(url ?: "http://localhost:1", http)
    override val account by lazy { Account(api(serverUrl), SessionStore(this, PlainVault)) }
    override val repository by lazy { TodoRepository(LocalDb(this), api(serverUrl), account, onChange = ::todosChanged) }
    override val shopping by lazy { ShoppingRepository(LocalDb(this, "shopping.db"), api(serverUrl), account, onChange = ::shoppingChanged) }
    override val calendar by lazy { CalendarRepository(LocalDb(this, "calendar.db"), api(calendarUrl), account, onChange = ::eventsChanged) }
    override val notes by lazy { NotesRepository(LocalDb(this, "notes.db"), api(notesUrl), account, onChange = ::notesChanged) }

    override fun onCreate() {
        WorkManagerTestInitHelper.initializeTestWorkManager(this)
        loggedInAs?.let { SessionStore(this, PlainVault).save(it) }
        super.onCreate()
    }
}
