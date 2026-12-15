package fr.johanbaskovec.organizer.data

import fr.johanbaskovec.organizer.BuildConfig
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
    private val cookieName: String = BuildConfig.COOKIE_NAME,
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

    fun updateNote(id: String, data: String, version: Long, token: String): Reply =
        call("PUT", "/notes/$id", json.encodeToString(UpdatedNote(data, version)), token)

    fun deleteNote(id: String, version: Long, token: String): Reply =
        call("DELETE", "/notes/$id?version=$version", null, token)

    @Serializable
    private data class NewNote(val id: String, val data: String)

    @Serializable
    private data class UpdatedNote(val data: String, val version: Long)

    /** Returns the answer's body, and the session token if the server set one. */
    private fun post(path: String, body: String, token: String?): Pair<String, String?> {
        val reply = call("POST", path, body, token)
        if (reply.ok) return reply.body to reply.token
        throw UserError(errorMessage(reply))
    }

    fun errorMessage(reply: Reply): String = runCatching { json.decodeFromString<ErrorReply>(reply.body).error }
        .getOrDefault("The server answered with an error (${reply.code}).")

    private fun call(method: String, path: String, body: String?, token: String?, headers: Map<String, String> = emptyMap()): Reply {
        val request = Request.Builder().url("$baseUrl/api$path")
            .method(method, body?.toRequestBody("application/json".toMediaType()))
            .apply { if (token != null) header("Cookie", "$cookieName=$token") }
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val text = response.body.string()
                if (response.code == 401) {
                    val message = runCatching { json.decodeFromString<ErrorReply>(text).error }.getOrDefault("Please log in.")
                    throw AuthRequired(message)
                }
                return Reply(response.code, text, response.header("ETag"), sessionToken(response))
            }
        } catch (_: IOException) {
            throw OfflineError()
        }
    }

    private fun sessionToken(response: Response): String? =
        response.headers.values("Set-Cookie")
            .firstOrNull { it.startsWith("$cookieName=") }?.substringAfter("=")?.substringBefore(";")
}
