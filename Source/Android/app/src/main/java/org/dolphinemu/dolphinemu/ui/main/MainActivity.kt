// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Animatable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.MarginLayoutParams
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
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

    private lateinit var binding: ActivityMainBinding

    private lateinit var menu: Menu

    private enum class XmbCategory { GAMECUBE, WII, SETTINGS, ABOUT }

    private class CategoryViews(
        val container: LinearLayout,
        val icon: ImageView,
        val label: TextView,
        val underline: View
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

        setInsets()

        categoryViews = mapOf(
            XmbCategory.GAMECUBE to CategoryViews(
                binding.catGamecube, binding.iconGamecube,
                binding.labelGamecube, binding.underlineGamecube
            ),
            XmbCategory.WII to CategoryViews(
                binding.catWii, binding.iconWii,
                binding.labelWii, binding.underlineWii
            ),
            XmbCategory.SETTINGS to CategoryViews(
                binding.catSettings, binding.iconSettings,
                binding.labelSettings, binding.underlineSettings
            ),
            XmbCategory.ABOUT to CategoryViews(
                binding.catAbout, binding.iconAbout,
                binding.labelAbout, binding.underlineAbout
            )
        )
        for ((category, views) in categoryViews) {
            views.container.setOnClickListener { selectCategory(category) }
        }

        binding.listXmb.layoutManager = LinearLayoutManager(this)
        binding.listXmb.adapter = xmbAdapter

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

        // Set up the FAB (game categories only; hidden elsewhere).
        binding.buttonAddDirectory.setOnClickListener {
            AfterDirectoryInitializationRunner().runWithLifecycle(this) {
                presenter.launchFileListActivity()
            }
        }

        currentCategory = restoreCategory()
        applyCategoryBarStyling()
        updateFabVisibility()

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

    private fun selectCategory(category: XmbCategory) {
        if (category == currentCategory && ::binding.isInitialized) {
            // Still refresh: Pengaturan rows carry dynamic titles.
            showGames()
            return
        }
        currentCategory = category
        getSharedPreferences(PREFS_XMB, Context.MODE_PRIVATE).edit()
            .putInt(KEY_LAST_CATEGORY, category.ordinal)
            .apply()
        applyCategoryBarStyling()
        updateFabVisibility()
        showGames()
        binding.listXmb.scrollToPosition(0)
    }

    private fun stepCategory(delta: Int) {
        val categories = XmbCategory.values()
        val next = (currentCategory.ordinal + delta + categories.size) % categories.size
        selectCategory(categories[next])
    }

    private fun applyCategoryBarStyling() {
        val density = resources.displayMetrics.density
        for ((category, views) in categoryViews) {
            val selected = category == currentCategory
            val iconSize = ((if (selected) 36 else 26) * density).toInt()
            val iconParams = views.icon.layoutParams
            iconParams.width = iconSize
            iconParams.height = iconSize
            views.icon.layoutParams = iconParams
            views.icon.alpha = if (selected) 1f else 0.75f
            views.label.textSize = if (selected) 13f else 11f
            views.label.setTextColor(
                MaterialColors.getColor(
                    views.label,
                    if (selected) R.attr.colorOnSurface else R.attr.colorOnSurfaceVariant
                )
            )
            views.underline.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun updateFabVisibility() {
        binding.buttonAddDirectory.visibility = when (currentCategory) {
            XmbCategory.GAMECUBE, XmbCategory.WII -> View.VISIBLE
            else -> View.GONE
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
        rows.add(XmbRow.Entry(R.drawable.ic_play, getString(R.string.grid_menu_open_file)) {
            presenter.handleOptionSelection(R.id.menu_open_file, this)
        })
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
     * CryOfAbyssTEAM: (re)load the Background setting's picture over
     * the drawn waves. Runs on every onResume, so a choice made in
     * BackgroundActivity applies as soon as the user returns, and the
     * animation only ever plays while HOME is visible (onPause stops
     * the drawable). Any load failure hides the ImageView again,
     * leaving the XmbWaveView as the fallback backdrop.
     */
    private fun applyHomeBackground() {
        val imageView = binding.imageBackground
        val customUri =
            if (XmbBackground.mode(this) == XmbBackground.MODE_CUSTOM) {
                XmbBackground.customUri(this)
            } else {
                null
            }
        val data: Any = customUri
            ?: Uri.parse("android.resource://$packageName/${R.raw.xmb_waves_navy}")
        imageView.scaleType =
            if (customUri == null) {
                ImageView.ScaleType.CENTER_CROP
            } else {
                when (XmbBackground.displayMode(this)) {
                    XmbBackground.DISPLAY_FIT -> ImageView.ScaleType.FIT_CENTER
                    XmbBackground.DISPLAY_STRETCH -> ImageView.ScaleType.FIT_XY
                    else -> ImageView.ScaleType.CENTER_CROP
                }
            }
        imageView.visibility = View.VISIBLE
        val request = ImageRequest.Builder(this)
            .data(data)
            .target(imageView)
            .listener(
                onSuccess = { _, result ->
                    (result.drawable as? Animatable)?.start()
                },
                onError = { _, _ ->
                    imageView.visibility = View.GONE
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

            val mlpFab = binding.buttonAddDirectory.layoutParams as MarginLayoutParams
            val fabPadding = resources.getDimensionPixelSize(R.dimen.spacing_large)

            mlpFab.leftMargin = insets.left + fabPadding
            mlpFab.bottomMargin = insets.bottom + fabPadding
            mlpFab.rightMargin = insets.right + fabPadding

            binding.buttonAddDirectory.layoutParams = mlpFab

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
    }
}
