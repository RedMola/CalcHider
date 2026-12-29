package com.redmola.calchider.util

import java.util.Locale

/**
 * Decides whether a gallery image is a screenshot from its file name or folder path.
 * Pure JVM code, unit tested.
 */
object ScreenshotCleaner {
    private val NAME_KEYWORDS = listOf(
        "screenshot", "screen_shot", "screen-shot", "screen shot", "screencap",
        "스크린샷", "스크린 샷"
    )
    private val PATH_KEYWORDS = listOf(
        "screenshots", "screen_shots", "screen shots", "스크린샷"
    )

    fun isScreenshot(name: String?, path: String?): Boolean {
        val lowerName = name?.lowercase(Locale.US).orEmpty()
        if (NAME_KEYWORDS.any { lowerName.contains(it) }) return true
        val lowerPath = path?.lowercase(Locale.US).orEmpty()
        return PATH_KEYWORDS.any { lowerPath.contains(it) }
    }
}
