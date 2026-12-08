// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.dolphinemu.dolphinemu.BuildConfig
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.activities.EmulationActivity
import org.dolphinemu.dolphinemu.features.settings.model.BooleanSetting
import org.dolphinemu.dolphinemu.features.settings.ui.MenuTag
import org.dolphinemu.dolphinemu.features.sysupdate.ui.SystemMenuNotInstalledDialogFragment
import org.dolphinemu.dolphinemu.features.sysupdate.ui.SystemUpdateProgressBarDialogFragment
import org.dolphinemu.dolphinemu.features.sysupdate.ui.SystemUpdateViewModel
import org.dolphinemu.dolphinemu.features.netplay.ui.NetplaySetupActivity
import org.dolphinemu.dolphinemu.fragments.AboutDialogFragment
import org.dolphinemu.dolphinemu.model.GameFileCache
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner
import org.dolphinemu.dolphinemu.utils.BooleanSupplier
import org.dolphinemu.dolphinemu.utils.ContentHandler
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import org.dolphinemu.dolphinemu.utils.FileBrowserHelper
import org.dolphinemu.dolphinemu.utils.PermissionsHandler
import org.dolphinemu.dolphinemu.utils.ThreadUtil
import org.dolphinemu.dolphinemu.utils.WiiUtils
import java.util.Arrays
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

