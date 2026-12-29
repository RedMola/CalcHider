package com.redmola.calchider.data

import androidx.annotation.StringRes
import com.redmola.calchider.R

/**
 * Categories assigned to each media item. Stored as a key in the vault index.
 * Built-in categories use fixed keys; user categories use "custom:<id>".
 */
object MediaCategory {
    const val PHOTO = "photo"
    const val VIDEO = "video"
    const val SCREENSHOT = "screenshot"
    const val DOWNLOAD = "download"
    const val OTHER = "other"
    const val CUSTOM_PREFIX = "custom:"

    val ALL = listOf(PHOTO, VIDEO, SCREENSHOT, DOWNLOAD, OTHER)

    fun forImport(isVideo: Boolean, isImage: Boolean, name: String): String {
        if (isVideo) return VIDEO
        if (!isImage) return OTHER
        val lower = name.lowercase()
        return when {
            lower.contains("screenshot") || lower.contains("스크린샷") || lower.contains("screen_shot") -> SCREENSHOT
            lower.contains("download") -> DOWNLOAD
            else -> PHOTO
        }
    }

    fun customKey(id: String): String = CUSTOM_PREFIX + id

    fun isCustom(category: String?): Boolean = category?.startsWith(CUSTOM_PREFIX) == true

    fun customId(category: String): String = category.removePrefix(CUSTOM_PREFIX)

    @StringRes
    fun labelRes(category: String?): Int = when (category) {
        PHOTO -> R.string.cat_photo
        VIDEO -> R.string.cat_video
        SCREENSHOT -> R.string.cat_screenshot
        DOWNLOAD -> R.string.cat_download
        OTHER -> R.string.cat_other
        else -> R.string.cat_all
    }
}
