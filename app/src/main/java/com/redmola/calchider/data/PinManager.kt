package com.redmola.calchider.data

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import com.redmola.calchider.security.VaultSession
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class PinManager(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val securityPrefs = context.applicationContext.getSharedPreferences(PREFS_SECURITY, Context.MODE_PRIVATE)

    /**
     * Returns [VaultSession.SLOT_MAIN] or [VaultSession.SLOT_DECOY] when [pin] matches that
     * vault's PIN, or null when it matches neither. With no PIN saved yet the default PIN
     * opens the main vault.
     */
    fun verifySlot(pin: String): String? {
        val mainSalt = prefs.getString(KEY_SALT, null)
        val mainHash = prefs.getString(KEY_HASH, null)
        if (mainSalt == null || mainHash == null) {
            if (pin == DEFAULT_PIN) return VaultSession.SLOT_MAIN
        } else if (matches(pin, mainSalt, mainHash)) {
            return VaultSession.SLOT_MAIN
        }
        val decoySalt = prefs.getString(KEY_DECOY_SALT, null)
        val decoyHash = prefs.getString(KEY_DECOY_HASH, null)
        if (decoySalt != null && decoyHash != null && matches(pin, decoySalt, decoyHash)) {
            return VaultSession.SLOT_DECOY
        }
        return null
    }

    fun verify(pin: String): Boolean = verifySlot(pin) != null

    /** Changes the main PIN. */
    fun setPin(pin: String) {
        val salt = newSalt()
        val derived = hash(pin, salt)
        prefs.edit()
            .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString(KEY_HASH, Base64.encodeToString(derived, Base64.NO_WRAP))
            .putInt(KEY_PIN_LENGTH, pin.length)
            .apply()
        resetFailures()
    }

    fun setDecoyPin(pin: String) {
        val salt = newSalt()
        val derived = hash(pin, salt)
        prefs.edit()
            .putString(KEY_DECOY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString(KEY_DECOY_HASH, Base64.encodeToString(derived, Base64.NO_WRAP))
            .putInt(KEY_DECOY_LENGTH, pin.length)
            .apply()
    }

    fun clearDecoyPin() {
        prefs.edit().remove(KEY_DECOY_SALT).remove(KEY_DECOY_HASH).remove(KEY_DECOY_LENGTH).apply()
    }

    /** True when [expression] has the same digit count as the main or decoy PIN. */
    fun couldBePin(expression: String): Boolean {
        val length = expression.length
        if (length == prefs.getInt(KEY_PIN_LENGTH, DEFAULT_PIN.length)) return true
        return hasDecoyPin() && length == prefs.getInt(KEY_DECOY_LENGTH, 0)
    }

    fun hasDecoyPin(): Boolean = prefs.getString(KEY_DECOY_HASH, null) != null

    fun isDefaultPinInUse(): Boolean = prefs.getString(KEY_HASH, null) == null

    private fun matches(pin: String, saltText: String, hashText: String): Boolean {
        return try {
            val salt = Base64.decode(saltText, Base64.NO_WRAP)
            val expected = Base64.decode(hashText, Base64.NO_WRAP)
            MessageDigest.isEqual(expected, hash(pin, salt))
        } catch (e: Exception) {
            false
        }
    }

    private fun newSalt(): ByteArray = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }

    private fun hash(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, KEY_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    // region Wrong PIN delay

    fun failedAttempts(): Int = prefs.getInt(KEY_FAILED_ATTEMPTS, 0)

    fun recordFailure() {
        prefs.edit()
            .putInt(KEY_FAILED_ATTEMPTS, failedAttempts() + 1)
            .putLong(KEY_LAST_FAILURE, SystemClock.elapsedRealtime())
            .apply()
    }

    fun resetFailures() {
        if (prefs.contains(KEY_FAILED_ATTEMPTS) || prefs.contains(KEY_LAST_FAILURE)) {
            prefs.edit().remove(KEY_FAILED_ATTEMPTS).remove(KEY_LAST_FAILURE).apply()
        }
    }

    fun remainingLockoutMillis(): Long =
        PinLockout.remainingMillis(failedAttempts(), prefs.getLong(KEY_LAST_FAILURE, 0L), SystemClock.elapsedRealtime())

    // endregion

    // region Biometric unlock

    fun isBiometricEnabled(): Boolean = securityPrefs.getBoolean(KEY_BIOMETRIC, false)

    fun setBiometricEnabled(enabled: Boolean) {
        securityPrefs.edit().putBoolean(KEY_BIOMETRIC, enabled).apply()
    }

    // endregion

    companion object {
        const val DEFAULT_PIN = "1234"
        const val MIN_LENGTH = 4
        const val MAX_LENGTH = 10
        private const val PREFS_NAME = "calc_state"
        private const val PREFS_SECURITY = "vault_security"
        private const val KEY_SALT = "k1"
        private const val KEY_HASH = "k2"
        private const val KEY_DECOY_SALT = "d1"
        private const val KEY_DECOY_HASH = "d2"
        private const val KEY_PIN_LENGTH = "pl"
        private const val KEY_DECOY_LENGTH = "dl"
        private const val KEY_FAILED_ATTEMPTS = "fa"
        private const val KEY_LAST_FAILURE = "fl"
        private const val KEY_BIOMETRIC = "biometric"
        private const val SALT_BYTES = 16
        private const val ITERATIONS = 120_000
        private const val KEY_BITS = 256
    }
}
