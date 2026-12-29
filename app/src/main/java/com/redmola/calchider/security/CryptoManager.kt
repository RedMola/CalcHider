package com.redmola.calchider.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM encryption with a key held in the Android Keystore.
 * Stream format: 12 byte IV followed by ciphertext and 16 byte GCM tag.
 */
object CryptoManager {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "calchider_vault_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH = 12
    private const val TAG_BITS = 128

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    @Synchronized
    private fun encryptCipher(): Cipher {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return cipher
    }

    @Synchronized
    private fun decryptCipher(iv: ByteArray): Cipher {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        return cipher
    }

    fun encrypt(input: InputStream, output: OutputStream) {
        val cipher = encryptCipher()
        output.write(cipher.iv)
        CipherOutputStream(output, cipher).use { stream ->
            input.use { it.copyTo(stream) }
        }
    }

    fun decrypt(input: InputStream, output: OutputStream) {
        val iv = input.readExact(IV_LENGTH)
        val cipher = decryptCipher(iv)
        CipherInputStream(input, cipher).use { stream ->
            output.use { stream.copyTo(it) }
        }
    }

    fun encryptBytes(plain: ByteArray): ByteArray {
        val cipher = encryptCipher()
        return cipher.iv + cipher.doFinal(plain)
    }

    fun decryptBytes(data: ByteArray): ByteArray {
        if (data.size < IV_LENGTH) throw IOException("Vault data is corrupted")
        val iv = data.copyOfRange(0, IV_LENGTH)
        return decryptCipher(iv).doFinal(data, IV_LENGTH, data.size - IV_LENGTH)
    }

    private fun InputStream.readExact(count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val got = read(buffer, read, count - read)
            if (got < 0) throw IOException("Vault file is corrupted")
            read += got
        }
        return buffer
    }
}
