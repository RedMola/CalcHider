package com.redmola.calchider.data

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaCategoryTest {

    @Test
    fun videosAreAutoCategorizedAsVideo() {
        assertEquals(MediaCategory.VIDEO, MediaCategory.forImport(true, false, "Screenshot_1.mp4"))
        assertEquals(MediaCategory.VIDEO, MediaCategory.forImport(true, false, "movie.mp4"))
    }

    @Test
    fun screenshotsAndDownloadsAreDetectedByName() {
        assertEquals(MediaCategory.SCREENSHOT, MediaCategory.forImport(false, true, "Screenshot_20260101.png"))
        assertEquals(MediaCategory.SCREENSHOT, MediaCategory.forImport(false, true, "스크린샷_2026-01-01.png"))
        assertEquals(MediaCategory.DOWNLOAD, MediaCategory.forImport(false, true, "downloaded_photo.jpg"))
        assertEquals(MediaCategory.PHOTO, MediaCategory.forImport(false, true, "IMG_0001.jpg"))
    }

    @Test
    fun otherFilesGoToOtherCategory() {
        assertEquals(MediaCategory.OTHER, MediaCategory.forImport(false, false, "document.pdf"))
        assertEquals(MediaCategory.OTHER, MediaCategory.forImport(false, false, "archive.zip"))
    }
}
