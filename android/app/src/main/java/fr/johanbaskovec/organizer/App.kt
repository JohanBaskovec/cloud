package fr.johanbaskovec.organizer

import android.app.Application
import android.content.res.Configuration
import fr.johanbaskovec.organizer.data.Account
import fr.johanbaskovec.organizer.data.Api
import fr.johanbaskovec.organizer.data.CalendarRepository
import fr.johanbaskovec.organizer.data.KeystoreVault
import fr.johanbaskovec.organizer.data.LocalDb
import fr.johanbaskovec.organizer.data.NotesRepository
import fr.johanbaskovec.organizer.data.SessionStore
import fr.johanbaskovec.organizer.data.ShoppingRepository
import fr.johanbaskovec.organizer.data.Texts
import fr.johanbaskovec.organizer.data.TodoRepository
import fr.johanbaskovec.organizer.reminders.Reminders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Holds the parts shared by the screens, the reminders and the background sync. */
open class App : Application() {
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Texts.use(resources) // the language may have changed
    }

    /** For work that must finish even if the screen that started it closes. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val reminders by lazy { Reminders(this) }

    /** One login for the three apps; each has its own server and its own database on the phone. */
    private val httpClient by lazy { Api.defaultClient() }
    open val account by lazy { Account(Api(BuildConfig.TODO_URL, httpClient), SessionStore(this, KeystoreVault())) }
    open val repository by lazy { TodoRepository(LocalDb(this), Api(BuildConfig.TODO_URL, httpClient), account, onChange = ::todosChanged) }
    open val shopping by lazy { ShoppingRepository(LocalDb(this, "shopping.db"), Api(BuildConfig.TODO_URL, httpClient), account, onChange = ::shoppingChanged) }
    open val calendar by lazy {
        CalendarRepository(LocalDb(this, "calendar.db"), Api(BuildConfig.CALENDAR_URL, httpClient), account, onChange = ::eventsChanged)
    }
    open val notes: NotesRepository by lazy { NotesRepository(LocalDb(this, "notes.db"), Api(BuildConfig.NOTES_URL, httpClient), account, onChange = ::notesChanged) }

    /** Edits that must be saved in the order they were made (typing in a note), one after the other. */
    private val serial = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    fun inOrder(edit: suspend () -> Unit) {
        serial.trySend(edit)
    }

    private val soon = HashMap<String, Job>()

    /** Sync soon: [delayMs] batches quick successive edits. Also later in the background, if the app closes first. */
    private fun syncSoon(name: String, delayMs: Long, sync: suspend () -> Boolean) {
        SyncWorker.syncSoon(this)
        synchronized(soon) {
            soon[name]?.cancel()
            soon[name] = scope.launch {
                delay(delayMs)
                scope.launch { sync() } // a newer edit must not cancel a sync under way
            }
        }
    }

    protected suspend fun todosChanged(edited: Boolean) {
        if (edited) syncSoon("todos", 300) { repository.sync() }
        updateReminders()
    }

    protected fun shoppingChanged(edited: Boolean) {
        if (edited) syncSoon("shopping", 300) { shopping.sync() }
    }

    protected suspend fun eventsChanged(edited: Boolean) {
        if (edited) syncSoon("calendar", 300) { calendar.sync() }
        updateReminders()
    }

    protected fun notesChanged(): Unit = syncSoon("notes", 800) { notes.sync() }

    suspend fun updateReminders() = reminders.update(repository, calendar)

    /**
     * Everything, as when the app is opened, and after a new password, what's
     * still encrypted with the previous key. Returns false if something should
     * be tried again later.
     */
    suspend fun syncAll(): Boolean = syncEach() && account.finishKeyChange(::syncEach)

    private suspend fun syncEach(): Boolean {
        val results = listOf(repository.sync(), shopping.sync(), calendar.sync(), notes.sync())
        return results.all { it }
    }

    override fun onCreate() {
        super.onCreate()
        Texts.use(resources)
        // All four now, so that logging in or out reaches each one's copy.
        listOf(repository, shopping, calendar, notes)
        account.onChange = ::updateReminders
        SyncWorker.schedulePeriodic(this)
        scope.launch { for (edit in serial) runCatching { edit() } }
        scope.launch { updateReminders() }
    }
}
