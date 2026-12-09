// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.activities

import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.overlay.InputOverlay

/**
 * CryOfAbyssTEAM: standalone touch-overlay layout editor, reachable from
 * the home screen's Controls section ("Edit Layout") without starting a
 * game. It hosts a bare [InputOverlay] in edit mode over a plain dark
 * background — no emulation surface, no emulation session — with a
 * family switcher (GameCube / Wii Remote+Nunchuk / Classic Controller /
 * Sideways Wii Remote) above the same editor top bar the in-game editor
 * uses. The sideways family exists here so its tilt-steering stick can
 * be arranged without starting a game.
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
    private lateinit var familySidewaysButton: Button
    private lateinit var layoutButton: Button
    private lateinit var moveButton: Button
    private lateinit var resizeButton: Button
    private lateinit var resetButton: Button
    private lateinit var gridButton: Button
    private lateinit var doneButton: Button

    private var family = InputOverlay.OVERLAY_GAMECUBE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_overlay_editor)

        enableFullscreenImmersive()

        overlay = findViewById(R.id.surface_input_overlay)
        familyBar = findViewById(R.id.editor_family_bar)
        editorBar = findViewById(R.id.editor_bar)
        familyGcButton = findViewById(R.id.editor_family_gc)
        familyWiiButton = findViewById(R.id.editor_family_wii)
        familyClassicButton = findViewById(R.id.editor_family_classic)
        familySidewaysButton = findViewById(R.id.editor_family_sideways)
        layoutButton = findViewById(R.id.editor_layout_button)
        moveButton = findViewById(R.id.editor_move_button)
        resizeButton = findViewById(R.id.editor_resize_button)
        resetButton = findViewById(R.id.editor_reset_button)
        gridButton = findViewById(R.id.editor_grid_button)
        doneButton = findViewById(R.id.done_control_config)

        setInsets()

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
        // The alignment grid opens as the user last left it (persisted
        // by the overlay, shared with the in-game editor).
        overlay.restoreEditorGrid()

        familyGcButton.setOnClickListener { switchFamily(InputOverlay.OVERLAY_GAMECUBE) }
        familyWiiButton.setOnClickListener { switchFamily(InputOverlay.OVERLAY_WIIMOTE_NUNCHUK) }
        familyClassicButton.setOnClickListener { switchFamily(InputOverlay.OVERLAY_WIIMOTE_CLASSIC) }
        familySidewaysButton.setOnClickListener { switchFamily(InputOverlay.OVERLAY_WIIMOTE_SIDEWAYS) }
        layoutButton.setOnClickListener { switchLayout() }
        moveButton.setOnClickListener { setEditResizeMode(false) }
        resizeButton.setOnClickListener { setEditResizeMode(true) }
        resetButton.setOnClickListener { resetOverlay() }
        gridButton.setOnClickListener {
            overlay.toggleEditorGrid()
            updateLabels()
        }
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

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enableFullscreenImmersive()
        }
    }

    // CryOfAbyssTEAM: the editor matches the in-game geometry, so it
    // uses the same transient immersive mode as EmulationActivity —
    // system bars hidden, revealed briefly by an edge swipe (the
    // reset-confirmation dialog hands focus back, which re-hides
    // them via onWindowFocusChanged).
    private fun enableFullscreenImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    // Full-bleed like in-game, but keep the bars and the overlay
    // clear of the display cutout (the only inset that remains once
    // the system bars report zero).
    private fun setInsets() {
        val root = familyBar.parent as View
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }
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
        overlay.applyStandaloneEditorFamily(target)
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
        gridButton.text = getString(
            if (overlay.editGridEnabled) {
                R.string.emulation_editor_grid_on
            } else {
                R.string.emulation_editor_grid_off
            }
        )
        // Layout switching only exists for the GameCube family.
        layoutButton.isEnabled = family == InputOverlay.OVERLAY_GAMECUBE
        familyGcButton.isEnabled = family != InputOverlay.OVERLAY_GAMECUBE
        familyWiiButton.isEnabled = family != InputOverlay.OVERLAY_WIIMOTE_NUNCHUK
        familyClassicButton.isEnabled = family != InputOverlay.OVERLAY_WIIMOTE_CLASSIC
        familySidewaysButton.isEnabled = family != InputOverlay.OVERLAY_WIIMOTE_SIDEWAYS
    }

    companion object {
        @JvmStatic
        fun launch(context: Context) {
            val launcher = Intent(context, OverlayEditorActivity::class.java)
            context.startActivity(launcher)
        }
    }
}
