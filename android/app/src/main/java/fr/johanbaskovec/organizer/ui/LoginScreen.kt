package fr.johanbaskovec.organizer.ui

import android.content.ClipData
import android.content.ClipDescription
import android.os.PersistableBundle
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import fr.johanbaskovec.organizer.R
import kotlinx.coroutines.launch

/** Before the account is open: log in, create an account, or reset a forgotten password. */
@Composable
fun LoginScreen(model: MainViewModel) {
    val state by model.login.collectAsStateWithLifecycle()
    val notice by model.account.loggedOutNotice.collectAsStateWithLifecycle()
    if (state.screen != AuthScreen.LOGIN) BackHandler { model.showAuth(AuthScreen.LOGIN) }
    when (state.screen) {
        AuthScreen.LOGIN -> LoginForm(state, notice, model::login, model::showAuth)
        AuthScreen.REGISTER -> RegisterForm(state, model::register) { model.showAuth(AuthScreen.LOGIN) }
        AuthScreen.RECOVER -> RecoverForm(state, model::recover) { model.showAuth(AuthScreen.LOGIN) }
    }
}

@Composable
private fun AuthPage(title: String, content: @Composable ColumnScope.() -> Unit) {
    SecureWindowEffect()
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Text(title, style = MaterialTheme.typography.headlineLarge)
        content()
    }
}

@Composable
private fun Hint(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun UsernameField(value: String, onChange: (String) -> Unit, enabled: Boolean) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth().semantics { contentType = ContentType.Username },
    label = { Text(stringResource(R.string.username)) }, singleLine = true, enabled = enabled,
    keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Next),
)

@Composable
private fun PasswordField(
    value: String, onChange: (String) -> Unit, label: String, enabled: Boolean, new: Boolean, onDone: (() -> Unit)?,
) = OutlinedTextField(
    value, onChange,
    Modifier.fillMaxWidth().semantics { contentType = if (new) ContentType.NewPassword else ContentType.Password },
    label = { Text(label) }, singleLine = true, enabled = enabled,
    visualTransformation = PasswordVisualTransformation(),
    // Without onDone, another field follows: Enter goes to it.
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = if (onDone != null) ImeAction.Go else ImeAction.Next),
    keyboardActions = KeyboardActions(onGo = { onDone?.invoke() }),
)

/** Logged in: a new password, with the current one. Then [close] goes back to the app. */
@Composable
fun ChangePasswordScreen(state: PasswordChange, onChange: (String, String, String) -> Unit, close: () -> Unit) {
    SecureWindowEffect()
    // Not saved: passwords must not be written anywhere.
    var current by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val editing = state as? PasswordChange.Editing
    val busy = editing?.busy == true
    BackHandler(enabled = !busy, onBack = close)
    val submit = { onChange(current, password, again) }
    AuthPage(stringResource(R.string.change_password)) {
        if (editing == null) {
            Text(stringResource(R.string.password_changed))
            Hint(stringResource(R.string.change_password_explained))
            Button(close, Modifier.fillMaxWidth()) { Text(stringResource(R.string.close)) }
            return@AuthPage
        }
        Hint(stringResource(R.string.change_password_explained))
        PasswordField(current, { current = it }, stringResource(R.string.current_password), !busy, new = false, null)
        PasswordField(password, { password = it }, stringResource(R.string.new_password), !busy, new = true, null)
        PasswordField(again, { again = it }, stringResource(R.string.confirm_new_password), !busy, new = true, submit)
        Hint(stringResource(R.string.password_rules))
        Error(editing.error)
        Button(submit, Modifier.fillMaxWidth(), enabled = !busy) {
            Text(stringResource(if (busy) R.string.changing_password else R.string.change))
        }
        TextButton(close, enabled = !busy) { Text(stringResource(R.string.back)) }
    }
}

@Composable
private fun Error(text: String) {
    if (text.isNotEmpty()) Text(text, color = MaterialTheme.colorScheme.error)
}

@Composable
fun LoginForm(state: LoginState, notice: String, onLogin: (String, String) -> Unit, onShow: (AuthScreen) -> Unit = {}) {
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") } // not saved: it must not be written anywhere
    val submit = { onLogin(username, password) }
    AuthPage(stringResource(R.string.app_name)) {
        UsernameField(username, { username = it }, !state.busy)
        PasswordField(password, { password = it }, stringResource(R.string.password), !state.busy, new = false, submit)
        Error(state.error.ifEmpty { notice })
        Button(submit, Modifier.fillMaxWidth(), enabled = !state.busy) {
            Text(stringResource(if (state.busy) R.string.logging_in else R.string.log_in))
        }
        Hint(stringResource(R.string.e2ee_hint))
        OutlinedButton({ onShow(AuthScreen.REGISTER) }, Modifier.fillMaxWidth(), enabled = !state.busy) {
            Text(stringResource(R.string.have_invitation))
        }
        TextButton({ onShow(AuthScreen.RECOVER) }, enabled = !state.busy) { Text(stringResource(R.string.forgot_password)) }
    }
}

