package fr.johanbaskovec.organizer.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import fr.johanbaskovec.organizer.reminders.Reminders
import kotlinx.coroutines.delay
import java.time.LocalDate
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model: MainViewModel by viewModels()

    /** The question was asked with the banner's button, not by saving a reminder. */
    private var fromBanner = false

    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        model.refreshPermission()
        // Refused before: Android doesn't ask again, only its settings can change it. Someone who
        // just saved a reminder isn't sent there: the banner stays, with its button.
        if (!granted && fromBanner && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) openSettings()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) openFrom(intent)
        // While the app is on screen: sync when it's opened, then every minute.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.refreshPermission()
                model.repository.open()
                model.calendar.open()
                model.notes.open()
                while (true) {
                    model.sync()
                    delay(60_000)
                }
            }
        }
        setContent {
            OrganizerTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    val data by model.repository.data.collectAsStateWithLifecycle()
                    val session by model.account.session.collectAsStateWithLifecycle()
                    when {
                        !data.loaded -> Unit // a few milliseconds
                        session == null -> LoginScreen(model)
                        else -> MainScreen(model, data, session!!.username, ::allowNotifications)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFrom(intent)
    }

    /** A reminder was tapped: open its list, or the event's day. */
    private fun openFrom(intent: Intent) {
        val data = intent.data?.takeIf { intent.action == Intent.ACTION_VIEW } ?: return
        val target = data.schemeSpecificPart ?: return
        if (data.scheme == Reminders.DAY_SCHEME) {
            runCatching { LocalDate.parse(target) }.getOrNull()?.let { model.day.value = it }
            model.openTab(Tab.CALENDAR)
        } else {
            model.openList(target)
            model.openTab(Tab.TODOS)
        }
    }

    private fun allowNotifications(banner: Boolean) {
        fromBanner = banner
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            askPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (banner && !model.notificationsAllowed.value) {
            openSettings()
        }
    }

    private fun openSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        } catch (_: ActivityNotFoundException) {
            // No such page on this device: the banner stays.
        }
    }
}
