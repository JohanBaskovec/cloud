package fr.johanbaskovec.organizer

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** Syncs while the app is closed: gets reminders set on other devices, and sends edits made offline. */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as App
        app.repository.open()
        app.calendar.open()
        app.notes.open()
        if (app.account.session.value == null) return Result.success()
        val ok = app.syncAll()
        if (app.account.session.value == null && app.account.loggedOutNotice.value.isNotEmpty()) {
            app.reminders.showLoggedOut()
        }
        app.updateReminders()
        return if (ok || runAttemptCount >= 5) Result.success() else Result.retry()
    }

    companion object {
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Every 15 minutes, the most Android allows (it may wait longer to save battery). */
        fun schedulePeriodic(context: Context) {
            val work = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(online).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("sync", ExistingPeriodicWorkPolicy.KEEP, work)
        }

        /** As soon as there's a connection, even if the app is closed by then. */
        fun syncSoon(context: Context) {
            val work = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online)
                .setInitialDelay(3, TimeUnit.SECONDS) // the open app is usually faster; then there's nothing left to do
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            WorkManager.getInstance(context).enqueueUniqueWork("sync-soon", ExistingWorkPolicy.REPLACE, work)
        }
    }
}
