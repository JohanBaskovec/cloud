package fr.johanbaskovec.organizer.data

import fr.johanbaskovec.organizer.R
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

/**
 * End-to-end encryption. Nothing secret ever leaves the phone:
 *
 *     password ──Argon2id(salt)──> master ──HKDF──> login key   (sent to the server)
 *                                           └─HKDF──> unlock key  (never sent)
 *
 * Argon2id needs a lot of memory (64 MiB), which makes guessing passwords slow
 * even on graphics cards. The server tells the parameters an account uses ("kdf").
 *
 * Data key: a random AES-256 key that encrypts the user's data. The server
 * stores it only locked ("wrapped") by the unlock key, and by the recovery
 * key, so the password (or the recovery key) can open it on any phone.
 *
 * Encrypted values look like "v1.<base64url(iv | ciphertext)>". The format is
 * the one the websites used (common/static/e2ee.js until they were removed):
 * what they wrote stays readable.
 */
object E2ee {
    /** Keys derived from the password: [authKey] is sent to the server, [unlockKey] never. */
    class PasswordKeys(val authKey: String, val unlockKey: ByteArray)

    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16
    private const val TAG_BITS = TAG_BYTES * 8
    private val KEY_AAD = "jb-apps data key v1".toByteArray()
    private val OLD_KEYS_AAD = "jb-apps old data keys v1".toByteArray()
    private val random = SecureRandom()

    /** Key derivation for new passwords: Argon2id, 64 MiB, 3 passes, 1 lane. */
    const val KDF = "argon2id-65536-3-1"

    private fun randomBytes(n: Int) = ByteArray(n).also(random::nextBytes)
    fun newSalt(): String = toB64url(randomBytes(SALT_BYTES))
    fun newDataKey(): ByteArray = randomBytes(32)

    // ---- Encoding: base64url without padding ----

