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
class Session(val userId: Long, val username: String, val token: String, val dataKey: ByteArray, @Transient val admin: Boolean? = null)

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
            json.decodeFromString<Session>(vault.open(Base64.decode(sealed, Base64.NO_WRAP)).decodeToString())
        }.getOrNull()
    }

    fun save(session: Session) {
        val sealed = vault.seal(json.encodeToString(session).toByteArray())
        prefs.edit(commit = true) { putString("session", Base64.encodeToString(sealed, Base64.NO_WRAP)) }
    }

    fun clear() = prefs.edit(commit = true) { remove("session"); remove("admin") }

    /** May the account invite people? null: not known (an older version's session). Nothing secret. */
    var admin: Boolean?
        get() = if (prefs.contains("admin")) prefs.getBoolean("admin", false) else null
        set(value) = prefs.edit(commit = true) { if (value == null) remove("admin") else putBoolean("admin", value) }
}
