package com.redmola.calchider.vault

import android.media.MediaDataSource
import com.redmola.calchider.security.VaultRandomReader
import java.io.IOException

/**
 * Lets MediaPlayer read a video/audio file straight from its encrypted vault file.
 * MediaPlayer asks for byte ranges; [VaultRandomReader] decrypts only those chunks.
 * Closing this source closes the reader and wipes the key.
 */
class VaultMediaDataSource(private val reader: VaultRandomReader) : MediaDataSource() {
    @Throws(IOException::class)
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
        reader.read(position, buffer, offset, size)

    override fun getSize(): Long = reader.size

    override fun close() {
        reader.close()
    }
}
