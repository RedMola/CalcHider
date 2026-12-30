package com.redmola.calchider.util

/**
 * Finds visually similar photos using a 64-bit difference hash (dHash).
 * Pure JVM code, unit tested. Photos are clustered against a cluster's keeper and the
 * largest file of each cluster is kept, because big similarity scans delete files.
 */
object SimilarPhotoFinder {
    /** Two 64-bit hashes at or below this Hamming distance count as the same picture. */
    const val DEFAULT_THRESHOLD = 4
    private const val MIN_DETAIL_BITS = 4

    data class Photo(val id: Long, val hash: Long, val size: Long, val dateAdded: Long)

    /** Computes a dHash from 9x8 grayscale pixels (row-major, 0..255). */
    fun dHash(gray9x8: IntArray): Long {
        require(gray9x8.size == 72) { "9x8 grayscale array expected" }
        var hash = 0L
        var bit = 0
        for (row in 0 until 8) {
            for (col in 0 until 8) {
                val left = gray9x8[row * 9 + col]
                val right = gray9x8[row * 9 + col + 1]
                if (left > right) hash = hash or (1L shl bit)
                bit++
            }
        }
        return hash
    }

    fun hamming(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    /** Flat or single-colour images give a nearly constant hash; never group or delete them. */
    private fun isDistinctive(hash: Long): Boolean {
        val bits = java.lang.Long.bitCount(hash)
        return bits in MIN_DETAIL_BITS..(64 - MIN_DETAIL_BITS)
    }

    /** Returns ids of photos that should be removed (smaller copies of a similar photo). */
    fun findSimilar(photos: List<Photo>, threshold: Int = DEFAULT_THRESHOLD): List<Long> {
        val ordered = photos.sortedWith(compareBy<Photo> { it.dateAdded }.thenBy { it.id })
        class Cluster(val repHash: Long, var keeper: Photo, val members: MutableList<Photo> = ArrayList())
        val clusters = ArrayList<Cluster>()
        for (photo in ordered) {
            if (!isDistinctive(photo.hash)) continue
            val cluster = clusters.firstOrNull { hamming(it.repHash, photo.hash) <= threshold }
            if (cluster == null) {
                clusters.add(Cluster(photo.hash, photo, arrayListOf(photo)))
                continue
            }
            cluster.members.add(photo)
            if (photo.size > cluster.keeper.size) cluster.keeper = photo
        }
        val removals = ArrayList<Long>()
        for (cluster in clusters) {
            if (cluster.members.size < 2) continue
            for (member in cluster.members) {
                if (member.id != cluster.keeper.id) removals.add(member.id)
            }
        }
        return removals.sorted()
    }
}