class MainPresenter(private val mainView: MainView, private val activity: FragmentActivity) {
private var dirToAdd: String? = null

private val requestDirectory = activity.registerForActivityResult(
    ActivityResultContracts.StartActivityForResult()
) { result: ActivityResult ->
    val intent = result.data
    if (result.resultCode == Activity.RESULT_OK && intent != null) {
        if (DirectoryInitialization.preferOldFolderPicker(activity)) {
            onDirectorySelected(FileBrowserHelper.getSelectedPath(intent))
        } else {
            onDirectorySelected(intent)
        }
    } else {
        skipRescanningLibrary()
    }
}

private val requestGameFile = activity.registerForActivityResult(
    ActivityResultContracts.OpenDocument()
) { uri: Uri? ->
    if (uri != null) {
        FileBrowserHelper.runAfterExtensionCheck(
            activity, uri, FileBrowserHelper.GAME_LIKE_EXTENSIONS
        ) {
            try {
                activity.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )

                val name = getDisplayName(uri)

                activity.getSharedPreferences(
                    PREFS_NAME,
                    Context.MODE_PRIVATE
                ).edit()
                    .putString(KEY_GAME_URI, uri.toString())
                    .putString(KEY_GAME_NAME, name)
                    .apply()

                mainView.setSelectedGameName(name)

                Toast.makeText(
                    activity,
                    R.string.game_file_selected,
                    Toast.LENGTH_SHORT
                ).show()
            } catch (e: SecurityException) {
                Toast.makeText(
                    activity,
                    R.string.game_file_permission_error,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    } else {
        skipRescanningLibrary()
    }
}

private val requestOpenFile = activity.registerForActivityResult(
    ActivityResultContracts.OpenDocument()
) { uri: Uri? ->
    if (uri != null) {
        FileBrowserHelper.runAfterExtensionCheck(
            activity, uri, FileBrowserHelper.GAME_LIKE_EXTENSIONS
        ) {
            try {
                activity.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (e: SecurityException) {
                Toast.makeText(
                    activity,
                    R.string.game_file_permission_error,
                    Toast.LENGTH_LONG
                ).show()
            }

            EmulationActivity.launch(activity, uri.toString(), false)
        }
    } else {
        skipRescanningLibrary()
    }
}

private val requestWadFile = activity.registerForActivityResult(
    ActivityResultContracts.GetContent()
) { uri: Uri? ->
    if (uri != null) {
        FileBrowserHelper.runAfterExtensionCheck(
            activity, uri, FileBrowserHelper.WAD_EXTENSION
        ) { installWAD(uri.toString()) }
    } else {
        skipRescanningLibrary()
    }
}

private val requestWiiSaveFile = activity.registerForActivityResult(
    ActivityResultContracts.GetContent()
) { uri: Uri? ->
    if (uri != null) {
        FileBrowserHelper.runAfterExtensionCheck(
            activity, uri, FileBrowserHelper.BIN_EXTENSION
        ) { importWiiSave(uri.toString()) }
    } else {
        skipRescanningLibrary()
    }
}

private val requestNandBinFile = activity.registerForActivityResult(
    ActivityResultContracts.GetContent()
) { uri: Uri? ->
    if (uri != null) {
        FileBrowserHelper.runAfterExtensionCheck(
            activity, uri, FileBrowserHelper.BIN_EXTENSION
        ) { importNANDBin(uri.toString()) }
    } else {
        skipRescanningLibrary()
    }
}

fun onCreate() {
    if (DirectoryInitialization.isWaitingForWriteAccess(activity)) {
        PermissionsHandler.requestWritePermission(activity)
    }

    showSharedStorageAccessPrompt()

    val versionName = BuildConfig.VERSION_NAME
    mainView.setVersionString(versionName)

    val savedGameName = activity.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    ).getString(KEY_GAME_NAME, null)

    mainView.setSelectedGameName(savedGameName)

    GameFileCacheManager.getGameFiles().observe(activity) {
        mainView.showGames()
    }

    val refreshObserver =
        Observer<Boolean> { _: Boolean? ->
            mainView.setRefreshing(GameFileCacheManager.isLoadingOrRescanning())
        }

    GameFileCacheManager.isLoading().observe(activity, refreshObserver)
    GameFileCacheManager.isRescanning().observe(activity, refreshObserver)
}

/**
 * CryOfAbyssTEAM: one-time prompt offering to keep the data folder in
 * "Dolphin-emu" on shared storage (see
 * [DirectoryInitialization.shouldPromptForSharedStorageAccess]). While the
 * prompt is unanswered, MainActivity holds off directory initialization;
 * "Grant" opens the system All files access page for this app and
 * initialization continues when the user returns, and "Not now" starts
 * initialization right away with the previous behaviour. The app is never
 * blocked by this prompt.
 */
private fun showSharedStorageAccessPrompt() {
    if (!DirectoryInitialization.shouldPromptForSharedStorageAccess(activity)) {
        return
    }

    MaterialAlertDialogBuilder(activity)
        .setTitle(R.string.shared_storage_access_prompt_title)
        .setMessage(R.string.shared_storage_access_prompt_message)
        .setPositiveButton(R.string.shared_storage_access_prompt_grant) { _: DialogInterface?, _: Int ->
            // CryOfAbyssTEAM: deliberately not dismissing the prompt here.
            // If the user backs out of the system page without toggling,
            // the prompt must come back next time; once the access is
            // actually granted, shouldPromptForSharedStorageAccess stops
            // showing it on its own.
            launchAllFilesAccessSettings()
        }
        .setNegativeButton(R.string.shared_storage_access_prompt_not_now) { _: DialogInterface?, _: Int ->
            DirectoryInitialization.dismissSharedStoragePrompt(activity)
            DirectoryInitialization.start(activity)
        }
        .show()
}

private fun launchAllFilesAccessSettings() {
    val appSettingsIntent = Intent(
        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        Uri.parse("package:" + activity.packageName)
    )

    try {
        activity.startActivity(appSettingsIntent)
    } catch (e: ActivityNotFoundException) {
        activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
    }
}

fun selectGameFile() {
    requestGameFile.launch(arrayOf("*/*"))
}

fun launchSelectedGame() {
    val preferences = activity.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    val uriString = preferences.getString(KEY_GAME_URI, null)

    if (uriString.isNullOrBlank()) {
        Toast.makeText(
            activity,
            R.string.select_game_file_first,
            Toast.LENGTH_SHORT
        ).show()
        return
    }

    val uri = Uri.parse(uriString)

    val hasPermission = activity.contentResolver.persistedUriPermissions.any {
        it.uri == uri && it.isReadPermission
    }

    if (!hasPermission) {
        Toast.makeText(
            activity,
            R.string.game_file_permission_missing,
            Toast.LENGTH_LONG
        ).show()

        selectGameFile()
        return
    }

    EmulationActivity.launch(activity, uri.toString(), false)
}

private fun getDisplayName(uri: Uri): String {
    var name: String? = null

    activity.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME),
        null,
        null,
        null
    )?.use { cursor ->
        if (cursor.moveToFirst()) {
            name = cursor.getString(0)
        }
    }

    return name ?: uri.lastPathSegment ?: "Game file"
}

fun launchFileListActivity() {
    val intent = if (DirectoryInitialization.preferOldFolderPicker(activity)) {
        FileBrowserHelper.createDirectoryPickerIntent(
            activity,
            FileBrowserHelper.GAME_EXTENSIONS,
        )
    } else {
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
    }

    requestDirectory.launch(intent)
}

fun handleOptionSelection(itemId: Int, activity: ComponentActivity): Boolean = when (itemId) {
    R.id.menu_settings -> {
        mainView.launchSettingsActivity(MenuTag.SETTINGS)
        true
    }

    R.id.menu_grid_options -> {
        mainView.showGridOptions()
        true
    }

    R.id.menu_refresh -> {
        mainView.setRefreshing(true)
        GameFileCacheManager.startRescan()
        true
    }

    // The add-directory action. The TV settings row's add card
    // carries this id and lands here. (The phone XMB bar's "Tambah"
    // item does NOT come through this branch: MainActivity wires it
    // directly to menu_open_file since the 2026-12-08 dedup.)
    R.id.cat_add -> {
        AfterDirectoryInitializationRunner().runWithLifecycle(activity) {
            launchFileListActivity()
        }
        true
    }

    R.id.menu_open_file -> {
        requestOpenFile.launch(arrayOf("*/*"))
        true
    }

    R.id.menu_load_wii_system_menu -> {
        launchWiiSystemMenu()
        true
    }

    R.id.menu_online_system_update -> {
        AfterDirectoryInitializationRunner().runWithLifecycle(activity) {
            launchOnlineUpdate()
        }
        true
    }

    R.id.menu_install_wad -> {
        AfterDirectoryInitializationRunner().runWithLifecycle(activity) {
            requestWadFile.launch("*/*")
        }
        true
    }

    R.id.menu_import_wii_save -> {
        AfterDirectoryInitializationRunner().runWithLifecycle(activity) {
            requestWiiSaveFile.launch("*/*")
        }
        true
    }

    R.id.menu_import_nand_backup -> {
        AfterDirectoryInitializationRunner().runWithLifecycle(activity) {
            requestNandBinFile.launch("*/*")
        }
        true
    }

    R.id.menu_netplay -> {
        NetplaySetupActivity.launch(activity)
        true
    }

    R.id.menu_about -> {
        showAboutDialog()
        false
    }

    else -> false
}

fun onResume() {
    if (dirToAdd != null) {
        GameFileCache.addGameFolder(dirToAdd!!)
        dirToAdd = null
    }

    if (shouldRescanLibrary) {
        GameFileCacheManager.startRescan()
    }

    shouldRescanLibrary = true
}

fun onDirectorySelected(dir: String?) {
    dirToAdd = dir
}

fun onDirectorySelected(result: Intent) {
    var uri = result.data!!

    val recursive = BooleanSetting.MAIN_RECURSIVE_ISO_PATHS.boolean
    val childNames = ContentHandler.getChildNames(uri, recursive)

    if (Arrays.stream(childNames).noneMatch {
            FileBrowserHelper.GAME_EXTENSIONS.contains(
                FileBrowserHelper.getExtension(it, false)
            )
        }) {
        MaterialAlertDialogBuilder(activity).setMessage(
            activity.getString(
                R.string.wrong_file_extension_in_directory,
                FileBrowserHelper.setToSortedDelimitedString(FileBrowserHelper.GAME_EXTENSIONS)
            )
        ).setPositiveButton(android.R.string.ok, null).show()
    }

    val contentResolver = activity.contentResolver
    val canonicalizedUri = contentResolver.canonicalize(uri)

    if (canonicalizedUri != null) {
        uri = canonicalizedUri
    }

    val takeFlags = result.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
    activity.contentResolver.takePersistableUriPermission(uri, takeFlags)

    dirToAdd = uri.toString()
}

fun installWAD(path: String?) {
    ThreadUtil.runOnThreadAndShowResult(
        activity, R.string.import_in_progress, 0, {
            val success = WiiUtils.installWAD(path!!)
            val message =
                if (success) R.string.wad_install_success else R.string.wad_install_failure
            activity.getString(message)
        })
}

fun importWiiSave(path: String?) {
    ThreadUtil.runOnThreadAndShowResult(
        activity, R.string.import_in_progress, 0, {
            val canOverwrite = BooleanSupplier {
                val latch = CountDownLatch(1)
                val decision = AtomicReference<Boolean>()

                activity.runOnUiThread {
                    MaterialAlertDialogBuilder(activity).setMessage(R.string.wii_save_exists)
                        .setCancelable(false)
                        .setPositiveButton(R.string.yes) { _: DialogInterface?, _: Int ->
                            decision.set(true)
                            latch.countDown()
                        }
                        .setNegativeButton(R.string.no) { _: DialogInterface?, _: Int ->
                            decision.set(false)
                            latch.countDown()
                        }
                        .show()
                }

                try {
                    latch.await()
                } catch (e: InterruptedException) {
                    throw RuntimeException(e)
                }

                decision.get() ?: false
            }

            val message: Int = when (WiiUtils.importWiiSave(path!!, canOverwrite)) {
                WiiUtils.RESULT_SUCCESS -> R.string.wii_save_import_success
                WiiUtils.RESULT_CORRUPTED_SOURCE -> R.string.wii_save_import_corruped_source
                WiiUtils.RESULT_TITLE_MISSING -> R.string.wii_save_import_title_missing
                WiiUtils.RESULT_CANCELLED -> return@runOnThreadAndShowResult null
                else -> R.string.wii_save_import_error
            }

            activity.resources.getString(message)
        })
}

fun importNANDBin(path: String?) {
    MaterialAlertDialogBuilder(activity).setMessage(R.string.nand_import_warning)
        .setNegativeButton(R.string.no) { dialog: DialogInterface, _: Int ->
            dialog.dismiss()
        }
        .setPositiveButton(R.string.yes) { dialog: DialogInterface, _: Int ->
            dialog.dismiss()

            ThreadUtil.runOnThreadAndShowResult(
                activity, R.string.import_in_progress, R.string.do_not_close_app, {
                    WiiUtils.importNANDBin(path!!)
                    null
                })
        }
        .show()
}

private fun launchOnlineUpdate() {
    if (WiiUtils.isSystemMenuInstalled()) {
        val viewModel = ViewModelProvider(activity)[SystemUpdateViewModel::class.java]
        viewModel.region = -1
        launchUpdateProgressBarFragment(activity)
    } else {
        SystemMenuNotInstalledDialogFragment().show(
            activity.supportFragmentManager,
            SystemMenuNotInstalledDialogFragment.TAG
        )
    }
}

private fun launchWiiSystemMenu() {
    AfterDirectoryInitializationRunner().runWithLifecycle(activity) {
        if (WiiUtils.isSystemMenuInstalled()) {
            EmulationActivity.launchSystemMenu(activity)
        } else {
            SystemMenuNotInstalledDialogFragment().show(
                activity.supportFragmentManager,
                SystemMenuNotInstalledDialogFragment.TAG
            )
        }
    }
}

private fun showAboutDialog() {
    AboutDialogFragment().show(
        activity.supportFragmentManager,
        AboutDialogFragment.TAG
    )
}

companion object {
    private const val PREFS_NAME = "nfs_prostreet_preferences"
    private const val KEY_GAME_URI = "selected_game_uri"
    private const val KEY_GAME_NAME = "selected_game_name"

    private var shouldRescanLibrary = true

    @JvmStatic
    fun skipRescanningLibrary() {
        shouldRescanLibrary = false
    }

    @JvmStatic
    fun launchDiscUpdate(path: String, activity: FragmentActivity) {
        val viewModel = ViewModelProvider(activity)[SystemUpdateViewModel::class.java]
        viewModel.discPath = path
        launchUpdateProgressBarFragment(activity)
    }

    private fun launchUpdateProgressBarFragment(activity: FragmentActivity) {
        val progressBarFragment = SystemUpdateProgressBarDialogFragment()
        progressBarFragment.show(
            activity.supportFragmentManager,
            SystemUpdateProgressBarDialogFragment.TAG
        )
        progressBarFragment.isCancelable = false
    }
}

}
