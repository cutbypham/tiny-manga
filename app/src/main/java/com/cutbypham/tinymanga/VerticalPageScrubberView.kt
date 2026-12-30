package com.cutbypham.tinymanga

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Pure-View vertical page scrubber matching Komikku's right-edge reader rail.
 */
class VerticalPageScrubberView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var max: Int = 0
        set(value) {
            field = value.coerceAtLeast(0)
            invalidate()
        }

    var progress: Int = 0
        set(value) {
            field = value.coerceIn(0, max)
            invalidate()
        }

    var onProgressChanged: ((progress: Int, fromUser: Boolean) -> Unit)? = null
    var onStopTracking: (() -> Unit)? = null

    private val density = resources.displayMetrics.density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x38FFFFFF
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFADC6FF.toInt()
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99ADC6FF.toInt()
    }

    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFADC6FF.toInt()
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val topPad = 8f * density
        val botPad = 8f * density
        val usableH = (height - topPad - botPad).coerceAtLeast(1f)

        canvas.drawLine(cx, topPad, cx, topPad + usableH, trackPaint)

        val ratio = if (max > 0) progress.toFloat() / max.toFloat() else 0f
        val thumbY = topPad + ratio * usableH
        canvas.drawLine(cx, topPad, cx, thumbY, fillPaint)

        // Subtle discrete dots along track (max ~24 dots so long chapters stay clean)
        if (max in 1..120) {
            val step = maxOf(1, (max + 23) / 24)
            var i = 0
            while (i <= max) {
                val dy = topPad + (i.toFloat() / max.toFloat()) * usableH
                canvas.drawCircle(cx, dy, 1.8f * density, dotPaint)
                i += step
            }
        }

        val halfThumb = 11f * density
        canvas.drawLine(cx - halfThumb, thumbY, cx + halfThumb, thumbY, thumbPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (max <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val topPad = 8f * density
                val botPad = 8f * density
                val usableH = (height - topPad - botPad).coerceAtLeast(1f)
                val ratio = ((event.y - topPad) / usableH).coerceIn(0f, 1f)
                val next = Math.round(ratio * max)
                if (next != progress) {
                    progress = next
                    onProgressChanged?.invoke(progress, true)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                onStopTracking?.invoke()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
