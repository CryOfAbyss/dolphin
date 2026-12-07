// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.activities

import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.random.Random
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.overlay.InputOverlay

/**
 * CryOfAbyssTEAM: standalone touch-overlay layout editor, reachable from
 * the home screen's Controls section ("Edit Layout") without starting a
 * game. It hosts a bare [InputOverlay] in edit mode over a plain dark
 * background — no emulation surface, no emulation session — with a
 * family switcher (GameCube / Wii Remote+Nunchuk / Classic Controller)
 * above the same editor top bar the in-game editor uses.
 *
 * The overlay runs in its standalone host mode (see
 * [InputOverlay.standaloneEditorHost]): the family is chosen here
 * instead of coming from a running game, the native controller
 * registration is never touched, and only the global Layout 1 / Layout 2
 * key spaces are edited — the per-game NFS Underground Layout 2 stays
 * editable in-game only, where the game is actually running. Every edit
 * lands in the same SharedPreferences the in-game editor writes, so what
 * is arranged here is exactly what the game shows.
 */
class OverlayEditorActivity : AppCompatActivity() {
    private lateinit var overlay: InputOverlay
    private lateinit var familyBar: LinearLayout
    private lateinit var editorBar: LinearLayout
    private lateinit var familyGcButton: Button
    private lateinit var familyWiiButton: Button
    private lateinit var familyClassicButton: Button
    private lateinit var layoutButton: Button
    private lateinit var moveButton: Button
    private lateinit var resizeButton: Button
    private lateinit var resetButton: Button
    private lateinit var doneButton: Button

