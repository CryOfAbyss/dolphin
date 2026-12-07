// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu

import android.app.Activity
import android.app.Application
import android.content.Context
import android.hardware.usb.UsbManager
import org.dolphinemu.dolphinemu.utils.ActivityTracker
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import org.dolphinemu.dolphinemu.utils.GCAdapter
import org.dolphinemu.dolphinemu.utils.WiimoteAdapter
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DolphinApplication : Application() {
    private val activityTracker = ActivityTracker()

    override fun onCreate() {
        super.onCreate()
        installCrashLogHandler()
        instance = this
        registerActivityLifecycleCallbacks(activityTracker)
        System.loadLibrary("main")

        val usbManager = getSystemService(USB_SERVICE) as UsbManager
        GCAdapter.manager = usbManager
        WiimoteAdapter.manager = usbManager

        // CryOfAbyssTEAM: on phones, while the one-time All Files Access
        // prompt is still unanswered, hold off initialization here too --
        // start() is one-shot, so starting now (before the user can grant)
        // would pin the app to the fallback directory for the whole
        // process lifetime. MainActivity.onResume starts initialization
        // once the prompt no longer applies. TV and pre-R devices never
        // prompt, so their behaviour is unchanged.
        if (DirectoryInitialization.shouldStart(applicationContext) &&
            !DirectoryInitialization.shouldPromptForSharedStorageAccess(applicationContext)
        ) {
            DirectoryInitialization.start(applicationContext)
        }
    }

    /**
     * CryOfAbyssTEAM: record Java/Kotlin crashes in the log the user reads.
     *
     * dolphin.log belongs to the native core's log manager, so an uncaught
     * exception on the Java side used to leave no trace in it: the trace
     * went to logcat only and the app just force-closed. This handler
     * appends a crash banner (timestamp, thread name) plus the full stack
     * trace to <user directory>/Logs/dolphin.log, then delegates to the
     * previous default handler so Android's normal crash behaviour (the
     * system crash dialog and exit info) is preserved.
     */
    private fun installCrashLogHandler() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                appendCrashToLog(thread, throwable)
            } catch (ignored: Throwable) {
                // The crash handler itself must never throw.
            } finally {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun appendCrashToLog(thread: Thread, throwable: Throwable) {
        val context = applicationContext

        // Resolve the user directory exactly like the app itself does. The
        // crash can happen before DirectoryInitialization has run (or while
        // it is still waiting for the storage prompt), so fall back to the
        // app-specific directories when no user path resolves.
        val userDirectory = try {
            DirectoryInitialization.getUserDirectoryPath(context)
        } catch (ignored: Throwable) {
            null
        } ?: context.getExternalFilesDir(null) ?: context.filesDir

        val logFile = File(File(userDirectory, "Logs"), "dolphin.log")
        logFile.parentFile?.mkdirs()

        val trace = StringWriter()
        throwable.printStackTrace(PrintWriter(trace))
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

        // Synchronous append with flush + close: the process is about to
        // die, so nothing may be left sitting in a buffer.
        FileOutputStream(logFile, true).bufferedWriter().use { writer ->
            writer.write("\n")
            writer.write("============================================================\n")
            writer.write("=== CRASH (Java/Kotlin) $timestamp ===\n")
            writer.write("=== Thread: ${thread.name} ===\n")
            writer.write("============================================================\n")
            writer.write(trace.toString())
            writer.write("\n")
            writer.flush()
        }
    }

    companion object {
        @JvmStatic
        lateinit var instance: DolphinApplication
            private set

        @JvmStatic
        fun getAppContext(): Context = instance.applicationContext

        @JvmStatic
        fun getAppActivity(): Activity? = instance.activityTracker.currentActivity
    }
}
