package com.cutbypham.tinymanga

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

/**
 * Pure-View page/tile renderer supporting both single 1280px tile-per-item rows
 * (for ultra-low GPU VRAM in vertical webtoon mode) and full multi-tile DecodedPage
 * rendering (for paged mode / single-tile pages), with pinch/double-tap zoom.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var page: DecodedPage? = null
    private var singleTile: Bitmap? = null
    private var tileSrcW: Int = 0
    private var tileSrcH: Int = 0
    private var verticalMode: Boolean = true
    var allowItemZoom: Boolean = true
    var placeholderLabel: String? = null
    var loadFailed: Boolean = false
        private set

    fun setLoadFailed(failed: Boolean) {
        if (loadFailed != failed) {
            loadFailed = failed
            invalidate()
        }
    }

    val isZoomed: Boolean
        get() = currentScale > 1.01f

    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val placeholderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF27272A.toInt()
        textSize = 13f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.MONOSPACE
    }
    private val clipRect = Rect()
    private val dstRect = RectF()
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

    fun setSingleTile(bitmap: Bitmap?, srcW: Int, srcH: Int, vertical: Boolean) {
        if (singleTile === bitmap && page == null && tileSrcW == srcW && tileSrcH == srcH && verticalMode == vertical) {
            return
        }
        if (bitmap != null) loadFailed = false
        page = null
        singleTile = bitmap
        tileSrcW = srcW
        tileSrcH = srcH
        verticalMode = vertical
        allowItemZoom = !vertical
        if (isZoomed) resetZoom()
        updateBaseFit()
        val needsLayout = when {
            !vertical -> false
            srcW > 0 && srcH > 0 && width > 0 -> {
                val expectedH = (srcH.toLong() * width / srcW).toInt().coerceAtLeast(1)
                height != expectedH
            }
            bitmap == null -> isAttachedToWindow && height != suggestedMinimumHeight.coerceAtLeast(1)
            else -> true
        }
        if (needsLayout) requestLayout()
        invalidate()
    }

    fun setPage(newPage: DecodedPage?, vertical: Boolean) {
        if (page === newPage && singleTile == null && verticalMode == vertical) return
        if (newPage != null) loadFailed = false
        singleTile = null
        tileSrcW = 0
        tileSrcH = 0
        page = newPage
        verticalMode = vertical
        allowItemZoom = !vertical
        if (isZoomed) resetZoom()
        updateBaseFit()
        val needsLayout = when {
            !vertical -> false
            newPage != null && width > 0 && newPage.totalWidth > 0 -> {
                val expectedH = (newPage.totalHeight.toLong() * width / newPage.totalWidth).toInt().coerceAtLeast(1)
                height != expectedH
            }
            newPage == null -> isAttachedToWindow && height != suggestedMinimumHeight.coerceAtLeast(1)
            else -> true
        }
        if (needsLayout) requestLayout()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateBaseFit()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        if (verticalMode) {
            if (tileSrcW > 0 && tileSrcH > 0) {
                val h = (tileSrcH.toLong() * w / tileSrcW).toInt().coerceAtLeast(1)
                setMeasuredDimension(w, h)
                return
            }
            val p = page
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
        if (width <= 0 || height <= 0) return
        val t = singleTile
        val cw: Int
        val ch: Int
        if (t != null && !t.isRecycled) {
            cw = t.width
            ch = t.height
        } else {
            val p = page ?: return
            cw = p.totalWidth
            ch = p.totalHeight
        }
        if (cw <= 0 || ch <= 0) return
        if (verticalMode) {
            baseScale = width.toFloat() / cw.toFloat()
            baseDx = 0f
            baseDy = 0f
        } else {
            val sx = width.toFloat() / cw.toFloat()
            val sy = height.toFloat() / ch.toFloat()
            baseScale = minOf(sx, sy)
            baseDx = (width - cw * baseScale) / 2f
            baseDy = (height - ch * baseScale) / 2f
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val t = singleTile
        if (t != null) {
            if (t.isRecycled || width <= 0 || height <= 0) return
            if (!canvas.isHardwareAccelerated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && t.config == Bitmap.Config.HARDWARE) {
                return
            }
            if (verticalMode && currentScale <= 1.001f && zoomMatrix.isIdentity) {
                dstRect.set(0f, 0f, width.toFloat(), height.toFloat())
                canvas.drawBitmap(t, null, dstRect, tilePaint)
                return
            }
            canvas.save()
            if (currentScale > 1.001f || !zoomMatrix.isIdentity) canvas.concat(zoomMatrix)
            if (baseDx != 0f || baseDy != 0f) canvas.translate(baseDx, baseDy)
            canvas.scale(baseScale, baseScale)
            canvas.drawBitmap(t, 0f, 0f, tilePaint)
            canvas.restore()
            return
        }

        val p = page
        if (p == null) {
            if (width > 0 && height > 0) {
                if (loadFailed) {
                    val label = placeholderLabel?.takeIf { it.isNotBlank() }?.let { "PAGE $it FAILED" } ?: "PAGE FAILED"
                    val centerY = height / 2f
                    val oldColor = placeholderPaint.color
                    placeholderPaint.color = 0xFFA1A1AA.toInt()
                    canvas.drawText(label, width / 2f, centerY - 6f * resources.displayMetrics.density, placeholderPaint)
                    placeholderPaint.color = 0xFFFAFAFA.toInt()
                    canvas.drawText("TAP TO RETRY", width / 2f, centerY + 14f * resources.displayMetrics.density, placeholderPaint)
                    placeholderPaint.color = oldColor
                } else {
                    val label = placeholderLabel
                    if (!label.isNullOrBlank()) {
                        val y = height / 2f - (placeholderPaint.descent() + placeholderPaint.ascent()) / 2f
                        canvas.drawText(label, width / 2f, y, placeholderPaint)
                    }
                }
            }
            return
        }
        if (!p.isValid || width <= 0 || height <= 0) return

        canvas.save()
        if (currentScale > 1.001f || !zoomMatrix.isIdentity) canvas.concat(zoomMatrix)
        if (baseDx != 0f || baseDy != 0f) canvas.translate(baseDx, baseDy)
        canvas.scale(baseScale, baseScale)

        val hasClip = canvas.getClipBounds(clipRect)
        var y = 0f
        for (tile in p.tiles) {
            if (tile.isRecycled) continue
            if (!canvas.isHardwareAccelerated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && tile.config == Bitmap.Config.HARDWARE) {
                y += tile.height
                continue
            }
            val tileBottom = y + tile.height
            if (!hasClip || (tileBottom >= clipRect.top && y <= clipRect.bottom)) {
                canvas.drawBitmap(tile, 0f, y, tilePaint)
            }
            y = tileBottom
        }
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!allowItemZoom) return false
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
        val cw: Int
        val ch: Int
        val t = singleTile
        if (t != null && !t.isRecycled) {
            cw = t.width
            ch = t.height
        } else {
            val p = page ?: return
            cw = p.totalWidth
            ch = p.totalHeight
        }
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        updateBaseFit()

        mappedRect.set(
            baseDx,
            baseDy,
            baseDx + cw * baseScale,
            baseDy + ch * baseScale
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
