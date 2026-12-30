package com.redmola.calchider.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SimilarPhotoFinderTest {

    private fun photo(id: Long, hash: Long, size: Long, date: Long = id) =
        SimilarPhotoFinder.Photo(id, hash, size, date)

    // 0xFFFF_0000_0000_0000 as a signed Long.
    private val highBits = -0x0001_0000_0000_0000L

    @Test
    fun dHashIsDeterministicAndDetectsGradientDirection() {
        val increasing = IntArray(72) { it % 9 * 10 }
        val decreasing = IntArray(72) { (8 - it % 9) * 10 }
        val a = SimilarPhotoFinder.dHash(increasing)
        assertEquals(a, SimilarPhotoFinder.dHash(increasing.copyOf()))
        val b = SimilarPhotoFinder.dHash(decreasing)
        // Every bit flips when the horizontal gradient reverses.
        assertEquals(64, SimilarPhotoFinder.hamming(a, b))
        assertEquals(0, SimilarPhotoFinder.hamming(a, a))
    }

    @Test
    fun hammingCountsDifferentBits() {
        assertEquals(0, SimilarPhotoFinder.hamming(0L, 0L))
        assertEquals(3, SimilarPhotoFinder.hamming(0b1011L, 0L))
        assertEquals(64, SimilarPhotoFinder.hamming(0L, -1L))
    }

    @Test
    fun keepsTheLargestFileOfASimilarCluster() {
        val photos = listOf(
            photo(id = 1, hash = highBits, size = 100),
            photo(id = 2, hash = highBits, size = 500),
            photo(id = 3, hash = highBits or 1L, size = 200) // 1 bit apart
        )
        assertEquals(listOf(1L, 3L), SimilarPhotoFinder.findSimilar(photos))
    }

    @Test
    fun differentPicturesStayUntouched() {
        val photos = listOf(
            photo(id = 1, hash = highBits, size = 100),
            photo(id = 2, hash = 0x0000_FFFF_0000_0000L, size = 500)
        )
        assertTrue(SimilarPhotoFinder.findSimilar(photos).isEmpty())
    }

    @Test
    fun thresholdIsRespected() {
        // The two hashes differ in 2 bits.
        val photos = listOf(
            photo(id = 1, hash = highBits or 0b1010L, size = 100),
            photo(id = 2, hash = highBits, size = 200)
        )
        assertTrue(SimilarPhotoFinder.findSimilar(photos, threshold = 1).isEmpty())
        assertEquals(listOf(1L), SimilarPhotoFinder.findSimilar(photos, threshold = 2))
    }

    @Test
    fun singlePhotosAndEmptyInputProduceNothing() {
        assertTrue(SimilarPhotoFinder.findSimilar(emptyList()).isEmpty())
        assertTrue(SimilarPhotoFinder.findSimilar(listOf(photo(1, highBits, 10))).isEmpty())
    }

    @Test
    fun flatImagesWithConstantHashesAreNeverGrouped() {
        val photos = listOf(
            photo(id = 1, hash = 0L, size = 100),
            photo(id = 2, hash = 0L, size = 500),
            photo(id = 3, hash = -1L, size = 200)
        )
        assertTrue(SimilarPhotoFinder.findSimilar(photos).isEmpty())
    }
}
