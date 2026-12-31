package com.redmola.calchider.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Tests the random-access reader used to stream videos straight from encrypted V3 vault files.
 * Uses a software key box instead of the Android Keystore.
 */
class VaultRandomReaderTest {

    private val box = TestKeyBox()

    private fun pattern(size: Int): ByteArray = ByteArray(size) { i ->
        val v = i
        ((v * 31) xor (v shr 8) xor (v shr 16)).toByte()
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(plain.size + 256)
        VaultCodec.encrypt(ByteArrayInputStream(plain), out, box)
        return out.toByteArray()
    }

    private fun tempEncrypted(plain: ByteArray): File {
        val file = File.createTempFile("vault-reader-test", ".enc")
        file.deleteOnExit()
        file.writeBytes(encrypt(plain))
        return file
    }

    @Test
    fun readsWholeMultiChunkFileInOrder() {
        val plain = pattern(VaultCodec.CHUNK_SIZE * 2 + 12345)
        val file = tempEncrypted(plain)
        VaultRandomReader(file, box).use { reader ->
            assertEquals(plain.size.toLong(), reader.size)
            val out = ByteArray(plain.size)
            var position = 0
            while (position < out.size) {
                val read = reader.read(position.toLong(), out, position, out.size - position)
                check(read > 0)
                position += read
            }
            assertArrayEquals(plain, out)
        }
    }

    @Test
    fun readsRangesAcrossChunkBoundaries() {
        val plain = pattern(VaultCodec.CHUNK_SIZE * 2 + 777)
        val file = tempEncrypted(plain)
        val chunk = VaultCodec.CHUNK_SIZE
        val ranges = listOf(
            0 to 10,
            chunk - 5 to 10,
            chunk - 1 to 2,
            chunk to 1,
            chunk + 100 to 4096,
            chunk * 2 - 3 to 20,
            plain.size - 50 to 50,
            plain.size - 1 to 1
        )
        VaultRandomReader(file, box).use { reader ->
            for ((start, length) in ranges) {
                val buffer = ByteArray(length)
                val read = reader.read(start.toLong(), buffer, 0, length)
                assertEquals("range $start+$length", length, read)
                assertArrayEquals(
                    "range $start+$length",
                    plain.copyOfRange(start, start + length),
                    buffer
                )
            }
        }
    }

    @Test
    fun readsAtOffsetInsideBufferAndStopsAtEnd() {
        val plain = pattern(VaultCodec.CHUNK_SIZE + 100)
        val file = tempEncrypted(plain)
        VaultRandomReader(file, box).use { reader ->
            val buffer = ByteArray(200)
            val read = reader.read(plain.size - 60L, buffer, 40, 100)
            assertEquals(60, read)
            assertArrayEquals(
                plain.copyOfRange(plain.size - 60, plain.size),
                buffer.copyOfRange(40, 100)
            )
            assertEquals(-1, reader.read(plain.size.toLong(), buffer, 0, 10))
            assertEquals(-1, reader.read(plain.size + 10L, buffer, 0, 10))
            assertEquals(0, reader.read(0, buffer, 0, 0))
        }
    }

    @Test
    fun emptyFileHasZeroSize() {
        val file = tempEncrypted(ByteArray(0))
        VaultRandomReader(file, box).use { reader ->
            assertEquals(0L, reader.size)
            assertEquals(-1, reader.read(0, ByteArray(4), 0, 4))
        }
    }

    @Test
    fun onlyReadsNeededChunks() {
        val plain = pattern(VaultCodec.CHUNK_SIZE + 500)
        val file = tempEncrypted(plain)
        // Flip a byte near the end of the file (inside the last chunk).
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(raf.length() - 10)
            val original = raf.readByte().toInt()
            raf.seek(raf.length() - 10)
            raf.write(original xor 0xFF)
        }
        VaultRandomReader(file, box).use { reader ->
            // The first chunk must still read fine, because the damaged chunk is never touched.
            val head = ByteArray(4096)
            assertEquals(4096, reader.read(0, head, 0, head.size))
            assertArrayEquals(plain.copyOfRange(0, 4096), head)
            // Reading the damaged chunk fails instead of returning bad data.
            assertThrows(Exception::class.java) {
                reader.read(VaultCodec.CHUNK_SIZE.toLong(), ByteArray(500), 0, 500)
            }
        }
    }

    @Test
    fun rejectsLegacyAndShortFiles() {
        val v2 = File.createTempFile("vault-reader-v2", ".enc")
        v2.deleteOnExit()
        v2.writeBytes("CHV2".toByteArray(Charsets.US_ASCII) + ByteArray(VaultCodec.HEADER_V3_BYTES))
        assertThrows(IOException::class.java) { VaultRandomReader(v2, box).close() }
        val short = File.createTempFile("vault-reader-short", ".enc")
        short.deleteOnExit()
        short.writeBytes(ByteArray(10))
        assertThrows(IOException::class.java) { VaultRandomReader(short, box).close() }
    }

    @Test
    fun readAfterCloseFails() {
        val file = tempEncrypted(pattern(1000))
        val reader = VaultRandomReader(file, box)
        reader.close()
        assertThrows(Exception::class.java) {
            reader.read(0, ByteArray(10), 0, 10)
        }
    }

    private class TestKeyBox : VaultCodec.KeyBox {
        private val random = SecureRandom().apply { setSeed(4242L) }
        private val wrapKey = SecretKeySpec(ByteArray(32).also { random.nextBytes(it) }, "AES")
        private val legacyKey = SecretKeySpec(ByteArray(32).also { random.nextBytes(it) }, "AES")

        override fun wrap(dataKey: ByteArray): VaultCodec.WrappedKey {
            val iv = ByteArray(VaultCodec.IV_LENGTH).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, wrapKey, GCMParameterSpec(VaultCodec.TAG_BITS, iv))
            return VaultCodec.WrappedKey(iv, cipher.doFinal(dataKey))
        }

        override fun unwrap(iv: ByteArray, wrappedKey: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, wrapKey, GCMParameterSpec(VaultCodec.TAG_BITS, iv))
            return cipher.doFinal(wrappedKey)
        }

        override fun legacyDecryptCipher(iv: ByteArray): Cipher {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, legacyKey, GCMParameterSpec(VaultCodec.TAG_BITS, iv))
            return cipher
        }
    }
}
