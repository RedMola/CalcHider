package com.redmola.calchider.security

import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM encryption with keys protected by the Android Keystore.
 *
 * V2 format (current): a random AES-256 data key encrypts the file with a
 * software cipher (fast for large videos, streams with constant memory).
 * The data key is wrapped by the Keystore key.
 * Layout: "CHV2" | wrapIv(12) | wrappedKey(48) | dataIv(12) | ciphertext+tag.
 *
 * V1 format (legacy files): iv(12) | ciphertext+tag, encrypted directly by the Keystore key.
 * Both formats can be read.
 */
object CryptoManager {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "calchider_vault_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH = 12
    private const val TAG_BITS = 128
    private const val TAG_BYTES = 16
    private const val DATA_KEY_BYTES = 32
    private const val KEY_ALGORITHM = "AES"
    private const val BUFFER_SIZE = 64 * 1024
    private const val PROGRESS_INTERVAL_MS = 250L
    private val MAGIC_V2 = byteArrayOf('C'.code.toByte(), 'H'.code.toByte(), 'V'.code.toByte(), '2'.code.toByte())
    private val random = SecureRandom()

    private fun keystoreKey(): SecretKey {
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
    private fun keystoreEncryptCipher(): Cipher {
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, keystoreKey())
        }
    }

    @Synchronized
    private fun keystoreDecryptCipher(iv: ByteArray): Cipher {
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(TAG_BITS, iv))
        }
    }

    private fun dataEncryptCipher(dataKey: ByteArray): Cipher {
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(dataKey, KEY_ALGORITHM))
        }
    }

    private fun dataDecryptCipher(dataKey: ByteArray, iv: ByteArray): Cipher {
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(dataKey, KEY_ALGORITHM), GCMParameterSpec(TAG_BITS, iv))
        }
    }

    private fun newDataKey(): ByteArray = ByteArray(DATA_KEY_BYTES).also { random.nextBytes(it) }

    /**
     * Encrypts [input] into [output]. [onChunk] is called with the number of plain bytes
     * processed so far, at most about every 250 ms. The caller closes the streams.
     */
    fun encrypt(input: InputStream, output: OutputStream, onChunk: ((Long) -> Unit)? = null) {
        val dataKey = newDataKey()
        try {
            val wrapCipher = keystoreEncryptCipher()
            val wrappedKey = wrapCipher.doFinal(dataKey)
            output.write(MAGIC_V2)
            output.write(wrapCipher.iv)
            output.write(wrappedKey)

            val dataCipher = dataEncryptCipher(dataKey)
            output.write(dataCipher.iv)

            val buffer = ByteArray(BUFFER_SIZE)
            var processed = 0L
            var lastReport = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                val encrypted = dataCipher.update(buffer, 0, read)
                if (encrypted != null && encrypted.isNotEmpty()) output.write(encrypted)
                processed += read
                if (onChunk != null) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastReport >= PROGRESS_INTERVAL_MS) {
                        lastReport = now
                        onChunk(processed)
                    }
                }
            }
            val finalBytes = dataCipher.doFinal()
            if (finalBytes != null && finalBytes.isNotEmpty()) output.write(finalBytes)
            output.flush()
            onChunk?.invoke(processed)
        } finally {
            dataKey.fill(0)
        }
    }

    fun decrypt(input: InputStream, output: OutputStream) {
        val first = input.readExact(MAGIC_V2.size)
        if (first.contentEquals(MAGIC_V2)) {
            val wrapIv = input.readExact(IV_LENGTH)
            val wrappedKey = input.readExact(DATA_KEY_BYTES + TAG_BYTES)
            val dataKey = keystoreDecryptCipher(wrapIv).doFinal(wrappedKey)
            try {
                val dataIv = input.readExact(IV_LENGTH)
                val dataCipher = dataDecryptCipher(dataKey, dataIv)
                CipherInputStream(input, dataCipher).use { stream ->
                    output.use { stream.copyTo(it) }
                }
            } finally {
                dataKey.fill(0)
            }
        } else {
            // Legacy V1 format: the first bytes are the start of the IV.
            val iv = ByteArray(IV_LENGTH)
            first.copyInto(iv, 0, 0, MAGIC_V2.size)
            input.readFully(iv, MAGIC_V2.size, IV_LENGTH - MAGIC_V2.size)
            val cipher = keystoreDecryptCipher(iv)
            CipherInputStream(input, cipher).use { stream ->
                output.use { stream.copyTo(it) }
            }
        }
    }

    fun encryptBytes(plain: ByteArray): ByteArray {
        val output = ByteArrayOutputStream(plain.size + 128)
        encrypt(ByteArrayInputStream(plain), output)
        return output.toByteArray()
    }

    fun decryptBytes(data: ByteArray): ByteArray {
        if (data.size < MAGIC_V2.size) throw IOException("Vault data is corrupted")
        val output = ByteArrayOutputStream(data.size)
        decrypt(ByteArrayInputStream(data), output)
        return output.toByteArray()
    }

    private fun InputStream.readExact(count: Int): ByteArray {
        val buffer = ByteArray(count)
        readFully(buffer, 0, count)
        return buffer
    }

    private fun InputStream.readFully(buffer: ByteArray, offset: Int, count: Int) {
        var read = 0
        while (read < count) {
            val got = read(buffer, offset + read, count - read)
            if (got < 0) throw IOException("Vault file is corrupted")
            read += got
        }
    }
}
