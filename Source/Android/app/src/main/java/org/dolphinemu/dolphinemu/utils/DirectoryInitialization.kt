/*
 * Copyright 2014 Dolphin Emulator Project
 * SPDX-License-Identifier: GPL-2.0-or-later
 */

package org.dolphinemu.dolphinemu.utils

import android.content.Context
import android.os.Build
import android.os.Environment
import android.widget.Toast
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.preference.PreferenceManager
import org.dolphinemu.dolphinemu.NativeLibrary
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.features.settings.model.BooleanSetting
import org.dolphinemu.dolphinemu.features.settings.model.IntSetting
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * A class that spawns its own thread in order perform initialization.
 *
 * The initialization steps include:
 * - Extracting the Sys directory from the APK so it can be accessed using regular file APIs
 * - Letting the native code know where on external storage it should place the User directory
 * - Running the native code's init steps (which include things like populating the User directory)
 */
object DirectoryInitialization {
    private val directoryState = MutableLiveData(DirectoryInitializationState.NOT_YET_INITIALIZED)

    @Volatile
    private var areDirectoriesAvailable = false

    private lateinit var userPath: String
    private lateinit var driverPath: String
    private var usingLegacyUserDirectory = false

    // CryOfAbyssTEAM: SharedPreferences keys for the shared-storage user
    // directory (see getUserDirectoryPath and migrateUserDirectoryToSharedStorage).
    private const val PREF_USER_DIR_COPIED_TO_SHARED = "userDirCopiedToShared"
    private const val PREF_USER_DIR_MIGRATION_COMPLETED_DIRS = "userDirMigrationCompletedDirs"
    private const val PREF_SHARED_STORAGE_PROMPT_DISMISSED = "sharedStoragePromptDismissed"

    // CryOfAbyssTEAM: true when this session's user directory is the shared
    // "Dolphin-emu" folder and it passed the write probe. Only then does the
    // background migration run.
    private var sharedDirectoryActive = false

    enum class DirectoryInitializationState {
        NOT_YET_INITIALIZED, INITIALIZING, DOLPHIN_DIRECTORIES_INITIALIZED
    }

    @JvmStatic
    fun start(context: Context) {
        if (directoryState.value != DirectoryInitializationState.NOT_YET_INITIALIZED) {
            return
        }

        directoryState.value = DirectoryInitializationState.INITIALIZING

        // Can take a few seconds to run, so don't block UI thread.
        thread { init(context) }
    }

    private fun init(context: Context) {
        if (directoryState.value == DirectoryInitializationState.DOLPHIN_DIRECTORIES_INITIALIZED) {
            return
        }

        // CryOfAbyssTEAM: startup hardening. Every step below is contained:
        // a failure in an optional feature (shared-storage migration, the
        // write probe, theme sync, ...) must never leave the splash stuck
        // on the logo. Any Throwable is caught and logged, the app-specific
        // directory is used as a fallback for this session when the chosen
        // user directory could not be set, and the initialized state is
        // always posted once a user directory exists.
        val externalStorageManager = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            Environment.isExternalStorageManager()
        Log.debug(
            "[DirectoryInitialization] Init started; " +
                "isExternalStorageManager=$externalStorageManager"
        )

        var userDirectorySet = false
        try {
            userDirectorySet = setDolphinUserDirectory(context)
        } catch (t: Throwable) {
            Log.error(
                "[DirectoryInitialization] Failed to choose user directory " +
                    "(${t.javaClass.simpleName}: ${t.message}); trying fallback"
            )
        }

        if (!userDirectorySet) {
            try {
                userDirectorySet = setFallbackUserDirectory(context)
                if (userDirectorySet) {
                    Log.debug(
                        "[DirectoryInitialization] Using fallback user directory " +
                            "for this session: $userPath"
                    )
                }
            } catch (t: Throwable) {
                Log.error(
                    "[DirectoryInitialization] Fallback user directory failed " +
                        "(${t.javaClass.simpleName}: ${t.message})"
                )
            }
        }

        if (!userDirectorySet) {
            // Upstream behaviour when no user directory can be determined at
            // all (e.g. external storage not mounted): tell the user and exit.
            ContextCompat.getMainExecutor(context).execute {
                Toast.makeText(context, R.string.external_storage_not_mounted, Toast.LENGTH_LONG)
                    .show()
                exitProcess(1)
            }
            return
        }

        try {
            extractSysDirectory(context)
            NativeLibrary.Initialize()

            areDirectoriesAvailable = true

            checkThemeSettings(context)

            Log.debug("[DirectoryInitialization] Init completed; user directory: $userPath")
        } catch (t: Throwable) {
            Log.error(
                "[DirectoryInitialization] Init failed after the user directory " +
                    "was set (${t.javaClass.simpleName}: ${t.message}); continuing startup"
            )
        } finally {
            directoryState.postValue(DirectoryInitializationState.DOLPHIN_DIRECTORIES_INITIALIZED)
            Log.debug("[DirectoryInitialization] Posted DOLPHIN_DIRECTORIES_INITIALIZED")
        }

        // CryOfAbyssTEAM: the legacy -> shared copy runs only now, on its own
        // thread, so it can never stall the splash or the home screen.
        if (sharedDirectoryActive) {
            thread { migrateUserDirectoryToSharedStorage(context) }
        }
    }

