package com.redmola.calchider.ui

import android.content.Context
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.min

/**
 * Image view with pinch zoom, drag while zoomed, and double tap zoom.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private val transform = Matrix()
    private val matrixValues = FloatArray(9)
    private var baseScale = 1f
    private var zoom = 1f

    /** Called with +1 (next) or -1 (previous) when the image is swiped horizontally at 1x zoom. */
    var onHorizontalFling: ((Int) -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                applyZoom(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (zoom > 1.01f) resetMatrix() else applyZoom(2.5f, e.x, e.y)
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (zoom <= 1.01f && abs(velocityX) > abs(velocityY) && abs(velocityX) > 500f) {
                    onHorizontalFling?.invoke(if (velocityX < 0f) 1 else -1)
                    return true
                }
                return false
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (zoom > 1.01f && !scaleDetector.isInProgress) {
                    transform.postTranslate(-distanceX, -distanceY)
                    clampTranslation()
                    imageMatrix = transform
                    return true
                }
                return false
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        post { resetMatrix() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetMatrix()
    }

    private fun resetMatrix() {
        val current = drawable ?: return
        val viewWidth = width.toFloat()
        val viewHeight = height.toFloat()
        // Some animated drawables report no intrinsic size; fall back to the view size.
        val drawableWidth = current.intrinsicWidth.toFloat().takeIf { it > 0f } ?: viewWidth
        val drawableHeight = current.intrinsicHeight.toFloat().takeIf { it > 0f } ?: viewHeight
        if (viewWidth <= 0f || viewHeight <= 0f) return
        baseScale = min(viewWidth / drawableWidth, viewHeight / drawableHeight)
        zoom = 1f
        transform.reset()
        transform.postScale(baseScale, baseScale)
        transform.postTranslate(
            (viewWidth - drawableWidth * baseScale) / 2f,
            (viewHeight - drawableHeight * baseScale) / 2f
        )
        imageMatrix = transform
    }

    private fun applyZoom(factor: Float, focusX: Float, focusY: Float) {
        if (drawable == null) return
        val target = (zoom * factor).coerceIn(1f, 6f)
        val applied = target / zoom
        if (applied == 1f) return
        zoom = target
        transform.postScale(applied, applied, focusX, focusY)
        clampTranslation()
        imageMatrix = transform
    }

    private fun clampTranslation() {
        val current = drawable ?: return
        transform.getValues(matrixValues)
        val scaleX = matrixValues[Matrix.MSCALE_X]
        val scaleY = matrixValues[Matrix.MSCALE_Y]
        val transX = matrixValues[Matrix.MTRANS_X]
        val transY = matrixValues[Matrix.MTRANS_Y]
        val viewWidth = width.toFloat()
        val viewHeight = height.toFloat()
        val contentWidth = current.intrinsicWidth * scaleX
        val contentHeight = current.intrinsicHeight * scaleY
        val clampedX = if (contentWidth <= viewWidth) {
            (viewWidth - contentWidth) / 2f
        } else {
            transX.coerceIn(viewWidth - contentWidth, 0f)
        }
        val clampedY = if (contentHeight <= viewHeight) {
            (viewHeight - contentHeight) / 2f
        } else {
            transY.coerceIn(viewHeight - contentHeight, 0f)
        }
        transform.postTranslate(clampedX - transX, clampedY - transY)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }
}
