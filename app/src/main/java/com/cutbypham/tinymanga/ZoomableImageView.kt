package com.cutbypham.tinymanga

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

/**
 * Pure-View multi-tile page renderer supporting full-res ARGB_8888 webtoon strips,
 * viewport culling, pinch-to-zoom, double-tap zoom, smooth pan/drag with bounds
 * clamping, and 3-zone tap callbacks.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onTapZone: ((Int) -> Unit)? = null

    private var page: DecodedPage? = null
    private var verticalMode: Boolean = true

    private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val clipRect = Rect()
    private val zoomMatrix = Matrix()
    private val mappedRect = RectF()
    private var currentScale = 1f
    private val minScale = 1f
    private val maxScale = 3.5f

    private var baseScale = 1f
    private var baseDx = 0f
    private var baseDy = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val target = (currentScale * detector.scaleFactor).coerceIn(minScale, maxScale)
                val applied = target / currentScale
                if (applied != 1f) {
                    currentScale = target
                    if (currentScale <= 1.01f) {
                        resetZoom()
                    } else {
                        zoomMatrix.postScale(applied, applied, detector.focusX, detector.focusY)
                        clampTranslation()
                        invalidate()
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
                    zoomMatrix.reset()
                    currentScale = 2.0f
                    zoomMatrix.postScale(2.0f, 2.0f, e.x, e.y)
                    clampTranslation()
                    invalidate()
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
                zoomMatrix.postTranslate(-distanceX, -distanceY)
                clampTranslation()
                invalidate()
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
        }
    )

    fun setPage(newPage: DecodedPage?, vertical: Boolean) {
        page = newPage
        verticalMode = vertical
        resetZoom()
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val p = page
        if (verticalMode) {
            if (p != null && p.totalWidth > 0 && p.totalHeight > 0) {
                val h = (p.totalHeight.toLong() * w / p.totalWidth).toInt().coerceAtLeast(1)
                setMeasuredDimension(w, h)
            } else {
                setMeasuredDimension(w, suggestedMinimumHeight.coerceAtLeast(1))
            }
        } else {
            setMeasuredDimension(w, MeasureSpec.getSize(heightMeasureSpec))
        }
    }

    private fun updateBaseFit() {
        val p = page ?: return
        if (width <= 0 || height <= 0 || p.totalWidth <= 0 || p.totalHeight <= 0) return
        if (verticalMode) {
            baseScale = width.toFloat() / p.totalWidth.toFloat()
            baseDx = 0f
            baseDy = 0f
        } else {
            val sx = width.toFloat() / p.totalWidth.toFloat()
            val sy = height.toFloat() / p.totalHeight.toFloat()
            baseScale = minOf(sx, sy)
            baseDx = (width - p.totalWidth * baseScale) / 2f
            baseDy = (height - p.totalHeight * baseScale) / 2f
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = page ?: return
        if (!p.isValid || width <= 0 || height <= 0) return
        updateBaseFit()

        canvas.save()
        canvas.concat(zoomMatrix)
        canvas.translate(baseDx, baseDy)
        canvas.scale(baseScale, baseScale)

        val hasClip = canvas.getClipBounds(clipRect)
        var y = 0f
        for (tile in p.tiles) {
            if (tile.isRecycled) continue
            val tileBottom = y + tile.height
            if (!hasClip || (tileBottom >= clipRect.top && y <= clipRect.bottom)) {
                canvas.drawBitmap(tile, 0f, y, tilePaint)
            }
            y = tileBottom
        }
        canvas.restore()
    }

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
        val p = page ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        updateBaseFit()

        mappedRect.set(
            baseDx,
            baseDy,
            baseDx + p.totalWidth * baseScale,
            baseDy + p.totalHeight * baseScale
        )
        zoomMatrix.mapRect(mappedRect)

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
            zoomMatrix.postTranslate(dx, dy)
        }
    }

    fun resetZoom() {
        currentScale = 1f
        zoomMatrix.reset()
        invalidate()
        parent?.requestDisallowInterceptTouchEvent(false)
    }
}