    private fun getLegacyUserDirectoryPath(): File? {
        val externalPath = Environment.getExternalStorageDirectory() ?: return null
        return File(externalPath, "dolphin-emu")
    }

    private fun getSharedUserDirectoryPath(): File? {
        val externalPath = Environment.getExternalStorageDirectory() ?: return null
        return File(externalPath, "Dolphin-emu")
    }

    @JvmStatic
    fun getUserDirectoryPath(context: Context?): File? {
        if (context == null) {
            return null
        }

        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) {
            return null
        }

        // CryOfAbyssTEAM: with All Files Access granted, keep the user
        // directory in a "Dolphin-emu" folder at the root of shared storage,
        // where the user can actually open it (the app-specific directory
        // under Android/data is locked away from file managers). This is
        // evaluated on every cold start, so granting or revoking the access
        // takes effect on the next launch. All upstream branches below
        // remain as fallbacks.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            Environment.isExternalStorageManager()
        ) {
            return getSharedUserDirectoryPath()
        }

        usingLegacyUserDirectory =
            preferLegacyUserDirectory(context) && PermissionsHandler.hasWriteAccess(context)

        return if (usingLegacyUserDirectory) {
            getLegacyUserDirectoryPath()
        } else {
            context.getExternalFilesDir(null)
        }
    }

    private fun setDolphinUserDirectory(context: Context): Boolean {
        val path = getUserDirectoryPath(context) ?: return false

        // CryOfAbyssTEAM: when the shared "Dolphin-emu" branch was selected,
        // prove the folder is actually writable before trusting it (holding
        // All Files Access does not guarantee it on every ROM). If the probe
        // fails, use the app-specific directory for this session instead.
        var effectivePath = path
        sharedDirectoryActive = false
        val sharedPath = getSharedUserDirectoryPath()
        if (sharedPath != null && path.absolutePath == sharedPath.absolutePath) {
            if (probeSharedDirectoryWritable(path)) {
                sharedDirectoryActive = true
                Log.debug(
                    "[DirectoryInitialization] Shared user directory passed " +
                        "the write probe: ${path.absolutePath}"
                )
            } else {
                Log.error(
                    "[DirectoryInitialization] Shared user directory " +
                        "${path.absolutePath} is not writable; using the " +
                        "app-specific directory for this session"
                )
                effectivePath = context.getExternalFilesDir(null) ?: return false
            }
        }

        userPath = effectivePath.absolutePath

        Log.debug("[DirectoryInitialization] User Dir: $userPath")
        NativeLibrary.SetUserDirectory(userPath)

        var cacheDir = context.externalCacheDir
        if (cacheDir == null) {
            // In some custom ROMs getExternalCacheDir might return null for some reason. If that
            // is the case, fallback to getCacheDir which seems to work just fine.
            cacheDir = context.cacheDir ?: return false
        }

        Log.debug("[DirectoryInitialization] Cache Dir: ${cacheDir.path}")
        NativeLibrary.SetCacheDirectory(cacheDir.path)

        return true
    }

    /**
     * CryOfAbyssTEAM: last-resort user directory for this session — the
     * app-specific directory, set directly without any shared-storage
     * probing. Used when choosing the regular user directory failed, so a
     * broken optional feature can never brick startup.
     */
    private fun setFallbackUserDirectory(context: Context): Boolean {
        val fallbackDirectory = context.getExternalFilesDir(null) ?: return false

        sharedDirectoryActive = false
        userPath = fallbackDirectory.absolutePath

        Log.debug("[DirectoryInitialization] Fallback User Dir: $userPath")
        NativeLibrary.SetUserDirectory(userPath)

        var cacheDir = context.externalCacheDir
        if (cacheDir == null) {
            // Same custom-ROM fallback as in setDolphinUserDirectory.
            cacheDir = context.cacheDir ?: return false
        }

        Log.debug("[DirectoryInitialization] Cache Dir: ${cacheDir.path}")
        NativeLibrary.SetCacheDirectory(cacheDir.path)

        return true
    }

    /**
     * CryOfAbyssTEAM: makes sure [directory] exists and that a file can be
     * created and deleted inside it. Every failure is logged; nothing here
     * throws.
     */
    private fun probeSharedDirectoryWritable(directory: File): Boolean {
        try {
            if (!directory.exists()) {
                val created = directory.mkdirs()
                if (!created && !directory.exists()) {
                    Log.error(
                        "[DirectoryInitialization] Write probe: could not create " +
                            directory.absolutePath
                    )
                    return false
                }
            }
        } catch (e: Exception) {
            Log.error(
                "[DirectoryInitialization] Write probe: could not create " +
                    "${directory.absolutePath} (${e.javaClass.simpleName}: ${e.message})"
            )
            return false
        }

        val probeFile = File(directory, ".dolphin_write_probe")
        return try {
            FileOutputStream(probeFile).use { output -> output.write(0) }
            val written = probeFile.exists()
            if (!probeFile.delete()) {
                Log.error(
                    "[DirectoryInitialization] Write probe: could not delete " +
                        probeFile.absolutePath
                )
            }
            written
        } catch (e: Exception) {
            Log.error(
                "[DirectoryInitialization] Write probe failed in " +
                    "${directory.absolutePath} (${e.javaClass.simpleName}: ${e.message})"
            )
            false
        }
    }

    /**
     * CryOfAbyssTEAM: one-time copy of the existing user directory from the
     * app-specific directory (which the user cannot open) to the shared
     * "Dolphin-emu" folder, once the All Files Access branch of
     * [getUserDirectoryPath] is in effect. It runs on a background thread
     * AFTER initialization has completed, so the (potentially slow, FUSE)
     * copy can never stall startup; it is strictly best-effort. The old
     * copy is left untouched, and the copy only starts when the target has
     * no Dolphin config of its own yet.
     *
     * The copy is resumable: Config is copied first, and each completed
     * top-level subdirectory is recorded in preferences, so if the app is
     * closed mid-copy the next launch continues where it stopped instead of
     * starting over. Only when every entry has been copied is the done
     * preference set and the progress bookkeeping cleared. The Logs folder
     * is the one exception: it is recorded as completed without copying,
     * because the target's log file is this session's live log — replacing
     * it mid-session would corrupt the very log these breadcrumbs land in.
     * Copied config and saves take effect from the next launch.
     */
    private fun migrateUserDirectoryToSharedStorage(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            !Environment.isExternalStorageManager()
        ) {
            Log.debug("[DirectoryInitialization] Migration skipped: All Files Access not granted")
            return
        }

        val targetDirectory = getSharedUserDirectoryPath()
        if (targetDirectory == null) {
            Log.debug("[DirectoryInitialization] Migration skipped: shared directory unavailable")
            return
        }

        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        if (preferences.getBoolean(PREF_USER_DIR_COPIED_TO_SHARED, false)) {
            Log.debug("[DirectoryInitialization] Migration skipped: already completed")
            return
        }

        val completedDirs = preferences.getStringSet(
            PREF_USER_DIR_MIGRATION_COMPLETED_DIRS, emptySet()
        ) ?: emptySet()

        // A Dolphin.ini in the target only blocks the migration when it is
        // not our own half-finished copy: once progress has been recorded,
        // an existing Dolphin.ini is the Config folder we already copied,
        // and the remaining folders still need to follow.
        if (File(targetDirectory, "Config/Dolphin.ini").exists() && completedDirs.isEmpty()) {
            Log.debug(
                "[DirectoryInitialization] Migration skipped: target already " +
                    "has its own Config/Dolphin.ini"
            )
            return
        }

        val oldDirectory = context.getExternalFilesDir(null)
        if (oldDirectory == null) {
            Log.debug("[DirectoryInitialization] Migration skipped: no app-specific directory")
            return
        }

        val oldContents = try {
            oldDirectory.listFiles()
        } catch (e: Exception) {
            Log.error(
                "[DirectoryInitialization] Migration skipped: cannot list " +
                    "${oldDirectory.absolutePath} (${e.javaClass.simpleName}: ${e.message})"
            )
            return
        }
        if (oldContents.isNullOrEmpty()) {
            Log.debug("[DirectoryInitialization] Migration skipped: source directory is empty")
            return
        }

        Log.debug(
            "[DirectoryInitialization] Migration started: copying user directory from " +
                "${oldDirectory.absolutePath} to ${targetDirectory.absolutePath}; " +
                "already completed: $completedDirs"
        )

        val completed = completedDirs.toMutableSet()

        // Config goes first so settings land as early as possible; the rest
        // follow in name order to keep the sequence deterministic.
        val orderedContents = oldContents.sortedWith(
            compareBy({ if (it.name == "Config") 0 else 1 }, { it.name })
        )

        var allCompleted = true
        for (child in orderedContents) {
            if (child.name in completed) {
                continue
            }

            if (child.name == "Logs") {
                // See the comment above: never replace the live session log.
                completed.add(child.name)
                preferences.edit {
                    putStringSet(PREF_USER_DIR_MIGRATION_COMPLETED_DIRS, completed.toSet())
                }
                Log.debug("[DirectoryInitialization] Migration: Logs left in place (live log)")
                continue
            }

            if (copyDirectoryRecursively(child, File(targetDirectory, child.name))) {
                completed.add(child.name)
                preferences.edit {
                    putStringSet(PREF_USER_DIR_MIGRATION_COMPLETED_DIRS, completed.toSet())
                }
                Log.debug("[DirectoryInitialization] Migration: copied ${child.name}")
            } else {
                allCompleted = false
                Log.error(
                    "[DirectoryInitialization] Migration: ${child.name} did not " +
                        "copy completely; it will resume on the next launch"
                )
            }
        }

        if (allCompleted) {
            preferences.edit {
                putBoolean(PREF_USER_DIR_COPIED_TO_SHARED, true)
                remove(PREF_USER_DIR_MIGRATION_COMPLETED_DIRS)
            }
            Log.debug("[DirectoryInitialization] Migration completed")
        } else {
            Log.debug(
                "[DirectoryInitialization] Migration paused; completed so far: $completed"
            )
        }
    }

    /**
     * CryOfAbyssTEAM: recursive copy used by the migration. Returns true
     * only when the whole tree was copied. Every step is guarded
     * individually — a SecurityException from a listing or a stream must
     * degrade to "this entry resumes next launch", never crash or hang the
     * caller — and mkdirs() results are checked and logged instead of
     * being silently ignored.
     */
    private fun copyDirectoryRecursively(source: File, target: File): Boolean {
        if (source.isDirectory) {
            if (!target.exists()) {
                val created = try {
                    target.mkdirs()
                } catch (e: Exception) {
                    Log.error(
                        "[DirectoryInitialization] Failed to create " +
                            "${target.absolutePath} (${e.javaClass.simpleName}: ${e.message})"
                    )
                    return false
                }
                if (!created && !target.exists()) {
                    Log.error(
                        "[DirectoryInitialization] Failed to create " +
                            target.absolutePath
                    )
                    return false
                }
            }

            val children = try {
                source.listFiles()
            } catch (e: Exception) {
                Log.error(
                    "[DirectoryInitialization] Failed to list " +
                        "${source.absolutePath} (${e.javaClass.simpleName}: ${e.message})"
                )
                return false
            } ?: return false

            var allCopied = true
            for (child in children) {
                if (!copyDirectoryRecursively(child, File(target, child.name))) {
                    allCopied = false
                }
            }
            return allCopied
        }

        return try {
            source.inputStream().use { input ->
                FileOutputStream(target).use { output ->
                    copyFile(input, output)
                }
            }
            true
        } catch (e: Exception) {
            Log.error(
                "[DirectoryInitialization] Failed to copy " +
                    "${source.absolutePath} (${e.javaClass.simpleName}: ${e.message})"
            )
            false
        }
    }

    /**
     * CryOfAbyssTEAM: whether the one-time All Files Access prompt should be
     * shown. The prompt explains that granting the access lets this build
     * keep its data folder in "Dolphin-emu" on shared storage, where the
     * user can open it, instead of the locked-away app directory. It is
     * shown at most once (until answered), never when the access is already
     * granted, and never on TV.
     */
    @JvmStatic
    fun shouldPromptForSharedStorageAccess(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return false
        }

        if (Environment.isExternalStorageManager()) {
            return false
        }

        if (TvUtil.isLeanback(context)) {
            return false
        }

        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        return !preferences.getBoolean(PREF_SHARED_STORAGE_PROMPT_DISMISSED, false)
    }

    @JvmStatic
    fun dismissSharedStoragePrompt(context: Context) {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        preferences.edit {
            putBoolean(PREF_SHARED_STORAGE_PROMPT_DISMISSED, true)
        }
    }

    private fun extractSysDirectory(context: Context) {
        val sysDirectory = File(context.filesDir, "Sys")

        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        val revision = NativeLibrary.GetGitRevision()
        if (preferences.getString("sysDirectoryVersion", "") != revision) {
            // There is no extracted Sys directory, or there is a Sys directory from another
            // version of Dolphin that might contain outdated files. Let's (re-)extract Sys.
            deleteDirectoryRecursively(sysDirectory)
            copyAssetFolder("Sys", sysDirectory, context)

            preferences.edit {
                putString("sysDirectoryVersion", revision)
            }
        }

        // Let the native code know where the Sys directory is.
        SetSysDirectory(sysDirectory.path)

        val driverDirectory = File(context.filesDir, "GPUDrivers")
        driverDirectory.mkdirs()
        val driverExtractedDir = File(driverDirectory, "Extracted")
        driverExtractedDir.mkdirs()
        val driverTmpDir = File(driverDirectory, "Tmp")
        driverTmpDir.mkdirs()
        val driverFileRedirectDir = File(driverDirectory, "FileRedirect")
        driverFileRedirectDir.mkdirs()

        SetGpuDriverDirectories(driverDirectory.path, context.applicationInfo.nativeLibraryDir)
        driverPath = driverExtractedDir.absolutePath
    }

    private fun deleteDirectoryRecursively(file: File) {
        if (file.isDirectory) {
            val files = file.listFiles() ?: return
            for (child in files) {
                deleteDirectoryRecursively(child)
            }
        }

        if (!file.delete()) {
            Log.error("[DirectoryInitialization] Failed to delete ${file.absolutePath}")
        }
    }

    @JvmStatic
    fun shouldStart(context: Context): Boolean {
        return getDolphinDirectoriesState().value == DirectoryInitializationState.NOT_YET_INITIALIZED && !isWaitingForWriteAccess(
            context
        )
    }

    @JvmStatic
    fun areDolphinDirectoriesReady(): Boolean {
        return directoryState.value == DirectoryInitializationState.DOLPHIN_DIRECTORIES_INITIALIZED
    }

    @JvmStatic
    fun getDolphinDirectoriesState(): LiveData<DirectoryInitializationState> {
        return directoryState
    }

    @JvmStatic
    fun getUserDirectory(): String {
        if (!areDirectoriesAvailable) {
            throw IllegalStateException(
                "DirectoryInitialization must run before accessing the user directory!"
            )
        }

        return userPath
    }

    @JvmStatic
    fun getExtractedDriverDirectory(): String {
        if (!areDirectoriesAvailable) {
            throw IllegalStateException(
                "DirectoryInitialization must run before accessing the driver directory!"
            )
        }

        return driverPath
    }

    @JvmStatic
    fun getGameListCache(): File {
        return File(NativeLibrary.GetCacheDirectory(), "gamelist.cache")
    }

    private fun copyAsset(asset: String, output: File, context: Context) {
        Log.verbose("[DirectoryInitialization] Copying File $asset to $output")

        try {
            context.assets.open(asset).use { input ->
                FileOutputStream(output).use { outputStream ->
                    copyFile(input, outputStream)
                }
            }
        } catch (e: IOException) {
            Log.error("[DirectoryInitialization] Failed to copy asset file: $asset${e.message}")
        }
    }

    private fun copyAssetFolder(assetFolder: String, outputFolder: File, context: Context) {
        Log.verbose("[DirectoryInitialization] Copying Folder $assetFolder to $outputFolder")

        try {
            val assetList = context.assets.list(assetFolder) ?: return

            var createdFolder = false
            for (file in assetList) {
                if (!createdFolder) {
                    if (!outputFolder.mkdir()) {
                        Log.error(
                            "[DirectoryInitialization] Failed to create folder " + outputFolder.absolutePath
                        )
                    }
                    createdFolder = true
                }

                val childAsset = assetFolder + File.separator + file
                val childOutput = File(outputFolder, file)
                copyAssetFolder(childAsset, childOutput, context)
                copyAsset(childAsset, childOutput, context)
            }
        } catch (e: IOException) {
            Log.error(
                "[DirectoryInitialization] Failed to copy asset folder: $assetFolder${e.message}"
            )
        }
    }

    @Throws(IOException::class)
    private fun copyFile(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(1024)
        var read: Int

        while (input.read(buffer).also { read = it } != -1) {
            output.write(buffer, 0, read)
        }
    }

    @JvmStatic
    fun preferOldFolderPicker(context: Context): Boolean {
        // As of January 2021, ACTION_OPEN_DOCUMENT_TREE seems to be broken on the Nvidia Shield TV
        // (the activity can't be navigated correctly with a gamepad). We can use the old folder
        // picker for the time being - Android 11 hasn't been released for this device. We have an
        // explicit check for Android 11 below in hopes that Nvidia will fix this before releasing
        // Android 11.
        //
        // No Android TV device other than the Nvidia Shield TV is known to have an implementation
        // of ACTION_OPEN_DOCUMENT or ACTION_OPEN_DOCUMENT_TREE that even launches, but
        // "fortunately", no Android TV device other than the Shield TV is known to be able to run
        // Dolphin (either due to the 64-bit requirement or due to the GLES 3.0 requirement), so
        // we can ignore this problem.
        //
        // All phones which are running a compatible version of Android support ACTION_OPEN_DOCUMENT
        // and ACTION_OPEN_DOCUMENT_TREE, as this is required by the mobile Android CTS (unlike
        // Android TV).

        return Build.VERSION.SDK_INT < Build.VERSION_CODES.R && PermissionsHandler.isExternalStorageLegacy() && TvUtil.isLeanback(
            context
        )
    }

    private fun isExternalFilesDirEmpty(context: Context): Boolean {
        val dir =
            context.getExternalFilesDir(null) ?: return false // External storage not available
        val contents = dir.listFiles()
        return contents == null || contents.isEmpty()
    }

    private fun legacyUserDirectoryExists(): Boolean {
        return try {
            getLegacyUserDirectoryPath()?.exists() == true
        } catch (_: SecurityException) {
            // Most likely we don't have permission to read external storage.
            // Return true so that external storage permissions will be requested.
            //
            // Strangely, we don't seem to trigger this case in practice, even with no
            // permissions... But this only makes things more convenient for users, so no harm
            // done.
            true
        }
    }

    private fun preferLegacyUserDirectory(context: Context): Boolean {
        return PermissionsHandler.isExternalStorageLegacy() && !PermissionsHandler.isWritePermissionDenied() && isExternalFilesDirEmpty(
            context
        ) && legacyUserDirectoryExists()
    }

    @JvmStatic
    fun isUsingLegacyUserDirectory(): Boolean {
        return usingLegacyUserDirectory
    }

    @JvmStatic
    fun isWaitingForWriteAccess(context: Context): Boolean {
        // This first check is only for performance, not correctness
        if (directoryState.value != DirectoryInitializationState.NOT_YET_INITIALIZED) {
            return false
        }

        return preferLegacyUserDirectory(context) && !PermissionsHandler.hasWriteAccess(context)
    }

    private fun checkThemeSettings(context: Context) {
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        if (IntSetting.MAIN_INTERFACE_THEME.int != preferences.getInt(
                ThemeHelper.CURRENT_THEME, ThemeHelper.DEFAULT
            )
        ) {
            preferences.edit {
                putInt(ThemeHelper.CURRENT_THEME, IntSetting.MAIN_INTERFACE_THEME.int)
            }
        }

        if (IntSetting.MAIN_INTERFACE_THEME_MODE.int != preferences.getInt(
                ThemeHelper.CURRENT_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            )
        ) {
            preferences.edit {
                putInt(ThemeHelper.CURRENT_THEME_MODE, IntSetting.MAIN_INTERFACE_THEME_MODE.int)
            }
        }

        if (BooleanSetting.MAIN_USE_BLACK_BACKGROUNDS.boolean != preferences.getBoolean(
                ThemeHelper.USE_BLACK_BACKGROUNDS, false
            )
        ) {
            preferences.edit {
                putBoolean(
                    ThemeHelper.USE_BLACK_BACKGROUNDS,
                    BooleanSetting.MAIN_USE_BLACK_BACKGROUNDS.boolean
                )
            }
        }
    }

    @Suppress("FunctionName")
    @JvmStatic
    private external fun SetSysDirectory(path: String)

    @Suppress("FunctionName")
    @JvmStatic
    private external fun SetGpuDriverDirectories(path: String, libPath: String)
}
