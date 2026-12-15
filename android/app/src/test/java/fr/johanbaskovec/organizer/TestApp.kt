package fr.johanbaskovec.organizer

import androidx.work.testing.WorkManagerTestInitHelper
import fr.johanbaskovec.organizer.data.Api
import fr.johanbaskovec.organizer.data.LocalDb
import fr.johanbaskovec.organizer.data.Session
import fr.johanbaskovec.organizer.data.SessionStore
import fr.johanbaskovec.organizer.data.TodoRepository
import fr.johanbaskovec.organizer.data.Vault
import okhttp3.OkHttpClient
import java.io.IOException

/** The tests' computer has no Android Keystore. */
object PlainVault : Vault {
    override fun seal(plain: ByteArray) = plain
    override fun open(sealed: ByteArray) = sealed
}

/** Set by e2e/test_android.py: a local server with an account made on the website. */
val serverUrl: String? = System.getenv("TODO_URL")

class TestApp : App() {
    companion object {
        /** Start already logged in, without a server. Set it before the app starts (@BeforeClass). */
        var loggedInAs: Session? = null
    }

    @Volatile var offline = false
    val http = OkHttpClient.Builder().addInterceptor { chain ->
        if (offline) throw IOException("airplane mode") else chain.proceed(chain.request())
    }.build()

    override val repository by lazy {
        TodoRepository(LocalDb(this), Api(serverUrl ?: "http://localhost:1", http), SessionStore(this, PlainVault), onChange = ::todosChanged)
    }

    override fun onCreate() {
        WorkManagerTestInitHelper.initializeTestWorkManager(this)
        loggedInAs?.let { SessionStore(this, PlainVault).save(it) }
        super.onCreate()
    }
}
