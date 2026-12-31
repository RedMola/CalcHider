package com.redmola.calchider.security

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Random-access reader for V3 vault files. Each 2 MB chunk is encrypted on its own, so this
 * reads and decrypts only the chunks needed for a byte range. Videos and audio can therefore
 * start playing (and seek) right away without decrypting the whole file to a temp copy.
 *
 * Pure JVM code, unit tested. [read] and [close] are thread-safe.
 */
class VaultRandomReader(file: File, keyBox: VaultCodec.KeyBox) : Closeable {
    private val raf: RandomAccessFile
    private val keySpec: SecretKeySpec
    private val baseIv: ByteArray
    private val headerSize: Int
    private val recordSize: Long
    private var dataKey: ByteArray? = null
    private var cipher: Cipher? = null

    /** Total size of the plain (decrypted) data in bytes. */
    val size: Long

    private val cache = object : LinkedHashMap<Long, ByteArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
            size > MAX_CACHED_CHUNKS
    }

    init {
        headerSize = VaultCodec.HEADER_V3_BYTES
        recordSize = 4L + VaultCodec.CHUNK_SIZE + VaultCodec.TAG_BYTES
        var stream: RandomAccessFile? = null
        var key: ByteArray? = null
        try {
            stream = RandomAccessFile(file, "r")
            val fileLength = stream.length()
            if (fileLength < headerSize) throw IOException("Vault file is corrupted")
            val header = ByteArray(headerSize)
            stream.readFully(header)
            if (!header.copyOfRange(0, 4).contentEquals(VaultCodec.MAGIC_V3)) {
                throw IOException("Not a V3 vault file")
            }
            val wrapIv = header.copyOfRange(4, 4 + VaultCodec.IV_LENGTH)
            val wrappedKey = header.copyOfRange(
                4 + VaultCodec.IV_LENGTH,
                4 + VaultCodec.IV_LENGTH + VaultCodec.WRAPPED_KEY_BYTES
            )
            baseIv = header.copyOfRange(headerSize - VaultCodec.IV_LENGTH, headerSize)
            key = keyBox.unwrap(wrapIv, wrappedKey)
            if (key.size != VaultCodec.DATA_KEY_BYTES) throw IOException("Vault file is corrupted")
            dataKey = key
            keySpec = SecretKeySpec(key, "AES")
            raf = stream

            val payloadLength = fileLength - headerSize
            if (payloadLength == 0L) {
                size = 0L
            } else {
                val chunkCount = (payloadLength + recordSize - 1) / recordSize
                val lastRecord = payloadLength - (chunkCount - 1) * recordSize
                val lastPlain = lastRecord - 4L - VaultCodec.TAG_BYTES
                if (lastPlain <= 0 || lastPlain > VaultCodec.CHUNK_SIZE) {
                    throw IOException("Vault file is corrupted")
                }
                size = (chunkCount - 1) * VaultCodec.CHUNK_SIZE + lastPlain
            }
        } catch (t: Throwable) {
            runCatching { stream?.close() }
            key?.fill(0)
            throw t
        }
    }

    /**
     * Reads up to [length] plain bytes starting at [position] into [buffer] at [offset].
     * Returns the number of bytes read, or -1 when [position] is at or past the end.
     */
    @Synchronized
    @Throws(IOException::class)
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position < 0 || position >= size) return -1
        val available = minOf(length.toLong(), size - position).toInt()
        var done = 0
        while (done < available) {
            val pos = position + done
            val chunkIndex = pos / VaultCodec.CHUNK_SIZE
            val offsetInChunk = (pos % VaultCodec.CHUNK_SIZE).toInt()
            val chunk = loadChunk(chunkIndex)
            val count = minOf(available - done, chunk.size - offsetInChunk)
            System.arraycopy(chunk, offsetInChunk, buffer, offset + done, count)
            done += count
        }
        return done
    }

    @Throws(IOException::class)
    private fun loadChunk(index: Long): ByteArray {
        cache[index]?.let { return it }
        val recordOffset = headerSize + index * recordSize
        if (recordOffset + 4 > raf.length()) throw IOException("Vault file is corrupted")
        raf.seek(recordOffset)
        val lengthBytes = ByteArray(4)
        raf.readFully(lengthBytes)
        val plainLength = VaultCodec.bytesToInt(lengthBytes)
        if (plainLength <= 0 || plainLength > VaultCodec.CHUNK_SIZE) {
            throw IOException("Vault file is corrupted")
        }
        val encrypted = ByteArray(plainLength + VaultCodec.TAG_BYTES)
        raf.readFully(encrypted)
        val c = cipher ?: Cipher.getInstance("AES/GCM/NoPadding").also { cipher = it }
        c.init(
            Cipher.DECRYPT_MODE,
            keySpec,
            GCMParameterSpec(VaultCodec.TAG_BITS, VaultCodec.chunkNonce(baseIv, index))
        )
        val plain = c.doFinal(encrypted)
        cache[index] = plain
        return plain
    }

    @Synchronized
    override fun close() {
        cache.clear()
        dataKey?.fill(0)
        dataKey = null
        cipher = null
        runCatching { raf.close() }
    }

    companion object {
        /** Enough for smooth playback while keeping memory use at a few MB. */
        private const val MAX_CACHED_CHUNKS = 4
    }
}
