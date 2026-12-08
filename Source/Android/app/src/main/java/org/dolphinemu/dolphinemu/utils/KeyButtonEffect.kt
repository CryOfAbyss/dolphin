// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.utils

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * CryOfAbyssTEAM: text-only press feedback for menu entries.
 *
 * Menu entries carry NO background of their own (an earlier build gave
 * them filled key faces on dark base plates; on device those rendered
 * as giant bloated slabs in the lists and did not render at all in the
 * Game Properties dialog, so the backgrounds were dropped by user
 * decision). Instead the feedback lives on the text itself: while an
 * entry is pressed, its label sinks a couple of dp and glows pure
 * white with a tight shadow hugging the glyphs — the same treatment
 * the selected game name gets on the XMB home — and on release both
 * restore over 100 ms.
 *
 * The touch listener only observes events and never consumes them, so
 * clicks, long-presses and scrolling containers (which deliver
 * [MotionEvent.ACTION_CANCEL] to the child) behave exactly as before.
 * The label's original translation and text colours are captured when
 * the press starts and restored verbatim when it ends; the stock
 * labels have no shadow layer, so release simply clears the glow the
 * same way XmbListAdapter clears its selection glow.
 *
 * Used by menu-choice surfaces only: the in-game pause menu entries,
 * the top-level settings navigation lists (settings root, home root,
 * Controls landing page), the cheats list headers/actions and the
 * Game Properties entries. Inner settings rows, individual cheat
 * rows, the XMB home lists and the touch-overlay buttons do not use
 * this.
 */
object KeyButtonEffect {
    private const val PRESS_DURATION_MS = 50L
    private const val RELEASE_DURATION_MS = 100L

    private val controllers = WeakHashMap<View, Controller>()

    /** Watches a menu row: its text labels sink + glow while pressed. */
    fun applyToRow(view: View) {
        controller(view).watch(collectLabels(view))
    }

    /** Watches a menu button: its own label sinks + glows while pressed. */
    fun applyToButton(button: Button) {
        controller(button).watch(listOf(button))
    }

    private fun controller(view: View): Controller =
        controllers.getOrPut(view) { Controller(view) }

    /**
     * The text labels inside a row: every descendant [TextView] that is
     * not itself a [Button] (icon buttons inside a row are not labels).
     * The first label found is the primary one and gets the title-size
     * glow; any following labels (descriptions) get the smaller one —
     * the same 4f/3f split the XMB home uses for title/caption.
     */
    private fun collectLabels(root: View): List<TextView> {
        val labels = ArrayList<TextView>()
        fun walk(view: View) {
            if (view is TextView && view !is Button) {
                labels.add(view)
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    walk(view.getChildAt(i))
                }
            }
        }
        walk(root)
        return labels
    }

    private class Controller(private val host: View) {
        private val sinkPx =
            (SINK_DP * host.resources.displayMetrics.density).roundToInt()

        private var labels: List<TextView> = emptyList()
        private var attached = false
        private var fraction = 0f
        private var animator: ValueAnimator? = null
        private var captured: List<Capture>? = null
        private var whitened = false

        /** A label's stock state, snapshotted when a press starts. */
        private class Capture(
            val label: TextView,
            val translationY: Float,
            val textColors: ColorStateList?
        )

        fun watch(newLabels: List<TextView>) {
            labels = newLabels
            attach()
        }

        @SuppressLint("ClickableViewAccessibility")
        private fun attach() {
            if (attached) return
            attached = true
            host.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        // Keep the first snapshot of a press cycle: a
                        // re-press mid-release must not mistake the
                        // whitened/sunk state for the stock state.
                        if (captured == null) capture()
                        animateTo(1f, PRESS_DURATION_MS)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        animateTo(0f, RELEASE_DURATION_MS)
                }
                false
            }
            host.addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit

                    override fun onViewDetachedFromWindow(v: View) {
                        animator?.cancel()
                        animator = null
                        fraction = 0f
                        applyFraction()
                    }
                }
            )
        }

        private fun capture() {
            captured = labels.map { label ->
                Capture(label, label.translationY, label.textColors)
            }
        }

        private fun animateTo(target: Float, durationMs: Long) {
            animator?.cancel()
            animator = ValueAnimator.ofFloat(fraction, target).apply {
                duration = durationMs
                addUpdateListener {
                    fraction = it.animatedValue as Float
                    applyFraction()
                }
                start()
            }
        }

        private fun applyFraction() {
            val snapshot = captured ?: return
            if (fraction == 0f) {
                for (c in snapshot) {
                    c.label.translationY = c.translationY
                    c.textColors?.let { c.label.setTextColor(it) }
                    c.label.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                }
                whitened = false
                captured = null
                return
            }
            if (!whitened) {
                for (c in snapshot) {
                    c.label.setTextColor(Color.WHITE)
                }
                whitened = true
            }
            val glowColor =
                Color.argb((fraction * 255).roundToInt(), 255, 255, 255)
            snapshot.forEachIndexed { index, c ->
                c.label.translationY = c.translationY + sinkPx * fraction
                val radius = if (index == 0) {
                    GLOW_RADIUS_PRIMARY
                } else {
                    GLOW_RADIUS_SECONDARY
                }
                c.label.setShadowLayer(radius * fraction, 0f, 0f, glowColor)
            }
        }
    }

    private const val SINK_DP = 2f

    /** Tight glow radius for primary labels — same as the XMB home game title. */
    private const val GLOW_RADIUS_PRIMARY = 4f

    /** Tight glow radius for secondary labels — same as the XMB home caption. */
    private const val GLOW_RADIUS_SECONDARY = 3f
}
