// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.fragments

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlin.random.Random
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.dolphinemu.dolphinemu.NativeLibrary
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.activities.EmulationActivity
import org.dolphinemu.dolphinemu.databinding.FragmentEmulationBinding
import org.dolphinemu.dolphinemu.features.netplay.NetplayManager
import org.dolphinemu.dolphinemu.features.settings.model.BooleanSetting
import org.dolphinemu.dolphinemu.features.settings.model.Settings
import org.dolphinemu.dolphinemu.overlay.InputOverlay
import org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner
import org.dolphinemu.dolphinemu.utils.Log
import java.io.File

class EmulationFragment : Fragment(), SurfaceHolder.Callback {
    private var inputOverlay: InputOverlay? = null

    private var gamePaths: Array<String>? = null
    private var riivolution = false
    private var runWhenSurfaceIsValid = false
    private var loadPreviousTemporaryState = false
    private var launchSystemMenu = false

    private var emulationActivity: EmulationActivity? = null

    private var _binding: FragmentEmulationBinding? = null
    private val binding get() = _binding!!

    override fun onAttach(context: Context) {
        super.onAttach(context)
        if (context is EmulationActivity) {
            emulationActivity = context
            NativeLibrary.setEmulationActivity(context)
        } else {
            throw IllegalStateException("EmulationFragment must have EmulationActivity parent")
        }
    }

