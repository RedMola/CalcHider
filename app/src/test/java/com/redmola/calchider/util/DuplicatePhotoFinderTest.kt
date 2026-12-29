package com.redmola.calchider.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class DuplicatePhotoFinderTest {

    private fun photo(id: Long, size: Long, date: Long) = DuplicatePhotoFinder.Photo(id, size, date)

    @Test
    fun identicalContentKeepsTheOldestAndReturnsTheRest() {
        val photos = listOf(
            photo(id = 3, size = 100, date = 300),
            photo(id = 1, size = 100, date = 100),
            photo(id = 2, size = 100, date = 200),
            photo(id = 4, size = 500, date = 400)
        )
        val hashes = mapOf(1L to "aaa", 2L to "aaa", 3L to "aaa", 4L to "bbb")
        val duplicates = DuplicatePhotoFinder.findDuplicates(photos) { hashes[it] }
        assertEquals(listOf(2L, 3L), duplicates)
    }

    @Test
    fun sameSizeDifferentContentIsNotADuplicate() {
        val photos = listOf(photo(1, 100, 1), photo(2, 100, 2), photo(3, 100, 3))
        val hashes = mapOf(1L to "aaa", 2L to "bbb", 3L to "aaa")
        assertEquals(listOf(3L), DuplicatePhotoFinder.findDuplicates(photos) { hashes[it] })
    }

    @Test
    fun differentSizeSameContentIsNotGroupedTogether() {
        val photos = listOf(photo(1, 100, 1), photo(2, 200, 2))
        // Even if a broken hash function returns the same value, sizes differ.
        assertEquals(emptyList<Long>(), DuplicatePhotoFinder.findDuplicates(photos) { "same" })
    }

    @Test
    fun unreadableOrUnknownSizePhotosAreSkipped() {
        val photos = listOf(
            photo(1, 100, 1),
            photo(2, 100, 2),
            photo(3, 0, 3),
            photo(4, 0, 4)
        )
        // Photo 1 and 2 cannot be read: nothing is considered a duplicate.
        assertTrue(DuplicatePhotoFinder.findDuplicates(photos) { null }.isEmpty())
        // Only photo 1 is readable: there is nothing to compare it with.
        val hashes = mapOf(1L to "aaa", 3L to "zero")
        assertTrue(DuplicatePhotoFinder.findDuplicates(photos) { hashes[it] }.isEmpty())
    }

    @Test
    fun hashIsComputedOnlyForSameSizeGroups() {
        val photos = listOf(
            photo(1, 100, 1),
            photo(2, 100, 2),
            photo(3, 300, 3),
            photo(4, 400, 4)
        )
        val hashed = ArrayList<Long>()
        DuplicatePhotoFinder.findDuplicates(photos) { id ->
            hashed.add(id)
            "h$id"
        }
        assertEquals(listOf(1L, 2L), hashed)
    }

    @Test
    fun multipleIndependentDuplicateGroups() {
        val photos = listOf(
            photo(1, 10, 1), photo(2, 10, 2), photo(3, 20, 3), photo(4, 20, 4), photo(5, 20, 5)
        )
        val hashes = mapOf(1L to "a", 2L to "a", 3L to "b", 4L to "b", 5L to "b")
        assertEquals(listOf(2L, 4L, 5L), DuplicatePhotoFinder.findDuplicates(photos) { hashes[it] })
    }

    @Test
    fun sha256MatchesKnownVectors() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            DuplicatePhotoFinder.sha256(ByteArrayInputStream("abc".toByteArray()))
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            DuplicatePhotoFinder.sha256(ByteArrayInputStream(ByteArray(0)))
        )
        val big = ByteArray(200_000) { (it * 7).toByte() }
        val first = DuplicatePhotoFinder.sha256(ByteArrayInputStream(big))
        val second = DuplicatePhotoFinder.sha256(ByteArrayInputStream(big))
        assertEquals(first, second)
        assertEquals(64, first.length)
    }
}
