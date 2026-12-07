// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import com.google.android.material.color.MaterialColors
import kotlin.random.Random
import org.dolphinemu.dolphinemu.R

/**
 * CryOfAbyssTEAM: the one shared fake-glass background used by every
 * panel in the app — the home header band, the settings header band,
 * the in-game menu panel, the overlay editor bars and the About sheet
 * all take their background from here, so the look is identical
 * everywhere and the grain texture is generated exactly once.
 *
 * The construction is the one the overlay editor bar shipped with: a
 * subtle grain texture tiled over a translucent dark fill, with a
 * light hairline along the bottom edge for the glass rim. There is
 * deliberately NO backdrop blur (no RenderEffect/RenderScript): each
 * drawable is built once when its view is created and is then a
 * static tiled bitmap, which costs nothing per frame, so gameplay is
 * never affected. Only backgrounds are styled — text and labels keep
 * their solid colours and stay perfectly sharp.
 */
object GlassBackground {

    /**
     * Panel glass for bars and bands: translucent dark fill, grain,
     * and the glass rim hairline along the bottom edge.
     */
    fun create(context: Context): Drawable {
        val fill = ColorDrawable(Color.argb(217, 32, 33, 36))
        val layers = LayerDrawable(arrayOf(fill, grainDrawable(context), rimDrawable()))
        layers.setLayerGravity(2, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
        layers.setLayerHeight(2, rimHeightPx(context))
        return layers
    }

    /**
     * Panel glass for the About bottom sheet: the same construction,
     * but the fill is rounded at the top (28dp, the Material bottom
     * sheet radius) so the sheet keeps its silhouette, and the grain
     * layer is inset by that radius so no speckle crosses the rounded
     * corners.
     */
    fun createSheet(context: Context): Drawable {
        val radiusPx = (28f * context.resources.displayMetrics.density).toInt()
        val fill = GradientDrawable()
        fill.setColor(Color.argb(217, 32, 33, 36))
        fill.cornerRadii = floatArrayOf(
            radiusPx.toFloat(), radiusPx.toFloat(),
            radiusPx.toFloat(), radiusPx.toFloat(),
            0f, 0f, 0f, 0f
        )
        val layers = LayerDrawable(arrayOf(fill, grainDrawable(context), rimDrawable()))
        layers.setLayerInset(1, radiusPx, radiusPx, radiusPx, 0)
        layers.setLayerGravity(2, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
        layers.setLayerHeight(2, rimHeightPx(context))
        return layers
    }

    /**
     * Full-area background (the home screen behind the game grid):
     * the theme's own surface colour, unchanged, with the grain
     * texture over it — no rim.
     */
    fun createBackground(context: Context): Drawable {
        val surface = MaterialColors.getColor(context, R.attr.colorSurface, Color.BLACK)
        val fill = ColorDrawable(surface)
        return LayerDrawable(arrayOf(fill, grainDrawable(context)))
    }

    private fun rimDrawable() = ColorDrawable(Color.argb(64, 255, 255, 255))

    private fun rimHeightPx(context: Context): Int =
        (context.resources.displayMetrics.density + 0.5f).toInt().coerceAtLeast(1)

    private fun grainDrawable(context: Context): BitmapDrawable {
        val grain = BitmapDrawable(context.resources, grainBitmap())
        grain.setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        // Keep the grain pixels crisp; smoothing them would read as blur.
        grain.isFilterBitmap = false
        return grain
    }

    // The grain bitmap is generated once per process (fixed seed, so
    // the texture is identical on every run) and shared by every
    // glass background built from it.
    private var grainBitmap: Bitmap? = null

    private fun grainBitmap(): Bitmap {
        grainBitmap?.let { return it }
        val size = 128
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val random = Random(GRAIN_SEED)
        val pixels = IntArray(size * size)
        for (i in pixels.indices) {
            // Near-invisible white speckle at very low alpha, with the
            // odd dark fleck — frosted-glass grain over the dark fill.
            val alpha = random.nextInt(30)
            val shade = if (random.nextInt(6) == 0) 0 else 255
            pixels[i] = Color.argb(alpha, shade, shade, shade)
        }
        bitmap.setPixels(pixels, 0, size, 0, 0, size, size)
        grainBitmap = bitmap
        return bitmap
    }

    private const val GRAIN_SEED = 0xC0FFEE
}
