// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Animatable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.MarginLayoutParams
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout.OnRefreshListener
import coil.request.ImageRequest
import com.google.android.material.color.MaterialColors
import org.dolphinemu.dolphinemu.BuildConfig
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.databinding.ActivityMainBinding
import org.dolphinemu.dolphinemu.features.settings.model.IntSetting
import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig
import org.dolphinemu.dolphinemu.features.settings.ui.MenuTag
import org.dolphinemu.dolphinemu.features.settings.ui.SettingsActivity
import org.dolphinemu.dolphinemu.fragments.GridOptionDialogFragment
import org.dolphinemu.dolphinemu.model.GameFile
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import org.dolphinemu.dolphinemu.ui.platform.PlatformTab
import org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import org.dolphinemu.dolphinemu.utils.InsetsHelper
import org.dolphinemu.dolphinemu.utils.PermissionsHandler
import org.dolphinemu.dolphinemu.utils.StartupHandler
import org.dolphinemu.dolphinemu.utils.ThemeHelper
import org.dolphinemu.dolphinemu.utils.WiiUtils
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * CryOfAbyssTEAM: the phone home is a PS3 XMB-style screen — a
 * horizontal category bar (GameCube, Wii, Pengaturan, Tentang) with
 * one vertical list under the selected category, over the animated
 * XmbWaveView. All actions still route through MainPresenter
 * (handleOptionSelection / launchFileListActivity), which is
 * untouched; only this activity's presentation changed. WiiWare
 * games are merged into the Wii category (user decision 2026-12-08),
 * and Grid Options is gone with the retired grid.
 */
class MainActivity : AppCompatActivity(), MainView, OnRefreshListener, ThemeProvider {
    override var themeId = 0

    private val presenter = MainPresenter(this, this)

