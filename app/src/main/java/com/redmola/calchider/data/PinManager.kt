package com.redmola.calchider.data

import android.content.Context
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class PinManager(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun verify(pin: String): Boolean {
        val saltText = prefs.getString(KEY_SALT, null)
        val hashText = prefs.getString(KEY_HASH, null)
        if (saltText == null || hashText == null) return pin == DEFAULT_PIN
        return try {
            val salt = Base64.decode(saltText, Base64.NO_WRAP)
            val expected = Base64.decode(hashText, Base64.NO_WRAP)
            MessageDigest.isEqual(expected, hash(pin, salt))
        } catch (e: Exception) {
            false
        }
    }

    fun setPin(pin: String) {
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val derived = hash(pin, salt)
        prefs.edit()
            .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString(KEY_HASH, Base64.encodeToString(derived, Base64.NO_WRAP))
            .apply()
    }

    fun isDefaultPinInUse(): Boolean = prefs.getString(KEY_HASH, null) == null

    private fun hash(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, KEY_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    companion object {
        const val DEFAULT_PIN = "1234"
        const val MIN_LENGTH = 4
        const val MAX_LENGTH = 10
        private const val PREFS_NAME = "calc_state"
        private const val KEY_SALT = "k1"
        private const val KEY_HASH = "k2"
        private const val SALT_BYTES = 16
        private const val ITERATIONS = 120_000
        private const val KEY_BITS = 256
    }
}
