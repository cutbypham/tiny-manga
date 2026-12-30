package com.cutbypham.tinymanga

import android.content.Context
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/**
 * Minimal pure-View ImageView supporting pinch-to-zoom, double-tap zoom,
 * and tap-zone callbacks without external dependencies.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    var onTapZone: ((Int) -> Unit)? = null

    private val matrixValues = FloatArray(9)
    private val imageMatrixWork = Matrix()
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
                        scaleType = ScaleType.MATRIX
                        imageMatrixWork.set(imageMatrix)
                        imageMatrixWork.postScale(applied, applied, detector.focusX, detector.focusY)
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
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (width > 0) {
                    val ratio = e.x / width.toFloat()
                    val zone = when {
                        ratio < 0.3f -> -1
                        ratio > 0.7f -> 1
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
                    currentScale = 2.0f
                    scaleType = ScaleType.MATRIX
                    imageMatrixWork.set(imageMatrix)
                    imageMatrixWork.postScale(2.0f, 2.0f, e.x, e.y)
                    imageMatrix = imageMatrixWork
                }
                return true
            }
        }
    )

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        if (event.pointerCount > 1 || currentScale > 1.01f) {
            parent?.requestDisallowInterceptTouchEvent(true)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            return true
        }
        return true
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
