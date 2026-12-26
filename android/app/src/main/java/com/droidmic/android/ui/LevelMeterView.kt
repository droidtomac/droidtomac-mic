package com.droidmic.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.droidmic.android.R
import kotlin.math.sqrt

/**
 * Lightweight real-time RMS + Peak audio level bar with zero allocations inside [onDraw].
 */
class LevelMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var rms: Float = 0f
    private var peak: Float = 0f
    private var muted: Boolean = false

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.meter_track)
        style = Paint.Style.FILL
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.meter_low)
        style = Paint.Style.FILL
    }
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.meter_peak)
        style = Paint.Style.FILL
    }

    private val colorLow = ContextCompat.getColor(context, R.color.meter_low)
    private val colorMid = ContextCompat.getColor(context, R.color.meter_mid)
    private val colorHot = ContextCompat.getColor(context, R.color.meter_hot)
    private val colorMuted = ContextCompat.getColor(context, R.color.meter_muted)

    private val trackRect = RectF()
    private val fillRect = RectF()
    private val peakRect = RectF()
    private val peakMarkerWidthPx = resources.displayMetrics.density * 3f

    fun updateLevels(rmsLinear: Float, peakLinear: Float, isMuted: Boolean) {
        // Apply mild perceptual sqrt curve so quiet speech is clearly visible.
        val nextRms = if (isMuted) 0f else sqrt(rmsLinear.coerceIn(0f, 1f))
        val nextPeak = if (isMuted) 0f else sqrt(peakLinear.coerceIn(0f, 1f))
        if (nextRms == rms && nextPeak == peak && isMuted == muted) return
        rms = nextRms
        peak = nextPeak
        muted = isMuted
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val radius = h * 0.5f
        trackRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)

        if (rms > 0.005f) {
            fillPaint.color = when {
                muted -> colorMuted
                peak >= 0.90f -> colorHot
                peak >= 0.70f -> colorMid
                else -> colorLow
            }
            val fillWidth = (w * rms).coerceIn(h, w)
            fillRect.set(0f, 0f, fillWidth, h)
            canvas.drawRoundRect(fillRect, radius, radius, fillPaint)
        }

        if (!muted && peak > 0.02f) {
            val peakX = (w * peak).coerceIn(peakMarkerWidthPx, w - peakMarkerWidthPx)
            peakRect.set(
                peakX - peakMarkerWidthPx * 0.5f,
                h * 0.15f,
                peakX + peakMarkerWidthPx * 0.5f,
                h * 0.85f,
            )
            canvas.drawRoundRect(peakRect, peakMarkerWidthPx * 0.5f, peakMarkerWidthPx * 0.5f, peakPaint)
        }
    }
}
