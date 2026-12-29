package com.redmola.calchider.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * JVM tests for the pure vault container codec (CHV3 chunked format + legacy V1/V2 formats).
 * Uses a software KeyBox instead of the Android Keystore.
 */
class VaultCodecTest {

    private val box = SoftwareKeyBox(seed = 1)

    private fun pattern(size: Int, start: Int = 0): ByteArray = ByteArray(size) { i ->
        val v = start + i
        ((v * 31) xor (v shr 8) xor (v shr 16)).toByte()
    }

    private fun encrypt(
        plain: ByteArray,
        chunkSize: Int = VaultCodec.CHUNK_SIZE,
        onChunk: ((Long) -> Unit)? = null,
        clock: (() -> Long)? = null
    ): ByteArray {
        val out = ByteArrayOutputStream()
        if (clock != null) {
            VaultCodec.encrypt(ByteArrayInputStream(plain), out, box, chunkSize, onChunk, clock)
        } else {
            VaultCodec.encrypt(ByteArrayInputStream(plain), out, box, chunkSize, onChunk)
        }
        return out.toByteArray()
    }

    private fun decrypt(data: ByteArray, keyBox: VaultCodec.KeyBox = box): ByteArray {
        val out = ByteArrayOutputStream()
        VaultCodec.decrypt(ByteArrayInputStream(data), out, keyBox)
        return out.toByteArray()
    }

    @Test
    fun roundTripSmallFile() {
        val plain = pattern(1234)
        val encrypted = encrypt(plain)
        assertEquals("CHV3", String(encrypted, 0, 4, Charsets.US_ASCII))
        assertArrayEquals(plain, decrypt(encrypted))
    }

    @Test
    fun emptyFileRoundTrip() {
        val progress = ArrayList<Long>()
        val encrypted = encrypt(ByteArray(0), onChunk = { progress.add(it) })
        assertEquals(VaultCodec.HEADER_V3_BYTES, encrypted.size)
        assertEquals(0, decrypt(encrypted).size)
        assertEquals(listOf(0L), progress)
    }

    @Test
    fun exactChunkBoundariesRoundTrip() {
        val chunk = 1024
        val sizes = intArrayOf(1, chunk - 1, chunk, chunk + 1, chunk * 2, chunk * 2 + 1)
        for (size in sizes) {
            val plain = pattern(size)
            val encrypted = encrypt(plain, chunkSize = chunk)
            val chunks = (size + chunk - 1) / chunk
            assertEquals(
                "container size for $size bytes",
                VaultCodec.HEADER_V3_BYTES + size + chunks * VaultCodec.CHUNK_OVERHEAD_BYTES,
                encrypted.size
            )
            assertArrayEquals("round trip for $size bytes", plain, decrypt(encrypted))
        }
    }

    @Test
    fun firstChunkLengthPrefixMatchesChunkSize() {
        val chunk = 4096
        val encrypted = encrypt(pattern(chunk + 10), chunkSize = chunk)
        val prefix = encrypted.copyOfRange(VaultCodec.HEADER_V3_BYTES, VaultCodec.HEADER_V3_BYTES + 4)
        assertEquals(chunk, VaultCodec.bytesToInt(prefix))
    }

