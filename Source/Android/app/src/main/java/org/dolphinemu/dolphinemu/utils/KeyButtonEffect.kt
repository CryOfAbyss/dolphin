// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.utils

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.drawable.LayerDrawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import org.dolphinemu.dolphinemu.R
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * CryOfAbyssTEAM: PPSSPP Classic-style physical key press effect.
 *
 * The view's background becomes [R.drawable.bg_key_button]: a filled face
 * resting on a darker base plate, with the face inset from the bottom by the
 * plate height. While the view is pressed, the face layer's insets and the
 * view's vertical padding shift together so the face (and its label) sinks
 * down onto the plate and the gap over the plate closes; on release it rises
 * back over 100 ms.
 *
 * The touch listener only observes events and never consumes them, so
 * clicks, long-presses and scrolling containers (which deliver
 * [MotionEvent.ACTION_CANCEL] to the child) behave exactly as before.
 *
 * Used only by real menu buttons: the in-game pause menu entries and the
 * top-level settings navigation lists. Inner settings rows, the XMB home
 * lists and the touch-overlay buttons do not use this.
 */
object KeyButtonEffect {
    private const val FACE_LAYER_INDEX = 1
    private const val PRESS_DURATION_MS = 50L
    private const val RELEASE_DURATION_MS = 100L

    private val controllers = WeakHashMap<View, Controller>()

    /** Styles a row of a top-level settings navigation list as a key. */
    fun applyToRow(view: View) {
        controller(view).styleRow()
    }

    /** Styles an in-game pause menu button as a key. */
    fun applyToButton(button: Button) {
        controller(button).styleButton()
    }

    private fun controller(view: View): Controller =
        controllers.getOrPut(view) { Controller(view) }

    private class Controller(private val view: View) {
        private val sinkPx =
            (SINK_DP * view.resources.displayMetrics.density).roundToInt()
        private val keyBackground: LayerDrawable =
            ContextCompat.getDrawable(
                view.context, R.drawable.bg_key_button
            ) as LayerDrawable

        private var basePadLeft = 0
        private var basePadTop = 0
        private var basePadRight = 0
        private var basePadBottom = 0
        private var paddingCaptured = false
        private var attached = false
        private var fraction = 0f
        private var animator: ValueAnimator? = null

        fun styleRow() {
            val spacingLarge =
                view.resources.getDimensionPixelSize(R.dimen.spacing_large)
            val spacingSmall =
                view.resources.getDimensionPixelSize(R.dimen.spacing_small)
            val lp = view.layoutParams as? ViewGroup.MarginLayoutParams
            if (lp != null) {
                lp.setMargins(spacingLarge, spacingSmall, spacingLarge, spacingSmall)
                view.layoutParams = lp
            }
            restyle()
        }

        fun styleButton() {
            // The key face replaces the MaterialButton background wholesale,
            // so the button's own background insets (which only offset that
            // background) must not shrink the key.
            (view as? MaterialButton)?.let { materialButton ->
                materialButton.insetTop = 0
                materialButton.insetBottom = 0
            }
            // Keys are inset from the drawer edges; the label keeps its
            // original 32dp alignment (16dp margin + 16dp padding).
            val spacingLarge =
                view.resources.getDimensionPixelSize(R.dimen.spacing_large)
            val spacingSmall =
                view.resources.getDimensionPixelSize(R.dimen.spacing_small)
            view.setPadding(
                spacingLarge, view.paddingTop, spacingLarge, view.paddingBottom
            )
            val lp = view.layoutParams as? ViewGroup.MarginLayoutParams
            if (lp != null) {
                lp.setMargins(spacingLarge, spacingSmall, spacingLarge, spacingSmall)
                view.layoutParams = lp
            }
            restyle()
        }

        private fun restyle() {
            if (view.background !== keyBackground) {
                view.background = keyBackground
            }
            if (!paddingCaptured) {
                basePadLeft = view.paddingLeft
                basePadTop = view.paddingTop
                basePadRight = view.paddingRight
                basePadBottom = view.paddingBottom
                paddingCaptured = true
            }
            attach()
        }

        @SuppressLint("ClickableViewAccessibility")
        private fun attach() {
            if (attached) return
            attached = true
            view.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> animateTo(1f, PRESS_DURATION_MS)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        animateTo(0f, RELEASE_DURATION_MS)
                }
                false
            }
            view.addOnAttachStateChangeListener(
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
            val shift = (sinkPx * fraction).roundToInt()
            keyBackground.setLayerInset(
                FACE_LAYER_INDEX, 0, shift, 0, sinkPx - shift
            )
            keyBackground.invalidateSelf()
            view.setPadding(
                basePadLeft,
                basePadTop + shift,
                basePadRight,
                basePadBottom - shift
            )
        }
    }

    private const val SINK_DP = 4f
}
