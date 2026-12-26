package com.droidmic.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.droidmic.android.R
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Editorial monochrome centerpiece with studio-grade color-accented vertical
 * equalizer bars. Zero allocations inside [onDraw].
 */
class LevelMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var targetRms: Float = 0f
    private var targetPeak: Float = 0f
    private var isLive: Boolean = false
    private var isMuted: Boolean = false
    private var lastFrameMs: Long = 0L

    private val displayLevels = FloatArray(BAR_COUNT)
    private val envelopes = FloatArray(BAR_COUNT)
    private val phasesA = FloatArray(BAR_COUNT)
    private val phasesB = FloatArray(BAR_COUNT)
    private val freqsA = FloatArray(BAR_COUNT)
    private val freqsB = FloatArray(BAR_COUNT)

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private val barGradients = arrayOfNulls<LinearGradient>(BAR_COUNT)

    private val colorIdle = ContextCompat.getColor(context, R.color.eq_idle_bar)
    private val colorMuted = ContextCompat.getColor(context, R.color.eq_muted_bar)
    private val colorMint = ContextCompat.getColor(context, R.color.eq_spectrum_mint)
    private val colorSky = ContextCompat.getColor(context, R.color.eq_spectrum_sky)
    private val colorIndigo = ContextCompat.getColor(context, R.color.eq_spectrum_indigo)
    private val colorAmber = ContextCompat.getColor(context, R.color.eq_spectrum_amber)
    private val colorCoral = ContextCompat.getColor(context, R.color.eq_spectrum_coral)

    private val density = resources.displayMetrics.density
    private val minPillHeightPx = density * 6f
    private val maxBarWidthPx = density * 6f

    private var attached = false

    init {
        for (i in 0 until BAR_COUNT) {
            val u = i.toFloat() / (BAR_COUNT - 1).toFloat() // 0..1 across stereo field
            val centered = (u - 0.5f) * 2f // -1..1
            // Smooth studio bell envelope with subtle natural asymmetry
            val bell = cos(centered * (PI * 0.44)).toFloat().coerceAtLeast(0.22f)
            val stereoTilt = 1f + 0.06f * sin(u * PI * 3.0).toFloat()
            envelopes[i] = (bell.pow(1.25f) * stereoTilt).coerceIn(0.28f, 1.0f)

            phasesA[i] = i * 0.72f + (i % 3) * 0.45f
            phasesB[i] = i * 1.37f + 1.1f
            freqsA[i] = 4.2f + (i % 5) * 0.65f
            freqsB[i] = 7.4f + ((BAR_COUNT - i) % 4) * 0.85f
        }
    }

    fun updateState(
        rmsLinear: Float,
        peakLinear: Float,
        isLive: Boolean,
        isMuted: Boolean,
    ) {
        val activeAudio = isLive && !isMuted
        val nextRms = if (activeAudio) sqrt(rmsLinear.coerceIn(0f, 1f)) else 0f
        val nextPeak = if (activeAudio) sqrt(peakLinear.coerceIn(0f, 1f)) else 0f

        val stateChanged = (isLive != this.isLive) || (isMuted != this.isMuted)
        val levelChanged = abs(nextRms - targetRms) > 0.002f || abs(nextPeak - targetPeak) > 0.002f
        if (!stateChanged && !levelChanged) return

        this.isLive = isLive
        this.isMuted = isMuted
        this.targetRms = nextRms
        this.targetPeak = nextPeak

        if (attached) {
            postInvalidateOnAnimation()
        } else {
            invalidate()
        }
    }

    fun updateLevels(rmsLinear: Float, peakLinear: Float, isMuted: Boolean) {
        updateState(
            rmsLinear = rmsLinear,
            peakLinear = peakLinear,
            isLive = !isMuted,
            isMuted = isMuted,
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        lastFrameMs = SystemClock.uptimeMillis()
        if (isLive && !isMuted) {
            postInvalidateOnAnimation()
        }
    }

    override fun onDetachedFromWindow() {
        attached = false
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val heightF = h.toFloat()
        val stops = floatArrayOf(0.0f, 0.14f, 0.30f, 0.50f, 0.70f, 0.86f, 1.0f)

        for (i in 0 until BAR_COUNT) {
            val u = i.toFloat() / (BAR_COUNT - 1).toFloat()
            val centerBias = 1f - abs(u * 2f - 1f) // 0 at outer edges, 1 at center
            val coreColor = lerpColor(colorMint, colorSky, centerBias * 0.75f)
            val midColor = lerpColor(colorSky, colorIndigo, centerBias * 0.85f)

            val colors = intArrayOf(
                colorCoral,
                colorAmber,
                midColor,
                coreColor,
                midColor,
                colorAmber,
                colorCoral,
            )
            barGradients[i] = LinearGradient(
                0f,
                0f,
                0f,
                heightF,
                colors,
                stops,
                Shader.TileMode.CLAMP,
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val nowMs = SystemClock.uptimeMillis()
        val dtSec = if (lastFrameMs == 0L) {
            0.016f
        } else {
            ((nowMs - lastFrameMs).coerceIn(1L, 50L)) / 1000f
        }
        lastFrameMs = nowMs

        val timeSec = nowMs / 1000f
        val activeLive = isLive && !isMuted
        val attackFactor = (1f - kotlin.math.exp((-26f * dtSec).toDouble()).toFloat()).coerceIn(0.15f, 0.65f)
        val releaseFactor = (1f - kotlin.math.exp((-10f * dtSec).toDouble()).toFloat()).coerceIn(0.08f, 0.35f)

        val horizontalInset = density * 4f
        val verticalInset = density * 4f
        val usableWidth = (w - horizontalInset * 2f).coerceAtLeast(1f)
        val totalSlotWidth = usableWidth / BAR_COUNT.toFloat()
        val barWidth = (totalSlotWidth * 0.44f).coerceIn(density * 3f, maxBarWidthPx)
        val radius = barWidth * 0.5f
        val centerY = h * 0.5f
        val maxBarHeight = (h - verticalInset * 2f).coerceAtLeast(minPillHeightPx)

        var needsNextFrame = activeLive

        for (i in 0 until BAR_COUNT) {
            val target = if (activeLive) {
                val energy = (targetRms * 0.82f + targetPeak * 0.34f).coerceIn(0f, 1.05f)
                if (energy < 0.012f) {
                    // Gentle alive idle breath when live & quiet
                    val breath = 0.035f + 0.018f * sin(timeSec * 2.1f + phasesA[i])
                    (breath * envelopes[i]).coerceIn(0.02f, 0.08f)
                } else {
                    val waveA = 0.5f + 0.5f * sin(timeSec * freqsA[i] + phasesA[i])
                    val waveB = 0.5f + 0.5f * sin(timeSec * freqsB[i] + phasesB[i])
                    val modulation = 0.58f + 0.42f * (waveA * 0.62f + waveB * 0.38f)
                    val peakBoost = if (targetPeak > 0.72f) {
                        (targetPeak - 0.72f) * 0.55f * envelopes[i]
                    } else {
                        0f
                    }
                    (energy * envelopes[i] * modulation + peakBoost).coerceIn(0.03f, 1.0f)
                }
            } else {
                0f
            }

            val current = displayLevels[i]
            val factor = if (target >= current) attackFactor else releaseFactor
            var next = current + (target - current) * factor
            if (!activeLive && next < 0.003f) {
                next = 0f
            } else if (!activeLive) {
                needsNextFrame = true
            }
            displayLevels[i] = next

            val barHeight = minPillHeightPx + (maxBarHeight - minPillHeightPx) * next
            val halfHeight = barHeight * 0.5f
            val centerX = horizontalInset + (i + 0.5f) * totalSlotWidth
            val left = centerX - radius
            val right = centerX + radius

            if (activeLive || next > 0.01f) {
                val gradient = barGradients[i]
                if (gradient != null) {
                    barPaint.shader = gradient
                    barPaint.alpha = if (activeLive) 255 else (next * 255f).toInt().coerceIn(36, 255)
                } else {
                    barPaint.shader = null
                    barPaint.color = colorSky
                }
            } else {
                barPaint.shader = null
                barPaint.color = if (isMuted) colorMuted else colorIdle
            }

            barRect.set(left, centerY - halfHeight, right, centerY + halfHeight)
            canvas.drawRoundRect(barRect, radius, radius, barPaint)
        }

        if (needsNextFrame && attached) {
            postInvalidateOnAnimation()
        }
    }

    private fun lerpColor(start: Int, end: Int, t: Float): Int {
        val clamped = t.coerceIn(0f, 1f)
        val a = (Color.alpha(start) + (Color.alpha(end) - Color.alpha(start)) * clamped).toInt()
        val r = (Color.red(start) + (Color.red(end) - Color.red(start)) * clamped).toInt()
        val g = (Color.green(start) + (Color.green(end) - Color.green(start)) * clamped).toInt()
        val b = (Color.blue(start) + (Color.blue(end) - Color.blue(start)) * clamped).toInt()
        return Color.argb(a, r, g, b)
    }

    companion object {
        private const val BAR_COUNT = 22
    }
}
