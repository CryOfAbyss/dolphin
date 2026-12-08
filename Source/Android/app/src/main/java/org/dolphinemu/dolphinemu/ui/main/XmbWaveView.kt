// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import kotlin.math.sin

/**
 * CryOfAbyssTEAM: the XMB home wave background, drawn entirely in
 * code the way PPSSPP draws its 'Waves' UI background (the user
 * chose this over the old recorded-wave WebP on 2026-12-08: the
 * recording's compression artefacts were unacceptable full-screen,
 * while drawn waves are crisp at any resolution and never stutter).
 *
 * A soft navy gradient carries several translucent sine ribbons
 * (#8FB4E3 family) that drift sideways at different speeds; each
 * ribbon is a filled band between two sine edges plus a brighter
 * crest stroke along its top edge. The pattern is a continuous
 * function of time and position -- there is no loop point, no seam,
 * no fade and no reverse playback. Pure canvas paths: four bands,
 * a handful of path draws per frame, cheap on a Helio G99.
 *
 * The phase only advances while the view is told to run
 * (MainActivity starts it in onResume and stops it in onPause), so
 * it costs nothing outside the home screen. The advance is driven
 * by a Choreographer frame callback and computed from the real
 * elapsed time between vsync timestamps -- never a fixed per-frame
 * step -- so the drift speed is identical at 60, 90 and 120 Hz, and
 * a dropped frame simply advances the phase by the time that truly
 * passed instead of juddering. One clamp: a single step is capped
 * (see MAX_FRAME_SECONDS) so a long stall can never make the wave
 * visibly leap when frames resume.
 */
class XmbWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private data class Band(
        // Vertical centre of the band, as a fraction of the height.
        val yFraction: Float,
        // Sine amplitude of the top edge, in dp.
        val amplitudeDp: Float,
        // One full sine period, as a fraction of the width.
        val wavelengthFraction: Float,
        // Band thickness in dp at its widest.
        val thicknessDp: Float,
        // Drift speed relative to the base band (sign = direction).
        val speed: Float,
        // Phase offset in cycles so the bands' crests never align.
        val phaseShift: Float,
        val fillAlpha: Int,
        val crestAlpha: Int,
        val crestWidthDp: Float
    )

    private val bands = listOf(
        Band(0.50f, 30f, 1.25f, 66f, 1.00f, 0.00f, 15, 58, 2.6f),
        Band(0.58f, 24f, 0.95f, 46f, -0.62f, 0.37f, 21, 84, 2.0f),
        Band(0.66f, 34f, 1.50f, 88f, 0.45f, 0.63f, 11, 40, 3.2f),
        Band(0.43f, 17f, 0.70f, 30f, 1.45f, 0.21f, 13, 48, 1.4f)
    )

    private val backgroundPaint = Paint()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(0x8F, 0xB4, 0xE3)
    }
    private val crestPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(0xD6, 0xE7, 0xFF)
        strokeCap = Paint.Cap.ROUND
    }

    private val fillPath = Path()
    private val crestPath = Path()

    private var backgroundShader: LinearGradient? = null
    private var shaderHeight = 0

    // Drift phase in cycles; one full cycle of the base band takes
    // about 26 seconds.
    private var phase = 0f
    private var lastFrameTimeNanos = 0L
    private var running = false

    private val choreographer = Choreographer.getInstance()

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) {
                return
            }
            if (lastFrameTimeNanos != 0L) {
                val elapsedSeconds =
                    (frameTimeNanos - lastFrameTimeNanos) / 1_000_000_000f
                phase += elapsedSeconds.coerceAtMost(MAX_FRAME_SECONDS) / CYCLE_SECONDS
            }
            lastFrameTimeNanos = frameTimeNanos
            invalidate()
            choreographer.postFrameCallback(this)
        }
    }

    fun startWave() {
        if (!running) {
            running = true
            // Restart the clock so the stopped interval never counts
            // as elapsed time on the first frame back.
            lastFrameTimeNanos = 0L
            choreographer.postFrameCallback(frameCallback)
            invalidate()
        }
    }

    fun stopWave() {
        running = false
        choreographer.removeFrameCallback(frameCallback)
    }

    override fun onDetachedFromWindow() {
        running = false
        choreographer.removeFrameCallback(frameCallback)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val width = width.toFloat()
        val height = height.toFloat()
        if (width == 0f || height == 0f) {
            return
        }

        drawBackground(canvas, width, height)

        val density = resources.displayMetrics.density
        for (band in bands) {
            drawBand(canvas, band, width, height, density)
        }
    }

    private fun drawBackground(canvas: Canvas, width: Float, height: Float) {
        if (backgroundShader == null || shaderHeight != height.toInt()) {
            backgroundShader = LinearGradient(
                0f, 0f, 0f, height,
                intArrayOf(
                    Color.rgb(0x10, 0x26, 0x4A),
                    Color.rgb(0x0C, 0x1B, 0x33),
                    Color.rgb(0x08, 0x14, 0x26)
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            shaderHeight = height.toInt()
            backgroundPaint.shader = backgroundShader
        }
        canvas.drawRect(0f, 0f, width, height, backgroundPaint)
    }

    private fun drawBand(
        canvas: Canvas,
        band: Band,
        width: Float,
        height: Float,
        density: Float
    ) {
        val baseY = height * band.yFraction
        val amplitude = band.amplitudeDp * density
        val wavelength = width * band.wavelengthFraction
        val maxThickness = band.thicknessDp * density
        val offset = (phase * band.speed + band.phaseShift) * wavelength
        val twoPi = (2f * Math.PI).toFloat()

        // Top edge, left to right; this same curve is the crest line.
        crestPath.reset()
        var x = -STEP_PX
        while (x <= width + STEP_PX) {
            val y = baseY + amplitude * sin(((x + offset) / wavelength) * twoPi)
            if (x == -STEP_PX) {
                crestPath.moveTo(x, y)
            } else {
                crestPath.lineTo(x, y)
            }
            x += STEP_PX
        }

        // Filled band: the top edge again, then back along a bottom
        // edge whose distance from the top swells and pinches with a
        // slower second sine, so the ribbon tapers like the PSP wave.
        fillPath.reset()
        fillPath.addPath(crestPath)
        x = width + STEP_PX
        while (x >= -STEP_PX) {
            val topY = baseY + amplitude * sin(((x + offset) / wavelength) * twoPi)
            val swell = 0.55f + 0.45f *
                sin(((x + offset * 0.7f) / (wavelength * 1.7f)) * twoPi + 1.3f)
            fillPath.lineTo(x, topY + maxThickness * swell)
            x -= STEP_PX
        }
        fillPath.close()

        fillPaint.alpha = band.fillAlpha
        canvas.drawPath(fillPath, fillPaint)

        crestPaint.alpha = band.crestAlpha
        crestPaint.strokeWidth = band.crestWidthDp * density
        canvas.drawPath(crestPath, crestPaint)
    }

    private companion object {
        const val STEP_PX = 6f
        const val CYCLE_SECONDS = 26f

        // Cap on one frame's phase advance (0.1 s of drift): absorbs
        // long stalls so the wave never leaps, while ordinary dropped
        // frames (16-33 ms) pass through untouched.
        const val MAX_FRAME_SECONDS = 0.1f
    }
}
