package com.redmola.calchider.security

import com.redmola.calchider.security.VaultCodec.readExact
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Password protected backup container. Pure JVM code, unit tested.
 *
 * Layout: "CHB1" | salt(16) | iterations(4) | baseIv(12) | chunked AES-256-GCM payload.
 * The payload key is derived from the password with PBKDF2-HMAC-SHA256, and the payload uses
 * the same chunked format as vault files ([VaultCodec.writeChunks]), so large backups never
 * need to be held in memory at once.
 */
object BackupCodec {
    const val MIN_PASSWORD_LENGTH = 4
    const val SALT_BYTES = 16
    const val ITERATIONS = 120_000
    const val HEADER_BYTES = 4 + SALT_BYTES + 4 + VaultCodec.IV_LENGTH
    private const val MAX_ITERATIONS = 2_000_000
    private val MAGIC = byteArrayOf('C'.code.toByte(), 'H'.code.toByte(), 'B'.code.toByte(), '1'.code.toByte())
    private val random = SecureRandom()

    fun encrypt(
        input: InputStream,
        output: OutputStream,
        password: String,
        onProgress: ((Long) -> Unit)? = null
    ): Long {
        require(password.length >= MIN_PASSWORD_LENGTH) { "Password is too short" }
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val baseIv = ByteArray(VaultCodec.IV_LENGTH).also { random.nextBytes(it) }
        val key = deriveKey(password, salt, ITERATIONS)
        try {
            output.write(MAGIC)
            output.write(salt)
            output.write(VaultCodec.intToBytes(ITERATIONS))
            output.write(baseIv)
            return VaultCodec.writeChunks(input, output, key, baseIv, onChunk = onProgress)
        } finally {
            key.fill(0)
        }
    }

    fun decrypt(input: InputStream, output: OutputStream, password: String) {
        val header = input.readExact(HEADER_BYTES)
        if (header.size < HEADER_BYTES) throw IOException("Invalid backup file")
        for (i in MAGIC.indices) {
            if (header[i] != MAGIC[i]) throw IOException("Invalid backup file")
        }
        val salt = header.copyOfRange(4, 4 + SALT_BYTES)
        val iterations = VaultCodec.bytesToInt(header.copyOfRange(4 + SALT_BYTES, 4 + SALT_BYTES + 4))
        if (iterations !in 1..MAX_ITERATIONS) throw IOException("Invalid backup file")
        val baseIv = header.copyOfRange(4 + SALT_BYTES + 4, HEADER_BYTES)
        val key = deriveKey(password, salt, iterations)
        try {
            VaultCodec.readChunks(input, output, key, baseIv)
        } finally {
            key.fill(0)
        }
    }

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}