    /**
     * Initialize anything that doesn't depend on the layout / views in here.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requireArguments().apply {
            gamePaths = getStringArray(KEY_GAMEPATHS)
            riivolution = getBoolean(KEY_RIIVOLUTION)
            launchSystemMenu = getBoolean(KEY_SYSTEM_MENU)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentEmulationBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // The new Surface created here will get passed to the native code via onSurfaceChanged.
        val surfaceView = binding.surfaceEmulation
        surfaceView.holder.addCallback(this)

        inputOverlay = binding.surfaceInputOverlay

        val doneButton = binding.doneControlConfig
        doneButton?.setOnClickListener { stopConfiguringControls() }

        // CryOfAbyssTEAM: editor top bar buttons.
        binding.editorLayoutButton?.setOnClickListener { switchEditorLayout() }
        binding.editorMoveButton?.setOnClickListener { setEditResizeMode(false) }
        binding.editorResizeButton?.setOnClickListener { setEditResizeMode(true) }
        binding.editorResetButton?.setOnClickListener { emulationActivity?.resetOverlay() }

        // CryOfAbyssTEAM: fake-glass background for the editor bar,
        // built once here (see createEditorBarBackground).
        binding.editorBar?.background = createEditorBarBackground()

        if (inputOverlay != null) {
            view.post {
                val overlayX = inputOverlay!!.left
                val overlayY = inputOverlay!!.top
                inputOverlay?.setSurfacePosition(
                    Rect(
                        surfaceView.left - overlayX,
                        surfaceView.top - overlayY,
                        surfaceView.right - overlayX,
                        surfaceView.bottom - overlayY
                    )
                )
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onResume() {
        super.onResume()
        if (NativeLibrary.IsGameMetadataValid()) {
            inputOverlay?.refreshControls()
        }

        AfterDirectoryInitializationRunner().runWithLifecycle(this) {
            run(emulationActivity!!.isActivityRecreated)
        }
    }

    override fun onPause() {
        if (NativeLibrary.IsRunningAndUnpaused() && !NativeLibrary.IsShowingAlertMessage()) {
            Log.debug("[EmulationFragment] Pausing emulation.")
            NativeLibrary.PauseEmulation(true)
        }
        super.onPause()
    }

    override fun onDestroy() {
        inputOverlay?.onDestroy()
        super.onDestroy()
    }

    override fun onDetach() {
        NativeLibrary.clearEmulationActivity()
        super.onDetach()
    }

    fun toggleInputOverlayVisibility(settings: Settings?) {
        BooleanSetting.MAIN_SHOW_INPUT_OVERLAY.setBoolean(
            settings!!, !BooleanSetting.MAIN_SHOW_INPUT_OVERLAY.boolean
        )

        inputOverlay?.refreshControls()
    }

    fun initInputPointer() = inputOverlay?.initTouchPointer()

    fun refreshInputOverlay() = inputOverlay?.refreshControls()

    fun refreshOverlayPointer() = inputOverlay?.refreshOverlayPointer()

    fun resetInputOverlay() = inputOverlay?.resetButtonPlacement()

    // CryOfAbyssTEAM Dual Layout passthroughs
    fun getActiveOverlayLayout(): Int = inputOverlay?.activeLayout ?: 1

    fun setActiveOverlayLayout(layout: Int) = inputOverlay?.setActiveLayout(layout)

    fun updateDoneButtonLabel() {
        binding.doneControlConfig?.text =
            getString(R.string.emulation_done_editing_layout, getActiveOverlayLayout())
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        // We purposely don't do anything here.
        // All work is done in surfaceChanged, which we are guaranteed to get even for surface creation.
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Log.debug("[EmulationFragment] Surface changed. Resolution: $width x $height")
        NativeLibrary.SurfaceChanged(holder.surface)
        if (runWhenSurfaceIsValid) {
            runWithValidSurface()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Log.debug("[EmulationFragment] Surface destroyed.")
        NativeLibrary.SurfaceDestroyed()
        runWhenSurfaceIsValid = true
    }

    fun resetEmulation() {
        Log.debug("[EmulationFragment] Resetting emulation.")
        NativeLibrary.ResetEmulation()
    }

    fun stopEmulation() {
        Log.debug("[EmulationFragment] Stopping emulation.")
        NativeLibrary.StopEmulation()
    }

    fun startConfiguringControls() {
        // CryOfAbyssTEAM: PPSSPP-style editor top bar. The bar lives above
        // the emulation area and shrinks it while editing, so no control
        // is ever hidden behind the panel; the overlay renders the layout
        // as a proportional replica below the bar (see
        // InputOverlay.editTopInset).
        binding.editorBar?.visibility = View.VISIBLE
        inputOverlay?.editMode = true
        // Every editing session starts in Move mode.
        inputOverlay?.editResizeMode = false
        val editorBar = binding.editorBar
        editorBar?.post {
            inputOverlay?.editTopInset = editorBar.height
            // Registration-preserving rebuild: entering the editor does
            // not pause emulation (the in-game menu never pauses the
            // game), and the full unregister/register cycle races the
            // emulation thread's input polling (see
            // InputOverlay.refreshControlsForEditor).
            inputOverlay?.refreshControlsForEditor()
        }
        updateEditorBarLabels()
        updateDoneButtonLabel()
    }

    fun stopConfiguringControls() {
        binding.editorBar?.visibility = View.GONE
        binding.doneControlConfig?.setText(R.string.emulation_done)
        inputOverlay?.editTopInset = 0
        inputOverlay?.editMode = false
        inputOverlay?.editResizeMode = false
        // Registration-preserving, like entering the editor: emulation
        // is still live and unpaused here.
        inputOverlay?.refreshControlsForEditor()
    }

    // CryOfAbyssTEAM: the bar's Layout button switches the GameCube
    // overlay layout being edited (same action as the in-game menu item).
    private fun switchEditorLayout() {
        val target = if (getActiveOverlayLayout() == 2) 1 else 2
        setActiveOverlayLayout(target)
        updateEditorBarLabels()
        updateDoneButtonLabel()
    }

    private fun setEditResizeMode(resize: Boolean) {
        inputOverlay?.editResizeMode = resize
        updateEditorBarLabels()
    }

    private fun updateEditorBarLabels() {
        binding.editorLayoutButton?.text =
            getString(R.string.emulation_editor_layout, getActiveOverlayLayout())
        // The active mode's button is disabled, so the bar itself shows
        // which mode is in effect.
        val resize = inputOverlay?.editResizeMode == true
        binding.editorMoveButton?.isEnabled = resize
        binding.editorResizeButton?.isEnabled = !resize
    }

    // CryOfAbyssTEAM: fake-glass background for the editor bar — a
    // subtle grain texture tiled over a translucent dark fill, with a
    // light hairline along the bottom edge for the glass rim. There is
    // deliberately NO backdrop blur (no RenderEffect/RenderScript):
    // the drawable is built once when the view is created, the bar
    // only exists in edit mode, and drawing a static tiled bitmap
    // costs nothing per frame, so gameplay is never affected. Only
    // the bar's background is styled — its text and button labels
    // keep their solid colours and stay perfectly sharp.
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

    // The grain bitmap is generated once per process (fixed seed, so
    // the texture is identical on every run) and shared by every
    // editor bar background built from it.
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

    val isConfiguringControls: Boolean
        get() = inputOverlay != null && inputOverlay!!.isInEditMode

    private fun run(isActivityRecreated: Boolean) {
        if (isActivityRecreated) {
            if (NativeLibrary.IsUninitialized()) {
                loadPreviousTemporaryState = true
            } else {
                loadPreviousTemporaryState = false
                deleteFile(temporaryStateFilePath)
            }
        } else {
            Log.debug("[EmulationFragment] activity resumed or fresh start")
            loadPreviousTemporaryState = false
            // activity resumed without being killed or this is the first run
            deleteFile(temporaryStateFilePath)
        }

        // If the surface is set, run now. Otherwise, wait for it to get set.
        if (NativeLibrary.HasSurface()) {
            runWithValidSurface()
        } else {
            runWhenSurfaceIsValid = true
        }
    }

    private fun runWithValidSurface() {
        runWhenSurfaceIsValid = false
        if (NativeLibrary.IsUninitialized()) {
            NativeLibrary.SetIsBooting()
            val emulationThread = Thread({
                // Don't load temporary saves when launching Netplay, this path can trigger
                // when a game starts due to orientation changes caused by a mismatch in menu
                // vs emulation activity orientations.
                val netplaySession = NetplayManager.activeSession
                if (loadPreviousTemporaryState && netplaySession?.isLaunching != true) {
                    Log.debug("[EmulationFragment] Starting emulation thread from previous state.")
                    val paths = requireNotNull(gamePaths) {
                        "Cannot start emulation without any game paths"
                    }
                    NativeLibrary.Run(paths, riivolution, temporaryStateFilePath, true)
                }
                if (launchSystemMenu) {
                    Log.debug("[EmulationFragment] Starting emulation thread for the Wii Menu.")
                    NativeLibrary.RunSystemMenu()
                } else if (netplaySession?.isLaunching == true) {
                    Log.debug("[EmulationFragment] Starting emulation thread for Netplay.")
                    val paths = requireNotNull(gamePaths) {
                        "Cannot start emulation without any game paths"
                    }
                    lifecycleScope.launch {
                        netplaySession.stopGame.first()
                        stopEmulation()
                    }
                    netplaySession
                        .desyncMessages
                        .onEach { Toast.makeText(requireContext(), it.message(requireContext()), Toast.LENGTH_SHORT).show() }
                        .launchIn(lifecycleScope)
                    NativeLibrary.RunNetPlay(
                        paths,
                        riivolution,
                        netplaySession.consumeBootSessionData()
                    )
                } else {
                    Log.debug("[EmulationFragment] Starting emulation thread.")
                    val paths = requireNotNull(gamePaths) {
                        "Cannot start emulation without any game paths"
                    }
                    NativeLibrary.Run(paths, riivolution)
                }
                EmulationActivity.stopIgnoringLaunchRequests()
            }, "NativeEmulation")
            emulationThread.start()
        } else {
            if (!EmulationActivity.hasUserPausedEmulation && !NativeLibrary.IsShowingAlertMessage()) {
                Log.debug("[EmulationFragment] Resuming emulation.")
                NativeLibrary.UnPauseEmulation()
            }
        }
    }

    fun saveTemporaryState() = NativeLibrary.SaveStateAs(temporaryStateFilePath)

    private val temporaryStateFilePath: String
        get() = "${requireContext().filesDir}${File.separator}temp.sav"

    companion object {
        private const val KEY_GAMEPATHS = "gamepaths"
        private const val KEY_RIIVOLUTION = "riivolution"
        private const val KEY_SYSTEM_MENU = "systemMenu"

        // CryOfAbyssTEAM: shared editor bar grain, see editorBarGrainBitmap().
        private var grainBitmap: Bitmap? = null
        private const val EDITOR_BAR_GRAIN_SEED = 0xC0FFEE

        fun newInstance(
            gamePaths: Array<String>?, riivolution: Boolean, systemMenu: Boolean
        ): EmulationFragment {
            val args = Bundle()
            args.apply {
                putStringArray(KEY_GAMEPATHS, gamePaths)
                putBoolean(KEY_RIIVOLUTION, riivolution)
                putBoolean(KEY_SYSTEM_MENU, systemMenu)
            }
            val fragment = EmulationFragment()
            fragment.arguments = args
            return fragment
        }

        private fun deleteFile(path: String) {
            try {
                val file = File(path)
                if (!file.delete()) {
                    Log.error("[EmulationFragment] Failed to delete ${file.absolutePath}")
                }
            } catch (ignored: Exception) {
            }
        }
    }
}