@Composable
fun RegisterForm(state: LoginState, onRegister: (String, String, String, String) -> Unit, onBack: () -> Unit) {
    var invitation by remember { mutableStateOf("") }
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val submit = { onRegister(invitation, username, password, again) }
    AuthPage(stringResource(R.string.create_account)) {
        // Can stay empty for a server's very first account: the server decides.
        OutlinedTextField(
            invitation, { invitation = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.invitation_code)) },
            singleLine = true, enabled = !state.busy,
            keyboardOptions = KeyboardOptions(
                KeyboardCapitalization.Characters, autoCorrectEnabled = false,
                keyboardType = KeyboardType.Password, imeAction = ImeAction.Next,
            ),
        )
        Hint(stringResource(R.string.invitation_code_hint))
        UsernameField(username, { username = it }, !state.busy)
        Hint(stringResource(R.string.username_rules))
        PasswordField(password, { password = it }, stringResource(R.string.password), !state.busy, new = true, null)
        PasswordField(again, { again = it }, stringResource(R.string.confirm_password), !state.busy, new = true, submit)
        Hint(stringResource(R.string.password_rules))
        Error(state.error)
        Button(submit, Modifier.fillMaxWidth(), enabled = !state.busy) {
            Text(stringResource(if (state.busy) R.string.creating_account else R.string.create_account))
        }
        Hint(stringResource(R.string.e2ee_hint))
        TextButton(onBack, enabled = !state.busy) { Text(stringResource(R.string.have_account)) }
    }
}

@Composable
fun RecoverForm(state: LoginState, onRecover: (String, String, String, String) -> Unit, onBack: () -> Unit) {
    var username by rememberSaveable { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val submit = { onRecover(username, key, password, again) }
    AuthPage(stringResource(R.string.reset_password)) {
        Hint(stringResource(R.string.recovery_key_where))
        UsernameField(username, { username = it }, !state.busy)
        OutlinedTextField(
            key, { key = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.recovery_key)) },
            singleLine = true, enabled = !state.busy,
            keyboardOptions = KeyboardOptions(
                KeyboardCapitalization.Characters, autoCorrectEnabled = false,
                keyboardType = KeyboardType.Password, imeAction = ImeAction.Next,
            ),
        )
        PasswordField(password, { password = it }, stringResource(R.string.new_password), !state.busy, new = true, null)
        PasswordField(again, { again = it }, stringResource(R.string.confirm_new_password), !state.busy, new = true, submit)
        Hint(stringResource(R.string.password_rules))
        Error(state.error)
        Button(submit, Modifier.fillMaxWidth(), enabled = !state.busy) {
            Text(stringResource(if (state.busy) R.string.resetting else R.string.set_new_password))
        }
        Hint(stringResource(R.string.recover_logs_out))
        TextButton(onBack, enabled = !state.busy) { Text(stringResource(R.string.back)) }
    }
}

/** Right after creating the account, once: the only way back in after a forgotten password. */
@Composable
fun RecoveryKeyScreen(key: String, onSaved: () -> Unit) {
    var saved by rememberSaveable { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    BackHandler {} // it won't be shown again: leaving is only by "Continue"
    // The key opens everything: not in screenshots, screen recordings or the list of recent apps.
    SecureWindowEffect()
    AuthPage(stringResource(R.string.your_recovery_key)) {
        Text(stringResource(R.string.recovery_key_explained))
        SelectionContainer {
            Text(key, style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace)
        }
        OutlinedButton({
            scope.launch {
                clipboard.setClipEntry(ClipEntry(recoveryKeyClip(key)))
                copied = true
            }
        }) { Text(stringResource(if (copied) R.string.copied else R.string.copy)) }
        Hint(stringResource(R.string.recovery_key_store))
        Row(
            Modifier.fillMaxWidth().toggleable(saved, role = Role.Checkbox) { saved = it },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(saved, null)
            Text(stringResource(R.string.recovery_key_saved))
        }
        Button(onSaved, Modifier.fillMaxWidth(), enabled = saved) { Text(stringResource(R.string.continue_)) }
    }
}

private val secureWindows = java.util.WeakHashMap<android.view.Window, Int>()

/** Keeps FLAG_SECURE set while at least one sensitive screen or dialog is shown on this window. */
@Composable
internal fun SecureWindowEffect() {
    val window = LocalActivity.current?.window
    DisposableEffect(window) {
        if (window != null) {
            val count = (secureWindows[window] ?: 0) + 1
            secureWindows[window] = count
            if (count == 1) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            if (window != null) {
                val count = (secureWindows[window] ?: 1) - 1
                if (count <= 0) {
                    secureWindows.remove(window)
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    secureWindows[window] = count
                }
            }
        }
    }
}

/** For the clipboard, marked as sensitive: Android 13+ then hides it in its preview of what was copied, and keyboards may leave it out of their history. */
internal fun recoveryKeyClip(key: String): ClipData = ClipData.newPlainText("", key).apply {
    description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
}
