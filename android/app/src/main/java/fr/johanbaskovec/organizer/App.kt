package fr.johanbaskovec.organizer

import android.app.Application
import fr.johanbaskovec.organizer.data.Api
import fr.johanbaskovec.organizer.data.KeystoreVault
import fr.johanbaskovec.organizer.data.LocalDb
import fr.johanbaskovec.organizer.data.SessionStore
import fr.johanbaskovec.organizer.data.TodoRepository
import fr.johanbaskovec.organizer.reminders.Reminders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Holds the parts shared by the screens, the reminders and the background sync. */
open class App : Application() {
    /** For work that must finish even if the screen that started it closes. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val reminders by lazy { Reminders(this) }
    open val repository by lazy {
        TodoRepository(LocalDb(this), Api(BuildConfig.TODO_URL), SessionStore(this, KeystoreVault()), onChange = ::todosChanged)
    }

    private var soon: Job? = null

    protected suspend fun todosChanged(edited: Boolean) {
        if (edited) {
            SyncWorker.syncSoon(this)
            soon?.cancel()
            soon = scope.launch {
                delay(300) // batch quick successive edits
                scope.launch { repository.sync() } // a newer edit must not cancel a sync under way
            }
        }
        reminders.update(repository)
    }

    override fun onCreate() {
        super.onCreate()
        SyncWorker.schedulePeriodic(this)
        scope.launch { reminders.update(repository) }
    }
}