    fun toB64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun fromB64url(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

    // ---- Keys ----

    /** Deliberately slow and memory-hungry (64 MiB): call it off the main thread. */
    fun passwordKeys(password: String, salt: String, kdf: String): PasswordKeys {
        val saltBytes = runCatching { fromB64url(salt) }.getOrNull()
        if (saltBytes == null || saltBytes.size != SALT_BYTES) throw UserError(Texts.get(R.string.error_strange_kdf))
        val master = masterKey(password, saltBytes, kdf)
        var login: ByteArray? = null
        return try {
            login = hkdf(master, "jb-apps login v1")
            PasswordKeys(
                authKey = toB64url(login),
                unlockKey = hkdf(master, "jb-apps unlock v1"),
            )
        } finally {
            master.fill(0)
            login?.fill(0)
        }
    }

    /**
     * The least Argon2 work accepted: the account's parameters come from the
     * server, and a server taken over could ask for almost none, to then guess
     * the password quickly from the login key this app sends. 64 MiB, 3 passes.
     */
    private const val MIN_MEMORY_KB = 65_536
    private const val MIN_PASSES = 3

    /**
     * The most accepted: beyond, a phone runs out of memory or takes minutes,
     * and a server taken over could make the app crash at every login.
     */
    private const val MAX_MEMORY_KB = 262_144
    private const val MAX_PASSES = 16
    private const val MAX_LANES = 16

    /** Argon2 parameters (memory in KiB, passes, lanes) from the server's "argon2id-m-t-p", checked before anything is computed. */
    internal fun argon2Params(kdf: String): Triple<Int, Int, Int> {
        val numbers = Regex("""^argon2id-(\d+)-(\d+)-(\d+)$""").find(kdf)?.groupValues?.drop(1)?.map { it.toIntOrNull() }
        if (numbers == null || numbers.any { it == null }) throw UserError(Texts.get(R.string.error_app_out_of_date))
        val (m, t, p) = numbers.map { it!! }
        if (m < MIN_MEMORY_KB || t < MIN_PASSES || p < 1) throw UserError(Texts.get(R.string.error_weak_kdf))
        if (m > MAX_MEMORY_KB || t > MAX_PASSES || p > MAX_LANES) throw UserError(Texts.get(R.string.error_strange_kdf))
        return Triple(m, t, p)
    }

    private fun masterKey(password: String, salt: ByteArray, kdf: String): ByteArray {
        val (m, t, p) = argon2Params(kdf)
        val generator = Argon2BytesGenerator()
        generator.init(
            Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(m).withIterations(t).withParallelism(p)
                .withSalt(salt)
                .build()
        )
        val out = ByteArray(32)
        val passwordBytes = Normalizer.normalize(password, Normalizer.Form.NFC).toByteArray()
        try {
            generator.generateBytes(passwordBytes, out)
        } finally {
            passwordBytes.fill(0)
        }
        return out
    }

    /** HKDF-SHA256 with an empty salt, 32 bytes out (so a single block). */
    private fun hkdf(ikm: ByteArray, info: String): ByteArray {
        val prk = hmac(ByteArray(32), ikm)
        return try {
            hmac(prk, info.toByteArray() + 1)
        } finally {
            prk.fill(0)
        }
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    /** The same idea for the recovery key: it's already random, so no slow Argon2 is needed. */
    fun recoveryKeys(recovery: ByteArray): PasswordKeys {
        val login = hkdf(recovery, "jb-apps recovery login v1")
        return try {
            PasswordKeys(
                authKey = toB64url(login),
                unlockKey = hkdf(recovery, "jb-apps recovery unlock v1"),
            )
        } finally {
            login.fill(0)
        }
    }

    /** Lock the data key with an unlock key: base64url(iv | encrypted key). */
    fun wrapDataKey(unlockKey: ByteArray, dataKey: ByteArray): String = toB64url(seal(unlockKey, dataKey, KEY_AAD))

    /** Unlock the data key. Throws if the unlock key is wrong. */
    fun unwrapDataKey(unlockKey: ByteArray, wrapped: String): ByteArray = open(unlockKey, fromB64url(wrapped), KEY_AAD)

    /**
     * After a new password, the data gets a new key. Until everything is
     * encrypted again with it, the devices need the previous keys: the server
     * keeps them locked by the new one ("v1.<base64url(iv | encrypted keys)>").
     */
    fun lockOldKeys(dataKey: ByteArray, oldKeys: List<ByteArray>): String {
        val plain = ByteArray(oldKeys.sumOf { it.size })
        var at = 0
        for (key in oldKeys) {
            key.copyInto(plain, at)
            at += key.size
        }
        return try {
            "v1." + toB64url(seal(dataKey, plain, OLD_KEYS_AAD))
        } finally {
            plain.fill(0)
        }
    }

    /** The previous keys. Throws if [dataKey] didn't lock them. */
    fun unlockOldKeys(dataKey: ByteArray, locked: String): List<ByteArray> {
        require(locked.startsWith("v1.")) { "unknown encryption format" }
        val bytes = open(dataKey, fromB64url(locked.substring(3)), OLD_KEYS_AAD)
        return try {
            require(bytes.size % 32 == 0) { "not keys" }
            (bytes.indices step 32).map { bytes.copyOfRange(it, it + 32) }
        } finally {
            bytes.fill(0)
        }
    }

    // ---- Recovery key: 128 random bits, written as 26 characters ----
    // Crockford base32: no I, L, O or U, so it's hard to misread or mistype.

    private const val BASE32 = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** The bytes, and how they're shown: "XXXX-XXXX-…-XX". */
    class RecoveryKey(val bytes: ByteArray, val text: String)

    fun newRecoveryKey(): RecoveryKey = recoveryKey(randomBytes(16))

    internal fun recoveryKey(bytes: ByteArray): RecoveryKey {
        val bits = bytes.joinToString("") { (it.toInt() and 0xff).toString(2).padStart(8, '0') }.padEnd(130, '0')
        val text = (0 until 130 step 5).map { BASE32[bits.substring(it, it + 5).toInt(2)] }.joinToString("")
        return RecoveryKey(bytes, text.chunked(4).joinToString("-"))
    }

    /** A typed recovery key (case, spaces and dashes don't matter), or null if it isn't one. */
    fun parseRecoveryKey(text: String): ByteArray? {
        val clean = text.uppercase(Locale.ROOT).replace(Regex("[\\s-]"), "").replace('O', '0').replace(Regex("[IL]"), "1")
        if (clean.length != 26 || clean.any { it !in BASE32 }) return null
        val bits = clean.map { BASE32.indexOf(it).toString(2).padStart(5, '0') }.joinToString("")
        return ByteArray(16) { bits.substring(it * 8, it * 8 + 8).toInt(2).toByte() }
    }

    // ---- Data ----

    /** [context] (e.g. "todo:<id>") is authenticated but not stored: a value copied to another record fails to decrypt. */
    fun encrypt(key: ByteArray, plain: String, context: String): String =
        "v1." + toB64url(seal(key, plain.toByteArray(), context.toByteArray()))

    fun decrypt(key: ByteArray, text: String, context: String): String {
        require(text.startsWith("v1.")) { "unknown encryption format" }
        return open(key, fromB64url(text.substring(3)), context.toByteArray()).decodeToString()
    }

    /** With the first of [keys] that opens it: the current data key, then the previous ones ([Session.oldKeys]). */
    fun decrypt(keys: List<ByteArray>, text: String, context: String): String {
        var error: Exception = IllegalArgumentException("no key")
        for (key in keys) {
            try {
                return decrypt(key, text, context)
            } catch (e: Exception) {
                error = e
            }
        }
        throw error
    }

    private fun seal(key: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
        val iv = randomBytes(IV_BYTES)
        return iv + cipher(Cipher.ENCRYPT_MODE, key, iv, aad).doFinal(plain)
    }

    private fun open(key: ByteArray, sealed: ByteArray, aad: ByteArray): ByteArray {
        require(sealed.size >= IV_BYTES + TAG_BYTES) { "ciphertext too short" }
        return cipher(Cipher.DECRYPT_MODE, key, sealed.copyOf(IV_BYTES), aad).doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray, aad: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
            updateAAD(aad)
        }
}

/** An error whose message is meant for the user. */
class UserError(message: String) : Exception(message)