    private var family = InputOverlay.OVERLAY_GAMECUBE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_overlay_editor)

        overlay = findViewById(R.id.surface_input_overlay)
        familyBar = findViewById(R.id.editor_family_bar)
        editorBar = findViewById(R.id.editor_bar)
        familyGcButton = findViewById(R.id.editor_family_gc)
        familyWiiButton = findViewById(R.id.editor_family_wii)
        familyClassicButton = findViewById(R.id.editor_family_classic)
        layoutButton = findViewById(R.id.editor_layout_button)
        moveButton = findViewById(R.id.editor_move_button)
        resizeButton = findViewById(R.id.editor_resize_button)
        resetButton = findViewById(R.id.editor_reset_button)
        doneButton = findViewById(R.id.done_control_config)

        // Same fake-glass background as the in-game editor bar (grain
        // over a translucent dark fill, no backdrop blur); only the
        // bars' backgrounds are styled, their text stays sharp.
        familyBar.background = createEditorBarBackground()
        editorBar.background = createEditorBarBackground()

        familyWiiButton.text =
            getString(R.string.wiimote) + " + " + getString(R.string.extension_nunchuk)

        // Standalone host mode must be set before the first rebuild, so
        // the overlay never consults native emulation state and never
        // registers controllers.
        overlay.standaloneEditorHost = true
        overlay.standaloneEditorFamily = family
        overlay.editMode = true
        // Every editing session starts in Move mode, like in-game.
        overlay.editResizeMode = false

        familyGcButton.setOnClickListener { switchFamily(InputOverlay.OVERLAY_GAMECUBE) }
        familyWiiButton.setOnClickListener { switchFamily(InputOverlay.OVERLAY_WIIMOTE_NUNCHUK) }
        familyClassicButton.setOnClickListener { switchFamily(InputOverlay.OVERLAY_WIIMOTE_CLASSIC) }
        layoutButton.setOnClickListener { switchLayout() }
        moveButton.setOnClickListener { setEditResizeMode(false) }
        resizeButton.setOnClickListener { setEditResizeMode(true) }
        resetButton.setOnClickListener { resetOverlay() }
        doneButton.setOnClickListener { finish() }

        // The two bars shrink the overlay while editing, exactly like
        // the in-game editor: stored positions render as a proportional
        // replica below the bars (see InputOverlay.editTopInset).
        overlay.post {
            overlay.editTopInset = familyBar.height + editorBar.height
            overlay.refreshControls()
        }
        updateLabels()
    }

    private fun switchFamily(target: Int) {
        if (target == family) {
            return
        }
        // Dual Layout is a GameCube feature; the Wii families have a
        // single layout, so never carry a Layout 2 selection into them.
        if (target != InputOverlay.OVERLAY_GAMECUBE && overlay.activeLayout == 2) {
            overlay.setActiveLayout(1)
        }
        family = target
        overlay.setStandaloneEditorFamily(target)
        updateLabels()
    }

    private fun switchLayout() {
        val target = if (overlay.activeLayout == 2) 1 else 2
        overlay.setActiveLayout(target)
        updateLabels()
    }

    private fun setEditResizeMode(resize: Boolean) {
        overlay.editResizeMode = resize
        updateLabels()
    }

    // Mirrors EmulationActivity.resetOverlay(): same title, and on the
    // GameCube overlay the dialog names the layout being reset.
    private fun resetOverlay() {
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.emulation_touch_overlay_reset))
        if (family == InputOverlay.OVERLAY_GAMECUBE) {
            builder.setMessage(
                getString(
                    R.string.emulation_touch_overlay_reset_layout,
                    overlay.activeLayout
                )
            )
        }
        builder.setPositiveButton(R.string.yes) { _: DialogInterface?, _: Int ->
            overlay.resetButtonPlacement()
        }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateLabels() {
        layoutButton.text = getString(R.string.emulation_editor_layout, overlay.activeLayout)
        doneButton.text =
            getString(R.string.emulation_done_editing_layout, overlay.activeLayout)
        // The active mode's button is disabled, so the bar itself shows
        // which mode is in effect (same convention as in-game).
        moveButton.isEnabled = overlay.editResizeMode
        resizeButton.isEnabled = !overlay.editResizeMode
        // Layout switching only exists for the GameCube family.
        layoutButton.isEnabled = family == InputOverlay.OVERLAY_GAMECUBE
        familyGcButton.isEnabled = family != InputOverlay.OVERLAY_GAMECUBE
        familyWiiButton.isEnabled = family != InputOverlay.OVERLAY_WIIMOTE_NUNCHUK
        familyClassicButton.isEnabled = family != InputOverlay.OVERLAY_WIIMOTE_CLASSIC
    }

    // Fake-glass editor bar background, identical to EmulationFragment's:
    // a subtle grain texture tiled over a translucent dark fill with a
    // light hairline along the bottom edge. Built once per view, never
    // per frame, and deliberately free of any backdrop blur.
    private fun createEditorBarBackground(): Drawable {
        val fill = ColorDrawable(Color.argb(217, 32, 33, 36))
        val grain = BitmapDrawable(resources, editorBarGrainBitmap())
        grain.setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        // Keep the grain pixels crisp; smoothing them would read as blur.
        grain.isFilterBitmap = false
        val rim = ColorDrawable(Color.argb(64, 255, 255, 255))
        val layers = LayerDrawable(arrayOf(fill, grain, rim))
        val rimHeight = (resources.displayMetrics.density + 0.5f).toInt().coerceAtLeast(1)
        layers.setLayerGravity(2, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
        layers.setLayerHeight(2, rimHeight)
        return layers
    }

    private fun editorBarGrainBitmap(): Bitmap {
        grainBitmap?.let { return it }
        val size = 128
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val random = Random(EDITOR_BAR_GRAIN_SEED)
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

    companion object {
        // Shared editor bar grain, same seed as EmulationFragment's, so
        // both bars show the identical texture.
        private var grainBitmap: Bitmap? = null
        private const val EDITOR_BAR_GRAIN_SEED = 0xC0FFEE

        @JvmStatic
        fun launch(context: Context) {
            val launcher = Intent(context, OverlayEditorActivity::class.java)
            context.startActivity(launcher)
        }
    }
}
