package com.redmola.calchider.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android entry point for vault encryption. The container format logic lives in [VaultCodec];
 * this class only supplies the Android Keystore key that wraps each file's data key.
 */
object CryptoManager {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "calchider_vault_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private val keyBox = object : VaultCodec.KeyBox {
        override fun wrap(dataKey: ByteArray): VaultCodec.WrappedKey {
            val cipher = keystoreEncryptCipher()
            val wrapped = cipher.doFinal(dataKey)
            return VaultCodec.WrappedKey(cipher.iv, wrapped)
        }

        override fun unwrap(iv: ByteArray, wrappedKey: ByteArray): ByteArray {
            return keystoreDecryptCipher(iv).doFinal(wrappedKey)
        }

        override fun legacyDecryptCipher(iv: ByteArray): Cipher = keystoreDecryptCipher(iv)
    }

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
            init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(VaultCodec.TAG_BITS, iv))
        }
    }

    /** Encrypts [input] into [output] in 2 MB chunks. Returns the number of plain bytes. */
    fun encrypt(input: InputStream, output: OutputStream, onChunk: ((Long) -> Unit)? = null): Long {
        return VaultCodec.encrypt(input, output, keyBox, onChunk = onChunk)
    }

    fun decrypt(input: InputStream, output: OutputStream) {
        VaultCodec.decrypt(input, output, keyBox)
    }

    /** Opens a V3 vault file for random-access streaming without making a temp copy. */
    fun openRandomReader(file: java.io.File): VaultRandomReader = VaultRandomReader(file, keyBox)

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
}
