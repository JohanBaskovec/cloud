package fr.johanbaskovec.organizer.data

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption, byte for byte the same as common/static/e2ee.js
 * (which explains the design): the websites and this app read each other's data.
 */
object E2ee {
    /** Keys derived from the password: [authKey] is sent to the server, [unlockKey] never. */
    class PasswordKeys(val authKey: String, val unlockKey: ByteArray)

    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private val KEY_AAD = "jb-apps data key v1".toByteArray()
    private val random = SecureRandom()

    // ---- Encoding: base64url without padding ----

    fun toB64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun fromB64url(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

    // ---- Keys ----

    /** Deliberately slow and memory-hungry (64 MiB): call it off the main thread. */
    fun passwordKeys(password: String, salt: String, kdf: String): PasswordKeys {
        val master = masterKey(password, fromB64url(salt), kdf)
        return PasswordKeys(
            authKey = toB64url(hkdf(master, "jb-apps login v1")),
            unlockKey = hkdf(master, "jb-apps unlock v1"),
        )
    }

    /**
     * The least Argon2 work accepted: the account's parameters come from the
     * server, and a server taken over could ask for almost none, to then guess
     * the password quickly from the login key this app sends. 64 MiB, 3 passes.
     */
    private const val MIN_MEMORY_KB = 65_536
    private const val MIN_PASSES = 3

    /** Argon2 parameters (memory in KiB, passes, lanes) from the server's "argon2id-m-t-p", checked before anything is computed. */
    internal fun argon2Params(kdf: String): Triple<Int, Int, Int> {
        val numbers = Regex("""^argon2id-(\d+)-(\d+)-(\d+)$""").find(kdf)?.groupValues?.drop(1)?.map { it.toIntOrNull() }
        if (numbers == null || numbers.any { it == null }) throw UserError("This app is out of date. Please install the latest version.")
        val (m, t, p) = numbers.map { it!! }
        if (m < MIN_MEMORY_KB || t < MIN_PASSES || p < 1) {
            throw UserError("The server asked for a weaker protection of your password than this app allows. Your password wasn't sent.")
        }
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
        generator.generateBytes(Normalizer.normalize(password, Normalizer.Form.NFC).toByteArray(), out)
        return out
    }

    /** HKDF-SHA256 with an empty salt, 32 bytes out (so a single block). */
    private fun hkdf(ikm: ByteArray, info: String): ByteArray {
        val prk = hmac(ByteArray(32), ikm)
        return hmac(prk, info.toByteArray() + 1)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

    /** Unlock the data key. Throws if the unlock key is wrong. */
    fun unwrapDataKey(unlockKey: ByteArray, wrapped: String): ByteArray = open(unlockKey, fromB64url(wrapped), KEY_AAD)

    // ---- Data ----

    /** [context] (e.g. "todo:<id>") is authenticated but not stored: a value copied to another record fails to decrypt. */
    fun encrypt(key: ByteArray, plain: String, context: String): String =
        "v1." + toB64url(seal(key, plain.toByteArray(), context.toByteArray()))

    fun decrypt(key: ByteArray, text: String, context: String): String {
        require(text.startsWith("v1.")) { "unknown encryption format" }
        return open(key, fromB64url(text.substring(3)), context.toByteArray()).decodeToString()
    }

    private fun seal(key: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        return iv + cipher(Cipher.ENCRYPT_MODE, key, iv, aad).doFinal(plain)
    }

    private fun open(key: ByteArray, sealed: ByteArray, aad: ByteArray): ByteArray =
        cipher(Cipher.DECRYPT_MODE, key, sealed.copyOf(IV_BYTES), aad).doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray, aad: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
            updateAAD(aad)
        }
}

/** An error whose message is meant for the user. */
class UserError(message: String) : Exception(message)
