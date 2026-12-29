package com.redmola.calchider.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class BackupCodecTest {

    private fun pattern(size: Int): ByteArray = ByteArray(size) { i ->
        ((i * 131) xor (i shr 7) xor 0x5A).toByte()
    }

    private fun encrypt(plain: ByteArray, password: String): ByteArray {
        val out = ByteArrayOutputStream()
        BackupCodec.encrypt(ByteArrayInputStream(plain), out, password)
        return out.toByteArray()
    }

    private fun decrypt(data: ByteArray, password: String): ByteArray {
        val out = ByteArrayOutputStream()
        BackupCodec.decrypt(ByteArrayInputStream(data), out, password)
        return out.toByteArray()
    }

    @Test
    fun roundTripSmallBackup() {
        val plain = pattern(1500)
        val encrypted = encrypt(plain, "backup-pw-1")
        assertEquals("CHB1", String(encrypted, 0, 4, Charsets.US_ASCII))
        assertEquals(BackupCodec.HEADER_BYTES + plain.size + VaultCodec.CHUNK_OVERHEAD_BYTES, encrypted.size)
        assertArrayEquals(plain, decrypt(encrypted, "backup-pw-1"))
    }

    @Test
    fun roundTripBackupLargerThanTwoMegabytes() {
        val plain = pattern(2 * 1024 * 1024 + 333)
        val progress = ArrayList<Long>()
        val out = ByteArrayOutputStream()
        BackupCodec.encrypt(ByteArrayInputStream(plain), out, "backup-pw-2") { progress.add(it) }
        val encrypted = out.toByteArray()
        val chunks = 2
        assertEquals(
            BackupCodec.HEADER_BYTES + plain.size + chunks * VaultCodec.CHUNK_OVERHEAD_BYTES,
            encrypted.size
        )
        assertEquals(plain.size.toLong(), progress.last())
        assertArrayEquals(plain, decrypt(encrypted, "backup-pw-2"))
    }

    @Test
    fun emptyBackupRoundTrip() {
        val encrypted = encrypt(ByteArray(0), "backup-pw-3")
        assertEquals(BackupCodec.HEADER_BYTES, encrypted.size)
        assertEquals(0, decrypt(encrypted, "backup-pw-3").size)
    }

    @Test
    fun wrongPasswordFails() {
        val encrypted = encrypt(pattern(3000), "correct-password")
        assertThrows(Exception::class.java) { decrypt(encrypted, "wrong-password") }
    }

    @Test
    fun tamperedBackupFails() {
        val encrypted = encrypt(pattern(3000), "backup-pw-4")
        encrypted[encrypted.size - 5] = (encrypted[encrypted.size - 5].toInt() xor 0x11).toByte()
        assertThrows(Exception::class.java) { decrypt(encrypted, "backup-pw-4") }
    }

    @Test
    fun shortPasswordIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            encrypt(pattern(10), "abc")
        }
    }

    @Test
    fun invalidHeaderFails() {
        assertThrows(Exception::class.java) { decrypt("not-a-backup-file".toByteArray(), "backup-pw-5") }
        assertThrows(Exception::class.java) { decrypt(ByteArray(0), "backup-pw-5") }
    }
}
