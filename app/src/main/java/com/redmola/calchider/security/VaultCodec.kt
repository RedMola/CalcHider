package com.redmola.calchider.security

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure (Android-free) vault container format codec. Runs on the JVM, so it can be unit tested.
 *
 * V3 format (current): the file is split into fixed chunks. Each chunk is encrypted with its
 * own AES-256-GCM nonce under one random data key, so memory use stays constant even for
 * multi-gigabyte videos. The data key is wrapped by a Keystore-backed key ([KeyBox]).
 * Layout: "CHV3" | wrapIv(12) | wrappedKey(48) | baseIv(12) | [len(4) | ciphertext+tag]...
 *
 * V2 format: "CHV2" | wrapIv(12) | wrappedKey(48) | dataIv(12) | ciphertext+tag.
 * V1 format (legacy): iv(12) | ciphertext+tag, encrypted directly by the Keystore key.
 */
object VaultCodec {
    const val CHUNK_SIZE = 2 * 1024 * 1024
    const val IV_LENGTH = 12
    const val TAG_BITS = 128
    const val TAG_BYTES = 16
    const val DATA_KEY_BYTES = 32
    const val WRAPPED_KEY_BYTES = DATA_KEY_BYTES + TAG_BYTES
    const val HEADER_V3_BYTES = 4 + IV_LENGTH + WRAPPED_KEY_BYTES + IV_LENGTH
    const val CHUNK_OVERHEAD_BYTES = 4 + TAG_BYTES
    const val PROGRESS_INTERVAL_MS = 250L

    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KEY_ALGORITHM = "AES"
    internal val MAGIC_V3 = byteArrayOf('C'.code.toByte(), 'H'.code.toByte(), 'V'.code.toByte(), '3'.code.toByte())
    private val MAGIC_V2 = byteArrayOf('C'.code.toByte(), 'H'.code.toByte(), 'V'.code.toByte(), '2'.code.toByte())
    private val random = SecureRandom()

    /** Wraps and unwraps the per-file data key. Implemented with Android Keystore in the app. */
    interface KeyBox {
        fun wrap(dataKey: ByteArray): WrappedKey
        fun unwrap(iv: ByteArray, wrappedKey: ByteArray): ByteArray
        fun legacyDecryptCipher(iv: ByteArray): Cipher
    }

    class WrappedKey(val iv: ByteArray, val wrappedKey: ByteArray)

    /**
     * Encrypts [input] into [output] in chunks and returns the number of plain bytes.
     * [onChunk] receives the plain bytes processed so far; it is always called once at the end.
     * The caller owns and closes the streams.
     */
    fun encrypt(
        input: InputStream,
        output: OutputStream,
        keyBox: KeyBox,
        chunkSize: Int = CHUNK_SIZE,
        onChunk: ((Long) -> Unit)? = null,
        clock: () -> Long = { System.nanoTime() / 1_000_000L }
    ): Long {
        require(chunkSize in 1..CHUNK_SIZE) { "Invalid chunk size" }
        val dataKey = ByteArray(DATA_KEY_BYTES).also { random.nextBytes(it) }
        try {
            val wrapped = keyBox.wrap(dataKey)
            val baseIv = ByteArray(IV_LENGTH).also { random.nextBytes(it) }
            output.write(MAGIC_V3)
            output.write(wrapped.iv)
            output.write(wrapped.wrappedKey)
            output.write(baseIv)
            return writeChunks(input, output, dataKey, baseIv, chunkSize, onChunk, clock)
        } finally {
            dataKey.fill(0)
        }
    }

