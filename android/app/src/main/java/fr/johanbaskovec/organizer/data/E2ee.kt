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

    private fun masterKey(password: String, salt: ByteArray, kdf: String): ByteArray {
        if (kdf.startsWith("pbkdf2-")) {
            // Accounts from before Argon2 switch to it on the websites.
            throw UserError("Please log in once on the website first: it updates your account's protection.")
        }
        val (m, t, p) = Regex("""^argon2id-(\d+)-(\d+)-(\d+)$""").find(kdf)?.destructured
            ?: throw UserError("This app is out of date. Please install the latest version.")
        val generator = Argon2BytesGenerator()
        generator.init(
            Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(m.toInt()).withIterations(t.toInt()).withParallelism(p.toInt())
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
