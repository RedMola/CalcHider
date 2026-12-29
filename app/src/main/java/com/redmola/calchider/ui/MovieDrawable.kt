package com.redmola.calchider.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Movie
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import java.io.File

/**
 * Animated GIF drawable for Android 8.0-9 (API 26-27), where AnimatedImageDrawable
 * (API 28+) is not available. Uses the platform [Movie] decoder and repaints about
 * 25 times per second while running.
 */
@Suppress("DEPRECATION")
class MovieDrawable private constructor(
    private val movie: Movie,
    maxDimension: Int
) : Drawable(), Animatable {

    private val scale: Float = run {
        val longest = maxOf(movie.width(), movie.height()).coerceAtLeast(1)
        if (longest > maxDimension) maxDimension.toFloat() / longest else 1f
    }
    private val intrinsicW: Int = (movie.width() * scale).toInt().coerceAtLeast(1)
    private val intrinsicH: Int = (movie.height() * scale).toInt().coerceAtLeast(1)
    private val duration: Int = movie.duration().let { if (it <= 0) 1000 else it }
    private var running = false
    private var startTime = 0L

    private val invalidateRunnable = Runnable { invalidateSelf() }

    override fun getIntrinsicWidth(): Int = intrinsicW

    override fun getIntrinsicHeight(): Int = intrinsicH

    override fun start() {
        if (running) return
        running = true
        startTime = SystemClock.uptimeMillis()
        invalidateSelf()
    }

    override fun stop() {
        running = false
        unscheduleSelf(invalidateRunnable)
    }

    override fun isRunning(): Boolean = running

    override fun draw(canvas: Canvas) {
        val bounds = bounds
        if (bounds.isEmpty) return
        val now = SystemClock.uptimeMillis()
        val elapsed = if (running) ((now - startTime) % duration).toInt() else 0
        movie.setTime(elapsed)
        val save = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        val sx = bounds.width().toFloat() / movie.width().coerceAtLeast(1)
        val sy = bounds.height().toFloat() / movie.height().coerceAtLeast(1)
        canvas.scale(sx, sy)
        movie.draw(canvas, 0f, 0f)
        canvas.restoreToCount(save)
        if (running) {
            scheduleSelf(invalidateRunnable, now + FRAME_DELAY_MS)
        }
    }

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        private const val FRAME_DELAY_MS = 40L

        fun fromFile(file: File, maxDimension: Int): MovieDrawable? {
            val movie = Movie.decodeFile(file.absolutePath) ?: return null
            if (movie.width() <= 0 || movie.height() <= 0) return null
            return MovieDrawable(movie, maxDimension)
        }
    }
}