    // One shared soft curve (Material's FastOutSlowIn control points)
    // for every category-switch motion, so the icons, labels and
    // list all move as a single gesture and nothing pops.
    // Interpolators are immutable, so sharing one is safe.
    private val categoryInterpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)

    private lateinit var binding: ActivityMainBinding

    private lateinit var menu: Menu

    private enum class XmbCategory { GAMECUBE, WII, SETTINGS, ABOUT }

    private class CategoryViews(
        val container: LinearLayout,
        val icon: ImageView,
        val label: TextView
    )

    private lateinit var categoryViews: Map<XmbCategory, CategoryViews>

    private val xmbAdapter = XmbListAdapter()

    private var currentCategory = XmbCategory.GAMECUBE

    private var versionString = ""

    private val clockHandler = Handler(Looper.getMainLooper())

    private val clockRunnable = object : Runnable {
        override fun run() {
            updateClock()
            val now = System.currentTimeMillis()
            clockHandler.postDelayed(this, 60_000L - (now % 60_000L) + 250L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // CryOfAbyssTEAM: while the one-time All Files Access prompt is
        // waiting for an answer, directory initialization deliberately has
        // not started yet, so the directories can never become ready and
        // this condition would hold the splash -- and the prompt dialog,
        // which MainPresenter.onCreate shows behind it -- on the logo
        // indefinitely. Release the splash whenever the prompt is pending;
        // once the prompt no longer applies, the splash is held until the
        // directories are ready, exactly as upstream.
        installSplashScreen().setKeepOnScreenCondition {
            !DirectoryInitialization.areDolphinDirectoriesReady() &&
                !DirectoryInitialization.shouldPromptForSharedStorageAccess(this@MainActivity)
        }

        ThemeHelper.setTheme(this)
        enableEdgeToEdge()

        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        enableFullscreenImmersive()

        setInsets()

        categoryViews = mapOf(
            XmbCategory.GAMECUBE to CategoryViews(
                binding.catGamecube, binding.iconGamecube, binding.labelGamecube
            ),
            XmbCategory.WII to CategoryViews(
                binding.catWii, binding.iconWii, binding.labelWii
            ),
            XmbCategory.SETTINGS to CategoryViews(
                binding.catSettings, binding.iconSettings, binding.labelSettings
            ),
            XmbCategory.ABOUT to CategoryViews(
                binding.catAbout, binding.iconAbout, binding.labelAbout
            )
        )
        for ((category, views) in categoryViews) {
            views.container.setOnClickListener { selectCategory(category) }
        }

        binding.listXmb.layoutManager = LinearLayoutManager(this)
        binding.listXmb.adapter = xmbAdapter
        // CryOfAbyssTEAM: selection changes reach this list as
        // notifyItemChanged() from XmbListAdapter's scroll listener --
        // on every scroll event. With the stock item animator those
        // run as CHANGE animations: RecyclerView keeps the pre-change
        // holder as a fading ghost at its stale pre-layout position
        // while the list scrolls on underneath it, so during a fling
        // (selection changing many times a second) ghost rows pile up
        // and draw on top of the real rows (device report 2026-12-09:
        // Tentang entries overlapping, one legal line drawn at two Y
        // positions at once; sometimes visible even at normal scroll
        // speed). The adapter's bind() applies the whole selection
        // look (glow, alpha, colours) synchronously, so the change
        // animation buys nothing here; switching it off turns
        // notifyItemChanged into a plain rebind and the list scrolls
        // clean at any speed.
        (binding.listXmb.itemAnimator as? SimpleItemAnimator)
            ?.supportsChangeAnimations = false

        // Horizontal flings over the list switch category, XMB-style.
        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float
                ): Boolean {
                    if (e1 == null) {
                        return false
                    }
                    val dx = e2.x - e1.x
                    val dy = e2.y - e1.y
                    if (abs(dx) > 120f && abs(dx) > abs(dy) * 2f && abs(velocityX) > 250f) {
                        if (dx < 0f) {
                            stepCategory(1)
                        } else {
                            stepCategory(-1)
                        }
                        return true
                    }
                    return false
                }
            })
        binding.listXmb.addOnItemTouchListener(
            object : RecyclerView.SimpleOnItemTouchListener() {
                override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                    gestureDetector.onTouchEvent(e)
                    return false
                }
            })

        binding.swipeRefresh.setProgressBackgroundColorSchemeColor(
            MaterialColors.getColor(binding.swipeRefresh, R.attr.colorPrimary)
        )
        binding.swipeRefresh.setColorSchemeColors(
            MaterialColors.getColor(binding.swipeRefresh, R.attr.colorOnPrimary)
        )
        binding.swipeRefresh.setOnRefreshListener(this)

        // The "Tambah" item in the category bar is NOT a category --
        // tapping it never changes the selection or the list. Since
        // the dedup decision (user, 2026-12-08) it runs Open File --
        // pick one game file and boot it directly, through the exact
        // presenter path the old Pengaturan "Open File" entry used --
        // instead of duplicating Folder Game's add-folder flow. (The
        // TV add-directory card still lands in the presenter's own
        // cat_add branch; this phone wiring never goes through it.)
        binding.catAdd.setOnClickListener {
            AfterDirectoryInitializationRunner().runWithLifecycle(this) {
                presenter.handleOptionSelection(R.id.menu_open_file, this)
            }
        }

        // Exit: a bare glyph at the old FAB spot, no container.
        binding.buttonExit.setOnClickListener { finishAffinity() }

        currentCategory = restoreCategory()
        applyCategoryBarStyling()

        presenter.onCreate()

        // Stuff in this block only happens when this activity is newly created (i.e. not a rotation)
        if (savedInstanceState == null) {
            StartupHandler.HandleInit(this)
            AfterDirectoryInitializationRunner().runWithLifecycle(this) {
                ThemeHelper.setCorrectTheme(this)
            }
        }

        if (!DirectoryInitialization.isWaitingForWriteAccess(this)) {
            AfterDirectoryInitializationRunner()
                .runWithLifecycle(this) {
                    startGameFileCacheService()
                }
        }

        // If initialization had not finished when restoreCategory() ran
        // above, complete the one-time category migration now that the
        // native config is safe to read (see restoreCategory()).
        AfterDirectoryInitializationRunner().runWithLifecycle(this) {
            finishRestoringCategory()
        }
    }

    override fun onResume() {
        ThemeHelper.setCorrectTheme(this)

        super.onResume()

        binding.waveView.startWave()
        applyHomeBackground()
        clockHandler.removeCallbacks(clockRunnable)
        clockHandler.post(clockRunnable)

        // CryOfAbyssTEAM: while the one-time All Files Access prompt (shown
        // by MainPresenter.onCreate) is unanswered, hold off initialization.
        // Answering "Grant" re-enters this method after returning from the
        // system settings page, and answering "Not now" starts
        // initialization from the dialog itself.
        if (DirectoryInitialization.shouldStart(this) &&
            !DirectoryInitialization.shouldPromptForSharedStorageAccess(this)
        ) {
            DirectoryInitialization.start(this)
            AfterDirectoryInitializationRunner()
                .runWithLifecycle(this) {
                    startGameFileCacheService()
                }
        }

        presenter.onResume()
    }

    override fun onPause() {
        clockHandler.removeCallbacks(clockRunnable)
        if (::binding.isInitialized) {
            binding.waveView.stopWave()
            // The Background picture only animates while HOME is visible.
            (binding.imageBackground.drawable as? Animatable)?.stop()
        }
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enableFullscreenImmersive()
        }
    }

    // CryOfAbyssTEAM: the XMB home is a true fullscreen screen — the
    // phone's status and navigation bars stay hidden and only appear
    // transiently on an edge swipe, then hide again (same mechanism
    // EmulationActivity already uses in-game). Re-applied from
    // onWindowFocusChanged so it re-engages after dialogs (e.g. the
    // About sheet) and system pickers take and return focus. With the
    // bars hidden, setInsets() sees zero system-bar insets and the
    // content draws full-bleed; the header and EXIT button carry their
    // own spacing, and transient bars simply overlay them.
    private fun enableFullscreenImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onStop() {
        super.onStop()

        if (isChangingConfigurations) {
            MainPresenter.skipRescanningLibrary()
        } else if (DirectoryInitialization.areDolphinDirectoriesReady()) {
            NativeConfig.save(NativeConfig.LAYER_BASE)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_game_grid, menu)
        this.menu = menu
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        AfterDirectoryInitializationRunner().runWithLifecycle(this) {
            if (WiiUtils.isSystemMenuInstalled()) {
                val resId =
                    if (WiiUtils.isSystemMenuvWii()) {
                        R.string.grid_menu_load_vwii_system_menu_installed
                    } else {
                        R.string.grid_menu_load_wii_system_menu_installed
                    }

                this.menu.findItem(R.id.menu_load_wii_system_menu).title =
                    getString(resId, WiiUtils.getSystemMenuVersion())
            }
        }

        return super.onPrepareOptionsMenu(menu)
    }

    /**
     * MainView
     */
    override fun setVersionString(version: String) {
        // The XMB top bar shows the app name and the rebuild credit
        // (static layout text); the version string itself is kept for
        // the Tentang category and still shown in the About dialog.
        versionString = version
    }

    /**
     * The selected game name was only used by the retired single-game menu.
     * The phone interface uses the game library, like Android TV.
     */
    override fun setSelectedGameName(name: String?) {
        // Not needed for the library interface.
    }

    override fun launchSettingsActivity(menuTag: MenuTag?) {
        // Entry-point distinction for the settings root: the phone home's
        // Settings entry (via MainPresenter) opens the decluttered home
        // root, where Graphics and the controller settings are hidden
        // because they have their own Pengaturan entries. The full root
        // (MenuTag.SETTINGS) is unchanged and is still what the in-game
        // menu opens; TvMainActivity has its own launchSettingsActivity
        // without this mapping, so TV is unaffected.
        val effectiveTag =
            if (menuTag == MenuTag.SETTINGS) MenuTag.SETTINGS_HOME else menuTag
        SettingsActivity.launch(this, effectiveTag)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == PermissionsHandler.REQUEST_CODE_WRITE_PERMISSION) {
            if (grantResults[0] == PackageManager.PERMISSION_DENIED) {
                PermissionsHandler.setWritePermissionDenied()
            }

            DirectoryInitialization.start(this)
            AfterDirectoryInitializationRunner()
                .runWithLifecycle(this) {
                    startGameFileCacheService()
                }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return presenter.handleOptionSelection(item.itemId, this)
    }

    override fun onRefresh() {
        setRefreshing(true)
        GameFileCacheManager.startRescan()
    }

    override fun setRefreshing(refreshing: Boolean) {
        if (::binding.isInitialized) {
            binding.swipeRefresh.isRefreshing = refreshing
        }
    }

    override fun showGames() {
        if (::binding.isInitialized) {
            xmbAdapter.swapRows(buildRows(currentCategory))
        }
    }

    override fun reloadGrid() {
        if (::binding.isInitialized) {
            xmbAdapter.refetchMetadata()
        }
    }

    override fun showGridOptions() =
        GridOptionDialogFragment().show(supportFragmentManager, "gridOptions")

    // Don't call this before DirectoryInitialization completes.
    private fun startGameFileCacheService() {
        showGames()
        GameFileCacheManager.startLoad()
    }

    private fun restoreCategory(): XmbCategory {
        val prefs = getSharedPreferences(PREFS_XMB, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_LAST_CATEGORY)) {
            val ordinal = prefs.getInt(KEY_LAST_CATEGORY, XmbCategory.GAMECUBE.ordinal)
            return XmbCategory.values().getOrElse(ordinal) { XmbCategory.GAMECUBE }
        }

        // First run of the XMB home: honour the old tab setting. That
        // setting lives in the native config, and reading it before
        // DirectoryInitialization has finished races the initialization
        // thread inside NativeLibrary.Initialize(): the two JNI calls run
        // concurrently against a half-initialized native config and can
        // segfault (device crash reports 2026-12-08 -- main thread in
        // onCreate -> restoreCategory -> NativeConfig.getInt while the
        // init thread was in NativeLibrary.Initialize). The pre-XMB home
        // only read this setting after initialization, inside the
        // runner-gated setPlatformTabsAndStartGameFileCacheService().
        // Until the directories are ready, fall back to GameCube;
        // finishRestoringCategory() performs the read once it is safe
        // and persists the result, so later launches never reach here.
        if (!DirectoryInitialization.areDolphinDirectoriesReady()) {
            return XmbCategory.GAMECUBE
        }

        return when (IntSetting.MAIN_LAST_PLATFORM_TAB.int) {
            PlatformTab.WII.toInt(), PlatformTab.WIIWARE.toInt() -> XmbCategory.WII
            else -> XmbCategory.GAMECUBE
        }
    }

    /**
     * Completes the one-time migration of the old last-platform tab
     * setting into the XMB category preference. Only called via
     * [AfterDirectoryInitializationRunner], i.e. once the native config
     * is safe to read. Persists the outcome so the native read never
     * has to happen during onCreate again.
     */
    private fun finishRestoringCategory() {
        val prefs = getSharedPreferences(PREFS_XMB, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_LAST_CATEGORY)) {
            return
        }
        val restored = restoreCategory()
        prefs.edit().putInt(KEY_LAST_CATEGORY, restored.ordinal).apply()
        if (restored != currentCategory) {
            selectCategory(restored)
        }
    }

    private fun selectCategory(category: XmbCategory, direction: Int = 0) {
        if (category == currentCategory && ::binding.isInitialized) {
            // Still refresh: Pengaturan rows carry dynamic titles.
            showGames()
            return
        }
        val travel = when {
            direction != 0 -> direction
            category.ordinal > currentCategory.ordinal -> 1
            else -> -1
        }
        currentCategory = category
        getSharedPreferences(PREFS_XMB, Context.MODE_PRIVATE).edit()
            .putInt(KEY_LAST_CATEGORY, category.ordinal)
            .apply()
        applyCategoryBarStyling(animate = true)
        showGames()
        binding.listXmb.scrollToPosition(0)
        animateListIn(travel)
    }

    private fun stepCategory(delta: Int) {
        val categories = XmbCategory.values()
        val next = (currentCategory.ordinal + delta + categories.size) % categories.size
        selectCategory(categories[next], delta)
    }

    /**
     * XMB-style list entrance: the new category's rows fade in while
     * sliding in from the side the user travelled towards (switching
     * right brings the content in from the right, and vice versa).
     */
    private fun animateListIn(travel: Int) {
        val list = binding.listXmb
        list.animate().cancel()
        val offset = resources.displayMetrics.density * 40f * (if (travel >= 0) 1f else -1f)
        list.translationX = offset
        list.alpha = 0f
        list.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(CATEGORY_ANIM_MS)
            .setInterpolator(categoryInterpolator)
            .start()
    }

    /**
     * Styles the category bar. With [animate] the icons glide between
     * the resting (26dp) and selected (36dp) sizes while fading and
     * the labels scale between 11sp and ~13sp; without it everything
     * snaps, which is what the first layout in onCreate wants. There
     * is deliberately no underline under the selected label (user
     * decision 2026-12-08: "Ganggu, hilangkan") -- selection reads
     * from the icon size/brightness and the label emphasis alone.
     */
    private fun applyCategoryBarStyling(animate: Boolean = false) {
        val density = resources.displayMetrics.density
        val duration = if (animate) CATEGORY_ANIM_MS else 0L
        for ((category, views) in categoryViews) {
            val selected = category == currentCategory
            val targetSize = ((if (selected) 36 else 26) * density).toInt()
            val iconParams = views.icon.layoutParams
            if (animate && iconParams.width != targetSize) {
                val startSize = iconParams.width
                ValueAnimator.ofInt(startSize, targetSize).apply {
                    this.duration = CATEGORY_ANIM_MS
                    interpolator = categoryInterpolator
                    addUpdateListener { animator ->
                        val size = animator.animatedValue as Int
                        val params = views.icon.layoutParams
                        params.width = size
                        params.height = size
                        views.icon.layoutParams = params
                    }
                    start()
                }
            } else {
                iconParams.width = targetSize
                iconParams.height = targetSize
                views.icon.layoutParams = iconParams
            }
            views.icon.animate().cancel()
            views.icon.animate()
                .alpha(if (selected) 1f else 0.75f)
                .setDuration(duration)
                .setInterpolator(categoryInterpolator)
                .start()
            // The label keeps its 11sp layout size and scales instead,
            // so the text grows smoothly instead of jumping a step.
            val targetScale = if (selected) 13f / 11f else 1f
            views.label.animate().cancel()
            views.label.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .setDuration(duration)
                .setInterpolator(categoryInterpolator)
                .start()
            views.label.setTextColor(
                MaterialColors.getColor(
                    views.label,
                    if (selected) R.attr.colorOnSurface else R.attr.colorOnSurfaceVariant
                )
            )
        }
    }

    private fun updateClock() {
        if (::binding.isInitialized) {
            binding.textClock.text =
                SimpleDateFormat("d/M  HH:mm", Locale.getDefault()).format(Date())
        }
    }

    private fun buildRows(category: XmbCategory): List<XmbRow> = when (category) {
        XmbCategory.GAMECUBE -> gameRows(
            GameFileCacheManager.getGameFilesForPlatformTab(PlatformTab.GAMECUBE)
        )

        XmbCategory.WII -> {
            // WiiWare merged into Wii (user decision 2026-12-08).
            val merged = ArrayList<GameFile>()
            merged.addAll(GameFileCacheManager.getGameFilesForPlatformTab(PlatformTab.WII))
            merged.addAll(GameFileCacheManager.getGameFilesForPlatformTab(PlatformTab.WIIWARE))
            merged.sortWith { lhs, rhs -> lhs.getTitle().compareTo(rhs.getTitle(), ignoreCase = true) }
            gameRows(merged)
        }

        XmbCategory.SETTINGS -> settingsRows()
        XmbCategory.ABOUT -> aboutRows()
    }

    private fun gameRows(games: List<GameFile>): List<XmbRow> {
        if (games.isEmpty()) {
            return listOf(XmbRow.Empty(getString(R.string.xmb_no_games)))
        }
        return games.map { XmbRow.Game(it) }
    }

    private fun settingsRows(): List<XmbRow> {
        val rows = ArrayList<XmbRow.Entry>()

        // Background first (user-approved order): Default navy waves
        // recording or the user's own image/GIF behind the XMB home.
        rows.add(
            XmbRow.Entry(
                R.drawable.ic_xmb_background,
                getString(R.string.xmb_background),
                getString(
                    if (XmbBackground.mode(this) == XmbBackground.MODE_CUSTOM) {
                        R.string.xmb_background_custom
                    } else {
                        R.string.xmb_background_default
                    }
                )
            ) {
                startActivity(Intent(this, BackgroundActivity::class.java))
            })
        rows.add(XmbRow.Entry(R.drawable.ic_xmb_graphics, getString(R.string.home_graphics)) {
            AfterDirectoryInitializationRunner().runWithLifecycle(this) {
                launchSettingsActivity(MenuTag.GRAPHICS)
            }
        })
        rows.add(XmbRow.Entry(R.drawable.ic_xmb_controls, getString(R.string.home_controls)) {
            AfterDirectoryInitializationRunner().runWithLifecycle(this) {
                launchSettingsActivity(MenuTag.CONTROLS)
            }
        })
        rows.add(XmbRow.Entry(R.drawable.ic_folder, getString(R.string.xmb_folder_game)) {
            AfterDirectoryInitializationRunner().runWithLifecycle(this) {
                presenter.launchFileListActivity()
            }
        })
        rows.add(XmbRow.Entry(R.drawable.ic_settings, getString(R.string.grid_menu_settings)) {
            presenter.handleOptionSelection(R.id.menu_settings, this)
        })
        // No "Open File" entry here anymore: the bar's Tambah item
        // runs that flow now (dedup, user decision 2026-12-08). The
        // menu_open_file id, its string and the ic_play icon stay --
        // the options menu (menu_game_grid.xml) still uses all three.
        rows.add(XmbRow.Entry(R.drawable.ic_xmb_netplay, getString(R.string.grid_menu_netplay)) {
            presenter.handleOptionSelection(R.id.menu_netplay, this)
        })
        rows.add(XmbRow.Entry(R.drawable.ic_refresh, getString(R.string.grid_menu_refresh)) {
            presenter.handleOptionSelection(R.id.menu_refresh, this)
        })

        // Wii library maintenance entries: in the old overflow menu these
        // were hidden until relevant, but every presenter action guards
        // itself (the system menu entry shows the not-installed dialog,
        // the others just open a file picker), so they stay reachable
        // here at all times.
        rows.add(
            XmbRow.Entry(
                R.drawable.ic_wii, wiiSystemMenuTitle()
            ) {
                presenter.handleOptionSelection(R.id.menu_load_wii_system_menu, this)
            })
        rows.add(XmbRow.Entry(R.drawable.ic_folder, getString(R.string.grid_menu_install_wad)) {
            presenter.handleOptionSelection(R.id.menu_install_wad, this)
        })
        rows.add(XmbRow.Entry(R.drawable.ic_folder, getString(R.string.grid_menu_import_wii_save)) {
            presenter.handleOptionSelection(R.id.menu_import_wii_save, this)
        })
        rows.add(
            XmbRow.Entry(
                R.drawable.ic_folder, getString(R.string.grid_menu_import_nand_backup)
            ) {
                presenter.handleOptionSelection(R.id.menu_import_nand_backup, this)
            })
        rows.add(
            XmbRow.Entry(
                R.drawable.ic_refresh, getString(R.string.grid_menu_online_system_update)
            ) {
                presenter.handleOptionSelection(R.id.menu_online_system_update, this)
            })

        return rows
    }

    /**
     * CryOfAbyssTEAM: (re)apply the Background setting. Runs on every
     * onResume, so a choice made in BackgroundActivity applies as
     * soon as the user returns. Default needs no picture at all: the
     * PPSSPP-style waves are drawn in code by the XmbWaveView behind
     * everything, so the ImageView is simply hidden. Kustom loads the
     * user's own image/GIF into the ImageView over the waves; the
     * animation only ever plays while HOME is visible (onPause stops
     * the drawable), a successful load stops the wave drawing it
     * covers, and any load failure hides the ImageView again, leaving
     * the drawn waves as the backdrop.
     */
    private fun applyHomeBackground() {
        val imageView = binding.imageBackground
        val customUri =
            if (XmbBackground.mode(this) == XmbBackground.MODE_CUSTOM) {
                XmbBackground.customUri(this)
            } else {
                null
            }
        if (customUri == null) {
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
            return
        }
        imageView.scaleType =
            when (XmbBackground.displayMode(this)) {
                XmbBackground.DISPLAY_FIT -> ImageView.ScaleType.FIT_CENTER
                XmbBackground.DISPLAY_STRETCH -> ImageView.ScaleType.FIT_XY
                else -> ImageView.ScaleType.CENTER_CROP
            }
        imageView.visibility = View.VISIBLE
        val request = ImageRequest.Builder(this)
            .data(customUri)
            .target(imageView)
            .listener(
                onSuccess = { _, result ->
                    (result.drawable as? Animatable)?.start()
                    binding.waveView.stopWave()
                },
                onError = { _, _ ->
                    imageView.visibility = View.GONE
                    binding.waveView.startWave()
                }
            )
            .build()
        XmbBackground.imageLoader(this).enqueue(request)
    }

    private fun wiiSystemMenuTitle(): String {
        if (DirectoryInitialization.areDolphinDirectoriesReady() &&
            WiiUtils.isSystemMenuInstalled()
        ) {
            val resId =
                if (WiiUtils.isSystemMenuvWii()) {
                    R.string.grid_menu_load_vwii_system_menu_installed
                } else {
                    R.string.grid_menu_load_wii_system_menu_installed
                }
            return getString(resId, WiiUtils.getSystemMenuVersion())
        }
        return getString(R.string.grid_menu_load_wii_system_menu)
    }

    private fun aboutRows(): List<XmbRow> {
        val rows = ArrayList<XmbRow.Entry>()

        rows.add(
            XmbRow.Entry(
                R.drawable.ic_dolphin,
                getString(R.string.app_name),
                getString(R.string.home_rebuild_credit)
            )
        )
        rows.add(
            XmbRow.Entry(
                R.drawable.ic_info,
                versionString.ifEmpty { BuildConfig.VERSION_NAME },
                getString(R.string.xmb_version_label)
            )
        )
        rows.add(
            XmbRow.Entry(
                R.drawable.ic_info,
                String.format(getString(R.string.about_branch), BuildConfig.BRANCH)
            )
        )
        rows.add(
            XmbRow.Entry(
                R.drawable.ic_info,
                String.format(getString(R.string.about_revision), BuildConfig.GIT_HASH)
            )
        )
        rows.add(
            XmbRow.Entry(
                R.drawable.ic_info,
                getString(R.string.about_dolphin_description)
            )
        )
        rows.add(
            XmbRow.Entry(
                R.drawable.ic_info,
                getString(R.string.about_copyright_warning)
            )
        )
        rows.add(XmbRow.Entry(R.drawable.ic_info, getString(R.string.grid_menu_about)) {
            presenter.handleOptionSelection(R.id.menu_about, this)
        })

        return rows
    }

    override fun setTheme(themeId: Int) {
        super.setTheme(themeId)
        this.themeId = themeId
    }

    private fun setInsets() =
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _: View?, windowInsets: WindowInsetsCompat ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())

            binding.contentMain.setPadding(insets.left, insets.top, insets.right, 0)

            val mlpExit = binding.buttonExit.layoutParams as MarginLayoutParams
            val exitPadding = resources.getDimensionPixelSize(R.dimen.spacing_large)

            mlpExit.leftMargin = insets.left + exitPadding
            mlpExit.bottomMargin = insets.bottom + exitPadding
            mlpExit.rightMargin = insets.right + exitPadding

            binding.buttonExit.layoutParams = mlpExit

            val listBottom = insets.bottom +
                resources.getDimensionPixelSize(R.dimen.spacing_list) +
                resources.getDimensionPixelSize(R.dimen.spacing_fab)
            binding.listXmb.setPadding(
                binding.listXmb.paddingLeft,
                binding.listXmb.paddingTop,
                binding.listXmb.paddingRight,
                listBottom
            )

            InsetsHelper.applyNavbarWorkaround(insets.bottom, binding.workaroundView)

            windowInsets
        }

    private companion object {
        const val PREFS_XMB = "xmb_home"
        const val KEY_LAST_CATEGORY = "last_category"
        const val CATEGORY_ANIM_MS = 320L
    }
}
