package com.redmola.calchider.util

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.redmola.calchider.R
import java.io.FileNotFoundException
import java.io.IOException

/** Formats "file name: reason" lines for files that could not be imported. */
object ImportErrorFormatter {

    fun fileName(context: Context, resolver: ContentResolver, uri: Uri): String {
        return runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.vault_import_failed_unknown_file)
    }

    fun reason(context: Context, error: Throwable?): String = when (error) {
        is OutOfMemoryError -> context.getString(R.string.import_error_memory)
        is SecurityException -> context.getString(R.string.import_error_permission)
        is FileNotFoundException -> context.getString(R.string.import_error_not_found)
        is IOException -> error.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.import_error_io)
        else -> error?.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.import_error_unknown)
    }

    fun describe(context: Context, resolver: ContentResolver, uri: Uri, error: Throwable?): String {
        return context.getString(R.string.vault_import_failed_detail_item, fileName(context, resolver, uri), reason(context, error))
    }
}
