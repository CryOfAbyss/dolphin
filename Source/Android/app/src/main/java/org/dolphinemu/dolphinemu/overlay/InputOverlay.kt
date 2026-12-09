// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.overlay

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.View.OnTouchListener
import android.widget.Toast
import androidx.preference.PreferenceManager
import org.dolphinemu.dolphinemu.DolphinApplication
import org.dolphinemu.dolphinemu.NativeLibrary
import org.dolphinemu.dolphinemu.NativeLibrary.ButtonType
import org.dolphinemu.dolphinemu.activities.EmulationActivity
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.features.input.model.InputMappingBooleanSetting
import org.dolphinemu.dolphinemu.features.input.model.InputOverrider
import org.dolphinemu.dolphinemu.features.input.model.InputOverrider.ControlId
import org.dolphinemu.dolphinemu.features.input.model.controlleremu.EmulatedController
import org.dolphinemu.dolphinemu.features.settings.model.BooleanSetting
import org.dolphinemu.dolphinemu.features.settings.model.IntSetting
import org.dolphinemu.dolphinemu.features.settings.model.IntSetting.Companion.getSettingForSIDevice
import org.dolphinemu.dolphinemu.features.settings.model.IntSetting.Companion.getSettingForWiimoteSource
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import java.io.File
import java.util.Arrays

/**
 * Draws the interactive input overlay on top of the
 * [SurfaceView] that is rendering emulation.
 *
 * @param context The current [Context].
 * @param attrs   [AttributeSet] for parsing XML attributes.
 */
