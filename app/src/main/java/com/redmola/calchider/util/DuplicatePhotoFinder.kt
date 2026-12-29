package com.redmola.calchider.util

import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * Finds duplicate gallery photos by exact content (same size + same SHA-256).
 * Pure JVM code, unit tested. Photos are grouped by size first, so only files with a
 * same-size sibling are ever hashed, which keeps scanning large galleries fast.
 */
object DuplicatePhotoFinder {
    data class Photo(val id: Long, val size: Long, val dateAdded: Long)

    /**
     * Returns ids of photos whose content equals an earlier photo of the same size.
     * The first photo of each identical group (oldest by dateAdded, then smallest id) is kept.
     * Photos with unknown size or unreadable content (hashOf returns null) are never removed.
     */
    fun findDuplicates(photos: List<Photo>, hashOf: (Long) -> String?): List<Long> {
        val ordered = photos.sortedWith(compareBy<Photo> { it.dateAdded }.thenBy { it.id })
        val sizeGroups = ordered.filter { it.size > 0 }.groupBy { it.size }.filterValues { it.size > 1 }
        val seen = HashSet<String>()
        val duplicates = ArrayList<Long>()
        for ((size, group) in sizeGroups) {
            for (photo in group) {
                val hash = hashOf(photo.id) ?: continue
                val key = "$size:$hash"
                if (!seen.add(key)) duplicates.add(photo.id)
            }
        }
        return duplicates
    }

    /** SHA-256 of the stream as lowercase hex. Does not close the stream. */
    fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) digest.update(buffer, 0, read)
        }
        val bytes = digest.digest()
        val builder = StringBuilder(bytes.size * 2)
        for (b in bytes) builder.append(String.format(Locale.US, "%02x", b))
        return builder.toString()
    }
}
