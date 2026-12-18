package fr.johanbaskovec.organizer.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The logged-in user: [token] for the server, [dataKey] to read and write
 * their data. [admin], as the server said when logging in: may invite people;
 * kept apart ([SessionStore.admin]), so that it can change without changing
 * the session.
 */
@Serializable
class Session(
    val userId: Long,
    val username: String,
    val token: String,
    val dataKey: ByteArray,
    /**
     * After a new password (and so a new [dataKey]) on any device, until all
     * the data is encrypted again with the new key: the previous keys, to read
     * what isn't yet ([Account.finishKeyChange]).
     */
    val oldKeys: List<ByteArray> = emptyList(),
    /** The same, locked by [dataKey], as the server gave them. */
    val lockedOldKeys: String? = null,
    @Transient val admin: Boolean? = null,
    /** The server's token for this phone in this account, after a login: see [SessionStore.device]. */
    @Transient val device: String? = null,
)

/** Encrypts the session for storage. */
interface Vault {
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
}

/** With a key that never leaves the phone's secure hardware. */
class KeystoreVault : Vault {
    private fun key(): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run { init(spec); generateKey() }
    }

    override fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray {
        require(sealed.size >= IV_BYTES + 16) { "session too short" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, IV_BYTES))
        return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "session"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}

class SessionStore(context: Context, private val vault: Vault, name: String = "session") {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    /** null if logged out, or if the phone lost the key (then the user logs in again). */
    fun load(): Session? {
        val sealed = prefs.getString("session", null) ?: return null
        return runCatching {
            val plain = vault.open(Base64.decode(sealed, Base64.NO_WRAP))
            try {
                json.decodeFromString<Session>(plain.decodeToString())
            } finally {
                plain.fill(0)
            }
        }.getOrNull()
    }

    fun save(session: Session) {
        val plain = json.encodeToString(session).toByteArray()
        try {
            val sealed = vault.seal(plain)
            prefs.edit(commit = true) { putString("session", Base64.encodeToString(sealed, Base64.NO_WRAP)) }
        } finally {
            plain.fill(0)
        }
    }

    /** Logging out keeps the [device] tokens. */
    fun clear() = prefs.edit(commit = true) { remove("session"); remove("admin"); remove("encrypting-again") }

    /**
     * The token the server gave this phone for [username]'s account, sent with
     * the next logins: too many wrong passwords from other devices (someone
     * guessing) don't block this one. Kept after logging out, for logging in
     * again. It doesn't open anything by itself (the password is still needed),
     * so it isn't encrypted.
     */
    fun device(username: String): String? = prefs.getString(deviceKey(username), null)

    fun saveDevice(username: String, token: String) = prefs.edit(commit = true) { putString(deviceKey(username), token) }

    private fun deviceKey(username: String) = "device:" + username.trim().lowercase(java.util.Locale.ROOT)

    /**
     * The previous data keys (locked, as [Session.lockedOldKeys]) whose data
     * this phone has queued to send again with the new key: once per change.
     */
    var encryptingAgain: String?
        get() = prefs.getString("encrypting-again", null)
        set(value) = prefs.edit(commit = true) { if (value == null) remove("encrypting-again") else putString("encrypting-again", value) }

    /** May the account invite people? null: not known (an older version's session). Nothing secret. */
    var admin: Boolean?
        get() = if (prefs.contains("admin")) prefs.getBoolean("admin", false) else null
        set(value) = prefs.edit(commit = true) { if (value == null) remove("admin") else putBoolean("admin", value) }
}
