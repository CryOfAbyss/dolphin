// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.sin

/**
 * CryOfAbyssTEAM: the PS3/PSP-style wave lines behind the XMB home.
 *
 * Three thin sine ribbons in the palette accent colour (#8FB4E3) at
 * low alpha drift slowly sideways over the flat theme background
 * (#0C1B33, painted by the root layout). Pure canvas strokes: no
 * bitmaps, no blur, no glass. The phase only advances while the view
 * is told to run (MainActivity starts it in onResume and stops it in
 * onPause), so it costs nothing outside the home screen.
 */
class XmbWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private data class Ribbon(
        val yFraction: Float,
        val amplitude: Float,
        val wavelengthFraction: Float,
        val speed: Float,
        val strokeWidthDp: Float,
        val alpha: Int
    )

    private val ribbons = listOf(
        Ribbon(0.46f, 26f, 1.15f, 0.055f, 14f, 26),
        Ribbon(0.50f, 30f, 1.15f, 0.055f, 2.2f, 74),
        Ribbon(0.56f, 22f, 0.85f, -0.038f, 1.4f, 44)
    )

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(0x8F, 0xB4, 0xE3)
        strokeCap = Paint.Cap.ROUND
    }

    private val path = Path()

    private var phase = 0f
    private var lastFrameTimeNanos = 0L
    private var running = false

    fun startWave() {
        if (!running) {
            running = true
            lastFrameTimeNanos = 0L
            invalidate()
        }
    }

    fun stopWave() {
        running = false
    }

    override fun onDetachedFromWindow() {
        running = false
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val width = width.toFloat()
        val height = height.toFloat()
        if (width == 0f || height == 0f) {
            scheduleNextFrame()
            return
        }

        val density = resources.displayMetrics.density

        for (ribbon in ribbons) {
            paint.alpha = ribbon.alpha
            paint.strokeWidth = ribbon.strokeWidthDp * density

            val baseY = height * ribbon.yFraction
            val amplitude = ribbon.amplitude * density
            val wavelength = width * ribbon.wavelengthFraction
            val offset = phase * ribbon.speed * width

            path.reset()
            var x = -10f
            while (x <= width + 10f) {
                val y = baseY + amplitude *
                    sin(((x + offset) / wavelength) * (2f * Math.PI.toFloat()))
                if (x == -10f) {
                    path.moveTo(x, y)
                } else {
                    path.lineTo(x, y)
                }
                x += 8f
            }
            canvas.drawPath(path, paint)
        }

        scheduleNextFrame()
    }

    private fun scheduleNextFrame() {
        if (!running) {
            return
        }

        val now = System.nanoTime()
        if (lastFrameTimeNanos != 0L) {
            val elapsedSeconds = (now - lastFrameTimeNanos) / 1_000_000_000f
            // One full drift cycle takes about 18 seconds.
            phase += elapsedSeconds / 18f
        }
        lastFrameTimeNanos = now
        postInvalidateOnAnimation()
    }
}
