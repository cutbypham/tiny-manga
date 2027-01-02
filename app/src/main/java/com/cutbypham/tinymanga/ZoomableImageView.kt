package com.cutbypham.tinymanga

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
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
import kotlin.math.abs

/**
 * Pure-View page/tile renderer supporting:
 * - Single 1280px tile-per-item rows for ultra-low GPU VRAM in vertical webtoon mode
 * - Full multi-tile DecodedPage rendering in paged RTL mode
 * - Border auto-crop & virtual RTL spread half slicing at the source-rect boundary
 * - ColorMatrixColorFilter (Crisp Ink, Warm Paper, Invert) & hardware mipmaps
 * - One-finger quick scale (double-tap-and-drag) & two-step edge handoff
 * - Deterministic 2-Half / 2x2 RTL overlap stepping (18% overlap, full page first/last)
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        const val HALF_WHOLE = 0
        const val HALF_RIGHT = 1
        const val HALF_LEFT = 2
        private const val STEP_OVERLAP = 0.18f
    }

    private var page: DecodedPage? = null
    private var singleTile: Bitmap? = null
    private var tileSrcW: Int = 0
    private var tileSrcH: Int = 0
    private var verticalMode: Boolean = true
    var allowItemZoom: Boolean = true
    var doubleTapZoomEnabled: Boolean = true
    var zoomOriginTopRight: Boolean = true
    var onZoomedSingleTap: ((rvX: Float, rvY: Float) -> Unit)? = null
    var fitHeightWideSpreads: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                if (!verticalMode && width > 0 && height > 0) {
                    if (value) applyAutoSpreadPanIfNeeded()
                    else if (isAutoSpreadPan) resetZoom()
                }
            }
        }
    var isAutoSpreadPan: Boolean = false
        private set
    var placeholderLabel: String? = null
    var loadFailed: Boolean = false
        private set

    private var cropRect: RectF? = null
    private var spreadHalf: Int = HALF_WHOLE
    private var steppingMode: String = ReaderSettings.STEP_OFF
    private var stepIndex: Int = 0 // 0 = full page, 1..N = overlap regions

    // Quick-scale (double-tap + drag) state
    private var quickScaleActive: Boolean = false
    private var quickScaleLastY: Float = 0f
    private var quickScaleFocusX: Float = 0f
    private var quickScaleFocusY: Float = 0f

    // Two-step edge handoff state
    private var hitEdgeDuringDrag: Boolean = false
    private var lastTouchX: Float = 0f
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var canPanLeftOnDown: Boolean = false
    private var canPanRightOnDown: Boolean = false
    private var edgeDecisionMade: Boolean = false
    private var dragStartedZoomed: Boolean = false
    private var disallowedParentOnDown: Boolean = false

    fun setLoadFailed(failed: Boolean) {
        if (loadFailed != failed) {
            loadFailed = failed
            invalidate()
        }
    }

    fun setColorFilter(filter: ColorFilter?) {
        if (tilePaint.colorFilter !== filter) {
            tilePaint.colorFilter = filter
            invalidate()
        }
    }

    fun setCropAndHalf(crop: RectF?, half: Int) {
        val changed = cropRect != crop || spreadHalf != half
        cropRect = crop
        spreadHalf = half
        if (changed) {
            if (isZoomed) resetZoom()
            updateBaseFit()
            if (!verticalMode) applyAutoSpreadPanIfNeeded()
            invalidate()
        }
    }

    fun setSteppingMode(mode: String) {
        if (steppingMode != mode) {
            steppingMode = mode
            stepIndex = 0
            if (!verticalMode) resetZoom()
        }
    }

    val isZoomed: Boolean
        get() = currentScale > 1.01f

    val currentStepIndex: Int
        get() = stepIndex

    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val placeholderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF27272A.toInt()
        textSize = 13f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.MONOSPACE
    }
    private val clipRect = Rect()
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val zoomMatrix = Matrix()
    private val mappedRect = RectF()
    private var currentScale = 1f
    private val minScale = 1f
    private val maxScale = 4.0f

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
                        isAutoSpreadPan = false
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

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (!doubleTapZoomEnabled && disallowedParentOnDown) {
                    onZoomedSingleTap?.invoke(left + e.x, top + e.y)
                    return true
                }
                return false
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (doubleTapZoomEnabled && disallowedParentOnDown) {
                    onZoomedSingleTap?.invoke(left + e.x, top + e.y)
                    return true
                }
                return false
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!doubleTapZoomEnabled) return false
                stepIndex = 0
                if (currentScale > 1.05f) {
                    resetZoom()
                } else {
                    isAutoSpreadPan = false
                    zoomMatrix.reset()
                    currentScale = 2.0f
                    val focusX = if (zoomOriginTopRight && !verticalMode) maxOf(e.x, width * 0.65f) else e.x
                    val focusY = if (zoomOriginTopRight && !verticalMode) minOf(e.y, height * 0.35f) else e.y
                    zoomMatrix.postScale(2.0f, 2.0f, focusX, focusY)
                    clampTranslation()
                    invalidate()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                return true
            }

            override fun onDoubleTapEvent(e: MotionEvent): Boolean {
                if (!doubleTapZoomEnabled) return false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        quickScaleLastY = e.y
                        quickScaleFocusX = e.x
                        quickScaleFocusY = e.y
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = e.y - quickScaleLastY
                        if (abs(dy) > 6f || quickScaleActive) {
                            quickScaleActive = true
                            val factor = (1f + dy / 220f).coerceIn(0.85f, 1.18f)
                            val target = (currentScale * factor).coerceIn(minScale, maxScale)
                            val applied = target / currentScale
                            if (applied != 1f) {
                                currentScale = target
                                if (currentScale <= 1.01f) {
                                    zoomMatrix.reset()
                                } else {
                                    zoomMatrix.postScale(applied, applied, quickScaleFocusX, quickScaleFocusY)
                                    clampTranslation()
                                }
                                invalidate()
                            }
                            quickScaleLastY = e.y
                            parent?.requestDisallowInterceptTouchEvent(true)
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        quickScaleActive = false
                    }
                }
                return quickScaleActive
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (quickScaleActive || currentScale <= 1.01f) return false
                val beforeLeft = mappedRect.left
                zoomMatrix.postTranslate(-distanceX, -distanceY)
                clampTranslation()
                val didPanX = abs(mappedRect.left - beforeLeft) > 0.5f
                if (!didPanX && abs(distanceX) > abs(distanceY) * 1.4f) {
                    hitEdgeDuringDrag = true
                }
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
        if (bitmap != null) {
            loadFailed = false
            ImageEffects.enableMipMap(bitmap)
        }
        page = null
        singleTile = bitmap
        tileSrcW = srcW
        tileSrcH = srcH
        verticalMode = vertical
        allowItemZoom = !vertical
        stepIndex = 0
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
        if (newPage != null) {
            loadFailed = false
            newPage.tiles.forEach { ImageEffects.enableMipMap(it) }
        }
        singleTile = null
        tileSrcW = 0
        tileSrcH = 0
        page = newPage
        verticalMode = vertical
        allowItemZoom = !vertical
        stepIndex = 0
        if (isZoomed) resetZoom()
        updateBaseFit()
        if (!vertical) applyAutoSpreadPanIfNeeded()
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

    /**
     * Computes the effective source rectangle (normalized 0..1) combining auto-crop
     * and virtual RTL spread half. Never applied in vertical/webtoon mode.
     */
    private fun effectiveRegionNormalized(): RectF {
        if (verticalMode) return BorderCropper.FULL_RECT
        val c = cropRect ?: BorderCropper.FULL_RECT
        val l = c.left.coerceIn(0f, 0.4f)
        val t = c.top.coerceIn(0f, 0.4f)
        val r = c.right.coerceIn(0.6f, 1f)
        val b = c.bottom.coerceIn(0.6f, 1f)
        val w = (r - l).coerceAtLeast(0.2f)
        return when (spreadHalf) {
            HALF_RIGHT -> RectF(l + w * 0.5f, t, r, b)
            HALF_LEFT -> RectF(l, t, l + w * 0.5f, b)
            else -> RectF(l, t, r, b)
        }
    }

    private fun currentContentSize(): Pair<Int, Int>? {
        val t = singleTile
        val fullW: Int
        val fullH: Int
        if (t != null && !t.isRecycled) {
            fullW = t.width
            fullH = t.height
        } else {
            val p = page ?: return null
            fullW = p.totalWidth
            fullH = p.totalHeight
        }
        if (fullW <= 0 || fullH <= 0) return null
        if (verticalMode) return fullW to fullH
        val norm = effectiveRegionNormalized()
        val ew = (fullW * (norm.right - norm.left)).toInt().coerceAtLeast(1)
        val eh = (fullH * (norm.bottom - norm.top)).toInt().coerceAtLeast(1)
        return ew to eh
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateBaseFit()
        if (!verticalMode) {
            if (stepIndex > 0) applyCurrentStep()
            else if (!isZoomed || isAutoSpreadPan) applyAutoSpreadPanIfNeeded()
        }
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
        val (cw, ch) = currentContentSize() ?: return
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
            val norm = effectiveRegionNormalized()
            srcRect.set(
                (t.width * norm.left).toInt().coerceIn(0, t.width - 1),
                (t.height * norm.top).toInt().coerceIn(0, t.height - 1),
                (t.width * norm.right).toInt().coerceIn(1, t.width),
                (t.height * norm.bottom).toInt().coerceIn(1, t.height)
            )
            val ew = (srcRect.right - srcRect.left).coerceAtLeast(1)
            val eh = (srcRect.bottom - srcRect.top).coerceAtLeast(1)
            canvas.save()
            if (currentScale > 1.001f || !zoomMatrix.isIdentity) canvas.concat(zoomMatrix)
            if (baseDx != 0f || baseDy != 0f) canvas.translate(baseDx, baseDy)
            canvas.scale(baseScale, baseScale)
            dstRect.set(0f, 0f, ew.toFloat(), eh.toFloat())
            canvas.drawBitmap(t, srcRect, dstRect, tilePaint)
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

        // Single-tile paged path supports crop & spread half cleanly
        if (!verticalMode && p.tiles.size == 1) {
            val bmp = p.tiles[0]
            if (bmp.isRecycled) return
            val norm = effectiveRegionNormalized()
            srcRect.set(
                (bmp.width * norm.left).toInt().coerceIn(0, bmp.width - 1),
                (bmp.height * norm.top).toInt().coerceIn(0, bmp.height - 1),
                (bmp.width * norm.right).toInt().coerceIn(1, bmp.width),
                (bmp.height * norm.bottom).toInt().coerceIn(1, bmp.height)
            )
            val ew = (srcRect.right - srcRect.left).coerceAtLeast(1)
            val eh = (srcRect.bottom - srcRect.top).coerceAtLeast(1)
            canvas.save()
            if (currentScale > 1.001f || !zoomMatrix.isIdentity) canvas.concat(zoomMatrix)
            if (baseDx != 0f || baseDy != 0f) canvas.translate(baseDx, baseDy)
            canvas.scale(baseScale, baseScale)
            dstRect.set(0f, 0f, ew.toFloat(), eh.toFloat())
            canvas.drawBitmap(bmp, srcRect, dstRect, tilePaint)
            canvas.restore()
            return
        }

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
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (currentScale > 1.01f) clampTranslation()
                downX = event.x
                downY = event.y
                canPanLeftOnDown = mappedRect.right > width + 2f
                canPanRightOnDown = mappedRect.left < -2f
                edgeDecisionMade = false
                dragStartedZoomed = currentScale > 1.01f
                disallowedParentOnDown = dragStartedZoomed
                hitEdgeDuringDrag = false
                lastTouchX = event.x
            }
            MotionEvent.ACTION_MOVE -> {
                if (!edgeDecisionMade && event.pointerCount == 1 && dragStartedZoomed && !quickScaleActive) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (abs(dx) > 10f || abs(dy) > 10f) {
                        edgeDecisionMade = true
                        if (abs(dx) > abs(dy)) {
                            if ((dx > 0f && !canPanRightOnDown) || (dx < 0f && !canPanLeftOnDown)) {
                                dragStartedZoomed = false
                                parent?.requestDisallowInterceptTouchEvent(false)
                            }
                        }
                    }
                }
            }
        }
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        val zoomed = currentScale > 1.01f
        val disallow = event.pointerCount > 1 || quickScaleActive || (zoomed && dragStartedZoomed)
        parent?.requestDisallowInterceptTouchEvent(disallow)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            quickScaleActive = false
            hitEdgeDuringDrag = false
            dragStartedZoomed = false
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    /**
     * Deterministic RTL overlap stepping:
     * - STEP_TWO_HALF: Full Page (0) -> Top Half (1) -> Bottom Half (2) -> Full Page (3)
     * - STEP_QUAD_RTL: Full Page (0) -> TR (1) -> TL (2) -> BR (3) -> BL (4) -> Full Page (5)
     * Returns true if consumed within this page, false when caller should turn to next/prev page.
     */
    fun stepWithinPage(delta: Int): Boolean {
        if (verticalMode || steppingMode == ReaderSettings.STEP_OFF) return false
        val maxStep = when (steppingMode) {
            ReaderSettings.STEP_TWO_HALF -> 3
            ReaderSettings.STEP_QUAD_RTL -> 5
            else -> return false
        }
        val next = stepIndex + delta
        if (next < 0 || next > maxStep) {
            stepIndex = 0
            resetZoom()
            return false
        }
        stepIndex = next
        applyCurrentStep()
        return true
    }

    private fun applyCurrentStep() {
        val (cw, ch) = currentContentSize() ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        updateBaseFit()

        val isPortrait = vh >= vw
        val renderedW = cw * baseScale
        val renderedH = ch * baseScale
        val isWideSpread = cw > ch * 1.15f

        if (steppingMode == ReaderSettings.STEP_QUAD_RTL && !isPortrait && !isWideSpread) {
            // Single portrait manga page on a wide landscape screen: 4 full-width vertical bands
            // from exact top to exact bottom instead of duplicate centered quadrants.
            if (stepIndex !in 1..4) {
                resetZoom()
                return
            }
            val scale = (vw / renderedW.coerceAtLeast(1f)).coerceIn(1.85f, maxScale)
            val zoomedH = renderedH * scale
            val visibleFrac = (vh / zoomedH.coerceAtLeast(1f)).coerceIn(0.1f, 1f)
            val t = (stepIndex - 1) / 3f
            val centerY = (visibleFrac / 2f) + t * (1f - visibleFrac)
            val focusX = baseDx + renderedW * 0.5f
            val focusY = baseDy + renderedH * centerY

            currentScale = scale
            zoomMatrix.reset()
            zoomMatrix.postTranslate(vw / 2f - focusX, vh / 2f - focusY)
            zoomMatrix.postScale(scale, scale, vw / 2f, vh / 2f)
            clampTranslation()
            invalidate()
            return
        }

        val normBox: RectF = when (steppingMode) {
            ReaderSettings.STEP_TWO_HALF -> if (isPortrait) {
                // Portrait (tall phone): adaptive RTL columns Right -> Left (~1.7x zoom).
                when (stepIndex) {
                    1 -> RectF(0.5f - STEP_OVERLAP * 0.5f, 0f, 1f, 1f)
                    2 -> RectF(0f, 0f, 0.5f + STEP_OVERLAP * 0.5f, 1f)
                    else -> {
                        resetZoom()
                        return
                    }
                }
            } else {
                // Landscape (wide screen): Top half -> Bottom half.
                when (stepIndex) {
                    1 -> RectF(0f, 0f, 1f, 0.5f + STEP_OVERLAP * 0.5f)
                    2 -> RectF(0f, 0.5f - STEP_OVERLAP * 0.5f, 1f, 1f)
                    else -> {
                        resetZoom()
                        return
                    }
                }
            }
            ReaderSettings.STEP_QUAD_RTL -> when (stepIndex) {
                // RTL reading order: Top-Right -> Top-Left -> Bottom-Right -> Bottom-Left
                1 -> RectF(0.5f - STEP_OVERLAP * 0.5f, 0f, 1f, 0.5f + STEP_OVERLAP * 0.5f)
                2 -> RectF(0f, 0f, 0.5f + STEP_OVERLAP * 0.5f, 0.5f + STEP_OVERLAP * 0.5f)
                3 -> RectF(0.5f - STEP_OVERLAP * 0.5f, 0.5f - STEP_OVERLAP * 0.5f, 1f, 1f)
                4 -> RectF(0f, 0.5f - STEP_OVERLAP * 0.5f, 0.5f + STEP_OVERLAP * 0.5f, 1f)
                else -> {
                    resetZoom()
                    return
                }
            }
            else -> {
                resetZoom()
                return
            }
        }

        val regionW = renderedW * normBox.width()
        val regionH = renderedH * normBox.height()
        val fitScale = minOf(vw / regionW.coerceAtLeast(1f), vh / regionH.coerceAtLeast(1f))
        val scale = if (steppingMode == ReaderSettings.STEP_QUAD_RTL && isPortrait) {
            // Ensure each quadrant in 2x2 RTL steps visibly zooms into its corner.
            maxOf(fitScale, 1.85f).coerceIn(1f, maxScale)
        } else if (steppingMode == ReaderSettings.STEP_QUAD_RTL && !isPortrait && isWideSpread) {
            // Ensure wide spread quadrants pan horizontally past vw in landscape.
            val minQuadWScale = vw / (renderedW * (0.5f + STEP_OVERLAP * 0.5f)).coerceAtLeast(1f)
            maxOf(fitScale, minQuadWScale).coerceIn(1.85f, maxScale)
        } else {
            fitScale.coerceIn(1f, maxScale)
        }

        val focusX = baseDx + cw * baseScale * normBox.centerX()
        val focusY = baseDy + ch * baseScale * normBox.centerY()

        currentScale = scale
        zoomMatrix.reset()
        zoomMatrix.postTranslate(vw / 2f - focusX, vh / 2f - focusY)
        zoomMatrix.postScale(scale, scale, vw / 2f, vh / 2f)
        clampTranslation()
        invalidate()
    }

    private fun clampTranslation() {
        val (cw, ch) = currentContentSize() ?: return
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

    /**
     * Auto-zooms uncut wide spreads to Fit-Height on portrait phones, starting flush on the
     * right edge so readers can smoothly pan RTL across the unbroken seam.
     */
    private fun applyAutoSpreadPanIfNeeded() {
        if (verticalMode || !fitHeightWideSpreads || spreadHalf != HALF_WHOLE || stepIndex != 0) return
        if (width <= 0 || height <= 0 || height <= width) {
            if (isAutoSpreadPan) resetZoom()
            return
        }
        val (cw, ch) = currentContentSize() ?: return
        if (cw <= ch * 1.15f) {
            if (isAutoSpreadPan) resetZoom()
            return
        }
        updateBaseFit()
        val renderedH = ch * baseScale
        val renderedW = cw * baseScale
        val targetScale = minOf(height.toFloat() / renderedH.coerceAtLeast(1f), 2.05f).coerceIn(1f, maxScale)
        if (targetScale <= 1.05f) {
            isAutoSpreadPan = false
            return
        }
        currentScale = targetScale
        isAutoSpreadPan = true
        zoomMatrix.reset()
        zoomMatrix.postScale(targetScale, targetScale, baseDx + renderedW, height / 2f)
        clampTranslation()
        invalidate()
    }

    /**
     * One-handed tap/volume paging step across an uncut Fit-Height spread (RTL: right -> left).
     * Returns true when panning within the spread; false at the edge so the page turns.
     */
    fun panAutoSpreadStep(delta: Int): Boolean {
        if (verticalMode || !isAutoSpreadPan || currentScale <= 1.05f || width <= 0) return false
        clampTranslation()
        if (delta > 0) {
            if (mappedRect.left < -8f) {
                val shift = minOf(width * 0.85f, -mappedRect.left)
                zoomMatrix.postTranslate(shift, 0f)
                clampTranslation()
                invalidate()
                return true
            }
            return false
        }
        if (delta < 0) {
            if (mappedRect.right > width + 8f) {
                val shift = minOf(width * 0.85f, mappedRect.right - width)
                zoomMatrix.postTranslate(-shift, 0f)
                clampTranslation()
                invalidate()
                return true
            }
            return false
        }
        return false
    }

    fun resetZoom() {
        currentScale = 1f
        isAutoSpreadPan = false
        zoomMatrix.reset()
        invalidate()
        parent?.requestDisallowInterceptTouchEvent(false)
    }
}
