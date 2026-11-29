package app.cardkeep.security

import app.cardkeep.data.CardSecret
import javax.crypto.BadPaddingException

/** Plaintext card secrets as typed by the user. Blank means "not provided / keep existing". */
data class SecretDraft(
    val number: String = "",
    val expiry: String = "",
    val cvv: String = "",
    val holder: String = "",
) {
    val isEmpty get() = number.isBlank() && expiry.isBlank() && cvv.isBlank() && holder.isBlank()
}

data class EncryptedDraft(
    val number: ByteArray?,
    val expiry: ByteArray?,
    val cvv: ByteArray?,
    val holder: ByteArray?,
)

/**
 * Field-level encryption for card secrets. Each field has its own Keystore RSA pair: new values are sealed
 * with the public key, which needs no auth (so saving a card doesn't prompt), and reading needs the private
 * key, which requires a biometric or device-credential auth within the last [Keys.AUTH_WINDOW_SECONDS].
 * With "Verify to reveal" turned off ([requireAuth] = false), values go under a second set of pairs whose
 * private keys need no auth (still Keystore-held, so they never leave the device).
 * Values saved before sealing existed sit under per-field auth-bound AES keys and still read through them.
 * Reads throw [android.security.keystore.UserNotAuthenticatedException] outside that window, and
 * [Vault.KeyLost] when stored blobs can't be read any more because the keys were invalidated.
 */
object Vault {
    /** The vault keys died (screen lock removed or changed): what was stored with them is unreadable for good. */
    class KeyLost : Exception("Card details were reset with your screen lock. Re-enter them or restore a backup.")

    private fun legacyAlias(field: String) = "duely_vault_${field}_v1"
    private fun alias(field: String) = "duely_vault_${field}_v2"
    private fun openAlias(field: String) = "duely_vault_${field}_open_v1"

    /**
     * Whether new values go under the auth-bound pairs (the default) or under pairs that need no auth, for
     * people who turned off "Verify to reveal". Set from Prefs.authToReveal at startup; flip it with [reseal].
     */
    @Volatile var requireAuth = true

    /** Runs [op]; a dead key is deleted (so the next use makes a fresh one) and reported as [KeyLost]. */
    private fun <T> guard(alias: String, op: () -> T): T =
        try {
            op()
        } catch (e: Exception) {
            if (!Keys.isInvalidated(e)) throw e
            Keys.delete(alias)
            throw KeyLost()
        }

    private fun enc(field: String, value: String, auth: Boolean = requireAuth): ByteArray? =
        value.trim().takeIf { it.isNotEmpty() }?.toByteArray()?.let { plain ->
            if (!auth) return@let Keys.seal(Keys.publicKey(openAlias(field), requireAuth = false), plain, open = true)
            val a = alias(field)
            // Sealing only uses the public key, which keeps working after the private one dies: check first, so
            // nothing new goes under a dead pair. New values can go under a fresh pair; only old blobs are lost.
            try { guard(a) { Keys.checkPrivateKey(a) } } catch (_: KeyLost) {}
            Keys.seal(Keys.publicKey(a, requireAuth = true), plain)
        }

    private fun dec(field: String, blob: ByteArray?): String? =
        blob?.let { b ->
            try {
                if (Keys.isOpenSealed(b)) {
                    val a = openAlias(field)
                    String(guard(a) { Keys.open(Keys.privateKey(a) ?: throw KeyLost(), b) })
                } else if (Keys.isSealed(b)) {
                    val a = alias(field)
                    String(guard(a) { Keys.open(Keys.privateKey(a) ?: throw KeyLost(), b) })
                } else {
                    val a = legacyAlias(field)
                    String(guard(a) { Keys.decrypt(Keys.getOrCreate(a, requireAuth = true), b) })
                }
            } catch (_: BadPaddingException) {
                throw KeyLost() // sealed under an earlier key that was since replaced
            }
        }
    fun encrypt(d: SecretDraft, auth: Boolean = requireAuth) = EncryptedDraft(
        number = enc("number", d.number.filter(Char::isDigit), auth),
        expiry = enc("expiry", d.expiry, auth),
        cvv = enc("cvv", d.cvv, auth),
        holder = enc("holder", d.holder, auth),
    )

    /** True when reading [s] needs a recent biometric / screen-lock auth (some field is under an auth-bound key). */
    fun needsAuth(s: CardSecret): Boolean =
        listOfNotNull(s.numberEnc, s.expiryEnc, s.cvvEnc, s.holderEnc).any { !Keys.isOpenSealed(it) }

    /**
     * Re-seals [s] under the auth-bound pairs ([auth] = true) or the no-auth ones. Reading old blobs may need
     * a recent auth, so call it inside [Auth.withVault] / [Auth.unlockVault].
     */
    fun reseal(s: CardSecret, auth: Boolean): CardSecret {
        val e = encrypt(decrypt(s), auth)
        return CardSecret(s.cardId, e.number, e.expiry, e.cvv, e.holder)
    }

    fun decrypt(s: CardSecret) = SecretDraft(
        number = dec("number", s.numberEnc).orEmpty(),
        expiry = dec("expiry", s.expiryEnc).orEmpty(),
        cvv = dec("cvv", s.cvvEnc).orEmpty(),
        holder = dec("holder", s.holderEnc).orEmpty(),
    )
}