class InputOverlay(context: Context?, attrs: AttributeSet?) : SurfaceView(context, attrs),
    OnTouchListener {
    private val overlayButtons: MutableSet<InputOverlayDrawableButton> = HashSet()
    private val overlayDpads: MutableSet<InputOverlayDrawableDpad> = HashSet()
    private val overlayJoysticks: MutableSet<InputOverlayDrawableJoystick> = HashSet()

    // NFS Underground's discrete steer/camera buttons (per-game Layout 2
    // only). They are not gamepad buttons: pressing them injects stick
    // axes, so they live in their own set, outside overlayButtons.
    private val overlayUndergroundButtons: MutableSet<InputOverlayDrawableButton> = HashSet()
    private var steerAxisX = 0.0
    private var cameraAxisY = 0.0
    private var overlayPointer: InputOverlayPointer? = null

    private var surfacePosition: Rect? = null

    private var isFirstRun = true
    private val gcPadRegistered = BooleanArray(4)
    private val wiimoteRegistered = BooleanArray(4)
    var editMode = false

    /**
     * CryOfAbyssTEAM: PPSSPP-style editor modes. While editing, this selects
     * what a drag does: false = Move (reposition, the stock behaviour),
     * true = Resize (dragging a control changes its size). Toggled from the
     * mode button next to Done in the editor (EmulationFragment); the
     * fragment resets it to Move every time editing starts.
     */
    var editResizeMode = false

    /**
     * CryOfAbyssTEAM: editor alignment grid (PPSSPP-style). While true,
     * [draw] paints a subtle alignment grid under the controls. Purely
     * visual — it never affects positions, input or saved data — and it
     * is gated on [editMode] in [draw], so it can never appear during
     * gameplay. The user's choice persists in the default
     * SharedPreferences (see [toggleEditorGrid] / [restoreEditorGrid]),
     * shared by the in-game editor and the standalone editor.
     */
    var editGridEnabled = false

    // Thin theme-accent lines at low alpha (#8FB4E3 at ~31%): readable
    // on both the dark editor background and bright game screens, while
    // staying subtle enough not to fight the controls drawn over them.
    private val editorGridPaint = Paint().apply {
        color = Color.argb(80, 143, 180, 227)
        strokeWidth = 1f
        isAntiAlias = false
    }

    /**
     * CryOfAbyssTEAM: custom button skins. When the Button Skin setting
     * (Controls page) is set to Custom, [decodeOverlayBitmap] first looks
     * for a PNG named after the built-in drawable (e.g. gcpad_a.png) in
     * the ButtonSkins folder inside the Dolphin user directory, and only
     * falls back to the bundled art when that file is missing or
     * unreadable. Both values are resolved once per overlay instance,
     * which lives for a single game/editor session, so changing the
     * setting applies from the next launch or editor open. In Default
     * mode the folder is never touched.
     */
    private val useButtonSkins: Boolean by lazy {
        IntSetting.MAIN_BUTTON_SKIN.int == BUTTON_SKIN_CUSTOM
    }
    private val buttonSkinDirectory: File by lazy {
        File(DirectoryInitialization.getUserDirectory(), BUTTON_SKIN_DIRECTORY_NAME)
    }

    /**
     * CryOfAbyssTEAM: standalone editor hosting (OverlayEditorActivity).
     * While [standaloneEditorHost] is true there is no emulation session:
     * the family being built comes from [standaloneEditorFamily] instead
     * of the native-driven configuredControllerType, the per-game
     * Underground Layout 2 can never activate, and the native controller
     * registration is never touched. Both properties keep their defaults
     * in-game, where every path below then behaves exactly as before.
     */
    var standaloneEditorHost = false
    var standaloneEditorFamily = OVERLAY_GAMECUBE

    private var resizeButton: InputOverlayDrawableButton? = null
    private var resizeDpad: InputOverlayDrawableDpad? = null
    private var resizeJoystick: InputOverlayDrawableJoystick? = null
    private var resizeStartBounds = Rect()
    private var resizeStartDistance = 1f
    private var resizeStartMultiplier = 1f
    private var resizeCurrentMultiplier = 1f

    /**
     * CryOfAbyssTEAM: height in pixels of the editor top bar. While the
     * editor is open, the bar (which lives outside this view, in
     * EmulationFragment's layout) shrinks this view, so stored positions —
     * which live in full-screen game space — are rendered as a
     * proportional replica that fits below the bar: no control is ever
     * hidden behind the bar, every control stays reachable, and positions
     * convert back to game space on save. Zero outside the editor.
     */
    var editTopInset = 0
    private var controllerType = -1
    private var controllerIndex = 0
    private var buttonBeingConfigured: InputOverlayDrawableButton? = null
    private var dpadBeingConfigured: InputOverlayDrawableDpad? = null
    private var joystickBeingConfigured: InputOverlayDrawableJoystick? = null
    private var toggleBeingConfigured: InputOverlayDrawableButton? = null
    private var layoutToggle: InputOverlayDrawableButton? = null
    private var menuButtonBeingConfigured: InputOverlayDrawableButton? = null
    private var menuButton: InputOverlayDrawableButton? = null

    /**
     * CryOfAbyssTEAM Dual Layout: the active GameCube overlay layout (1 or 2).
     * Held in memory only, so every emulation session starts on Layout 1.
     * Layout 1 uses the historical SharedPreferences keys; Layout 2 uses the
     * same keys with an "L2-" prefix. Visibility, scale and opacity are shared
     * between the two layouts.
     *
     * Per-game Layout 2: while NFS Underground (GNDE69) is running, Layout 2
     * resolves to that game's own "UG-L2-" key space instead of the shared
     * one, so the user can keep a dedicated layout for this game. Layout 1
     * stays global, and every other game keeps the shared Layout 2.
     */
    var activeLayout = 1
        private set

    // Resolved lazily from NativeLibrary on first use and cached for the
    // rest of the session (one InputOverlay serves exactly one game). Stays
    // null while the game metadata is not available yet, so an early call
    // can never lock in a wrong answer.
    private var undergroundRunning: Boolean? = null

    private val preferences: SharedPreferences
        get() =
            PreferenceManager.getDefaultSharedPreferences(DolphinApplication.getAppContext())

    init {
        if (!preferences.getBoolean("OverlayInitV3", false))
            defaultOverlay()

        // Set the on touch listener.
        setOnTouchListener(this)

        // Force draw
        setWillNotDraw(false)

        // Request focus for the overlay so it has priority on presses.
        requestFocus()
    }

    fun setSurfacePosition(rect: Rect?) {
        surfacePosition = rect
        initTouchPointer()
    }

    fun initTouchPointer() {
        // Check if we have all the data we need yet
        val aspectRatioAvailable = NativeLibrary.IsRunning()
        if (!aspectRatioAvailable || surfacePosition == null)
            return

        // Check if there's any point in running the pointer code
        if (!NativeLibrary.IsEmulatingWii())
            return

        var doubleTapButton = IntSetting.MAIN_DOUBLE_TAP_BUTTON.int

        if (configuredControllerType != OVERLAY_WIIMOTE_CLASSIC &&
            doubleTapButton == ButtonType.CLASSIC_BUTTON_A
        ) {
            doubleTapButton = ButtonType.WIIMOTE_BUTTON_A
        }

        var doubleTapControl = ControlId.WIIMOTE_A_BUTTON
        when (doubleTapButton) {
            ButtonType.WIIMOTE_BUTTON_A -> doubleTapControl = ControlId.WIIMOTE_A_BUTTON
            ButtonType.WIIMOTE_BUTTON_B -> doubleTapControl = ControlId.WIIMOTE_B_BUTTON
            ButtonType.WIIMOTE_BUTTON_2 -> doubleTapControl = ControlId.WIIMOTE_TWO_BUTTON
        }

        overlayPointer = InputOverlayPointer(
            surfacePosition!!,
            doubleTapControl,
            IntSetting.MAIN_IR_MODE.int,
            BooleanSetting.MAIN_IR_ALWAYS_RECENTER.boolean,
            controllerIndex
        )
    }

    override fun draw(canvas: Canvas) {
        super.draw(canvas)

        // CryOfAbyssTEAM: the alignment grid is drawn first, under the
        // controls, and only while editing — editMode is never true
        // during gameplay, so the grid can never leak into a game.
        if (editMode && editGridEnabled) {
            drawEditorGrid(canvas)
        }

        for (button in overlayButtons) {
            button.draw(canvas)
        }

        for (dpad in overlayDpads) {
            dpad.draw(canvas)
        }

        for (joystick in overlayJoysticks) {
            joystick.draw(canvas)
        }

        for (button in overlayUndergroundButtons) {
            button.draw(canvas)
        }

        // Drawn last so they stay on top: the Dual Layout switch toggle
        // and the emulation-menu gear button.
        layoutToggle?.draw(canvas)
        menuButton?.draw(canvas)
    }

    /**
     * CryOfAbyssTEAM: paints the editor alignment grid: lines every 5%
     * of the view's width and height (a 20 x 20 grid). The percentage
     * spacing matches the overlay's own coordinate system — control
     * positions are stored as fractions of the screen — so the lines
     * land on round positions in both editors and in-game.
     */
    private fun drawEditorGrid(canvas: Canvas) {
        val stepX = width / GRID_DIVISIONS.toFloat()
        val stepY = height / GRID_DIVISIONS.toFloat()
        for (i in 1 until GRID_DIVISIONS) {
            val x = stepX * i
            canvas.drawLine(x, 0f, x, height.toFloat(), editorGridPaint)
            val y = stepY * i
            canvas.drawLine(0f, y, width.toFloat(), y, editorGridPaint)
        }
    }

    /**
     * CryOfAbyssTEAM: flips the editor alignment grid and persists the
     * choice, so both editors open with the grid as the user left it.
     */
    fun toggleEditorGrid() {
        editGridEnabled = !editGridEnabled
        preferences.edit().putBoolean(PREF_EDITOR_GRID, editGridEnabled).apply()
        invalidate()
    }

    /**
     * CryOfAbyssTEAM: loads the persisted grid choice. The editor hosts
     * call this when an editing session starts.
     */
    fun restoreEditorGrid() {
        editGridEnabled = preferences.getBoolean(PREF_EDITOR_GRID, false)
    }

    override fun onTouch(v: View, event: MotionEvent): Boolean {
        if (editMode) {
            return onTouchWhileEditing(event)
        }

        val action = event.actionMasked
        val firstPointer = action != MotionEvent.ACTION_POINTER_DOWN &&
                action != MotionEvent.ACTION_POINTER_UP
        val pointerIndex = if (firstPointer) 0 else event.actionIndex
        // Tracks if any button/joystick is pressed down
        var pressed = false

        // The Dual Layout switch is hit-tested first. It is not part of
        // overlayButtons and never calls InputOverrider, so tapping it can
        // never send input to the game.
        val toggle = layoutToggle
        if (toggle != null) {
            when (action) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (toggle.bounds.contains(
                            event.getX(pointerIndex).toInt(),
                            event.getY(pointerIndex).toInt()
                        )
                    ) {
                        toggle.trackId = event.getPointerId(pointerIndex)
                        toggle.setPressedState(true)
                        invalidate()
                        return true
                    }
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP -> {
                    if (toggle.trackId == event.getPointerId(pointerIndex)) {
                        toggle.trackId = -1
                        toggle.setPressedState(false)
                        if (toggle.bounds.contains(
                                event.getX(pointerIndex).toInt(),
                                event.getY(pointerIndex).toInt()
                            )
                        ) {
                            setActiveLayout(if (activeLayout == 1) 2 else 1)
                        }
                        invalidate()
                        return true
                    }
                }
            }
        }

        // The menu gear is hit-tested next, for the same reason: it is a
        // pure UI affordance that opens the emulation menu (the system Back
        // button's code path) and can never send input to the game.
        val gear = menuButton
        if (gear != null) {
            when (action) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (gear.bounds.contains(
                            event.getX(pointerIndex).toInt(),
                            event.getY(pointerIndex).toInt()
                        )
                    ) {
                        gear.trackId = event.getPointerId(pointerIndex)
                        gear.setPressedState(true)
                        invalidate()
                        return true
                    }
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP -> {
                    if (gear.trackId == event.getPointerId(pointerIndex)) {
                        gear.trackId = -1
                        gear.setPressedState(false)
                        if (gear.bounds.contains(
                                event.getX(pointerIndex).toInt(),
                                event.getY(pointerIndex).toInt()
                            )
                        ) {
                            openEmulationMenu()
                        }
                        invalidate()
                        return true
                    }
                }
            }
        }

        // NFS Underground's discrete steer/camera buttons: pressing one
        // injects a stick axis (see updateUndergroundAxes), so they are
        // hit-tested here rather than joining overlayButtons.
        for (button in overlayUndergroundButtons) {
            when (action) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (button.bounds.contains(
                            event.getX(pointerIndex).toInt(),
                            event.getY(pointerIndex).toInt()
                        )
                    ) {
                        button.trackId = event.getPointerId(pointerIndex)
                        button.setPressedState(true)
                        updateUndergroundAxes()
                        pressed = true
                    }
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP -> {
                    if (button.trackId == event.getPointerId(pointerIndex)) {
                        button.trackId = -1
                        button.setPressedState(false)
                        updateUndergroundAxes()
                    }
                }
            }
        }

        for (button in overlayButtons) {
            // Determine the button state to apply based on the MotionEvent action flag.
            when (action) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // If a pointer enters the bounds of a button, press that button.
                    if (button.bounds.contains(
                            event.getX(pointerIndex).toInt(),
                            event.getY(pointerIndex).toInt()
                        )
                    ) {
                        button.setPressedState(if (button.latching) !button.getPressedState() else true)
                        button.trackId = event.getPointerId(pointerIndex)
                        pressed = true
                        InputOverrider.setControlState(controllerIndex, button.control, if (button.getPressedState()) 1.0 else 0.0)

                        val analogControl = getAnalogControlForTrigger(button.control)
                        if (analogControl >= 0)
                            InputOverrider.setControlState(
                                controllerIndex,
                                analogControl,
                                1.0
                            )
                    }
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP -> {
                    // If a pointer ends, release the button it was pressing.
                    if (button.trackId == event.getPointerId(pointerIndex)) {
                        if (!button.latching)
                            button.setPressedState(false)
                        InputOverrider.setControlState(controllerIndex, button.control, if (button.getPressedState()) 1.0 else 0.0)

                        val analogControl = getAnalogControlForTrigger(button.control)
                        if (analogControl >= 0)
                            InputOverrider.setControlState(
                                controllerIndex,
                                analogControl,
                                0.0
                            )

                        button.trackId = -1
                    }
                }
            }
        }

        for (dpad in overlayDpads) {
            // Determine the button state to apply based on the MotionEvent action flag.
            when (event.action and MotionEvent.ACTION_MASK) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // If a pointer enters the bounds of a button, press that button.
                    if (dpad.bounds
                            .contains(
                                event.getX(pointerIndex).toInt(),
                                event.getY(pointerIndex).toInt()
                            )
                    ) {
                        dpad.trackId = event.getPointerId(pointerIndex)
                        pressed = true
                    }
                }
            }
            when (event.action and MotionEvent.ACTION_MASK) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN,
                MotionEvent.ACTION_MOVE -> {
                    if (dpad.trackId == event.getPointerId(pointerIndex)) {
                        val dpadPressed = booleanArrayOf(false, false, false, false)

                        if (dpad.bounds.top + dpad.height / 3 > event.getY(pointerIndex).toInt())
                            dpadPressed[0] = true
                        if (dpad.bounds.bottom - dpad.height / 3 < event.getY(pointerIndex).toInt())
                            dpadPressed[1] = true
                        if (dpad.bounds.left + dpad.width / 3 > event.getX(pointerIndex).toInt())
                            dpadPressed[2] = true
                        if (dpad.bounds.right - dpad.width / 3 < event.getX(pointerIndex).toInt())
                            dpadPressed[3] = true

                        // Release the buttons first, then press
                        for (i in dpadPressed.indices) {
                            if (!dpadPressed[i]) {
                                InputOverrider.setControlState(
                                    controllerIndex,
                                    dpad.getControl(i),
                                    0.0
                                )
                            } else {
                                InputOverrider.setControlState(
                                    controllerIndex,
                                    dpad.getControl(i),
                                    1.0
                                )
                            }
                        }
                        setDpadState(
                            dpad,
                            dpadPressed[0],
                            dpadPressed[1],
                            dpadPressed[2],
                            dpadPressed[3]
                        )
                    }
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP -> {
                    // If a pointer ends, release the buttons.
                    if (dpad.trackId == event.getPointerId(pointerIndex)) {
                        for (i in 0 until 4) {
                            dpad.setState(InputOverlayDrawableDpad.STATE_DEFAULT)
                            InputOverrider.setControlState(
                                controllerIndex,
                                dpad.getControl(i),
                                0.0
                            )
                        }
                        dpad.trackId = -1
                    }
                }
            }
        }

        for (joystick in overlayJoysticks) {
            if (joystick.trackEvent(event)) {
                if (joystick.trackId != -1)
                    pressed = true
            }

            InputOverrider.setControlState(
                controllerIndex,
                joystick.xControl,
                joystick.x.toDouble()
            )
            InputOverrider.setControlState(
                controllerIndex,
                joystick.yControl,
                -joystick.y.toDouble()
            )
        }

        // While a discrete Underground steer/camera button is held, its
        // axis wins over the matching stick axis (which the loop above
        // just rewrote from the stick's own state). On release the axes
        // return to the stick untouched: the loop above writes the
        // stick's current value (centred when untouched) on that event.
        if (steerAxisX != 0.0) {
            InputOverrider.setControlState(
                controllerIndex,
                ControlId.GCPAD_MAIN_STICK_X,
                steerAxisX
            )
        }
        if (cameraAxisY != 0.0) {
            InputOverrider.setControlState(
                controllerIndex,
                ControlId.GCPAD_C_STICK_Y,
                cameraAxisY
            )
        }

        // No button/joystick pressed, safe to move pointer
        if (!pressed && overlayPointer != null) {
            overlayPointer!!.onTouch(event)
            InputOverrider.setControlState(
                controllerIndex,
                ControlId.WIIMOTE_IR_X,
                overlayPointer!!.x.toDouble()
            )
            InputOverrider.setControlState(
                controllerIndex,
                ControlId.WIIMOTE_IR_Y,
                -overlayPointer!!.y.toDouble()
            )
        }

        invalidate()

        return true
    }

    /**
     * Resize-mode editing (PPSSPP-style): dragging a control scales it
     * around its centre — the further the finger moves from the centre,
     * the bigger the control gets. During the drag only the drawable's
     * bounds are stretched as a preview; on release the size multiplier is
     * persisted and the overlay is rebuilt so the control is re-rendered
     * crisply at its new size.
     */
    private fun onTouchWhileResizing(event: MotionEvent, orientation: String): Boolean {
        val pointerIndex = event.actionIndex
        val fingerX = event.getX(pointerIndex).toInt()
        val fingerY = event.getY(pointerIndex).toInt()

        when (event.action and MotionEvent.ACTION_MASK) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Same hit order as move mode: layout toggle, menu gear,
                // buttons, D-Pads, joysticks.
                val toggle = layoutToggle
                if (toggle != null && toggle.bounds.contains(fingerX, fingerY)) {
                    beginResize(
                        toggle.bounds,
                        sharedScaleMultiplier(LAYOUT_TOGGLE_ID, orientation),
                        fingerX, fingerY
                    )
                    resizeButton = toggle
                    return true
                }
                val gear = menuButton
                if (gear != null && gear.bounds.contains(fingerX, fingerY)) {
                    beginResize(
                        gear.bounds,
                        sharedScaleMultiplier(MENU_BUTTON_ID, orientation),
                        fingerX, fingerY
                    )
                    resizeButton = gear
                    return true
                }
                for (button in overlayButtons) {
                    if (button.bounds.contains(fingerX, fingerY)) {
                        beginResize(
                            button.bounds,
                            controlScaleMultiplier(button.legacyId, orientation),
                            fingerX, fingerY
                        )
                        resizeButton = button
                        return true
                    }
                }
                for (button in overlayUndergroundButtons) {
                    if (button.bounds.contains(fingerX, fingerY)) {
                        beginResize(
                            button.bounds,
                            controlScaleMultiplier(button.legacyId, orientation),
                            fingerX, fingerY
                        )
                        resizeButton = button
                        return true
                    }
                }
                for (dpad in overlayDpads) {
                    if (dpad.bounds.contains(fingerX, fingerY)) {
                        beginResize(
                            dpad.bounds,
                            controlScaleMultiplier(dpad.legacyId, orientation),
                            fingerX, fingerY
                        )
                        resizeDpad = dpad
                        return true
                    }
                }
                for (joystick in overlayJoysticks) {
                    if (joystick.bounds.contains(fingerX, fingerY)) {
                        beginResize(
                            joystick.bounds,
                            controlScaleMultiplier(joystick.legacyId, orientation),
                            fingerX, fingerY
                        )
                        resizeJoystick = joystick
                        return true
                    }
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (resizeButton == null && resizeDpad == null && resizeJoystick == null) {
                    return false
                }
                val distance = Math.hypot(
                    (fingerX - resizeStartBounds.centerX()).toDouble(),
                    (fingerY - resizeStartBounds.centerY()).toDouble()
                ).toFloat()
                resizeCurrentMultiplier =
                    (resizeStartMultiplier * distance / resizeStartDistance)
                        .coerceIn(MIN_SCALE_MULTIPLIER, MAX_SCALE_MULTIPLIER)
                val newBounds =
                    scaledBounds(resizeStartBounds, resizeCurrentMultiplier / resizeStartMultiplier)
                resizeButton?.setBounds(
                    newBounds.left, newBounds.top, newBounds.right, newBounds.bottom
                )
                resizeDpad?.setBounds(
                    newBounds.left, newBounds.top, newBounds.right, newBounds.bottom
                )
                resizeJoystick?.let { it.bounds = Rect(newBounds) }
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_POINTER_UP -> {
                val button = resizeButton
                val dpad = resizeDpad
                val joystick = resizeJoystick
                if (button == null && dpad == null && joystick == null) {
                    return false
                }
                when {
                    button != null && button === layoutToggle ->
                        saveSharedScaleMultiplier(
                            LAYOUT_TOGGLE_ID, orientation, resizeCurrentMultiplier
                        )

                    button != null && button === menuButton ->
                        saveSharedScaleMultiplier(
                            MENU_BUTTON_ID, orientation, resizeCurrentMultiplier
                        )

                    button != null ->
                        saveControlScaleMultiplier(
                            button.legacyId, orientation, resizeCurrentMultiplier
                        )

                    dpad != null ->
                        saveControlScaleMultiplier(
                            dpad.legacyId, orientation, resizeCurrentMultiplier
                        )

                    joystick != null ->
                        saveControlScaleMultiplier(
                            joystick.legacyId, orientation, resizeCurrentMultiplier
                        )
                }
                clearResizeTarget()
                // Rebuild so the resized control is re-rendered crisply at
                // its new size instead of the stretched preview bounds.
                // Registration-preserving: editing runs while emulation
                // is live (see refreshControlsForEditor).
                refreshControls(keepControllerRegistration = controllersRegistered())
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (resizeButton == null && resizeDpad == null && resizeJoystick == null) {
                    return false
                }
                clearResizeTarget()
                refreshControls(keepControllerRegistration = controllersRegistered())
                return true
            }
        }
        return false
    }

    private fun beginResize(bounds: Rect, currentMultiplier: Float, fingerX: Int, fingerY: Int) {
        resizeStartBounds = Rect(bounds)
        // A finger landing (almost) exactly on the centre would make the
        // drag ratio explode; floor the start distance.
        resizeStartDistance = maxOf(
            Math.hypot(
                (fingerX - bounds.centerX()).toDouble(),
                (fingerY - bounds.centerY()).toDouble()
            ).toFloat(),
            10f
        )
        resizeStartMultiplier = currentMultiplier
        resizeCurrentMultiplier = currentMultiplier
    }

    private fun scaledBounds(bounds: Rect, ratio: Float): Rect {
        val newWidth = (bounds.width() * ratio).toInt()
        val newHeight = (bounds.height() * ratio).toInt()
        val centerX = bounds.centerX()
        val centerY = bounds.centerY()
        return Rect(
            centerX - newWidth / 2,
            centerY - newHeight / 2,
            centerX + newWidth / 2,
            centerY + newHeight / 2
        )
    }

    private fun clearResizeTarget() {
        resizeButton = null
        resizeDpad = null
        resizeJoystick = null
    }

    fun onTouchWhileEditing(event: MotionEvent): Boolean {
        val pointerIndex = event.actionIndex
        val fingerPositionX = event.getX(pointerIndex).toInt()
        val fingerPositionY = event.getY(pointerIndex).toInt()

        val orientation =
            if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) "-Portrait" else ""

        if (editResizeMode) {
            return onTouchWhileResizing(event, orientation)
        }

        // The Dual Layout switch is hit-tested first in edit mode too, so it
        // can be dragged like any other control. Its position is shared by
        // both layouts, so it is saved without the layout prefix.
        val toggle = layoutToggle
        if (toggle != null) {
            when (event.action and MotionEvent.ACTION_MASK) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (toggleBeingConfigured == null &&
                        toggle.bounds.contains(fingerPositionX, fingerPositionY)
                    ) {
                        toggleBeingConfigured = toggle
                        toggleBeingConfigured?.onConfigureTouch(event)
                        return true
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (toggleBeingConfigured != null) {
                        toggleBeingConfigured?.onConfigureTouch(event)
                        invalidate()
                        return true
                    }
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP -> {
                    if (toggleBeingConfigured == toggle) {
                        saveLayoutTogglePosition(
                            toggleBeingConfigured!!.bounds.left,
                            toggleBeingConfigured!!.bounds.top,
                            orientation
                        )
                        toggleBeingConfigured = null
                        return true
                    }
                }
            }
        }

        // The menu gear is hit-tested next in edit mode too, so it can be
        // dragged like any other control. Its position is shared by both
        // layouts and every game, so it is saved without the layout prefix.
        val gear = menuButton
        if (gear != null) {
            when (event.action and MotionEvent.ACTION_MASK) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (menuButtonBeingConfigured == null &&
                        gear.bounds.contains(fingerPositionX, fingerPositionY)
                    ) {
                        menuButtonBeingConfigured = gear
                        menuButtonBeingConfigured?.onConfigureTouch(event)
                        return true
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (menuButtonBeingConfigured != null) {
                        menuButtonBeingConfigured?.onConfigureTouch(event)
                        invalidate()
                        return true
                    }
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP -> {
                    if (menuButtonBeingConfigured == gear) {
                        saveMenuButtonPosition(
                            menuButtonBeingConfigured!!.bounds.left,
                            menuButtonBeingConfigured!!.bounds.top,
                            orientation
                        )
                        menuButtonBeingConfigured = null
                        return true
                    }
                }
            }
        }

        // NFS Underground's discrete buttons are draggable like any
        // other control; they share buttonBeingConfigured with the regular
        // buttons, and this block runs first so their drags are claimed
        // before the regular button loop sees them.
        for (button in overlayUndergroundButtons) {
            when (event.action and MotionEvent.ACTION_MASK) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (buttonBeingConfigured == null &&
                        button.bounds.contains(fingerPositionX, fingerPositionY)
                    ) {
                        buttonBeingConfigured = button
                        buttonBeingConfigured?.onConfigureTouch(event)
                        return true
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (buttonBeingConfigured == button) {
                        buttonBeingConfigured?.onConfigureTouch(event)
                        invalidate()
                        return true
                    }
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP -> {
                    if (buttonBeingConfigured == button) {
                        saveControlPosition(
                            buttonBeingConfigured!!.legacyId,
                            buttonBeingConfigured!!.bounds.left,
                            buttonBeingConfigured!!.bounds.top, orientation
                        )
                        buttonBeingConfigured = null
                        return true
                    }
                }
            }
        }

        // Maybe combine Button and Joystick as subclasses of the same parent?
        // Or maybe create an interface like IMoveableHUDControl?

        for (button in overlayButtons) {
            // Determine the button state to apply based on the MotionEvent action flag.
            when (event.action and MotionEvent.ACTION_MASK) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // If no button is being moved now, remember the currently touched button to move.
                    if (buttonBeingConfigured == null &&
                        button.bounds.contains(fingerPositionX, fingerPositionY)
                    ) {
                        buttonBeingConfigured = button
                        buttonBeingConfigured?.onConfigureTouch(event)
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (buttonBeingConfigured != null) {
                        buttonBeingConfigured?.onConfigureTouch(event)
                        invalidate()
                        return true
                    }
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP -> {
                    if (buttonBeingConfigured == button) {
                        // Persist button position by saving new place.
                        saveControlPosition(
                            buttonBeingConfigured!!.legacyId,
                            buttonBeingConfigured!!.bounds.left,
                            buttonBeingConfigured!!.bounds.top, orientation
                        )
                        buttonBeingConfigured = null
                    }
                }
            }
        }

        for (dpad in overlayDpads) {
            // Determine the button state to apply based on the MotionEvent action flag.
            when (event.action and MotionEvent.ACTION_MASK) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // If no button is being moved now, remember the currently touched button to move.
                    if (buttonBeingConfigured == null &&
                        dpad.bounds.contains(fingerPositionX, fingerPositionY)
                    ) {
                        dpadBeingConfigured = dpad
                        dpadBeingConfigured?.onConfigureTouch(event)
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (dpadBeingConfigured != null) {
                        dpadBeingConfigured?.onConfigureTouch(event)
                        invalidate()
                        return true
                    }
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP -> {
                    if (dpadBeingConfigured == dpad) {
                        // Persist button position by saving new place.
                        saveControlPosition(
                            dpadBeingConfigured!!.legacyId,
                            dpadBeingConfigured!!.bounds.left,
                            dpadBeingConfigured!!.bounds.top,
                            orientation
                        )
                        dpadBeingConfigured = null
                    }
                }
            }
        }

        for (joystick in overlayJoysticks) {
            when (event.action) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (joystickBeingConfigured == null &&
                        joystick.bounds.contains(fingerPositionX, fingerPositionY)
                    ) {
                        joystickBeingConfigured = joystick
                        joystickBeingConfigured?.onConfigureTouch(event)
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (joystickBeingConfigured != null) {
                        joystickBeingConfigured?.onConfigureTouch(event)
                        invalidate()
                    }
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP -> {
                    if (joystickBeingConfigured != null) {
                        saveControlPosition(
                            joystickBeingConfigured!!.legacyId,
                            joystickBeingConfigured!!.bounds.left,
                            joystickBeingConfigured!!.bounds.top,
                            orientation
                        )
                        joystickBeingConfigured = null
                    }
                }
            }
        }
        return true
    }

    fun onDestroy() {
        unregisterControllers()
    }

    private fun unregisterControllers() {
        for (i in gcPadRegistered.indices) {
            if (gcPadRegistered[i])
                InputOverrider.unregisterGameCube(i)
        }

        for (i in wiimoteRegistered.indices) {
            if (wiimoteRegistered[i])
                InputOverrider.unregisterWii(i)
        }

        Arrays.fill(gcPadRegistered, false)
        Arrays.fill(wiimoteRegistered, false)
    }

    private fun getAnalogControlForTrigger(control: Int): Int = when (control) {
        ControlId.GCPAD_L_DIGITAL -> ControlId.GCPAD_L_ANALOG
        ControlId.GCPAD_R_DIGITAL -> ControlId.GCPAD_R_ANALOG
        ControlId.CLASSIC_L_DIGITAL -> ControlId.CLASSIC_L_ANALOG
        ControlId.CLASSIC_R_DIGITAL -> ControlId.CLASSIC_R_ANALOG
        else -> -1
    }

    private fun setDpadState(
        dpad: InputOverlayDrawableDpad,
        up: Boolean,
        down: Boolean,
        left: Boolean,
        right: Boolean
    ) {
        if (up) {
            if (left) {
                dpad.setState(InputOverlayDrawableDpad.STATE_PRESSED_UP_LEFT)
            } else {
                if (right) {
                    dpad.setState(InputOverlayDrawableDpad.STATE_PRESSED_UP_RIGHT)
                } else {
                    dpad.setState(InputOverlayDrawableDpad.STATE_PRESSED_UP)
                }
            }
        } else if (down) {
            if (left) {
                dpad.setState(InputOverlayDrawableDpad.STATE_PRESSED_DOWN_LEFT)
            } else {
                if (right) {
                    dpad.setState(InputOverlayDrawableDpad.STATE_PRESSED_DOWN_RIGHT)
                } else {
                    dpad.setState(InputOverlayDrawableDpad.STATE_PRESSED_DOWN)
                }
            }
        } else if (left) {
            dpad.setState(InputOverlayDrawableDpad.STATE_PRESSED_LEFT)
        } else if (right) {
            dpad.setState(InputOverlayDrawableDpad.STATE_PRESSED_RIGHT)
        }
    }

    private fun addGameCubeOverlayControls(orientation: String) {
        // CryOfAbyssTEAM: NFS Underground's per-game Layout 2 skins the
        // eight GameCube buttons with the game's own RACE art
        // (Configuration Type 1: throttle on R, brake/reverse on L,
        // nitrous on B, e-brake on A, shift up on Y, shift down on X,
        // reset car on Z). Pressed states reuse the same image, as in the
        // user's other sets. Layout 1 and every other game keep the
        // current art untouched.
        val ug = isUndergroundLayout2()
        val aRes = if (ug) R.drawable.ug_e_brake else R.drawable.gcpad_a
        val aPressedRes = if (ug) R.drawable.ug_e_brake else R.drawable.gcpad_a_pressed
        val bRes = if (ug) R.drawable.ug_nitrous else R.drawable.gcpad_b
        val bPressedRes = if (ug) R.drawable.ug_nitrous else R.drawable.gcpad_b_pressed
        val xRes = if (ug) R.drawable.ug_shift_down else R.drawable.gcpad_x
        val xPressedRes = if (ug) R.drawable.ug_shift_down else R.drawable.gcpad_x_pressed
        val yRes = if (ug) R.drawable.ug_shift_up else R.drawable.gcpad_y
        val yPressedRes = if (ug) R.drawable.ug_shift_up else R.drawable.gcpad_y_pressed
        val zRes = if (ug) R.drawable.ug_reset_car else R.drawable.gcpad_z
        val zPressedRes = if (ug) R.drawable.ug_reset_car else R.drawable.gcpad_z_pressed
        val startRes = if (ug) R.drawable.ug_start else R.drawable.gcpad_start
        val startPressedRes = if (ug) R.drawable.ug_start else R.drawable.gcpad_start_pressed
        val lRes = if (ug) R.drawable.ug_brake_reverse else R.drawable.gcpad_l
        val lPressedRes = if (ug) R.drawable.ug_brake_reverse else R.drawable.gcpad_l_pressed
        val rRes = if (ug) R.drawable.ug_throttle else R.drawable.gcpad_r
        val rPressedRes = if (ug) R.drawable.ug_throttle else R.drawable.gcpad_r_pressed
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_GC_0.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    aRes,
                    aPressedRes,
                    ButtonType.BUTTON_A,
                    ControlId.GCPAD_A_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_GC_0.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_GC_1.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    bRes,
                    bPressedRes,
                    ButtonType.BUTTON_B,
                    ControlId.GCPAD_B_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_GC_1.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_GC_2.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    xRes,
                    xPressedRes,
                    ButtonType.BUTTON_X,
                    ControlId.GCPAD_X_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_GC_2.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_GC_3.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    yRes,
                    yPressedRes,
                    ButtonType.BUTTON_Y,
                    ControlId.GCPAD_Y_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_GC_3.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_GC_4.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    zRes,
                    zPressedRes,
                    ButtonType.BUTTON_Z,
                    ControlId.GCPAD_Z_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_GC_4.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_GC_5.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    startRes,
                    startPressedRes,
                    ButtonType.BUTTON_START,
                    ControlId.GCPAD_START_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_GC_5.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_GC_6.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    lRes,
                    lPressedRes,
                    ButtonType.TRIGGER_L,
                    ControlId.GCPAD_L_DIGITAL,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_GC_6.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_GC_7.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    rRes,
                    rPressedRes,
                    ButtonType.TRIGGER_R,
                    ControlId.GCPAD_R_DIGITAL,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_GC_7.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_GC_8.boolean) {
            overlayDpads.add(
                initializeOverlayDpad(
                    context,
                    R.drawable.gcwii_dpad,
                    R.drawable.gcwii_dpad_pressed_one_direction,
                    R.drawable.gcwii_dpad_pressed_two_directions,
                    ButtonType.BUTTON_UP,
                    ControlId.GCPAD_DPAD_UP,
                    ControlId.GCPAD_DPAD_DOWN,
                    ControlId.GCPAD_DPAD_LEFT,
                    ControlId.GCPAD_DPAD_RIGHT,
                    orientation
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_GC_9.boolean) {
            overlayJoysticks.add(
                initializeOverlayJoystick(
                    context,
                    R.drawable.gcwii_joystick_range,
                    R.drawable.gcwii_joystick,
                    R.drawable.gcwii_joystick_pressed,
                    ButtonType.STICK_MAIN,
                    ControlId.GCPAD_MAIN_STICK_X,
                    ControlId.GCPAD_MAIN_STICK_Y,
                    orientation
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_GC_10.boolean) {
            overlayJoysticks.add(
                initializeOverlayJoystick(
                    context,
                    R.drawable.gcwii_joystick_range,
                    R.drawable.gcpad_c,
                    R.drawable.gcpad_c_pressed,
                    ButtonType.STICK_C,
                    ControlId.GCPAD_C_STICK_X,
                    ControlId.GCPAD_C_STICK_Y,
                    orientation
                )
            )
        }
    }

    /**
     * Builds NFS Underground's four discrete buttons. They exist only in
     * the per-game Layout 2: steering left/right as buttons flanking the
     * main stick, and change camera / look back next to the C-Stick side.
     * Default positions are starting points; the user can move and resize
     * them in the editor like any other control, persisted under the same
     * per-game Layout 2 keys.
     */
    private fun addUndergroundOverlayControls(orientation: String) {
        overlayUndergroundButtons.add(
            initializeUndergroundButton(
                R.drawable.ug_steer_left, STEER_LEFT_ID, orientation, 0.02f, 0.52f
            )
        )
        overlayUndergroundButtons.add(
            initializeUndergroundButton(
                R.drawable.ug_steer_right, STEER_RIGHT_ID, orientation, 0.16f, 0.72f
            )
        )
        overlayUndergroundButtons.add(
            initializeUndergroundButton(
                R.drawable.ug_change_camera, CHANGE_CAMERA_ID, orientation, 0.60f, 0.55f
            )
        )
        overlayUndergroundButtons.add(
            initializeUndergroundButton(
                R.drawable.ug_look_back, LOOK_BACK_ID, orientation, 0.60f, 0.68f
            )
        )
    }

    private fun initializeUndergroundButton(
        resId: Int,
        legacyId: Int,
        orientation: String,
        defaultXFraction: Float,
        defaultYFraction: Float
    ): InputOverlayDrawableButton {
        var scale = 0.125f
        scale *= (IntSetting.MAIN_CONTROL_SCALE.int + 50).toFloat()
        scale /= 100f
        scale *= controlScaleMultiplier(legacyId, orientation)
        scale *= editScaleFactor()

        val bitmap = resizeBitmap(
            context,
            decodeOverlayBitmap(resId),
            scale
        )
        // Control -1: not a gamepad button. The overlay injects the axes
        // itself while the button is held (see updateUndergroundAxes).
        val button = InputOverlayDrawableButton(resources, bitmap, bitmap, legacyId, -1, false)

        val metrics = resources.displayMetrics
        val keyX = getXKey(legacyId, controllerType, orientation)
        val keyY = getYKey(legacyId, controllerType, orientation)
        val drawableX = if (preferences.contains(keyX)) {
            toViewX(preferences.getFloat(keyX, 0f)).toInt()
        } else {
            (metrics.widthPixels * defaultXFraction).toInt()
        }
        val drawableY = if (preferences.contains(keyY)) {
            toViewY(preferences.getFloat(keyY, 0f)).toInt()
        } else {
            (metrics.heightPixels * defaultYFraction).toInt()
        }

        button.setBounds(drawableX, drawableY, drawableX + button.width, drawableY + button.height)
        button.setPosition(drawableX, drawableY)
        button.setOpacity(IntSetting.MAIN_CONTROL_OPACITY.int * 255 / 100)
        return button
    }

    /**
     * Recomputes the injected axes from the Underground buttons' pressed
     * states: steer right/left drive the main stick X at full deflection,
     * change camera / look back drive the C-Stick Y up/down. Releasing
     * every button of a pair returns its axis to centre (0).
     */
    private fun updateUndergroundAxes() {
        fun pressed(id: Int): Boolean =
            overlayUndergroundButtons.any { it.legacyId == id && it.getPressedState() }

        steerAxisX = when {
            pressed(STEER_RIGHT_ID) -> 1.0
            pressed(STEER_LEFT_ID) -> -1.0
            else -> 0.0
        }
        cameraAxisY = when {
            pressed(LOOK_BACK_ID) -> -1.0
            pressed(CHANGE_CAMERA_ID) -> 1.0
            else -> 0.0
        }
    }

    private fun addWiimoteOverlayControls(orientation: String) {
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_WII_0.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.wiimote_a,
                    R.drawable.wiimote_a_pressed,
                    ButtonType.WIIMOTE_BUTTON_A,
                    ControlId.WIIMOTE_A_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_WII_0.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_WII_1.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.wiimote_b,
                    R.drawable.wiimote_b_pressed,
                    ButtonType.WIIMOTE_BUTTON_B,
                    ControlId.WIIMOTE_B_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_WII_1.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_WII_2.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.wiimote_one,
                    R.drawable.wiimote_one_pressed,
                    ButtonType.WIIMOTE_BUTTON_1,
                    ControlId.WIIMOTE_ONE_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_WII_2.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_WII_3.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.wiimote_two,
                    R.drawable.wiimote_two_pressed,
                    ButtonType.WIIMOTE_BUTTON_2,
                    ControlId.WIIMOTE_TWO_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_WII_3.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_WII_4.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.wiimote_plus,
                    R.drawable.wiimote_plus_pressed,
                    ButtonType.WIIMOTE_BUTTON_PLUS,
                    ControlId.WIIMOTE_PLUS_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_WII_4.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_WII_5.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.wiimote_minus,
                    R.drawable.wiimote_minus_pressed,
                    ButtonType.WIIMOTE_BUTTON_MINUS,
                    ControlId.WIIMOTE_MINUS_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_WII_5.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_WII_6.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.wiimote_home,
                    R.drawable.wiimote_home_pressed,
                    ButtonType.WIIMOTE_BUTTON_HOME,
                    ControlId.WIIMOTE_HOME_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_WII_6.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_WII_7.boolean) {
            overlayDpads.add(
                initializeOverlayDpad(
                    context,
                    R.drawable.gcwii_dpad,
                    R.drawable.gcwii_dpad_pressed_one_direction,
                    R.drawable.gcwii_dpad_pressed_two_directions,
                    ButtonType.WIIMOTE_UP,
                    ControlId.WIIMOTE_DPAD_UP,
                    ControlId.WIIMOTE_DPAD_DOWN,
                    ControlId.WIIMOTE_DPAD_LEFT,
                    ControlId.WIIMOTE_DPAD_RIGHT,
                    orientation
                )
            )
        }
    }

    /**
     * CryOfAbyssTEAM: builds the tilt-steering stick of the sideways Wii
     * Remote layout. Tilt-only steering games (NFS ProStreet Wii is the
     * test case) have no stick scheme in-game: they steer from the Wii
     * Remote's tilt alone, which on Android defaults to the phone's
     * sensors — a constant pull in a gaming grip, plus sensor jitter.
     * This stick writes the Wiimote Tilt group through the input
     * override (WIIMOTE_TILT_X/Y) instead, so steering is a stick again:
     * proportional and ramped by EmulateTilt, centred at exactly 0 when
     * untouched. It is an ordinary member of overlayJoysticks, so the
     * gameplay write loop, the editor's move/resize handling and the
     * draw pass all treat it like any other stick; only its reserved id
     * and its control ids are special.
     */
    private fun addTiltStickOverlayControls(orientation: String) {
        overlayJoysticks.add(
            initializeTiltStick(orientation)
        )
    }

    private fun addNunchukOverlayControls(orientation: String) {
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_WII_8.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.nunchuk_c,
                    R.drawable.nunchuk_c_pressed,
                    ButtonType.NUNCHUK_BUTTON_C,
                    ControlId.NUNCHUK_C_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_WII_8.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_WII_9.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.nunchuk_z,
                    R.drawable.nunchuk_z_pressed,
                    ButtonType.NUNCHUK_BUTTON_Z,
                    ControlId.NUNCHUK_Z_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_WII_9.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_WII_10.boolean) {
            overlayJoysticks.add(
                initializeOverlayJoystick(
                    context,
                    R.drawable.gcwii_joystick_range,
                    R.drawable.gcwii_joystick,
                    R.drawable.gcwii_joystick_pressed,
                    ButtonType.NUNCHUK_STICK,
                    ControlId.NUNCHUK_STICK_X,
                    ControlId.NUNCHUK_STICK_Y,
                    orientation
                )
            )
        }
    }

    private fun addClassicOverlayControls(orientation: String) {
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_0.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.classic_a,
                    R.drawable.classic_a_pressed,
                    ButtonType.CLASSIC_BUTTON_A,
                    ControlId.CLASSIC_A_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_CLASSIC_0.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_1.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.classic_b,
                    R.drawable.classic_b_pressed,
                    ButtonType.CLASSIC_BUTTON_B,
                    ControlId.CLASSIC_B_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_CLASSIC_1.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_2.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.classic_x,
                    R.drawable.classic_x_pressed,
                    ButtonType.CLASSIC_BUTTON_X,
                    ControlId.CLASSIC_X_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_CLASSIC_2.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_3.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.classic_y,
                    R.drawable.classic_y_pressed,
                    ButtonType.CLASSIC_BUTTON_Y,
                    ControlId.CLASSIC_Y_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_CLASSIC_3.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_4.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.wiimote_plus,
                    R.drawable.wiimote_plus_pressed,
                    ButtonType.CLASSIC_BUTTON_PLUS,
                    ControlId.CLASSIC_PLUS_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_CLASSIC_4.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_5.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.wiimote_minus,
                    R.drawable.wiimote_minus_pressed,
                    ButtonType.CLASSIC_BUTTON_MINUS,
                    ControlId.CLASSIC_MINUS_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_CLASSIC_5.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_6.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.wiimote_home,
                    R.drawable.wiimote_home_pressed,
                    ButtonType.CLASSIC_BUTTON_HOME,
                    ControlId.CLASSIC_HOME_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_CLASSIC_6.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_7.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.classic_l,
                    R.drawable.classic_l_pressed,
                    ButtonType.CLASSIC_TRIGGER_L,
                    ControlId.CLASSIC_L_DIGITAL,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_CLASSIC_7.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_8.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.classic_r,
                    R.drawable.classic_r_pressed,
                    ButtonType.CLASSIC_TRIGGER_R,
                    ControlId.CLASSIC_R_DIGITAL,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_CLASSIC_8.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_9.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.classic_zl,
                    R.drawable.classic_zl_pressed,
                    ButtonType.CLASSIC_BUTTON_ZL,
                    ControlId.CLASSIC_ZL_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_CLASSIC_9.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_10.boolean) {
            overlayButtons.add(
                initializeOverlayButton(
                    context,
                    R.drawable.classic_zr,
                    R.drawable.classic_zr_pressed,
                    ButtonType.CLASSIC_BUTTON_ZR,
                    ControlId.CLASSIC_ZR_BUTTON,
                    orientation,
                    BooleanSetting.MAIN_BUTTON_LATCHING_CLASSIC_10.boolean
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_11.boolean) {
            overlayDpads.add(
                initializeOverlayDpad(
                    context,
                    R.drawable.gcwii_dpad,
                    R.drawable.gcwii_dpad_pressed_one_direction,
                    R.drawable.gcwii_dpad_pressed_two_directions,
                    ButtonType.CLASSIC_DPAD_UP,
                    ControlId.CLASSIC_DPAD_UP,
                    ControlId.CLASSIC_DPAD_DOWN,
                    ControlId.CLASSIC_DPAD_LEFT,
                    ControlId.CLASSIC_DPAD_RIGHT,
                    orientation
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_12.boolean) {
            overlayJoysticks.add(
                initializeOverlayJoystick(
                    context,
                    R.drawable.gcwii_joystick_range,
                    R.drawable.gcwii_joystick,
                    R.drawable.gcwii_joystick_pressed,
                    ButtonType.CLASSIC_STICK_LEFT,
                    ControlId.CLASSIC_LEFT_STICK_X,
                    ControlId.CLASSIC_LEFT_STICK_Y,
                    orientation
                )
            )
        }
        if (BooleanSetting.MAIN_BUTTON_TOGGLE_CLASSIC_13.boolean) {
            overlayJoysticks.add(
                initializeOverlayJoystick(
                    context,
                    R.drawable.gcwii_joystick_range,
                    R.drawable.gcwii_joystick,
                    R.drawable.gcwii_joystick_pressed,
                    ButtonType.CLASSIC_STICK_RIGHT,
                    ControlId.CLASSIC_RIGHT_STICK_X,
                    ControlId.CLASSIC_RIGHT_STICK_Y,
                    orientation
                )
            )
        }
    }

    fun refreshControls() {
        refreshControls(keepControllerRegistration = false)
    }

    /**
     * CryOfAbyssTEAM: rebuilds the drawables for the overlay editor
     * (entering/exiting the editor, resetting the placement, finishing a
     * resize drag). Those flows run while emulation is live and unpaused
     * — the in-game menu does not pause the game — so they must not
     * churn the native controller registration: unregistering/registering
     * swaps ControllerEmu's input-override std::function with no lock
     * while the emulation thread is invoking it to poll inputs, the same
     * race the Dual Layout switch fix removed (see the refreshControls
     * overload below). A placement rebuild never changes which controller
     * is registered, so an existing registration is preserved; if none is
     * in place yet, the full registering rebuild runs, exactly like
     * setActiveLayout.
     */
    fun refreshControlsForEditor() {
        refreshControls(keepControllerRegistration = controllersRegistered())
    }

    /**
     * Rebuilds the overlay drawables. When [keepControllerRegistration] is
     * true, the native input-override registration is left completely
     * untouched. That matters for callers that run while emulation is
     * unpaused (the in-game Dual Layout toggle): registering/unregistering
     * goes through JNI to ControllerEmu::SetInputOverrideFunction /
     * ClearInputOverrideFunction, which assign a plain std::function with
     * no lock while the emulation thread is invoking that same function
     * to poll inputs — swapping it mid-game is a data race that crashes
     * the process. A layout switch never changes which controller is
     * registered (that depends only on the controller settings), so it
     * must not churn the registration. The overlay editor's rebuilds
     * (refreshControlsForEditor and the internal placement/resize
     * rebuilds) preserve it for the same reason: the in-game menu does
     * not pause emulation. Every other caller keeps the full
     * unregister/register cycle; those flows all run while emulation is
     * paused or not started.
     */
    private fun refreshControls(keepControllerRegistration: Boolean) {
        // A standalone editor host has no emulation session, so the native
        // registration is left untouched no matter what the caller asked
        // for: registering would be meaningless there, and churning it is
        // exactly what the keepControllerRegistration path exists to avoid.
        val keepRegistration = keepControllerRegistration || standaloneEditorHost
        if (!keepRegistration) {
            unregisterControllers()
        }

        // Remove all the overlay buttons from the HashSet.
        overlayButtons.removeAll(overlayButtons)
        overlayDpads.removeAll(overlayDpads)
        overlayJoysticks.removeAll(overlayJoysticks)
        overlayUndergroundButtons.removeAll(overlayUndergroundButtons)
        steerAxisX = 0.0
        cameraAxisY = 0.0
        layoutToggle = null
        menuButton = null

        val orientation =
            if (resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) "-Portrait" else ""

        controllerType = effectiveControllerType()

        val controllerIndex = if (standaloneEditorHost) {
            // No emulated console to ask which controller is in use: the
            // standalone editor always edits the first controller of the
            // chosen family. The index only feeds the drawables' control
            // ids, which are inert while editing.
            if (controllerType == OVERLAY_GAMECUBE) 0 else 4
        } else {
            val controllerSetting =
                if (NativeLibrary.IsEmulatingWii()) IntSetting.MAIN_OVERLAY_WII_CONTROLLER else IntSetting.MAIN_OVERLAY_GC_CONTROLLER
            controllerSetting.int
        }

        // A standalone editor must show the controls even when the
        // in-game overlay is toggled off; arranging them is its only job.
        if (standaloneEditorHost || BooleanSetting.MAIN_SHOW_INPUT_OVERLAY.boolean) {
            // Add all the enabled overlay items back to the HashSet.
            when (controllerType) {
                OVERLAY_GAMECUBE -> {
                    if (!standaloneEditorHost && getSettingForSIDevice(controllerIndex).int == DISABLED_GAMECUBE_CONTROLLER && isFirstRun) {
                        Toast.makeText(
                            context,
                            R.string.disabled_gc_overlay_notice,
                            Toast.LENGTH_SHORT
                        ).show()
                    }

                    this.controllerIndex = controllerIndex
                    if (!keepRegistration) {
                        InputOverrider.registerGameCube(this.controllerIndex)
                        gcPadRegistered[this.controllerIndex] = true
                    }

                    if (activeLayout == 2) {
                        ensureLayout2Copied(orientation)
                    }
                    addGameCubeOverlayControls(orientation)
                    if (isUndergroundLayout2()) {
                        addUndergroundOverlayControls(orientation)
                    }
                    layoutToggle = initializeLayoutToggle(orientation)
                }

                OVERLAY_WIIMOTE,
                OVERLAY_WIIMOTE_SIDEWAYS -> {
                    this.controllerIndex = controllerIndex - 4
                    if (!keepRegistration) {
                        InputOverrider.registerWii(this.controllerIndex)
                        wiimoteRegistered[this.controllerIndex] = true
                    }

                    addWiimoteOverlayControls(orientation)
                    if (controllerType == OVERLAY_WIIMOTE_SIDEWAYS) {
                        addTiltStickOverlayControls(orientation)
                    }
                }

                OVERLAY_WIIMOTE_NUNCHUK -> {
                    this.controllerIndex = controllerIndex - 4
                    if (!keepRegistration) {
                        InputOverrider.registerWii(this.controllerIndex)
                        wiimoteRegistered[this.controllerIndex] = true
                    }

                    addWiimoteOverlayControls(orientation)
                    addNunchukOverlayControls(orientation)
                }

                OVERLAY_WIIMOTE_CLASSIC -> {
                    this.controllerIndex = controllerIndex - 4
                    if (!keepRegistration) {
                        InputOverrider.registerWii(this.controllerIndex)
                        wiimoteRegistered[this.controllerIndex] = true
                    }

                    addClassicOverlayControls(orientation)
                }

                OVERLAY_NONE -> {}
            }

            // The menu gear belongs to every overlay family: it opens the
            // emulation menu and is not tied to any controller or layout.
            if (controllerType != OVERLAY_NONE) {
                menuButton = initializeMenuButton(orientation)
            }
        }

        isFirstRun = false
        invalidate()
    }

    /**
     * CryOfAbyssTEAM: switches the family a standalone editor host is
     * editing (GameCube / Wii Remote+Nunchuk / Classic Controller) and
     * rebuilds for it. Only meaningful while [standaloneEditorHost] is
     * set; in-game the family keeps coming from the running game. The
     * rebuild goes through the registration-preserving path, like a
     * layout switch.
     */
    fun applyStandaloneEditorFamily(family: Int) {
        if (!standaloneEditorHost || family == standaloneEditorFamily) {
            return
        }
        standaloneEditorFamily = family
        buttonBeingConfigured = null
        dpadBeingConfigured = null
        joystickBeingConfigured = null
        toggleBeingConfigured = null
        menuButtonBeingConfigured = null
        refreshControls(keepControllerRegistration = true)
    }

    /**
     * CryOfAbyssTEAM Dual Layout: switches the active GameCube overlay layout.
     * Switching while editing is safe: any in-progress drag is dropped before
     * the controls are rebuilt for the newly active layout.
     *
     * This runs while emulation is live and unpaused (the in-game toggle),
     * so the rebuild preserves the controller registration: swapping the
     * native input-override function mid-game races the emulation thread
     * and force-closes the app (see the refreshControls overload). If no
     * controller is registered yet, the full registering rebuild runs.
     */
    fun setActiveLayout(layout: Int) {
        if (layout == activeLayout || (layout != 1 && layout != 2)) {
            return
        }
        activeLayout = layout
        buttonBeingConfigured = null
        dpadBeingConfigured = null
        joystickBeingConfigured = null
        toggleBeingConfigured = null
        menuButtonBeingConfigured = null
        refreshControls(keepControllerRegistration = controllersRegistered())
    }

    /** True while any controller's input override is registered natively. */
    private fun controllersRegistered(): Boolean =
        gcPadRegistered.any { it } || wiimoteRegistered.any { it }

    /**
     * Seeds the active Layout 2 key space with a copy of an existing layout
     * the first time it is used for a given orientation. The shared Layout 2
     * copies Layout 1; NFS Underground's per-game Layout 2 copies the shared
     * Layout 2 when it exists and Layout 1 otherwise. Copies every
     * positioned element of the GameCube family; users who never switch
     * never get the extra keys.
     */
    private fun ensureLayout2Copied(orientation: String) {
        val targetPrefix = layoutPrefix()
        val anchorKey =
            targetPrefix + getKey(ButtonType.BUTTON_A, OVERLAY_GAMECUBE, orientation, "-X")
        if (preferences.contains(anchorKey)) {
            return
        }
        val sourcePrefix =
            if (targetPrefix == UNDERGROUND_LAYOUT_2_PREFIX &&
                preferences.contains(
                    LAYOUT_2_PREFIX +
                        getKey(ButtonType.BUTTON_A, OVERLAY_GAMECUBE, orientation, "-X")
                )
            ) {
                LAYOUT_2_PREFIX
            } else {
                ""
            }
        copyGameCubeLayout(sourcePrefix, targetPrefix, orientation)
    }

    private fun copyGameCubeLayout(
        sourcePrefix: String,
        targetPrefix: String,
        orientation: String
    ) {
        val editor = preferences.edit()
        for (id in GC_LAYOUT_ELEMENTS) {
            for (suffix in listOf("-X", "-Y")) {
                val key = getKey(id, OVERLAY_GAMECUBE, orientation, suffix)
                val sourceKey = sourcePrefix + key
                if (preferences.contains(sourceKey)) {
                    editor.putFloat(
                        targetPrefix + key,
                        preferences.getFloat(sourceKey, 0f)
                    )
                }
            }
        }
        editor.apply()
    }

    /**
     * Builds the Dual Layout switch toggle. It is a plain drawable owned by
     * the overlay itself (never added to overlayButtons), positioned from a
     * reserved SharedPreferences id that is shared by both layouts, so the
     * toggle never jumps when the layout switches. Default: top centre.
     */
    private fun initializeLayoutToggle(orientation: String): InputOverlayDrawableButton {
        var scale = 0.125f
        scale *= (IntSetting.MAIN_CONTROL_SCALE.int + 50).toFloat()
        scale /= 100f
        scale *= sharedScaleMultiplier(LAYOUT_TOGGLE_ID, orientation)
        scale *= editScaleFactor()

        val bitmap = resizeBitmap(
            context,
            decodeOverlayBitmap(R.drawable.button_ui),
            scale
        )
        val toggle =
            InputOverlayDrawableButton(resources, bitmap, bitmap, LAYOUT_TOGGLE_ID, -1, false)

        val metrics = resources.displayMetrics
        val defaultX = (metrics.widthPixels - toggle.width) / 2
        val defaultY = (metrics.heightPixels * 0.02f).toInt()
        val toggleKeyX = LAYOUT_TOGGLE_ID.toString() + orientation + "-X"
        val toggleKeyY = LAYOUT_TOGGLE_ID.toString() + orientation + "-Y"
        val drawableX = if (preferences.contains(toggleKeyX)) {
            toViewX(preferences.getFloat(toggleKeyX, 0f)).toInt()
        } else {
            defaultX
        }
        val drawableY = if (preferences.contains(toggleKeyY)) {
            toViewY(preferences.getFloat(toggleKeyY, 0f)).toInt()
        } else {
            defaultY
        }

        toggle.setBounds(drawableX, drawableY, drawableX + toggle.width, drawableY + toggle.height)
        toggle.setPosition(drawableX, drawableY)
        toggle.setOpacity(IntSetting.MAIN_CONTROL_OPACITY.int * 255 / 100)
        return toggle
    }

    private fun saveLayoutTogglePosition(x: Int, y: Int, orientation: String) {
        // Deliberately bypasses the layout-aware key functions: the toggle's
        // position is one and the same in Layout 1 and Layout 2.
        preferences.edit()
            .putFloat(LAYOUT_TOGGLE_ID.toString() + orientation + "-X", toStoredX(x.toFloat()))
            .putFloat(LAYOUT_TOGGLE_ID.toString() + orientation + "-Y", toStoredY(y.toFloat()))
            .apply()
    }

    /**
     * Builds the emulation-menu gear button. Like the layout toggle it is a
     * plain drawable owned by the overlay itself (never added to
     * overlayButtons, so it is not a mappable gamepad button), positioned
     * from a reserved SharedPreferences id that is shared by both layouts
     * and every game. Default: the top-left corner, clear of the
     * top-centre layout toggle and the top-right FPS readout.
     */
    private fun initializeMenuButton(orientation: String): InputOverlayDrawableButton {
        var scale = 0.125f
        scale *= (IntSetting.MAIN_CONTROL_SCALE.int + 50).toFloat()
        scale /= 100f
        scale *= sharedScaleMultiplier(MENU_BUTTON_ID, orientation)
        scale *= editScaleFactor()

        val bitmap = resizeBitmap(
            context,
            decodeOverlayBitmap(
                // NFS Underground's per-game Layout 2 has its own gear art;
                // everywhere else the shared gear is used.
                if (isUndergroundLayout2()) R.drawable.ug_settings else R.drawable.button_settings
            ),
            scale
        )
        val button =
            InputOverlayDrawableButton(resources, bitmap, bitmap, MENU_BUTTON_ID, -1, false)

        val metrics = resources.displayMetrics
        val defaultX = (metrics.widthPixels * 0.02f).toInt()
        val defaultY = (metrics.heightPixels * 0.02f).toInt()
        val gearKeyX = MENU_BUTTON_ID.toString() + orientation + "-X"
        val gearKeyY = MENU_BUTTON_ID.toString() + orientation + "-Y"
        val drawableX = if (preferences.contains(gearKeyX)) {
            toViewX(preferences.getFloat(gearKeyX, 0f)).toInt()
        } else {
            defaultX
        }
        val drawableY = if (preferences.contains(gearKeyY)) {
            toViewY(preferences.getFloat(gearKeyY, 0f)).toInt()
        } else {
            defaultY
        }

        button.setBounds(drawableX, drawableY, drawableX + button.width, drawableY + button.height)
        button.setPosition(drawableX, drawableY)
        button.setOpacity(IntSetting.MAIN_CONTROL_OPACITY.int * 255 / 100)
        return button
    }

    private fun saveMenuButtonPosition(x: Int, y: Int, orientation: String) {
        // Deliberately bypasses the layout-aware key functions, like the
        // layout toggle: the gear's position is one and the same in
        // Layout 1 and Layout 2.
        preferences.edit()
            .putFloat(MENU_BUTTON_ID.toString() + orientation + "-X", toStoredX(x.toFloat()))
            .putFloat(MENU_BUTTON_ID.toString() + orientation + "-Y", toStoredY(y.toFloat()))
            .apply()
    }

    /**
     * Opens the in-game emulation menu by running the exact code path of
     * the system Back button on the hosting EmulationActivity — a lifeline
     * on gesture-navigation phones, where reaching Back mid-game means
     * swiping to reveal the system bar first.
     */
    private fun openEmulationMenu() {
        var ctx: Context = context
        while (ctx is ContextWrapper) {
            if (ctx is EmulationActivity) {
                ctx.onBackPressed()
                return
            }
            ctx = ctx.baseContext
        }
    }

    fun refreshOverlayPointer() {
        if (overlayPointer != null) {
            overlayPointer?.setMode(IntSetting.MAIN_IR_MODE.int)
            overlayPointer?.setRecenter(BooleanSetting.MAIN_IR_ALWAYS_RECENTER.boolean)
        }
    }

    fun resetButtonPlacement() {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val orientation = if (isLandscape) "" else "-Portrait"

        val controller = effectiveControllerType()
        if (controller == OVERLAY_GAMECUBE) {
            // Dual Layout: reset only the active layout's positions.
            if (isLandscape) {
                gcDefaultOverlay(layoutPrefix())
            } else {
                gcPortraitDefaultOverlay(layoutPrefix())
            }
            // The default-writers restore positions only; the per-control
            // size multipliers of this layout must go too, or a resized
            // button keeps its custom size after a Reset.
            clearControlSizes(GC_LAYOUT_ELEMENTS, listOf(OVERLAY_GAMECUBE), orientation)
            if (isUndergroundLayout2()) {
                // The discrete steer/camera buttons have no default-writer
                // entries; clearing their keys restores the built-in
                // default positions and sizes.
                val editor = preferences.edit()
                for (id in UNDERGROUND_BUTTON_IDS) {
                    for (suffix in listOf("-X", "-Y", "-S")) {
                        editor.remove(
                            layoutPrefix() + getKey(id, OVERLAY_GAMECUBE, orientation, suffix)
                        )
                    }
                }
                editor.apply()
            }
        } else if (controller == OVERLAY_WIIMOTE_CLASSIC) {
            if (isLandscape) {
                wiiClassicDefaultOverlay()
            } else {
                wiiClassicPortraitDefaultOverlay()
            }
            clearControlSizes(
                CLASSIC_LAYOUT_ELEMENTS,
                listOf(OVERLAY_WIIMOTE_CLASSIC),
                orientation
            )
        } else {
            if (isLandscape) {
                wiiDefaultOverlay()
                wiiOnlyDefaultOverlay()
            } else {
                wiiPortraitDefaultOverlay()
                wiiOnlyPortraitDefaultOverlay()
            }
            // All three Wii Remote variants: their getKey forms (plain,
            // "_O", "_H") are the key forms the editor can have written
            // this family's sizes under.
            clearControlSizes(
                WII_LAYOUT_ELEMENTS,
                listOf(OVERLAY_WIIMOTE, OVERLAY_WIIMOTE_SIDEWAYS, OVERLAY_WIIMOTE_NUNCHUK),
                orientation
            )
            // The tilt-steering stick has no default-writer entries
            // either (same as NFS Underground's discrete buttons):
            // clearing its keys restores the built-in default position
            // and size.
            val tiltEditor = preferences.edit()
            for (suffix in listOf("-X", "-Y", "-S")) {
                tiltEditor.remove(
                    layoutPrefix() + getKey(TILT_STICK_ID, OVERLAY_WIIMOTE_SIDEWAYS, orientation, suffix)
                )
            }
            tiltEditor.apply()
        }
        // Registration-preserving: the editor's Reset runs while
        // emulation is live (see refreshControlsForEditor). Resetting
        // positions never changes which controller is registered.
        refreshControls(keepControllerRegistration = controllersRegistered())
    }

    /**
     * Removes the per-control size multipliers ("-S" keys) of [ids] at
     * [orientation]. Reset restores positions by rewriting the defaults,
     * which never touches the "-S" keys, so without this a resized button
     * kept its custom size after a Reset. Keys are built exactly as the
     * size writer builds them (layout prefix + [getKey] with "-S"), once
     * per controller variant of the family, so every key form the editor
     * can have written is covered — and the clearing stays inside the
     * layout scope the position reset just used: Layout 1 never touches
     * Layout 2 sizes, and the per-game Underground reset never touches
     * the shared Layout 2.
     */
    private fun clearControlSizes(ids: List<Int>, controllers: List<Int>, orientation: String) {
        val editor = preferences.edit()
        for (id in ids) {
            for (controller in controllers) {
                editor.remove(layoutPrefix() + getKey(id, controller, orientation, "-S"))
            }
        }
        editor.apply()
    }

    private fun saveControlPosition(sharedPrefsId: Int, x: Int, y: Int, orientation: String) {
        preferences.edit()
            .putFloat(getXKey(sharedPrefsId, controllerType, orientation), toStoredX(x.toFloat()))
            .putFloat(getYKey(sharedPrefsId, controllerType, orientation), toStoredY(y.toFloat()))
            .apply()
    }

    /**
     * CryOfAbyssTEAM: the single bitmap loading point for every overlay
     * button, D-Pad, joystick and overlay chrome element. With custom
     * button skins enabled, a PNG named after [resId]'s drawable (e.g.
     * gcpad_a.png) in the ButtonSkins folder replaces the bundled art;
     * a missing or unreadable file falls back to the bundled art for
     * that one element only. Runs only while the overlay is being built,
     * so there is no file I/O while a game is running.
     */
    private fun decodeOverlayBitmap(resId: Int): Bitmap {
        if (useButtonSkins) {
            try {
                val skinFile = File(
                    buttonSkinDirectory,
                    resources.getResourceEntryName(resId) + ".png"
                )
                if (skinFile.isFile) {
                    val skinBitmap = BitmapFactory.decodeFile(skinFile.absolutePath)
                    if (skinBitmap != null) {
                        return skinBitmap
                    }
                }
            } catch (e: Exception) {
                // Any failure (user directory not ready, bad file) falls
                // through to the bundled art below.
            }
        }
        return BitmapFactory.decodeResource(resources, resId)
    }

    /**
     * Initializes an InputOverlayDrawableButton, given by resId, with all of the
     * parameters set for it to be properly shown on the InputOverlay.
     *
     * This works due to the way the X and Y coordinates are stored within
     * the [SharedPreferences].
     *
     * In the input overlay configuration menu,
     * once a touch event begins and then ends (ie. Organizing the buttons to one's own liking for the overlay).
     * the X and Y coordinates of the button at the END of its touch event
     * (when you remove your finger/stylus from the touchscreen) are then stored
     * within a SharedPreferences instance so that those values can be retrieved here.
     *
     * This has a few benefits over the conventional way of storing the values
     * (ie. within the Dolphin ini file).
     *
     *  * No native calls
     *  * Keeps Android-only values inside the Android environment
     *
     * Technically no modifications should need to be performed on the returned
     * InputOverlayDrawableButton. Simply add it to the HashSet of overlay items and wait
     * for Android to call the onDraw method.
     *
     * @param context      The current [Context].
     * @param defaultResId The resource ID of the [Drawable] to get the [Bitmap] of (Default State).
     * @param pressedResId The resource ID of the [Drawable] to get the [Bitmap] of (Pressed State).
     * @param legacyId     Legacy identifier for the button the InputOverlayDrawableButton represents.
     * @param control      Control identifier for the button the InputOverlayDrawableButton represents.
     * @param latching     Whether the button is latching.
     * @return An [InputOverlayDrawableButton] with the correct drawing bounds set.
     */
    private fun initializeOverlayButton(
        context: Context,
        defaultResId: Int,
        pressedResId: Int,
        legacyId: Int,
        control: Int,
        orientation: String,
        latching: Boolean
    ): InputOverlayDrawableButton {
        // Decide scale based on button ID and user preference
        var scale = when (legacyId) {
            ButtonType.BUTTON_A,
            ButtonType.WIIMOTE_BUTTON_B,
            ButtonType.NUNCHUK_BUTTON_Z -> 0.2f

            ButtonType.BUTTON_X,
            ButtonType.BUTTON_Y -> 0.175f

            ButtonType.BUTTON_Z,
            ButtonType.TRIGGER_L,
            ButtonType.TRIGGER_R -> 0.225f

            // CryOfAbyssTEAM: START was 0.075f, far smaller than every other
            // GameCube button, which made it a tiny, hard-to-tap pill. It now
            // uses the standard face-button size (0.125f, same as BUTTON_B).
            // Button sizes are derived from this table on every overlay load;
            // only positions are persisted, so this reaches all installs.
            ButtonType.BUTTON_START -> 0.125f
            ButtonType.WIIMOTE_BUTTON_1,
            ButtonType.WIIMOTE_BUTTON_2 -> if (controllerType == OVERLAY_WIIMOTE_SIDEWAYS) 0.14f else 0.0875f

            // CryOfAbyssTEAM: raised from 0.0625f (smaller even than START
            // was) to the size of the neighbouring Wiimote 1/2 buttons.
            ButtonType.WIIMOTE_BUTTON_PLUS,
            ButtonType.WIIMOTE_BUTTON_MINUS,
            ButtonType.WIIMOTE_BUTTON_HOME,
            ButtonType.CLASSIC_BUTTON_PLUS,
            ButtonType.CLASSIC_BUTTON_MINUS,
            ButtonType.CLASSIC_BUTTON_HOME -> 0.0875f

            ButtonType.CLASSIC_TRIGGER_L,
            ButtonType.CLASSIC_TRIGGER_R,
            ButtonType.CLASSIC_BUTTON_ZL,
            ButtonType.CLASSIC_BUTTON_ZR -> 0.25f

            else -> 0.125f
        }

        scale *= (IntSetting.MAIN_CONTROL_SCALE.int + 50).toFloat()
        scale /= 100f
        scale *= controlScaleMultiplier(legacyId, orientation)
        scale *= editScaleFactor()

        // Initialize the InputOverlayDrawableButton.
        val defaultStateBitmap =
            resizeBitmap(context, decodeOverlayBitmap(defaultResId), scale)
        val pressedStateBitmap =
            resizeBitmap(context, decodeOverlayBitmap(pressedResId), scale)

        val overlayDrawable = InputOverlayDrawableButton(
            resources,
            defaultStateBitmap,
            pressedStateBitmap,
            legacyId,
            control,
            latching
        )

        // The X and Y coordinates of the InputOverlayDrawableButton on the InputOverlay.
        // These were set in the input overlay configuration menu.
        val drawableX =
            toViewX(preferences.getFloat(getXKey(legacyId, controllerType, orientation), 0f))
                .toInt()
        val drawableY =
            toViewY(preferences.getFloat(getYKey(legacyId, controllerType, orientation), 0f))
                .toInt()

        val width = overlayDrawable.width
        val height = overlayDrawable.height

        // Now set the bounds for the InputOverlayDrawableButton.
        // This will dictate where on the screen (and the what the size) the InputOverlayDrawableButton will be.
        overlayDrawable.setBounds(drawableX, drawableY, drawableX + width, drawableY + height)

        // Need to set the image's position
        overlayDrawable.setPosition(drawableX, drawableY)
        overlayDrawable.setOpacity(IntSetting.MAIN_CONTROL_OPACITY.int * 255 / 100)

        return overlayDrawable
    }

    /**
     * Initializes an [InputOverlayDrawableDpad]
     *
     * @param context                   The current [Context].
     * @param defaultResId              The [Bitmap] resource ID of the default sate.
     * @param pressedOneDirectionResId  The [Bitmap] resource ID of the pressed sate in one direction.
     * @param pressedTwoDirectionsResId The [Bitmap] resource ID of the pressed sate in two directions.
     * @param legacyId                  Legacy identifier for the up button.
     * @param upControl                 Control identifier for the up button.
     * @param downControl               Control identifier for the down button.
     * @param leftControl               Control identifier for the left button.
     * @param rightControl              Control identifier for the right button.
     * @return the initialized [InputOverlayDrawableDpad]
     */
    private fun initializeOverlayDpad(
        context: Context,
        defaultResId: Int,
        pressedOneDirectionResId: Int,
        pressedTwoDirectionsResId: Int,
        legacyId: Int,
        upControl: Int,
        downControl: Int,
        leftControl: Int,
        rightControl: Int,
        orientation: String
    ): InputOverlayDrawableDpad {
        // Decide scale based on button ID and user preference
        var scale: Float = when (legacyId) {
            ButtonType.BUTTON_UP -> 0.2375f
            ButtonType.CLASSIC_DPAD_UP -> 0.275f
            else -> if (controllerType == OVERLAY_WIIMOTE_SIDEWAYS || controllerType == OVERLAY_WIIMOTE) 0.275f else 0.2125f
        }

        scale *= (IntSetting.MAIN_CONTROL_SCALE.int + 50).toFloat()
        scale /= 100f
        scale *= controlScaleMultiplier(legacyId, orientation)
        scale *= editScaleFactor()

        // Initialize the InputOverlayDrawableDpad.
        val defaultStateBitmap =
            resizeBitmap(context, decodeOverlayBitmap(defaultResId), scale)
        val pressedOneDirectionStateBitmap = resizeBitmap(
            context,
            decodeOverlayBitmap(pressedOneDirectionResId),
            scale
        )
        val pressedTwoDirectionsStateBitmap = resizeBitmap(
            context,
            decodeOverlayBitmap(pressedTwoDirectionsResId),
            scale
        )
        val overlayDrawable = InputOverlayDrawableDpad(
            resources,
            defaultStateBitmap,
            pressedOneDirectionStateBitmap,
            pressedTwoDirectionsStateBitmap,
            legacyId,
            upControl,
            downControl,
            leftControl,
            rightControl
        )

        // The X and Y coordinates of the InputOverlayDrawableDpad on the InputOverlay.
        // These were set in the input overlay configuration menu.
        val drawableX =
            toViewX(preferences.getFloat(getXKey(legacyId, controllerType, orientation), 0f))
                .toInt()
        val drawableY =
            toViewY(preferences.getFloat(getYKey(legacyId, controllerType, orientation), 0f))
                .toInt()

        val width = overlayDrawable.width
        val height = overlayDrawable.height

        // Now set the bounds for the InputOverlayDrawableDpad.
        // This will dictate where on the screen (and the what the size) the InputOverlayDrawableDpad will be.
        overlayDrawable.setBounds(drawableX, drawableY, drawableX + width, drawableY + height)

        // Need to set the image's position
        overlayDrawable.setPosition(drawableX, drawableY)
        overlayDrawable.setOpacity(IntSetting.MAIN_CONTROL_OPACITY.int * 255 / 100)

        return overlayDrawable
    }

    /**
     * Initializes an [InputOverlayDrawableJoystick]
     *
     * @param context         The current [Context]
     * @param resOuter        Resource ID for the outer image of the joystick (the static image that shows the circular bounds).
     * @param defaultResInner Resource ID for the default inner image of the joystick (the one you actually move around).
     * @param pressedResInner Resource ID for the pressed inner image of the joystick.
     * @param legacyId        Legacy identifier (ButtonType) for which joystick this is.
     * @param xControl        Control identifier for the X axis.
     * @param yControl        Control identifier for the Y axis.
     * @return the initialized [InputOverlayDrawableJoystick].
     */
    private fun initializeOverlayJoystick(
        context: Context,
        resOuter: Int,
        defaultResInner: Int,
        pressedResInner: Int,
        legacyId: Int,
        xControl: Int,
        yControl: Int,
        orientation: String
    ): InputOverlayDrawableJoystick {
        // Decide scale based on user preference
        var scale = 0.275f
        scale *= (IntSetting.MAIN_CONTROL_SCALE.int + 50).toFloat()
        scale /= 100f
        scale *= controlScaleMultiplier(legacyId, orientation)
        scale *= editScaleFactor()

        // Initialize the InputOverlayDrawableJoystick.
        val bitmapOuter =
            resizeBitmap(context, decodeOverlayBitmap(resOuter), scale)
        val bitmapInnerDefault = decodeOverlayBitmap(defaultResInner)
        val bitmapInnerPressed = decodeOverlayBitmap(pressedResInner)

        // The X and Y coordinates of the InputOverlayDrawableButton on the InputOverlay.
        // These were set in the input overlay configuration menu.
        val drawableX =
            toViewX(preferences.getFloat(getXKey(legacyId, controllerType, orientation), 0f))
                .toInt()
        val drawableY =
            toViewY(preferences.getFloat(getYKey(legacyId, controllerType, orientation), 0f))
                .toInt()

        // Decide inner scale based on joystick ID
        val innerScale: Float = if (legacyId == ButtonType.STICK_C) 1.833f else 1.375f

        // Now set the bounds for the InputOverlayDrawableJoystick.
        // This will dictate where on the screen (and the what the size) the InputOverlayDrawableJoystick will be.
        val outerSize = bitmapOuter.width
        val outerRect = Rect(drawableX, drawableY, drawableX + outerSize, drawableY + outerSize)
        val innerRect =
            Rect(0, 0, (outerSize / innerScale).toInt(), (outerSize / innerScale).toInt())

        // Send the drawableId to the joystick so it can be referenced when saving control position.
        val overlayDrawable = InputOverlayDrawableJoystick(
            resources,
            bitmapOuter,
            bitmapInnerDefault,
            bitmapInnerPressed,
            outerRect,
            innerRect,
            legacyId,
            xControl,
            yControl,
            controllerIndex
        )

        // Need to set the image's position
        overlayDrawable.setPosition(drawableX, drawableY)
        overlayDrawable.setOpacity(IntSetting.MAIN_CONTROL_OPACITY.int * 255 / 100)
        return overlayDrawable
    }

    /**
     * CryOfAbyssTEAM: builds the tilt-steering stick drawable. Identical
     * construction to [initializeOverlayJoystick] (same ring/knob art,
     * same scale path, same per-control size multiplier), with two
     * differences: the control ids are the Tilt group's, and the
     * position falls back to a built-in default when the user has never
     * moved the stick — lower-left, mirroring the Nunchuk stick's
     * default spot, clear of the sideways layout's D-Pad (upper-left)
     * and buttons (right side). The fallback matters because the stock
     * initialiser reads (0, 0) for unstored keys, and the default-overlay
     * writers that seed the other sticks ran once on first install,
     * before this stick existed; like NFS Underground's discrete
     * buttons, the built-in default is the value Reset restores by
     * clearing the stored keys.
     */
    private fun initializeTiltStick(orientation: String): InputOverlayDrawableJoystick {
        var scale = 0.275f
        scale *= (IntSetting.MAIN_CONTROL_SCALE.int + 50).toFloat()
        scale /= 100f
        scale *= controlScaleMultiplier(TILT_STICK_ID, orientation)
        scale *= editScaleFactor()

        val bitmapOuter =
            resizeBitmap(
                context,
                decodeOverlayBitmap(R.drawable.gcwii_joystick_range),
                scale
            )
        val bitmapInnerDefault =
            decodeOverlayBitmap(R.drawable.gcwii_joystick)
        val bitmapInnerPressed =
            decodeOverlayBitmap(R.drawable.gcwii_joystick_pressed)

        val metrics = resources.displayMetrics
        val keyX = getXKey(TILT_STICK_ID, controllerType, orientation)
        val keyY = getYKey(TILT_STICK_ID, controllerType, orientation)
        val drawableX = if (preferences.contains(keyX)) {
            toViewX(preferences.getFloat(keyX, 0f)).toInt()
        } else {
            (metrics.widthPixels * 0.05f).toInt()
        }
        val drawableY = if (preferences.contains(keyY)) {
            toViewY(preferences.getFloat(keyY, 0f)).toInt()
        } else {
            (metrics.heightPixels * 0.68f).toInt()
        }

        val outerSize = bitmapOuter.width
        val outerRect = Rect(drawableX, drawableY, drawableX + outerSize, drawableY + outerSize)
        val innerRect =
            Rect(0, 0, (outerSize / 1.375f).toInt(), (outerSize / 1.375f).toInt())

        val overlayDrawable = InputOverlayDrawableJoystick(
            resources,
            bitmapOuter,
            bitmapInnerDefault,
            bitmapInnerPressed,
            outerRect,
            innerRect,
            TILT_STICK_ID,
            ControlId.WIIMOTE_TILT_X,
            ControlId.WIIMOTE_TILT_Y,
            controllerIndex
        )

        overlayDrawable.setPosition(drawableX, drawableY)
        overlayDrawable.setOpacity(IntSetting.MAIN_CONTROL_OPACITY.int * 255 / 100)
        return overlayDrawable
    }

    override fun isInEditMode(): Boolean {
        return editMode
    }

    private fun defaultOverlay() {
        if (!preferences.getBoolean("OverlayInitV2", false)) {
            // It's possible that a user has created their overlay before this was added
            // Only change the overlay if the 'A' button is not in the upper corner.
            // GameCube
            if (preferences.getFloat(ButtonType.BUTTON_A.toString() + "-X", 0f) == 0f) {
                gcDefaultOverlay()
            }
            if (preferences.getFloat(
                    ButtonType.BUTTON_A.toString() + "-Portrait" + "-X",
                    0f
                ) == 0f
            ) {
                gcPortraitDefaultOverlay()
            }

            // Wii
            if (preferences.getFloat(ButtonType.WIIMOTE_BUTTON_A.toString() + "-X", 0f) == 0f) {
                wiiDefaultOverlay()
            }
            if (preferences.getFloat(
                    ButtonType.WIIMOTE_BUTTON_A.toString() + "-Portrait" + "-X",
                    0f
                ) == 0f
            ) {
                wiiPortraitDefaultOverlay()
            }

            // Wii Classic
            if (preferences.getFloat(ButtonType.CLASSIC_BUTTON_A.toString() + "-X", 0f) == 0f) {
                wiiClassicDefaultOverlay()
            }
            if (preferences.getFloat(
                    ButtonType.CLASSIC_BUTTON_A.toString() + "-Portrait" + "-X",
                    0f
                ) == 0f
            ) {
                wiiClassicPortraitDefaultOverlay()
            }
        }

        if (!preferences.getBoolean("OverlayInitV3", false)) {
            wiiOnlyDefaultOverlay()
            wiiOnlyPortraitDefaultOverlay()
        }

        preferences.edit()
            .putBoolean("OverlayInitV2", true)
            .putBoolean("OverlayInitV3", true)
            .apply()
    }

    private fun gcDefaultOverlay(prefix: String = "") {
        // Get screen size
        val display = (context as Activity).windowManager.defaultDisplay
        val outMetrics = DisplayMetrics()
        display.getMetrics(outMetrics)
        var maxX = outMetrics.heightPixels.toFloat()
        var maxY = outMetrics.widthPixels.toFloat()
        // Height and width changes depending on orientation. Use the larger value for height.
        if (maxY > maxX) {
            val tmp = maxX
            maxX = maxY
            maxY = tmp
        }

        // Each value is a percent from max X/Y stored as an int. Have to bring that value down
        // to a decimal before multiplying by MAX X/Y.
        preferences.edit()
            .putFloat(
                prefix + ButtonType.BUTTON_A.toString() + "-X",
                resources.getInteger(R.integer.BUTTON_A_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_A.toString() + "-Y",
                resources.getInteger(R.integer.BUTTON_A_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.BUTTON_B.toString() + "-X",
                resources.getInteger(R.integer.BUTTON_B_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_B.toString() + "-Y",
                resources.getInteger(R.integer.BUTTON_B_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.BUTTON_X.toString() + "-X",
                resources.getInteger(R.integer.BUTTON_X_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_X.toString() + "-Y",
                resources.getInteger(R.integer.BUTTON_X_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.BUTTON_Y.toString() + "-X",
                resources.getInteger(R.integer.BUTTON_Y_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_Y.toString() + "-Y",
                resources.getInteger(R.integer.BUTTON_Y_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.BUTTON_Z.toString() + "-X",
                resources.getInteger(R.integer.BUTTON_Z_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_Z.toString() + "-Y",
                resources.getInteger(R.integer.BUTTON_Z_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.BUTTON_UP.toString() + "-X",
                resources.getInteger(R.integer.BUTTON_UP_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_UP.toString() + "-Y",
                resources.getInteger(R.integer.BUTTON_UP_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.TRIGGER_L.toString() + "-X",
                resources.getInteger(R.integer.TRIGGER_L_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.TRIGGER_L.toString() + "-Y",
                resources.getInteger(R.integer.TRIGGER_L_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.TRIGGER_R.toString() + "-X",
                resources.getInteger(R.integer.TRIGGER_R_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.TRIGGER_R.toString() + "-Y",
                resources.getInteger(R.integer.TRIGGER_R_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.BUTTON_START.toString() + "-X",
                resources.getInteger(R.integer.BUTTON_START_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_START.toString() + "-Y",
                resources.getInteger(R.integer.BUTTON_START_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.STICK_C.toString() + "-X",
                resources.getInteger(R.integer.STICK_C_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.STICK_C.toString() + "-Y",
                resources.getInteger(R.integer.STICK_C_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.STICK_MAIN.toString() + "-X",
                resources.getInteger(R.integer.STICK_MAIN_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.STICK_MAIN.toString() + "-Y",
                resources.getInteger(R.integer.STICK_MAIN_Y).toFloat() / 1000 * maxY
            )
            .apply()
    }

    private fun gcPortraitDefaultOverlay(prefix: String = "") {
        // Get screen size
        val display = (context as Activity).windowManager.defaultDisplay
        val outMetrics = DisplayMetrics()
        display.getMetrics(outMetrics)
        var maxX = outMetrics.heightPixels.toFloat()
        var maxY = outMetrics.widthPixels.toFloat()
        // Height and width changes depending on orientation. Use the larger value for height.
        if (maxY < maxX) {
            val tmp = maxX
            maxX = maxY
            maxY = tmp
        }
        val portrait = "-Portrait"

        // Each value is a percent from max X/Y stored as an int. Have to bring that value down
        // to a decimal before multiplying by MAX X/Y.
        preferences.edit()
            .putFloat(
                prefix + ButtonType.BUTTON_A.toString() + portrait + "-X",
                resources.getInteger(R.integer.BUTTON_A_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_A.toString() + portrait + "-Y",
                resources.getInteger(R.integer.BUTTON_A_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.BUTTON_B.toString() + portrait + "-X",
                resources.getInteger(R.integer.BUTTON_B_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_B.toString() + portrait + "-Y",
                resources.getInteger(R.integer.BUTTON_B_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.BUTTON_X.toString() + portrait + "-X",
                resources.getInteger(R.integer.BUTTON_X_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_X.toString() + portrait + "-Y",
                resources.getInteger(R.integer.BUTTON_X_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.BUTTON_Y.toString() + portrait + "-X",
                resources.getInteger(R.integer.BUTTON_Y_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_Y.toString() + portrait + "-Y",
                resources.getInteger(R.integer.BUTTON_Y_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.BUTTON_Z.toString() + portrait + "-X",
                resources.getInteger(R.integer.BUTTON_Z_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_Z.toString() + portrait + "-Y",
                resources.getInteger(R.integer.BUTTON_Z_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.BUTTON_UP.toString() + portrait + "-X",
                resources.getInteger(R.integer.BUTTON_UP_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_UP.toString() + portrait + "-Y",
                resources.getInteger(R.integer.BUTTON_UP_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.TRIGGER_L.toString() + portrait + "-X",
                resources.getInteger(R.integer.TRIGGER_L_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.TRIGGER_L.toString() + portrait + "-Y",
                resources.getInteger(R.integer.TRIGGER_L_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.TRIGGER_R.toString() + portrait + "-X",
                resources.getInteger(R.integer.TRIGGER_R_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.TRIGGER_R.toString() + portrait + "-Y",
                resources.getInteger(R.integer.TRIGGER_R_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.BUTTON_START.toString() + portrait + "-X",
                resources.getInteger(R.integer.BUTTON_START_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.BUTTON_START.toString() + portrait + "-Y",
                resources.getInteger(R.integer.BUTTON_START_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.STICK_C.toString() + portrait + "-X",
                resources.getInteger(R.integer.STICK_C_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.STICK_C.toString() + portrait + "-Y",
                resources.getInteger(R.integer.STICK_C_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.STICK_MAIN.toString() + portrait + "-X",
                resources.getInteger(R.integer.STICK_MAIN_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.STICK_MAIN.toString() + portrait + "-Y",
                resources.getInteger(R.integer.STICK_MAIN_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .apply()
    }

    private fun wiiDefaultOverlay(prefix: String = "") {
        // Get screen size
        val display = (context as Activity).windowManager.defaultDisplay
        val outMetrics = DisplayMetrics()
        display.getMetrics(outMetrics)
        var maxX = outMetrics.heightPixels.toFloat()
        var maxY = outMetrics.widthPixels.toFloat()
        // Height and width changes depending on orientation. Use the larger value for maxX.
        if (maxY > maxX) {
            val tmp = maxX
            maxX = maxY
            maxY = tmp
        }

        // Each value is a percent from max X/Y stored as an int. Have to bring that value down
        // to a decimal before multiplying by MAX X/Y.
        preferences.edit()
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_A.toString() + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_A_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_A.toString() + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_A_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_B.toString() + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_B_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_B.toString() + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_B_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_1.toString() + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_1_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_1.toString() + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_1_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_2.toString() + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_2_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_2.toString() + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_2_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.NUNCHUK_BUTTON_Z.toString() + "-X",
                resources.getInteger(R.integer.NUNCHUK_BUTTON_Z_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.NUNCHUK_BUTTON_Z.toString() + "-Y",
                resources.getInteger(R.integer.NUNCHUK_BUTTON_Z_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.NUNCHUK_BUTTON_C.toString() + "-X",
                resources.getInteger(R.integer.NUNCHUK_BUTTON_C_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.NUNCHUK_BUTTON_C.toString() + "-Y",
                resources.getInteger(R.integer.NUNCHUK_BUTTON_C_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_MINUS.toString() + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_MINUS_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_MINUS.toString() + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_MINUS_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_PLUS.toString() + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_PLUS_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_PLUS.toString() + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_PLUS_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_UP.toString() + "-X",
                resources.getInteger(R.integer.WIIMOTE_UP_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_UP.toString() + "-Y",
                resources.getInteger(R.integer.WIIMOTE_UP_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_HOME.toString() + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_HOME_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_HOME.toString() + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_HOME_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.NUNCHUK_STICK.toString() + "-X",
                resources.getInteger(R.integer.NUNCHUK_STICK_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.NUNCHUK_STICK.toString() + "-Y",
                resources.getInteger(R.integer.NUNCHUK_STICK_Y).toFloat() / 1000 * maxY
            )
            .apply()
    }

    private fun wiiOnlyDefaultOverlay(prefix: String = "") {
        // Get screen size
        val display = (context as Activity).windowManager.defaultDisplay
        val outMetrics = DisplayMetrics()
        display.getMetrics(outMetrics)
        var maxX = outMetrics.heightPixels.toFloat()
        var maxY = outMetrics.widthPixels.toFloat()
        // Height and width changes depending on orientation. Use the larger value for maxX.
        if (maxY > maxX) {
            val tmp = maxX
            maxX = maxY
            maxY = tmp
        }

        // Each value is a percent from max X/Y stored as an int. Have to bring that value down
        // to a decimal before multiplying by MAX X/Y.
        preferences.edit()
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_A.toString() + "_H-X",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_A_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_A.toString() + "_H-Y",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_A_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_B.toString() + "_H-X",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_B_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_B.toString() + "_H-Y",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_B_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_1.toString() + "_H-X",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_1_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_1.toString() + "_H-Y",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_1_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_2.toString() + "_H-X",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_2_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_2.toString() + "_H-Y",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_2_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_UP.toString() + "_O-X",
                resources.getInteger(R.integer.WIIMOTE_O_UP_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_UP.toString() + "_O-Y",
                resources.getInteger(R.integer.WIIMOTE_O_UP_Y).toFloat() / 1000 * maxY
            )
            // Horizontal dpad
            .putFloat(
                prefix + ButtonType.WIIMOTE_RIGHT.toString() + "-X",
                resources.getInteger(R.integer.WIIMOTE_RIGHT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_RIGHT.toString() + "-Y",
                resources.getInteger(R.integer.WIIMOTE_RIGHT_Y).toFloat() / 1000 * maxY
            )
            .apply()
    }

    private fun wiiPortraitDefaultOverlay(prefix: String = "") {
        // Get screen size
        val display = (context as Activity).windowManager.defaultDisplay
        val outMetrics = DisplayMetrics()
        display.getMetrics(outMetrics)
        var maxX = outMetrics.heightPixels.toFloat()
        var maxY = outMetrics.widthPixels.toFloat()
        // Height and width changes depending on orientation. Use the larger value for maxX.
        if (maxY < maxX) {
            val tmp = maxX
            maxX = maxY
            maxY = tmp
        }
        val portrait = "-Portrait"

        // Each value is a percent from max X/Y stored as an int. Have to bring that value down
        // to a decimal before multiplying by MAX X/Y.
        preferences.edit()
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_A.toString() + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_A_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_A.toString() + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_A_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_B.toString() + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_B_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_B.toString() + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_B_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_1.toString() + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_1_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_1.toString() + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_1_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_2.toString() + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_2_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_2.toString() + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_2_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.NUNCHUK_BUTTON_Z.toString() + portrait + "-X",
                resources.getInteger(R.integer.NUNCHUK_BUTTON_Z_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.NUNCHUK_BUTTON_Z.toString() + portrait + "-Y",
                resources.getInteger(R.integer.NUNCHUK_BUTTON_Z_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.NUNCHUK_BUTTON_C.toString() + portrait + "-X",
                resources.getInteger(R.integer.NUNCHUK_BUTTON_C_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.NUNCHUK_BUTTON_C.toString() + portrait + "-Y",
                resources.getInteger(R.integer.NUNCHUK_BUTTON_C_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_MINUS.toString() + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_MINUS_PORTRAIT_X)
                    .toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_MINUS.toString() + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_MINUS_PORTRAIT_Y)
                    .toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_PLUS.toString() + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_PLUS_PORTRAIT_X)
                    .toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_PLUS.toString() + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_PLUS_PORTRAIT_Y)
                    .toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_UP.toString() + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_UP_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_UP.toString() + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_UP_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_HOME.toString() + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_HOME_PORTRAIT_X)
                    .toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_HOME.toString() + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_BUTTON_HOME_PORTRAIT_Y)
                    .toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.NUNCHUK_STICK.toString() + portrait + "-X",
                resources.getInteger(R.integer.NUNCHUK_STICK_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.NUNCHUK_STICK.toString() + portrait + "-Y",
                resources.getInteger(R.integer.NUNCHUK_STICK_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            // Horizontal dpad
            .putFloat(
                prefix + ButtonType.WIIMOTE_RIGHT.toString() + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_RIGHT_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_RIGHT.toString() + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_RIGHT_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .apply()
    }

    private fun wiiOnlyPortraitDefaultOverlay(prefix: String = "") {
        // Get screen size
        val display = (context as Activity).windowManager.defaultDisplay
        val outMetrics = DisplayMetrics()
        display.getMetrics(outMetrics)
        var maxX = outMetrics.heightPixels.toFloat()
        var maxY = outMetrics.widthPixels.toFloat()
        // Height and width changes depending on orientation. Use the larger value for maxX.
        if (maxY < maxX) {
            val tmp = maxX
            maxX = maxY
            maxY = tmp
        }
        val portrait = "-Portrait"

        // Each value is a percent from max X/Y stored as an int. Have to bring that value down
        // to a decimal before multiplying by MAX X/Y.
        preferences.edit()
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_A.toString() + "_H" + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_A_PORTRAIT_X)
                    .toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_A.toString() + "_H" + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_A_PORTRAIT_Y)
                    .toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_B.toString() + "_H" + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_B_PORTRAIT_X)
                    .toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_B.toString() + "_H" + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_B_PORTRAIT_Y)
                    .toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_1.toString() + "_H" + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_1_PORTRAIT_X)
                    .toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_1.toString() + "_H" + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_1_PORTRAIT_Y)
                    .toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_2.toString() + "_H" + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_2_PORTRAIT_X)
                    .toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_BUTTON_2.toString() + "_H" + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_H_BUTTON_2_PORTRAIT_Y)
                    .toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_UP.toString() + "_O" + portrait + "-X",
                resources.getInteger(R.integer.WIIMOTE_O_UP_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.WIIMOTE_UP.toString() + "_O" + portrait + "-Y",
                resources.getInteger(R.integer.WIIMOTE_O_UP_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .apply()
    }

    private fun wiiClassicDefaultOverlay(prefix: String = "") {
        // Get screen size
        val display = (context as Activity).windowManager.defaultDisplay
        val outMetrics = DisplayMetrics()
        display.getMetrics(outMetrics)
        var maxX = outMetrics.heightPixels.toFloat()
        var maxY = outMetrics.widthPixels.toFloat()
        // Height and width changes depending on orientation. Use the larger value for maxX.
        if (maxY > maxX) {
            val tmp = maxX
            maxX = maxY
            maxY = tmp
        }

        // Each value is a percent from max X/Y stored as an int. Have to bring that value down
        // to a decimal before multiplying by MAX X/Y.
        preferences.edit()
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_A.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_A_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_A.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_A_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_B.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_B_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_B.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_B_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_X.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_X_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_X.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_X_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_Y.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_Y_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_Y.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_Y_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_MINUS.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_MINUS_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_MINUS.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_MINUS_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_PLUS.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_PLUS_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_PLUS.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_PLUS_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_HOME.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_HOME_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_HOME.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_HOME_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_ZL.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_ZL_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_ZL.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_ZL_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_ZR.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_ZR_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_ZR.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_ZR_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_DPAD_UP.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_DPAD_UP_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_DPAD_UP.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_DPAD_UP_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_STICK_LEFT.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_STICK_LEFT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_STICK_LEFT.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_STICK_LEFT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_STICK_RIGHT.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_STICK_RIGHT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_STICK_RIGHT.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_STICK_RIGHT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_TRIGGER_L.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_TRIGGER_L_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_TRIGGER_L.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_TRIGGER_L_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_TRIGGER_R.toString() + "-X",
                resources.getInteger(R.integer.CLASSIC_TRIGGER_R_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_TRIGGER_R.toString() + "-Y",
                resources.getInteger(R.integer.CLASSIC_TRIGGER_R_Y).toFloat() / 1000 * maxY
            )
            .apply()
    }

    private fun wiiClassicPortraitDefaultOverlay(prefix: String = "") {
        // Get screen size
        val display = (context as Activity).windowManager.defaultDisplay
        val outMetrics = DisplayMetrics()
        display.getMetrics(outMetrics)
        var maxX = outMetrics.heightPixels.toFloat()
        var maxY = outMetrics.widthPixels.toFloat()
        // Height and width changes depending on orientation. Use the larger value for maxX.
        if (maxY < maxX) {
            val tmp = maxX
            maxX = maxY
            maxY = tmp
        }
        val portrait = "-Portrait"

        // Each value is a percent from max X/Y stored as an int. Have to bring that value down
        // to a decimal before multiplying by MAX X/Y.
        preferences.edit()
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_A.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_A_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_A.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_A_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_B.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_B_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_B.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_B_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_X.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_X_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_X.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_X_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_Y.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_Y_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_Y.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_Y_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_MINUS.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_MINUS_PORTRAIT_X)
                    .toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_MINUS.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_MINUS_PORTRAIT_Y)
                    .toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_PLUS.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_PLUS_PORTRAIT_X)
                    .toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_PLUS.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_PLUS_PORTRAIT_Y)
                    .toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_HOME.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_HOME_PORTRAIT_X)
                    .toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_HOME.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_HOME_PORTRAIT_Y)
                    .toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_ZL.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_ZL_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_ZL.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_ZL_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_ZR.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_BUTTON_ZR_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_BUTTON_ZR.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_BUTTON_ZR_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_DPAD_UP.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_DPAD_UP_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_DPAD_UP.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_DPAD_UP_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_STICK_LEFT.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_STICK_LEFT_PORTRAIT_X)
                    .toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_STICK_LEFT.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_STICK_LEFT_PORTRAIT_Y)
                    .toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_STICK_RIGHT.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_STICK_RIGHT_PORTRAIT_X)
                    .toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_STICK_RIGHT.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_STICK_RIGHT_PORTRAIT_Y)
                    .toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_TRIGGER_L.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_TRIGGER_L_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_TRIGGER_L.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_TRIGGER_L_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_TRIGGER_R.toString() + portrait + "-X",
                resources.getInteger(R.integer.CLASSIC_TRIGGER_R_PORTRAIT_X).toFloat() / 1000 * maxX
            )
            .putFloat(
                prefix + ButtonType.CLASSIC_TRIGGER_R.toString() + portrait + "-Y",
                resources.getInteger(R.integer.CLASSIC_TRIGGER_R_PORTRAIT_Y).toFloat() / 1000 * maxY
            )
            .apply()
    }

    companion object {
        const val OVERLAY_GAMECUBE = 0
        const val OVERLAY_WIIMOTE = 1
        const val OVERLAY_WIIMOTE_SIDEWAYS = 2
        const val OVERLAY_WIIMOTE_NUNCHUK = 3
        const val OVERLAY_WIIMOTE_CLASSIC = 4
        const val OVERLAY_NONE = 5
        // CryOfAbyssTEAM Dual Layout: SharedPreferences prefix for Layout 2
        // keys, and the reserved id of the layout switch toggle (never a real
        // ButtonType, so its keys can never collide with a control's keys).
        private const val LAYOUT_2_PREFIX = "L2-"
        private const val LAYOUT_TOGGLE_ID = -1

        // CryOfAbyssTEAM: editor alignment grid — the SharedPreferences
        // key holding the user's on/off choice, and the grid density
        // (20 divisions = a line every 5% of the view).
        private const val PREF_EDITOR_GRID = "EditorGridEnabled"
        private const val GRID_DIVISIONS = 20

        // CryOfAbyssTEAM: custom button skins — the folder inside the
        // Dolphin user directory holding the user's PNG overrides, and
        // the Button Skin setting value that enables them (0 = Default).
        private const val BUTTON_SKIN_DIRECTORY_NAME = "ButtonSkins"
        private const val BUTTON_SKIN_CUSTOM = 1

        // Reserved id of the emulation-menu gear button (never a real
        // ButtonType, so its keys can never collide with a control's keys).
        private const val MENU_BUTTON_ID = -2

        // Resize-mode clamps for the per-control size multipliers.
        private const val MIN_SCALE_MULTIPLIER = 0.5f
        private const val MAX_SCALE_MULTIPLIER = 2.5f

        // Reserved ids of NFS Underground's discrete steer/camera buttons
        // (never real ButtonTypes, so their keys can never collide with a
        // control's keys; positions live under the per-game "UG-L2-"
        // Layout 2 prefix).
        private const val STEER_LEFT_ID = -3
        private const val STEER_RIGHT_ID = -4
        private const val CHANGE_CAMERA_ID = -5
        private const val LOOK_BACK_ID = -6

        // Reserved id of the sideways Wii Remote layout's tilt-steering
        // stick (never a real ButtonType, same reasoning as above). It is
        // a full joystick drawable in overlayJoysticks; only its control
        // ids differ (WIIMOTE_TILT_X/Y instead of a stick's).
        private const val TILT_STICK_ID = -7

        private val UNDERGROUND_BUTTON_IDS =
            listOf(STEER_LEFT_ID, STEER_RIGHT_ID, CHANGE_CAMERA_ID, LOOK_BACK_ID)

        // Per-game Layout 2 for NFS Underground (GameCube, USA): while this
        // game runs, Layout 2 keys live under their own prefix so they never
        // mix with the shared Layout 2 of the other games.
        private const val UNDERGROUND_GAME_ID = "GNDE69"
        private const val UNDERGROUND_LAYOUT_2_PREFIX = "UG-L2-"

        // Every positioned element of the GameCube overlay family, used to
        // seed Layout 2 from Layout 1. The D-Pad is stored under BUTTON_UP.
        private val GC_LAYOUT_ELEMENTS = listOf(
            ButtonType.BUTTON_A,
            ButtonType.BUTTON_B,
            ButtonType.BUTTON_X,
            ButtonType.BUTTON_Y,
            ButtonType.BUTTON_Z,
            ButtonType.BUTTON_START,
            ButtonType.TRIGGER_L,
            ButtonType.TRIGGER_R,
            ButtonType.BUTTON_UP,
            ButtonType.STICK_MAIN,
            ButtonType.STICK_C
        )

        // Every positioned element of the Wii Remote overlay family,
        // across the upright, sideways and Nunchuk key spaces (the
        // wii/wiiOnly default-writers are the position authority). The
        // D-Pad is stored under WIIMOTE_UP, or WIIMOTE_RIGHT when the
        // remote is held sideways.
        private val WII_LAYOUT_ELEMENTS = listOf(
            ButtonType.WIIMOTE_BUTTON_A,
            ButtonType.WIIMOTE_BUTTON_B,
            ButtonType.WIIMOTE_BUTTON_1,
            ButtonType.WIIMOTE_BUTTON_2,
            ButtonType.WIIMOTE_BUTTON_PLUS,
            ButtonType.WIIMOTE_BUTTON_MINUS,
            ButtonType.WIIMOTE_BUTTON_HOME,
            ButtonType.WIIMOTE_UP,
            ButtonType.WIIMOTE_RIGHT,
            ButtonType.NUNCHUK_BUTTON_C,
            ButtonType.NUNCHUK_BUTTON_Z,
            ButtonType.NUNCHUK_STICK
        )

        // Every positioned element of the Wii Classic Controller overlay
        // family. The D-Pad is stored under CLASSIC_DPAD_UP.
        private val CLASSIC_LAYOUT_ELEMENTS = listOf(
            ButtonType.CLASSIC_BUTTON_A,
            ButtonType.CLASSIC_BUTTON_B,
            ButtonType.CLASSIC_BUTTON_X,
            ButtonType.CLASSIC_BUTTON_Y,
            ButtonType.CLASSIC_BUTTON_PLUS,
            ButtonType.CLASSIC_BUTTON_MINUS,
            ButtonType.CLASSIC_BUTTON_HOME,
            ButtonType.CLASSIC_BUTTON_ZL,
            ButtonType.CLASSIC_BUTTON_ZR,
            ButtonType.CLASSIC_DPAD_UP,
            ButtonType.CLASSIC_TRIGGER_L,
            ButtonType.CLASSIC_TRIGGER_R,
            ButtonType.CLASSIC_STICK_LEFT,
            ButtonType.CLASSIC_STICK_RIGHT
        )

        private const val DISABLED_GAMECUBE_CONTROLLER = 0
        private const val EMULATED_GAMECUBE_CONTROLLER = 6
        private const val EMULATED_AM_BASEBOARD = 11
        private const val GAMECUBE_ADAPTER = 12

        // Buttons that have special positions in Wiimote only
        private val WIIMOTE_H_BUTTONS = ArrayList<Int>()

        init {
            WIIMOTE_H_BUTTONS.add(ButtonType.WIIMOTE_BUTTON_A)
            WIIMOTE_H_BUTTONS.add(ButtonType.WIIMOTE_BUTTON_B)
            WIIMOTE_H_BUTTONS.add(ButtonType.WIIMOTE_BUTTON_1)
            WIIMOTE_H_BUTTONS.add(ButtonType.WIIMOTE_BUTTON_2)
        }

        private val WIIMOTE_O_BUTTONS = ArrayList<Int>()

        init {
            WIIMOTE_O_BUTTONS.add(ButtonType.WIIMOTE_UP)
        }

        /**
         * Resizes a [Bitmap] by a given scale factor
         *
         * @param context The current [Context]
         * @param bitmap  The [Bitmap] to scale.
         * @param scale   The scale factor for the bitmap.
         * @return The scaled [Bitmap]
         */
        fun resizeBitmap(context: Context, bitmap: Bitmap, scale: Float): Bitmap {
            // Determine the button size based on the smaller screen dimension.
            // This makes sure the buttons are the same size in both portrait and landscape.
            val dm = context.resources.displayMetrics
            val minScreenDimension = dm.widthPixels.coerceAtMost(dm.heightPixels)

            val maxBitmapDimension = bitmap.width.coerceAtLeast(bitmap.height)
            val bitmapScale = scale * minScreenDimension / maxBitmapDimension

            return Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * bitmapScale).toInt(),
                (bitmap.height * bitmapScale).toInt(),
                true
            )
        }

        @JvmStatic
        val configuredControllerType: Int
            get() {
                val controllerSetting =
                    if (NativeLibrary.IsEmulatingWii()) IntSetting.MAIN_OVERLAY_WII_CONTROLLER else IntSetting.MAIN_OVERLAY_GC_CONTROLLER
                val controllerIndex = controllerSetting.int

                if (controllerIndex in 0 until 4) {
                    // GameCube controller
                    when (getSettingForSIDevice(controllerIndex).int) {
                        EMULATED_GAMECUBE_CONTROLLER, EMULATED_AM_BASEBOARD -> {
                            return OVERLAY_GAMECUBE
                        }
                    }
                } else if (controllerIndex in 4 until 8) {
                    // Wii Remote
                    val wiimoteIndex = controllerIndex - 4
                    if (getSettingForWiimoteSource(wiimoteIndex).int == 1) {
                        when (EmulatedController.getSelectedWiimoteAttachment(wiimoteIndex)) {
                            1 -> return OVERLAY_WIIMOTE_NUNCHUK
                            2 -> return OVERLAY_WIIMOTE_CLASSIC
                        }

                        val sidewaysSetting =
                            EmulatedController.getSidewaysWiimoteSetting(wiimoteIndex)
                        val sideways: Boolean =
                            InputMappingBooleanSetting(sidewaysSetting).boolean

                        return if (sideways) OVERLAY_WIIMOTE_SIDEWAYS else OVERLAY_WIIMOTE
                    }
                }
                return OVERLAY_NONE
            }

        private fun getKey(
            sharedPrefsId: Int,
            controller: Int,
            orientation: String,
            suffix: String
        ): String =
            if (controller == OVERLAY_WIIMOTE_SIDEWAYS && WIIMOTE_H_BUTTONS.contains(sharedPrefsId)) {
                sharedPrefsId.toString() + "_H" + orientation + suffix
            } else if (controller == OVERLAY_WIIMOTE && WIIMOTE_O_BUTTONS.contains(sharedPrefsId)) {
                sharedPrefsId.toString() + "_O" + orientation + suffix
            } else {
                sharedPrefsId.toString() + orientation + suffix
            }
    }

    // Editor inset conversion (see editTopInset): stored positions live
    // in full-screen game space; while the editor bar shrinks this view,
    // they render as a proportional replica (uniform scale, centred
    // horizontally) and convert back on save. Outside the editor the
    // factor is 1 and every conversion is the identity.
    private fun editScaleFactor(): Float =
        if (editMode && editTopInset > 0 && height > 0) {
            height.toFloat() / (height + editTopInset)
        } else {
            1f
        }

    private fun editOffsetX(): Float {
        val factor = editScaleFactor()
        return if (factor < 1f) (width - width * factor) / 2f else 0f
    }

    private fun toViewX(storedX: Float): Float = storedX * editScaleFactor() + editOffsetX()

    private fun toViewY(storedY: Float): Float = storedY * editScaleFactor()

    private fun toStoredX(viewX: Float): Float = (viewX - editOffsetX()) / editScaleFactor()

    private fun toStoredY(viewY: Float): Float = viewY / editScaleFactor()

    private fun layoutPrefix(): String = when {
        activeLayout != 2 -> ""
        isUndergroundRunning() -> UNDERGROUND_LAYOUT_2_PREFIX
        else -> LAYOUT_2_PREFIX
    }

    /**
     * True while the running game is NFS Underground (GameCube, USA,
     * GNDE69). The id comes from the native side
     * ([NativeLibrary.GetCurrentGameID] — the same id Dolphin uses for
     * per-game settings). If no game metadata is available yet, this
     * returns false without caching, so the shared Layout 2 is used until
     * the game is known.
     */
    /**
     * True when the per-game NFS Underground Layout 2 is the layout in
     * effect: Layout 2 active while Underground is running. The
     * Underground skins and the discrete steer/camera buttons key off
     * this, so they can never leak into Layout 1 or other games.
     */
    private fun isUndergroundLayout2(): Boolean = activeLayout == 2 && isUndergroundRunning()

    /**
     * The controller family this overlay builds: the standalone editor's
     * explicit choice while it hosts the overlay, otherwise the
     * native-driven configured type of the running game.
     */
    private fun effectiveControllerType(): Int =
        if (standaloneEditorHost) standaloneEditorFamily else configuredControllerType

    private fun isUndergroundRunning(): Boolean {
        // A standalone editor host has no running game, so the per-game
        // Underground Layout 2 can never be in effect there; only the
        // global Layout 1 / Layout 2 key spaces are edited standalone.
        if (standaloneEditorHost) {
            return false
        }
        undergroundRunning?.let { return it }
        val gameId = runCatching { NativeLibrary.GetCurrentGameID() }.getOrNull() ?: return false
        return (gameId == UNDERGROUND_GAME_ID).also { undergroundRunning = it }
    }

    private fun getXKey(sharedPrefsId: Int, controller: Int, orientation: String): String =
        layoutPrefix() + getKey(sharedPrefsId, controller, orientation, "-X")

    private fun getYKey(sharedPrefsId: Int, controller: Int, orientation: String): String =
        layoutPrefix() + getKey(sharedPrefsId, controller, orientation, "-Y")

    private fun getScaleKey(sharedPrefsId: Int, controller: Int, orientation: String): String =
        layoutPrefix() + getKey(sharedPrefsId, controller, orientation, "-S")

    /**
     * Per-control size multiplier, stored next to the control's position
     * under the same key scheme ("-S" suffix), so each Dual Layout — and
     * NFS Underground's per-game Layout 2 — keeps its own sizes. The
     * default, 1.0, reproduces the stock scale tables exactly, so installs
     * that never resize keep today's sizes.
     */
    private fun controlScaleMultiplier(sharedPrefsId: Int, orientation: String): Float =
        preferences.getFloat(getScaleKey(sharedPrefsId, controllerType, orientation), 1f)

    private fun saveControlScaleMultiplier(
        sharedPrefsId: Int,
        orientation: String,
        multiplier: Float
    ) {
        preferences.edit()
            .putFloat(getScaleKey(sharedPrefsId, controllerType, orientation), multiplier)
            .apply()
    }

    // The layout toggle and the menu gear share one size across layouts
    // and games, like their positions: unprefixed keys under their
    // reserved ids.
    private fun sharedScaleMultiplier(id: Int, orientation: String): Float =
        preferences.getFloat(id.toString() + orientation + "-S", 1f)

    private fun saveSharedScaleMultiplier(id: Int, orientation: String, multiplier: Float) {
        preferences.edit()
            .putFloat(id.toString() + orientation + "-S", multiplier)
            .apply()
    }
}
