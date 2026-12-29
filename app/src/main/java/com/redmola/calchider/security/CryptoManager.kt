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
 * V3 format (current): the file is split into fixed 2 MB chunks. Each chunk is encrypted
 * with its own AES-256-GCM nonce under one random data key, so memory use stays constant
 * even for multi-gigabyte videos and no cipher provider has to buffer the whole file.
 * The data key is wrapped by the Keystore key.
 * Layout: "CHV3" | wrapIv(12) | wrappedKey(48) | baseIv(12) | [len(4) | ciphertext+tag]...
 *
 * V2 format: "CHV2" | wrapIv(12) | wrappedKey(48) | iv(12) | ciphertext+tag.
 * V1 format (legacy): iv(12) | ciphertext+tag, encrypted directly by the Keystore key.
 * All formats can be read.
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
    private const val CHUNK_SIZE = 2 * 1024 * 1024
    private const val PROGRESS_INTERVAL_MS = 250L
    private val MAGIC_V3 = byteArrayOf('C'.code.toByte(), 'H'.code.toByte(), 'V'.code.toByte(), '3'.code.toByte())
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

    private fun dataDecryptCipher(dataKey: ByteArray, iv: ByteArray): Cipher {
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(dataKey, KEY_ALGORITHM), GCMParameterSpec(TAG_BITS, iv))
        }
    }

    private fun newDataKey(): ByteArray = ByteArray(DATA_KEY_BYTES).also { random.nextBytes(it) }

    /**
     * Encrypts [input] into [output] in 2 MB chunks and returns the number of plain bytes.
     * [onChunk] is called with the plain bytes processed so far, at most about every 250 ms.
     * The caller owns and closes the streams.
     */
    fun encrypt(input: InputStream, output: OutputStream, onChunk: ((Long) -> Unit)? = null): Long {
        val dataKey = newDataKey()
        try {
            val wrapCipher = keystoreEncryptCipher()
            val wrappedKey = wrapCipher.doFinal(dataKey)
            output.write(MAGIC_V3)
            output.write(wrapCipher.iv)
            output.write(wrappedKey)
            val baseIv = ByteArray(IV_LENGTH).also { random.nextBytes(it) }
            output.write(baseIv)

            val keySpec = SecretKeySpec(dataKey, KEY_ALGORITHM)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val buffer = ByteArray(CHUNK_SIZE)
            var processed = 0L
            var counter = 0L
            var lastReport = 0L
            while (true) {
                val read = readUpTo(input, buffer, buffer.size)
                if (read <= 0) break
                cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, chunkNonce(baseIv, counter)))
                val encrypted = cipher.doFinal(buffer, 0, read)
                output.write(intToBytes(read))
                output.write(encrypted)
                processed += read
                counter++
                if (onChunk != null) {
                    val now = SystemClock.elapsedRealtime()
                    if (read < CHUNK_SIZE || now - lastReport >= PROGRESS_INTERVAL_MS) {
                        lastReport = now
                        onChunk(processed)
                    }
                }
                if (read < CHUNK_SIZE) break
            }
            output.flush()
            if (onChunk != null && processed == 0L) onChunk(0L)
            return processed
        } finally {
            dataKey.fill(0)
        }
    }

    fun decrypt(input: InputStream, output: OutputStream) {
        val first = input.readExact(4)
        when {
            first.contentEquals(MAGIC_V3) -> decryptV3(input, output)
            first.contentEquals(MAGIC_V2) -> decryptV2(input, output)
            else -> decryptV1(input, output, first)
        }
    }

    private fun decryptV3(input: InputStream, output: OutputStream) {
        val wrapIv = input.readExact(IV_LENGTH)
        val wrappedKey = input.readExact(DATA_KEY_BYTES + TAG_BYTES)
        val dataKey = keystoreDecryptCipher(wrapIv).doFinal(wrappedKey)
        try {
            val baseIv = input.readExact(IV_LENGTH)
            val keySpec = SecretKeySpec(dataKey, KEY_ALGORITHM)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val lengthBytes = ByteArray(4)
            var counter = 0L
            output.use { out ->
                while (true) {
                    val prefix = readUpTo(input, lengthBytes, lengthBytes.size)
                    if (prefix == 0) break
                    if (prefix < lengthBytes.size) throw IOException("Vault file is corrupted")
                    val plainLength = bytesToInt(lengthBytes)
                    if (plainLength <= 0 || plainLength > CHUNK_SIZE) throw IOException("Vault file is corrupted")
                    val encrypted = input.readExact(plainLength + TAG_BYTES)
                    cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, chunkNonce(baseIv, counter)))
                    out.write(cipher.doFinal(encrypted))
                    counter++
                }
            }
        } finally {
            dataKey.fill(0)
        }
    }

    private fun decryptV2(input: InputStream, output: OutputStream) {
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
    }

    private fun decryptV1(input: InputStream, output: OutputStream, prefix: ByteArray) {
        // Legacy V1 format: the first bytes are the start of the IV.
        val iv = ByteArray(IV_LENGTH)
        prefix.copyInto(iv, 0, 0, 4)
        input.readFully(iv, 4, IV_LENGTH - 4)
        val cipher = keystoreDecryptCipher(iv)
        CipherInputStream(input, cipher).use { stream ->
            output.use { stream.copyTo(it) }
        }
    }

    fun encryptBytes(plain: ByteArray): ByteArray {
        val output = ByteArrayOutputStream(plain.size + 128)
        encrypt(ByteArrayInputStream(plain), output)
        return output.toByteArray()
    }

    fun decryptBytes(data: ByteArray): ByteArray {
        if (data.size < 4) throw IOException("Vault data is corrupted")
        val output = ByteArrayOutputStream(data.size)
        decrypt(ByteArrayInputStream(data), output)
        return output.toByteArray()
    }

    private fun chunkNonce(baseIv: ByteArray, counter: Long): ByteArray {
        val nonce = baseIv.copyOf()
        for (i in 0 until 8) {
            val value = ((counter ushr ((7 - i) * 8)) and 0xFFL).toInt()
            nonce[4 + i] = (nonce[4 + i].toInt() xor value).toByte()
        }
        return nonce
    }

    private fun intToBytes(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte()
    )

    private fun bytesToInt(bytes: ByteArray): Int =
        ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)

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

    /** Reads until [buffer] is filled or the stream ends. Returns the number of bytes read. */
    private fun readUpTo(input: InputStream, buffer: ByteArray, count: Int): Int {
        var total = 0
        while (total < count) {
            val got = input.read(buffer, total, count - total)
            if (got < 0) break
            total += got
        }
        return total
    }
}
