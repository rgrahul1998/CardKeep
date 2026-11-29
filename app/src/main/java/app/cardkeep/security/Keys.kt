package app.cardkeep.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.UnrecoverableKeyException
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * Keys held in Android Keystore.
 * - AES-256-GCM keys: blobs are iv(12) || ciphertext+tag.
 * - RSA-2048 pairs for sealing: anyone can seal with the public key (no auth), only the (optionally
 *   auth-bound) private key opens. Sealed blobs are [SEAL_MAGIC] || RSA-OAEP(aesKey)(256) || iv(12) || ciphertext+tag.
 */
object Keys {
    private const val STORE = "AndroidKeyStore"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val IV_LEN = 12

    /** Seconds a vault key stays usable after a biometric / device-credential auth. */
    const val AUTH_WINDOW_SECONDS = 20

    fun getOrCreate(alias: String, requireAuth: Boolean): SecretKey {
        val ks = KeyStore.getInstance(STORE).apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }

        val spec = KeyGenParameterSpec.Builder(
            alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)

        if (requireAuth) requireAuth(spec)

        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).run {
            init(spec.build())
            generateKey()
        }
    }

    private fun requireAuth(spec: KeyGenParameterSpec.Builder) {
        spec.setUserAuthenticationRequired(true)
        if (Build.VERSION.SDK_INT >= 30) {
            spec.setUserAuthenticationParameters(
                AUTH_WINDOW_SECONDS,
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            )
        } else {
            @Suppress("DEPRECATION")
            spec.setUserAuthenticationValidityDurationSeconds(AUTH_WINDOW_SECONDS)
        }
        // Enrolling a new fingerprint must not destroy the stored cards.
        spec.setInvalidatedByBiometricEnrollment(false)
    }

    // ---- Sealing (public-key encrypt, auth-bound private-key decrypt) ----

    private const val RSA_TRANSFORM = "RSA/ECB/OAEPPadding"
    private const val WRAPPED_LEN = 256 // RSA-2048
    private val SEAL_MAGIC = byteArrayOf(0x43, 0x4B, 0x53, 0x32) // "CKS2": sealed under an auth-bound pair
    private val OPEN_SEAL_MAGIC = byteArrayOf(0x43, 0x4B, 0x53, 0x33) // "CKS3": sealed under a pair needing no auth

    // Keystore only does MGF1 with SHA-1, so pin it on both sides.
    private val OAEP = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)

    /** The pair's private key, or null when it doesn't exist yet. */
    fun privateKey(alias: String): PrivateKey? {
        val ks = KeyStore.getInstance(STORE).apply { load(null) }
        return ks.getKey(alias, null) as? PrivateKey
    }

    /**
     * The public half of [alias]'s pair, as a plain software key so sealing never goes through Keystore (and
     * never needs auth). Creates the pair if missing.
     */
    fun publicKey(alias: String, requireAuth: Boolean): PublicKey {
        val ks = KeyStore.getInstance(STORE).apply { load(null) }
        val pub = ks.getCertificate(alias)?.publicKey ?: run {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
            if (requireAuth) requireAuth(spec)
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, STORE).run {
                initialize(spec.build())
                generateKeyPair().public
            }
        }
        return KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(pub.encoded))
    }

    /**
     * Throws if [alias]'s private key is permanently invalidated (screen lock removed), without needing auth:
     * a merely locked key fails with [UserNotAuthenticatedException], which is fine here.
     */
    fun checkPrivateKey(alias: String) {
        val key = privateKey(alias) ?: return
        try {
            Cipher.getInstance(RSA_TRANSFORM).init(Cipher.DECRYPT_MODE, key, OAEP)
        } catch (_: UserNotAuthenticatedException) {
        }
    }

    private fun hasMagic(blob: ByteArray, magic: ByteArray) =
        blob.size > magic.size + WRAPPED_LEN + IV_LEN && magic.indices.all { blob[it] == magic[it] }

    /** Sealed under an auth-bound pair. */
    fun isSealed(blob: ByteArray): Boolean = hasMagic(blob, SEAL_MAGIC)

    /** Sealed under a pair whose private key needs no auth. */
    fun isOpenSealed(blob: ByteArray): Boolean = hasMagic(blob, OPEN_SEAL_MAGIC)

    /** [open] marks the blob as sealed under a no-auth pair, so reads know which pair to use. */
    fun seal(pub: PublicKey, plain: ByteArray, open: Boolean = false): ByteArray {
        val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val rsa = Cipher.getInstance(RSA_TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, pub, OAEP) }
        val wrapped = rsa.doFinal(aes.encoded)
        check(wrapped.size == WRAPPED_LEN)
        return (if (open) OPEN_SEAL_MAGIC else SEAL_MAGIC) + wrapped + encrypt(aes, plain)
    }

    fun open(priv: PrivateKey, blob: ByteArray): ByteArray {
        val rsa = Cipher.getInstance(RSA_TRANSFORM).apply { init(Cipher.DECRYPT_MODE, priv, OAEP) }
        val start = SEAL_MAGIC.size
        val aesBytes = rsa.doFinal(blob, start, WRAPPED_LEN)
        val aes = SecretKeySpec(aesBytes, "AES")
        return decrypt(aes, blob.copyOfRange(start + WRAPPED_LEN, blob.size))
    }

    /** Removes a key entry, so the next [getOrCreate] makes a fresh one. */
    fun delete(alias: String) {
        runCatching { KeyStore.getInstance(STORE).apply { load(null) }.deleteEntry(alias) }
    }

    /**
     * True when [e] means the key is gone for good, not just waiting for an unlock: auth-bound keys are
     * permanently invalidated when the screen lock is removed (some devices then fail the key lookup itself).
     */
    fun isInvalidated(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.take(8).any { it is KeyPermanentlyInvalidatedException || it is UnrecoverableKeyException }

    fun encrypt(key: SecretKey, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key)
        return c.iv + c.doFinal(plain)
    }

    fun decrypt(key: SecretKey, blob: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, IV_LEN))
        return c.doFinal(blob, IV_LEN, blob.size - IV_LEN)
    }
}
