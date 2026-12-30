package com.cutbypham.tinymanga

import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/**
 * Pure-View ImageView supporting pinch-to-zoom, double-tap zoom, smooth pan/drag
 * with bounds clamping, and tap-zone callbacks without external dependencies.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    var onTapZone: ((Int) -> Unit)? = null

    private val matrixValues = FloatArray(9)
    private val imageMatrixWork = Matrix()
    private val mappedRect = RectF()
    private var currentScale = 1f
    private val minScale = 1f
    private val maxScale = 3.5f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val target = (currentScale * factor).coerceIn(minScale, maxScale)
                val applied = target / currentScale
                if (applied != 1f) {
                    currentScale = target
                    if (currentScale <= 1.01f) {
                        resetZoom()
                    } else {
                        imageMatrixWork.set(imageMatrix)
                        scaleType = ScaleType.MATRIX
                        imageMatrixWork.postScale(applied, applied, detector.focusX, detector.focusY)
                        clampTranslation()
                        imageMatrix = imageMatrixWork
                    }
                }
                parent?.requestDisallowInterceptTouchEvent(currentScale > 1.01f)
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (width > 0) {
                    val ratio = e.x / width.toFloat()
                    val zone = when {
                        ratio < 0.25f -> -1
                        ratio > 0.75f -> 1
                        else -> 0
                    }
                    onTapZone?.invoke(zone)
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (currentScale > 1.05f) {
                    resetZoom()
                } else {
                    imageMatrixWork.set(imageMatrix)
                    scaleType = ScaleType.MATRIX
                    currentScale = 2.0f
                    imageMatrixWork.postScale(2.0f, 2.0f, e.x, e.y)
                    clampTranslation()
                    imageMatrix = imageMatrixWork
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (currentScale <= 1.01f) return false
                imageMatrixWork.set(imageMatrix)
                imageMatrixWork.postTranslate(-distanceX, -distanceY)
                clampTranslation()
                imageMatrix = imageMatrixWork
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
        }
    )

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        val zoomed = currentScale > 1.01f
        if (event.pointerCount > 1 || zoomed) {
            parent?.requestDisallowInterceptTouchEvent(true)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        } else {
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    private fun clampTranslation() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        mappedRect.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        imageMatrixWork.mapRect(mappedRect)

        val dx = when {
            mappedRect.width() <= vw -> (vw - mappedRect.width()) / 2f - mappedRect.left
            mappedRect.left > 0f -> -mappedRect.left
            mappedRect.right < vw -> vw - mappedRect.right
            else -> 0f
        }
        val dy = when {
            mappedRect.height() <= vh -> (vh - mappedRect.height()) / 2f - mappedRect.top
            mappedRect.top > 0f -> -mappedRect.top
            mappedRect.bottom < vh -> vh - mappedRect.bottom
            else -> 0f
        }
        if (dx != 0f || dy != 0f) {
            imageMatrixWork.postTranslate(dx, dy)
        }
    }

    fun resetZoom() {
        currentScale = 1f
        imageMatrixWork.reset()
        scaleType = ScaleType.FIT_CENTER
        imageMatrix = imageMatrixWork
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    @Suppress("unused")
    fun currentZoomScale(): Float {
        imageMatrix.getValues(matrixValues)
        return currentScale
    }
}
