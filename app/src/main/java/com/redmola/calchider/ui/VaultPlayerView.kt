package com.redmola.calchider.ui

import android.content.Context
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.util.AttributeSet
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.MediaController

/**
 * Small SurfaceView-based player with the parts of VideoView the viewer needs, plus
 * [setDataSource] support for [MediaDataSource] (streaming straight from the encrypted vault).
 * Playback controls go through MediaController, which drives this view as a [MediaPlayerControl].
 */
class VaultPlayerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr), SurfaceHolder.Callback, MediaController.MediaPlayerControl {

    private val surfaceView = SurfaceView(context)
    private var surfaceReady = false
    private var player: MediaPlayer? = null
    private var dataSource: MediaDataSource? = null
    private var bufferPercent = 0
    private var controller: MediaController? = null

    private var onPreparedListener: ((MediaPlayer) -> Unit)? = null
    private var onCompletionListener: (() -> Unit)? = null
    private var onErrorListener: ((MediaPlayer, Int, Int) -> Boolean)? = null

    init {
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        surfaceView.holder.addCallback(this)
    }

    fun setOnPreparedListener(listener: ((MediaPlayer) -> Unit)?) {
        onPreparedListener = listener
    }

    fun setOnCompletionListener(listener: (() -> Unit)?) {
        onCompletionListener = listener
    }

    fun setOnErrorListener(listener: ((MediaPlayer, Int, Int) -> Boolean)?) {
        onErrorListener = listener
    }

    fun setMediaController(controller: MediaController?) {
        this.controller?.hide()
        this.controller = controller
        controller?.setMediaPlayer(this)
    }

    /** Plays a file from a normal filesystem path (used for legacy or temporary files). */
    fun setVideoPath(path: String) {
        prepare(null) { mp -> mp.setDataSource(path) }
    }

    /** Plays straight from [source]; the view closes the source when playback stops. */
    fun setDataSource(source: MediaDataSource) {
        prepare(source) { mp -> mp.setDataSource(source) }
    }

    private fun prepare(source: MediaDataSource?, setup: (MediaPlayer) -> Unit) {
        releasePlayer()
        val mp = MediaPlayer()
        player = mp
        dataSource = source
        bufferPercent = 0
        try {
            setup(mp)
        } catch (t: Throwable) {
            releasePlayer()
            post { onErrorListener?.invoke(mp, MediaPlayer.MEDIA_ERROR_UNKNOWN, 0) }
            return
        }
        mp.setOnPreparedListener { p ->
            if (p !== player) return@setOnPreparedListener
            attachDisplay(p)
            onPreparedListener?.invoke(p)
        }
        mp.setOnCompletionListener { p ->
            if (p === player) onCompletionListener?.invoke()
        }
        mp.setOnErrorListener { p, what, extra ->
            if (p !== player) return@setOnErrorListener false
            onErrorListener?.invoke(p, what, extra) ?: false
        }
        mp.setOnBufferingUpdateListener { p, percent ->
            if (p === player) bufferPercent = percent
        }
        mp.setOnVideoSizeChangedListener { p, _, _ ->
            if (p === player) attachDisplay(p)
        }
        attachDisplay(mp)
        mp.prepareAsync()
    }

    private fun attachDisplay(mp: MediaPlayer) {
        if (!surfaceReady) return
        runCatching { mp.setDisplay(surfaceView.holder) }
    }

    override fun pause() {
        val mp = player ?: return
        runCatching { if (mp.isPlaying) mp.pause() }
    }

    fun stopPlayback() {
        controller?.hide()
        releasePlayer()
        onPreparedListener = null
        onCompletionListener = null
        onErrorListener = null
    }

    private fun releasePlayer() {
        val mp = player
        player = null
        bufferPercent = 0
        if (mp != null) {
            runCatching { mp.setOnPreparedListener(null) }
            runCatching { mp.setOnCompletionListener(null) }
            runCatching { mp.setOnErrorListener(null) }
            runCatching { mp.setOnBufferingUpdateListener(null) }
            runCatching { mp.setOnVideoSizeChangedListener(null) }
            runCatching { mp.setDisplay(null) }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
        dataSource?.let { runCatching { it.close() } }
        dataSource = null
    }

    /** Size of the video being shown (0 while audio-only or before the first frame). */
    fun videoWidthPx(): Int =
        player?.let { runCatching { it.videoWidth }.getOrDefault(0) } ?: 0

    fun videoHeightPx(): Int =
        player?.let { runCatching { it.videoHeight }.getOrDefault(0) } ?: 0

    /** True when the drawing surface is ready and can receive video frames. */
    fun hasSurface(): Boolean = surfaceReady && surfaceView.holder.surface?.isValid == true

    /** Current playback speed of the player (1.0 by default). */
    val currentPlaybackSpeed: Float
        get() = player?.let { runCatching { it.playbackParams.speed }.getOrDefault(1f) } ?: 1f

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        player?.let { attachDisplay(it) }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        runCatching { player?.setDisplay(null) }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        controller?.hide()
        releasePlayer()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) controller?.hide()
    }

    // MediaPlayerControl

    override fun start() {
        val mp = player ?: return
        runCatching { if (!mp.isPlaying) mp.start() }
    }

    override fun canPause(): Boolean = true

    override fun canSeekBackward(): Boolean = true

    override fun canSeekForward(): Boolean = true

    override fun getAudioSessionId(): Int =
        player?.let { runCatching { it.audioSessionId }.getOrDefault(0) } ?: 0

    override fun getBufferPercentage(): Int = bufferPercent

    override fun getCurrentPosition(): Int =
        player?.let { runCatching { it.currentPosition }.getOrDefault(0) } ?: 0

    override fun getDuration(): Int =
        player?.let { runCatching { it.duration }.getOrDefault(0) } ?: 0

    override fun isPlaying(): Boolean =
        player?.let { runCatching { it.isPlaying }.getOrDefault(false) } ?: false

    override fun seekTo(pos: Int) {
        player?.let { runCatching { it.seekTo(pos) } }
    }
}