    /**
     * Writes a chunked, AES-256-GCM encrypted payload with the given data key and base nonce.
     * Shared by the V3 vault format and the backup format. Returns the number of plain bytes.
     */
    fun writeChunks(
        input: InputStream,
        output: OutputStream,
        dataKey: ByteArray,
        baseIv: ByteArray,
        chunkSize: Int = CHUNK_SIZE,
        onChunk: ((Long) -> Unit)? = null,
        clock: () -> Long = { System.nanoTime() / 1_000_000L }
    ): Long {
        require(chunkSize in 1..CHUNK_SIZE) { "Invalid chunk size" }
        require(baseIv.size == IV_LENGTH) { "Invalid IV" }
        val keySpec = SecretKeySpec(dataKey, KEY_ALGORITHM)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val buffer = ByteArray(chunkSize)
        var processed = 0L
        var counter = 0L
        var lastReport = 0L
        var lastReportedBytes = -1L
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
                val now = clock()
                if (read < chunkSize || now - lastReport >= PROGRESS_INTERVAL_MS) {
                    lastReport = now
                    lastReportedBytes = processed
                    onChunk(processed)
                }
            }
            if (read < chunkSize) break
        }
        output.flush()
        if (onChunk != null && lastReportedBytes != processed) onChunk(processed)
        return processed
    }

    /** Reads and decrypts a chunked payload until the end of [input]. */
    fun readChunks(input: InputStream, output: OutputStream, dataKey: ByteArray, baseIv: ByteArray) {
        require(baseIv.size == IV_LENGTH) { "Invalid IV" }
        val keySpec = SecretKeySpec(dataKey, KEY_ALGORITHM)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val lengthBytes = ByteArray(4)
        var counter = 0L
        while (true) {
            val prefix = readUpTo(input, lengthBytes, lengthBytes.size)
            if (prefix == 0) break
            if (prefix < lengthBytes.size) throw IOException("Vault file is corrupted")
            val plainLength = bytesToInt(lengthBytes)
            if (plainLength <= 0 || plainLength > CHUNK_SIZE) throw IOException("Vault file is corrupted")
            val encrypted = input.readExact(plainLength + TAG_BYTES)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, chunkNonce(baseIv, counter)))
            output.write(cipher.doFinal(encrypted))
            counter++
        }
        output.flush()
    }

    /** Decrypts a V3, V2 or V1 container. The caller owns and closes the streams. */
    fun decrypt(input: InputStream, output: OutputStream, keyBox: KeyBox) {
        val first = input.readExact(4)
        when {
            first.contentEquals(MAGIC_V3) -> decryptV3(input, output, keyBox)
            first.contentEquals(MAGIC_V2) -> decryptV2(input, output, keyBox)
            else -> decryptV1(input, output, keyBox, first)
        }
    }

    private fun decryptV3(input: InputStream, output: OutputStream, keyBox: KeyBox) {
        val wrapIv = input.readExact(IV_LENGTH)
        val wrappedKey = input.readExact(WRAPPED_KEY_BYTES)
        val dataKey = keyBox.unwrap(wrapIv, wrappedKey)
        try {
            val baseIv = input.readExact(IV_LENGTH)
            readChunks(input, output, dataKey, baseIv)
        } finally {
            dataKey.fill(0)
        }
    }

    private fun decryptV2(input: InputStream, output: OutputStream, keyBox: KeyBox) {
        val wrapIv = input.readExact(IV_LENGTH)
        val wrappedKey = input.readExact(WRAPPED_KEY_BYTES)
        val dataKey = keyBox.unwrap(wrapIv, wrappedKey)
        try {
            val dataIv = input.readExact(IV_LENGTH)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(dataKey, KEY_ALGORITHM), GCMParameterSpec(TAG_BITS, dataIv))
            }
            val stream = CipherInputStream(input, cipher)
            copyStream(stream, output)
            output.flush()
        } finally {
            dataKey.fill(0)
        }
    }

    private fun decryptV1(input: InputStream, output: OutputStream, keyBox: KeyBox, prefix: ByteArray) {
        val iv = ByteArray(IV_LENGTH)
        prefix.copyInto(iv, 0, 0, 4)
        input.readFully(iv, 4, IV_LENGTH - 4)
        val cipher = keyBox.legacyDecryptCipher(iv)
        val stream = CipherInputStream(input, cipher)
        copyStream(stream, output)
        output.flush()
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) output.write(buffer, 0, read)
        }
    }

    internal fun chunkNonce(baseIv: ByteArray, counter: Long): ByteArray {
        val nonce = baseIv.copyOf()
        for (i in 0 until 8) {
            val value = ((counter ushr ((7 - i) * 8)) and 0xFFL).toInt()
            nonce[4 + i] = (nonce[4 + i].toInt() xor value).toByte()
        }
        return nonce
    }

    internal fun intToBytes(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte()
    )

    internal fun bytesToInt(bytes: ByteArray): Int =
        ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)

    internal fun InputStream.readExact(count: Int): ByteArray {
        val buffer = ByteArray(count)
        readFully(buffer, 0, count)
        return buffer
    }

    internal fun InputStream.readFully(buffer: ByteArray, offset: Int, count: Int) {
        var read = 0
        while (read < count) {
            val got = read(buffer, offset + read, count - read)
            if (got < 0) throw IOException("Vault file is corrupted")
            read += got
        }
    }

    /** Reads until [count] bytes are read or the stream ends. Returns the bytes read. */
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