    @Test
    fun fileLargerThanTwoMegabytesRoundTrip() {
        val twoMb = 2 * 1024 * 1024
        val plain = pattern(twoMb * 2 + 123_457)
        val progress = ArrayList<Long>()
        val encrypted = encrypt(plain, onChunk = { progress.add(it) })
        val chunks = 3 // 2 MB + 2 MB + ~120 KB
        assertEquals(
            VaultCodec.HEADER_V3_BYTES + plain.size + chunks * VaultCodec.CHUNK_OVERHEAD_BYTES,
            encrypted.size
        )
        assertArrayEquals(plain, decrypt(encrypted))
        assertEquals(plain.size.toLong(), progress.last())
        assertTrue("progress must not decrease", progress.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test
    fun progressIsReportedAtMostEveryIntervalAndAlwaysAtTheEnd() {
        var now = 0L
        val progress = ArrayList<Long>()
        encrypt(pattern(2500), chunkSize = 1000, onChunk = { progress.add(it) }, clock = {
            now += 1000
            now
        })
        assertEquals(listOf(1000L, 2000L, 2500L), progress)
    }

    @Test
    fun progressForExactMultipleOfChunkSizeEndsAtTotal() {
        val progress = ArrayList<Long>()
        encrypt(pattern(3000), chunkSize = 1000, onChunk = { progress.add(it) }, clock = { 1_000_000L })
        assertEquals(3000L, progress.last())
        assertEquals(progress.distinct(), progress)
    }

    @Test
    fun eachChunkUsesADifferentNonce() {
        val chunk = 512
        val plain = pattern(chunk * 3)
        val first = encrypt(plain, chunkSize = chunk)
        val second = encrypt(plain, chunkSize = chunk)
        // Random data key and IV per file: the same plaintext must not produce the same container.
        assertTrue(!first.contentEquals(second))
        // Same plaintext bytes encrypted under different chunks must not share ciphertext blocks.
        val bodyStart = VaultCodec.HEADER_V3_BYTES + 4
        val chunkCipherLen = chunk + VaultCodec.TAG_BYTES
        val chunk1 = first.copyOfRange(bodyStart, bodyStart + chunkCipherLen)
        val chunk2 = first.copyOfRange(
            bodyStart + chunkCipherLen + 4,
            bodyStart + chunkCipherLen * 2 + 4
        )
        assertTrue(!chunk1.contentEquals(chunk2))
    }

    @Test
    fun corruptedCiphertextFails() {
        val encrypted = encrypt(pattern(5000), chunkSize = 1024)
        encrypted[VaultCodec.HEADER_V3_BYTES + 4 + 10] =
            (encrypted[VaultCodec.HEADER_V3_BYTES + 4 + 10].toInt() xor 0x01).toByte()
        assertThrows(Exception::class.java) { decrypt(encrypted) }
    }

    @Test
    fun corruptedAuthTagOfLastChunkFails() {
        val encrypted = encrypt(pattern(3000), chunkSize = 1024)
        encrypted[encrypted.size - 1] = (encrypted[encrypted.size - 1].toInt() xor 0x40).toByte()
        assertThrows(Exception::class.java) { decrypt(encrypted) }
    }

    @Test
    fun corruptedChunkLengthPrefixFails() {
        val encrypted = encrypt(pattern(3000), chunkSize = 1024)
        val tooLarge = encrypted.copyOf()
        val huge = VaultCodec.intToBytes(VaultCodec.CHUNK_SIZE + 1)
        huge.copyInto(tooLarge, VaultCodec.HEADER_V3_BYTES)
        assertThrows(IOException::class.java) { decrypt(tooLarge) }

        val zero = encrypted.copyOf()
        VaultCodec.intToBytes(0).copyInto(zero, VaultCodec.HEADER_V3_BYTES)
        assertThrows(IOException::class.java) { decrypt(zero) }

        val negative = encrypted.copyOf()
        VaultCodec.intToBytes(-5).copyInto(negative, VaultCodec.HEADER_V3_BYTES)
        assertThrows(IOException::class.java) { decrypt(negative) }
    }

    @Test
    fun truncatedHeaderFails() {
        val encrypted = encrypt(pattern(100))
        assertThrows(IOException::class.java) {
            decrypt(encrypted.copyOf(VaultCodec.HEADER_V3_BYTES - 1))
        }
        assertThrows(IOException::class.java) { decrypt(ByteArray(0)) }
    }

    @Test
    fun truncatedChunkFails() {
        val encrypted = encrypt(pattern(3000), chunkSize = 1024)
        assertThrows(IOException::class.java) { decrypt(encrypted.copyOf(encrypted.size - 1)) }
        assertThrows(IOException::class.java) {
            decrypt(encrypted.copyOf(VaultCodec.HEADER_V3_BYTES + 2))
        }
    }

    @Test
    fun wrongKeystoreKeyCannotDecryptV3() {
        val encrypted = encrypt(pattern(2000))
        val otherBox = SoftwareKeyBox(seed = 2)
        assertThrows(Exception::class.java) { decrypt(encrypted, otherBox) }
    }

    @Test
    fun v2FormatIsReadable() {
        val plain = pattern(5000)
        assertArrayEquals(plain, decrypt(box.buildV2(plain)))
    }

    @Test
    fun v2EmptyPayloadIsReadable() {
        assertEquals(0, decrypt(box.buildV2(ByteArray(0))).size)
    }

    @Test
    fun v1FormatIsReadable() {
        val plain = pattern(4321)
        assertArrayEquals(plain, decrypt(box.buildV1(plain)))
    }

    @Test
    fun mixedFilesDecryptIndependently() {
        val v1 = box.buildV1(pattern(777, start = 1))
        val v2 = box.buildV2(pattern(888, start = 2))
        val v3 = encrypt(pattern(4096 + 3, start = 3), chunkSize = 1024)
        assertArrayEquals(pattern(777, start = 1), decrypt(v1))
        assertArrayEquals(pattern(888, start = 2), decrypt(v2))
        assertArrayEquals(pattern(4096 + 3, start = 3), decrypt(v3))
    }

    /** Software stand-in for the Android Keystore: wraps with AES-GCM under fixed JVM keys. */
    private class SoftwareKeyBox(seed: Int) : VaultCodec.KeyBox {
        private val random = SecureRandom().apply { setSeed(seed.toLong() * 7919L + 17L) }
        private val wrapKey: SecretKeySpec
        private val legacyKey: SecretKeySpec

        init {
            val wrapBytes = ByteArray(32).also { random.nextBytes(it) }
            val legacyBytes = ByteArray(32).also { random.nextBytes(it) }
            wrapKey = SecretKeySpec(wrapBytes, "AES")
            legacyKey = SecretKeySpec(legacyBytes, "AES")
        }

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

        /** Builds a V2 container: "CHV2" | wrapIv | wrappedKey | dataIv | single GCM payload. */
        fun buildV2(plain: ByteArray): ByteArray {
            val dataKey = ByteArray(VaultCodec.DATA_KEY_BYTES).also { random.nextBytes(it) }
            val wrapped = wrap(dataKey)
            val dataIv = ByteArray(VaultCodec.IV_LENGTH).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(dataKey, "AES"), GCMParameterSpec(VaultCodec.TAG_BITS, dataIv))
            val body = cipher.doFinal(plain)
            val out = ByteArrayOutputStream()
            out.write("CHV2".toByteArray(Charsets.US_ASCII))
            out.write(wrapped.iv)
            out.write(wrapped.wrappedKey)
            out.write(dataIv)
            out.write(body)
            return out.toByteArray()
        }

        /** Builds a legacy V1 container: iv | single GCM payload encrypted by the legacy key. */
        fun buildV1(plain: ByteArray): ByteArray {
            val iv = ByteArray(VaultCodec.IV_LENGTH).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, legacyKey, GCMParameterSpec(VaultCodec.TAG_BITS, iv))
            val out = ByteArrayOutputStream()
            out.write(iv)
            out.write(cipher.doFinal(plain))
            return out.toByteArray()
        }
    }
}
