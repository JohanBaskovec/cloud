package fr.johanbaskovec.organizer.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The server can't be reached. */
class OfflineError : Exception("You're offline. Connect to the internet and try again.")

/** Not logged in (any more). */
class AuthRequired(message: String) : Exception(message)

/** The server's JSON API, the same one the website uses. Calls block: use them off the main thread. */
class Api(
    private val baseUrl: String,
    private val client: OkHttpClient = OkHttpClient.Builder().callTimeout(40, TimeUnit.SECONDS).build(),
) {
    @Serializable
    private data class Prelogin(val username: String)

    @Serializable
    private data class LoginKeys(val salt: String, val kdf: String)

    @Serializable
    private data class Login(val username: String, @SerialName("auth_key") val authKey: String)

    @Serializable
    private data class Me(val id: Long, val username: String, @SerialName("wrapped_key") val wrappedKey: String)

    @Serializable
    private data class ErrorReply(val error: String)

    /** The password never leaves the phone: only a key derived from it does. Takes a few seconds. */
    fun login(username: String, password: String): Session {
        val keys = json.decodeFromString<LoginKeys>(post("/prelogin", json.encodeToString(Prelogin(username)), null).first)
        val derived = E2ee.passwordKeys(password, keys.salt, keys.kdf)
        val (body, token) = try {
            post("/login", json.encodeToString(Login(username, derived.authKey)), null)
        } catch (e: AuthRequired) {
            throw UserError(e.message!!)
        }
        val me = json.decodeFromString<Me>(body)
        return Session(
            userId = me.id,
            username = me.username,
            token = token ?: throw UserError("The server didn't start a session."),
            dataKey = E2ee.unwrapDataKey(derived.unlockKey, me.wrappedKey),
        )
    }

    fun logout(token: String) {
        post("/logout", "{}", token)
    }

    fun sync(request: SyncRequest, token: String): SyncReply =
        json.decodeFromString(post("/sync", json.encodeToString(request), token).first)

    /** Returns the answer's body, and the session token if the server set one. */
    private fun post(path: String, body: String, token: String?): Pair<String, String?> {
        val request = Request.Builder().url("$baseUrl/api$path")
            .post(body.toRequestBody("application/json".toMediaType()))
            .apply { if (token != null) header("Cookie", "session=$token") }
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val text = response.body.string()
                if (response.isSuccessful) return text to sessionToken(response)
                val message = runCatching { json.decodeFromString<ErrorReply>(text).error }
                    .getOrDefault("The server answered with an error (${response.code}).")
                throw if (response.code == 401) AuthRequired(message) else UserError(message)
            }
        } catch (_: IOException) {
            throw OfflineError()
        }
    }

    private fun sessionToken(response: Response): String? =
        response.headers.values("Set-Cookie")
            .firstOrNull { it.startsWith("session=") }?.substringAfter("=")?.substringBefore(";")
}
