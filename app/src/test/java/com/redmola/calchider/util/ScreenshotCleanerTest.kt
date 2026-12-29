package com.redmola.calchider.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotCleanerTest {

    @Test
    fun detectsScreenshotsByName() {
        assertTrue(ScreenshotCleaner.isScreenshot("Screenshot_20260101-123456.png", "Pictures/Screenshots/"))
        assertTrue(ScreenshotCleaner.isScreenshot("screenshot_123.jpg", "DCIM/Camera/"))
        assertTrue(ScreenshotCleaner.isScreenshot("SCREENSHOT_2026.png", null))
        assertTrue(ScreenshotCleaner.isScreenshot("Screen_Shot_2026.png", null))
        assertTrue(ScreenshotCleaner.isScreenshot("Screen Shot 2026-01-01.png", null))
        assertTrue(ScreenshotCleaner.isScreenshot("ScreenCap_2026.png", null))
        assertTrue(ScreenshotCleaner.isScreenshot("스크린샷_2026-01-01.png", null))
    }

    @Test
    fun detectsScreenshotsByFolder() {
        assertTrue(ScreenshotCleaner.isScreenshot("img_001.png", "Pictures/Screenshots/"))
        assertTrue(ScreenshotCleaner.isScreenshot("img_001.jpg", "/storage/emulated/0/Pictures/Screen_Shots/"))
        assertTrue(ScreenshotCleaner.isScreenshot("img_001.jpg", "DCIM/스크린샷/"))
    }

    @Test
    fun doesNotFlagNormalPhotosOrVideos() {
        assertFalse(ScreenshotCleaner.isScreenshot("IMG_20260101_123456.jpg", "DCIM/Camera/"))
        assertFalse(ScreenshotCleaner.isScreenshot("photo.png", "Pictures/"))
        assertFalse(ScreenshotCleaner.isScreenshot("Screen_Recording_2026.mp4", "DCIM/ScreenRecorder/"))
        assertFalse(ScreenshotCleaner.isScreenshot("KakaoTalk_20260101.jpg", "Pictures/KakaoTalk/"))
        assertFalse(ScreenshotCleaner.isScreenshot(null, null))
    }
}
