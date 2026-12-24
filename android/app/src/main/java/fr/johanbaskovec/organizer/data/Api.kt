package fr.johanbaskovec.organizer.data

import fr.johanbaskovec.organizer.BuildConfig
import fr.johanbaskovec.organizer.R
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** The server can't be reached. */
class OfflineError : Exception(Texts.get(R.string.error_offline))

/** Not logged in (any more). */
open class AuthRequired(message: String) : Exception(message)

/** The connection was lost while changing the password: changed or not, this phone can't tell which key to use. */
class PasswordChangeUnsure : AuthRequired(Texts.get(R.string.error_password_change_unsure))

/** The servers' JSON API. Calls block: use them off the main thread. */
class Api(
    private val baseUrl: String,
    private val client: OkHttpClient = defaultClient(),
    private val cookieName: String = BuildConfig.COOKIE_NAME,
) {
    @Serializable
    private data class Prelogin(val username: String)

    @Serializable
    private data class LoginKeys(
        val salt: String,
        val kdf: String,
        /** The server takes a new data key with a new password (older ones don't say it). */
        @SerialName("key_change") val keyChange: Boolean = false,
    )

    @Serializable
    private data class Login(val username: String, @SerialName("auth_key") val authKey: String, val device: String? = null)

    @Serializable
    private data class Me(
        val id: Long,
        val username: String,
        @SerialName("wrapped_key") val wrappedKey: String,
        val admin: Boolean? = null,
        /** This phone's token for the account (servers before it don't send one). */
        val device: String? = null,
        /** After a new data key, until everything is encrypted again: the previous ones, locked by it. */
        @SerialName("old_keys") val oldKeys: String? = null,
    )

    @Serializable
    private data class ErrorReply(val error: String)

    @Serializable
    private data class Register(
        val username: String,
        val salt: String,
        val kdf: String,
        @SerialName("auth_key") val authKey: String,
        @SerialName("wrapped_key") val wrappedKey: String,
        @SerialName("recovery_auth") val recoveryAuth: String,
        @SerialName("recovery_wrapped_key") val recoveryWrappedKey: String,
        val invitation: String?,
    )

    /** A code to give to someone, so they can create an account; [expiresAt] in unix seconds. */
    @Serializable
    data class Invitation(val code: String, @SerialName("expires_at") val expiresAt: Long)

    @Serializable
    private data class RecoverStart(val username: String, @SerialName("recovery_auth") val recoveryAuth: String)

    @Serializable
    private data class RecoveryLocked(
        @SerialName("recovery_wrapped_key") val recoveryWrappedKey: String,
        @SerialName("key_change") val keyChange: Boolean = false,
        @SerialName("old_keys") val oldKeys: String? = null,
    )

    @Serializable
    private data class RecoverFinish(
        val username: String,
        @SerialName("recovery_auth") val recoveryAuth: String,
        val salt: String,
        val kdf: String,
        @SerialName("auth_key") val authKey: String,
        @SerialName("wrapped_key") val wrappedKey: String,
        @SerialName("new_recovery_auth") val newRecoveryAuth: String? = null,
        @SerialName("new_recovery_wrapped_key") val newRecoveryWrappedKey: String? = null,
        @SerialName("old_keys") val oldKeys: String? = null,
    )

    @Serializable
    private data class ChangePassword(
        @SerialName("auth_key") val authKey: String,
        val salt: String,
        val kdf: String,
        @SerialName("new_auth_key") val newAuthKey: String,
        @SerialName("wrapped_key") val wrappedKey: String,
        @SerialName("recovery_auth") val recoveryAuth: String? = null,
        @SerialName("recovery_wrapped_key") val recoveryWrappedKey: String? = null,
        @SerialName("old_keys") val oldKeys: String? = null,
        /** This phone takes a new session: a copy of its token, stolen before, stops working. Older servers ignore it. */
        @SerialName("new_session") val newSession: Boolean = true,
    )

    /**
     * After [changePassword]: this phone's new token for the account; the
     * session to go on with, if it changed (a new session token, a new data
     * key); with a new data key, the new recovery key.
     */
    class PasswordChanged(val device: String?, val session: Session? = null, val recoveryKey: String? = null)

    @Serializable
    private data class KeysDone(@SerialName("old_keys") val oldKeys: String)

    /**
     * The password never leaves the phone: only a key derived from it does.
     * Takes a few seconds. [device]: this phone's token for the account, if it
     * logged into it before ([Session.device]).
     */
    fun login(username: String, password: String, device: String? = null): Session {
        val keys = json.decodeFromString<LoginKeys>(post("/prelogin", json.encodeToString(Prelogin(username)), null).first)
        val derived = E2ee.passwordKeys(password, keys.salt, keys.kdf)
        return try {
            val (body, token) = post("/login", json.encodeToString(Login(username, derived.authKey, device)), null)
            session(body, token, derived.unlockKey)
        } finally {
            derived.unlockKey.fill(0)
        }
    }

    /**
     * A new account, with a new data key, with the [invitation] an
     * administrator gave (a server's first account needs none). Returns the
     * session and the recovery key, to show once.
     */
    fun register(username: String, password: String, invitation: String?): Pair<Session, String> {
        val salt = E2ee.newSalt()
        val derived = E2ee.passwordKeys(password, salt, E2ee.KDF)
        val dataKey = E2ee.newDataKey()
        val recovery = E2ee.newRecoveryKey()
        val recoveryKeys = E2ee.recoveryKeys(recovery.bytes)
        return try {
            val request = Register(
                username, salt, E2ee.KDF, derived.authKey, E2ee.wrapDataKey(derived.unlockKey, dataKey),
                recoveryKeys.authKey, E2ee.wrapDataKey(recoveryKeys.unlockKey, dataKey), invitation?.takeIf { it.isNotBlank() },
            )
            val (body, token) = post("/register", json.encodeToString(request), null)
            session(body, token, derived.unlockKey) to recovery.text
        } finally {
            derived.unlockKey.fill(0)
            dataKey.fill(0)
            recovery.bytes.fill(0)
            recoveryKeys.unlockKey.fill(0)
        }
    }

    /**
     * Forgotten password: the recovery key opens the previous data key, then
     * generates a new data key and a new recovery key (refusing if the server
     * doesn't advertise `key_change`), locking the previous keys under the new
     * one until everything is encrypted again ([Account.finishKeyChange]). Logs
     * out the other devices and returns the session and the new recovery key.
     */
    fun recover(username: String, recoveryKey: String, newPassword: String): Pair<Session, String> {
        val bytes = E2ee.parseRecoveryKey(recoveryKey) ?: throw UserError(Texts.get(R.string.error_not_a_recovery_key))
        val recovery = E2ee.recoveryKeys(bytes)
        var oldDataKey: ByteArray? = null
        var priorOldKeys: List<ByteArray> = emptyList()
        var newDataKey: ByteArray? = null
        var newRecovery: E2ee.RecoveryKey? = null
        var newRecoveryKeys: E2ee.PasswordKeys? = null
        var derived: E2ee.PasswordKeys? = null
        return try {
            val locked = json.decodeFromString<RecoveryLocked>(
                post("/recover/start", json.encodeToString(RecoverStart(username, recovery.authKey)), null).first)
            if (!locked.keyChange) throw UserError(Texts.get(R.string.error_no_key_change))
            oldDataKey = E2ee.unwrapDataKey(recovery.unlockKey, locked.recoveryWrappedKey)
            priorOldKeys = locked.oldKeys?.let { runCatching { E2ee.unlockOldKeys(oldDataKey, it) }.getOrNull() } ?: emptyList()
            val salt = E2ee.newSalt()
            derived = E2ee.passwordKeys(newPassword, salt, E2ee.KDF)
            newDataKey = E2ee.newDataKey()
            newRecovery = E2ee.newRecoveryKey()
            newRecoveryKeys = E2ee.recoveryKeys(newRecovery.bytes)
            val allOldKeys = listOf(oldDataKey) + priorOldKeys
            val lockedOld = E2ee.lockOldKeys(newDataKey, allOldKeys)
            val request = RecoverFinish(
                username, recovery.authKey, salt, E2ee.KDF, derived.authKey,
                E2ee.wrapDataKey(derived.unlockKey, newDataKey),
                newRecoveryKeys.authKey, E2ee.wrapDataKey(newRecoveryKeys.unlockKey, newDataKey), lockedOld,
            )
            val (body, token) = post("/recover/finish", json.encodeToString(request), null)
            session(body, token, derived.unlockKey) to newRecovery.text
        } finally {
            bytes.fill(0)
            recovery.unlockKey.fill(0)
            oldDataKey?.fill(0)
            priorOldKeys.forEach { it.fill(0) }
            newDataKey?.fill(0)
            newRecovery?.bytes?.fill(0)
            newRecoveryKeys?.unlockKey?.fill(0)
            derived?.unlockKey?.fill(0)
        }
    }

    /**
     * A new password, for [session]'s user, who proves they know the [current]
     * one, with a new data key, locked by the new password and a new recovery
     * key; the previous keys go along, locked by the new one, until everything
     * is encrypted again ([Account.finishKeyChange]). Refuses to proceed if the
     * server doesn't advertise `key_change`, so a compromised server can't
     * silently prevent key rotation. This phone stays logged in, with a new
     * session token if the server gives one; the other devices are logged out.
     */
    fun changePassword(session: Session, current: String, newPassword: String): PasswordChanged {
        val keys = json.decodeFromString<LoginKeys>(post("/prelogin", json.encodeToString(Prelogin(session.username)), null).first)
        if (!keys.keyChange) throw UserError(Texts.get(R.string.error_no_key_change))
        val old = E2ee.passwordKeys(current, keys.salt, keys.kdf)
        val salt = E2ee.newSalt()
        val derived = E2ee.passwordKeys(newPassword, salt, E2ee.KDF)
        val dataKey = E2ee.newDataKey()
        val recovery = E2ee.newRecoveryKey()
        val recoveryKeys = E2ee.recoveryKeys(recovery.bytes)
        return try {
            val oldKeys = listOf(session.dataKey) + session.oldKeys
            val locked = E2ee.lockOldKeys(dataKey, oldKeys)
            val request = ChangePassword(
                old.authKey, salt, E2ee.KDF, derived.authKey, E2ee.wrapDataKey(derived.unlockKey, dataKey),
                recoveryKeys.authKey, E2ee.wrapDataKey(recoveryKeys.unlockKey, dataKey), locked,
            )
            val (body, token) = try {
                post("/password", json.encodeToString(request), session.token)
            } catch (_: OfflineError) {
                throw PasswordChangeUnsure() // logging in again answers
            }
            val me = json.decodeFromString<Me>(body)
            val now = Session(session.userId, session.username, token ?: session.token, dataKey, oldKeys, locked, admin = session.admin, device = me.device)
            PasswordChanged(me.device, now, recovery.text)
        } finally {
            old.unlockKey.fill(0)
            derived.unlockKey.fill(0)
            recovery.bytes.fill(0)
            recoveryKeys.unlockKey.fill(0)
        }
    }

    /** Everything is encrypted with the new data key: the server can forget the previous ones ([locked]). */
    fun keysDone(locked: String, token: String) {
        post("/keys/done", json.encodeToString(KeysDone(locked)), token)
    }

    private fun session(body: String, token: String?, unlockKey: ByteArray): Session {
        val me = json.decodeFromString<Me>(body)
        val dataKey = E2ee.unwrapDataKey(unlockKey, me.wrappedKey)
        // Not locked by this data key: not the previous keys, nothing to do with them.
        val oldKeys = me.oldKeys?.let { runCatching { E2ee.unlockOldKeys(dataKey, it) }.getOrNull() }
        return Session(
            userId = me.id,
            username = me.username,
            token = token ?: throw UserError(Texts.get(R.string.error_no_session)),
            dataKey = dataKey,
            oldKeys = oldKeys ?: emptyList(),
            lockedOldKeys = me.oldKeys.takeIf { oldKeys != null },
            admin = me.admin,
            device = me.device,
        )
    }

    /** For an administrator: a new invitation. Others get a [UserError]. */
    fun createInvitation(token: String): Invitation = json.decodeFromString(post("/invitations", "{}", token).first)

    fun logout(token: String) {
        post("/logout", "{}", token)
    }

    fun sync(request: SyncRequest, token: String): SyncReply =
        json.decodeFromString(post("/sync", json.encodeToString(request), token).first)

    fun shoppingSync(request: ShoppingSyncRequest, token: String): ShoppingSyncReply =
        json.decodeFromString(post("/shopping/sync", json.encodeToString(request), token).first)

    fun shoppingTokenStatus(token: String): ShoppingTokenStatus {
        val reply = call("GET", "/shopping/token", null, token)
        if (!reply.ok) throw UserError(errorMessage(reply))
        return json.decodeFromString(reply.body)
    }

    fun createShoppingToken(token: String): ShoppingTokenCreated =
        json.decodeFromString(post("/shopping/token", "{}", token).first)

    fun deleteShoppingToken(token: String) {
        val reply = call("DELETE", "/shopping/token", null, token)
        if (!reply.ok) throw UserError(errorMessage(reply))
    }

    /** The calendar's sync (on the calendar's server). */
    fun calendarSync(request: CalendarSyncRequest, token: String): CalendarSyncReply =
        json.decodeFromString(post("/sync", json.encodeToString(request), token).first)

    /** The server's answer, whatever its status; 401 and network errors still throw. */
    class Reply(val code: Int, val body: String, val etag: String? = null, val token: String? = null) {
        val ok get() = code in 200..299
    }

    /** Notes (on the notes' server): REST, with versions. */
    fun notes(token: String, ifNoneMatch: String?): Reply =
        call("GET", "/notes", null, token, ifNoneMatch?.let { mapOf("If-None-Match" to it) } ?: emptyMap())

    fun createNote(id: String, data: String, token: String): Reply =
        call("POST", "/notes", json.encodeToString(NewNote(id, data)), token)

    /** [sameNote]: only encrypted again with a new data key, the note keeps its date. */
    fun updateNote(id: String, data: String, version: Long, token: String, sameNote: Boolean = false): Reply =
        call("PUT", "/notes/$id", json.encodeToString(UpdatedNote(data, version, sameNote)), token)

    fun deleteNote(id: String, version: Long, token: String): Reply =
        call("DELETE", "/notes/$id?version=$version", null, token)

    @Serializable
    private data class NewNote(val id: String, val data: String)

    @Serializable
    private data class UpdatedNote(val data: String, val version: Long, @SerialName("same_note") val sameNote: Boolean = false)

    /** Returns the answer's body, and the session token if the server set one. */
    private fun post(path: String, body: String, token: String?): Pair<String, String?> {
        val reply = try {
            call("POST", path, body, token)
        } catch (e: AuthRequired) {
            if (token != null) throw e
            // Logging in or recovering: a wrong password or recovery key, not an ended session.
            throw UserError(Texts.get(if (path.startsWith("/recover")) R.string.error_wrong_recovery else R.string.error_wrong_login))
        }
        if (reply.ok) return reply.body to reply.token
        throw UserError(errorMessage(reply))
    }

    /** The server's errors are in English: the ones a user can meet, in the app's language. */
    fun errorMessage(reply: Reply): String {
        val text = runCatching { json.decodeFromString<ErrorReply>(reply.body).error }.getOrNull()
        return when {
            reply.code == 409 && text?.contains("taken") == true -> Texts.get(R.string.error_username_taken)
            reply.code == 400 && text?.startsWith("username must be") == true -> Texts.get(R.string.error_username_rules)
            reply.code == 400 && text?.contains("out of date") == true -> Texts.get(R.string.error_app_out_of_date)
            reply.code == 403 && text?.contains("invitation is needed") == true -> Texts.get(R.string.error_invitation_needed)
            reply.code == 403 && text?.contains("invitation is not valid") == true -> Texts.get(R.string.error_invitation_invalid)
            reply.code == 403 && text?.contains("current password") == true -> Texts.get(R.string.error_wrong_current_password)
            reply.code == 403 && text?.contains("administrator") == true -> Texts.get(R.string.error_not_admin)
            reply.code == 429 && text?.contains("new devices") == true -> Texts.get(R.string.error_account_protected)
            reply.code == 429 && text?.contains("failed attempts") == true -> Texts.get(R.string.error_too_many_failures)
            reply.code == 429 -> Texts.get(R.string.error_too_many_requests)
            reply.code >= 500 -> Texts.get(R.string.error_server, reply.code)
            text != null -> text
            else -> Texts.get(R.string.error_server, reply.code)
        }
    }

    private fun call(method: String, path: String, body: String?, token: String?, headers: Map<String, String> = emptyMap()): Reply {
        val request = Request.Builder().url("$baseUrl/api$path")
            .method(method, body?.toRequestBody("application/json".toMediaType()))
            .apply { if (token != null) header("Cookie", "$cookieName=$token") }
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val responseBody = response.body
                val source = responseBody.source()
                source.request(MAX_RESPONSE_BYTES + 1)
                if (source.buffer.size > MAX_RESPONSE_BYTES) throw UserError(Texts.get(R.string.error_server, response.code))
                val text = responseBody.string()
                if (response.code == 401) {
                    // nginx asking for a password (the dev servers' gate, for an address it doesn't let
                    // the app through) isn't the end of the session: logging out wouldn't help.
                    if (response.header("WWW-Authenticate")?.startsWith("Basic") == true) {
                        throw UserError(Texts.get(R.string.error_server, response.code))
                    }
                    throw AuthRequired(Texts.get(R.string.error_logged_out))
                }
                return Reply(response.code, text, response.header("ETag"), sessionToken(response))
            }
        } catch (_: IOException) {
            throw OfflineError()
        }
    }

    private fun sessionToken(response: Response): String? =
        response.headers.values("Set-Cookie")
            .firstOrNull { it.startsWith("$cookieName=") }
            ?.substringAfter("=")?.substringBefore(";")?.trim()?.ifEmpty { null }

    companion object {
        private const val MAX_RESPONSE_BYTES = 16L * 1024 * 1024

        /** Never follows redirects (manual Cookie headers must never leave the configured host). */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .build()
    }
}
