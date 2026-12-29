package com.redmola.calchider.data

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-process state for the background import service. The vault screen observes [progress]
 * and [completion]; a finished completion stays available until the screen takes it.
 */
object ImportCoordinator {
    data class Progress(val position: Int, val total: Int, val copied: Long, val totalBytes: Long)

    data class Completion(
        val imported: Int,
        val failed: Int,
        val failedDetails: List<String>,
        val deletedOriginals: Int,
        /** MediaStore URIs whose originals still need the system delete confirmation dialog. */
        val pendingDeleteUris: List<Uri>,
        val skipped: Int
    )

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    private val _completion = MutableStateFlow<Completion?>(null)
    val completion: StateFlow<Completion?> = _completion.asStateFlow()

    val isRunning: Boolean get() = _progress.value != null

    fun publishProgress(progress: Progress) {
        _progress.value = progress
    }

    fun finish(completion: Completion) {
        _completion.value = completion
        _progress.value = null
    }

    fun takeCompletion(): Completion? {
        val current = _completion.value
        if (current != null) _completion.value = null
        return current
    }

    fun reset() {
        _progress.value = null
        _completion.value = null
    }
}
