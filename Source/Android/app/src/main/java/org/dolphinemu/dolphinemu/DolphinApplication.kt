// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.annotation.RequiresApi
import org.dolphinemu.dolphinemu.utils.ActivityTracker
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import org.dolphinemu.dolphinemu.utils.GCAdapter
import org.dolphinemu.dolphinemu.utils.WiimoteAdapter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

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

        reportPreviousExit()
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

    /**
     * CryOfAbyssTEAM: record how the previous process died in the log.
     *
     * The handler above only sees Java/Kotlin crashes. A native crash
     * kills the process before any Java code can react, so it used to
     * leave no trace in dolphin.log at all. Since API 30, Android itself
     * records process exits (see
     * [ActivityManager.getHistoricalProcessExitReasons]); on startup we
     * copy the newest not-yet-reported exit -- reason, description,
     * timestamp, pid, and the trace stream when Android has one -- into
     * the same <user directory>/Logs/dolphin.log. A timestamp kept in
     * SharedPreferences makes sure each exit is reported exactly once.
     * The work runs on a background thread and can never break startup.
     */
    private fun reportPreviousExit() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return
        }
        thread(name = "PreviousExitReporter") {
            try {
                appendPreviousExitToLog()
            } catch (ignored: Throwable) {
                // Exit reporting must never disturb startup.
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun appendPreviousExitToLog() {
        val context = applicationContext
        val activityManager =
            context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val latestExit = activityManager
            .getHistoricalProcessExitReasons(context.packageName, 0, 0)
            .maxByOrNull { it.timestamp } ?: return

        val preferences =
            context.getSharedPreferences(EXIT_REPORT_PREFERENCE_FILE, Context.MODE_PRIVATE)
        if (latestExit.timestamp <= preferences.getLong(EXIT_REPORT_LAST_TIMESTAMP_KEY, 0L)) {
            return
        }
        // Stamp the exit before writing, so a failure below can never
        // cause the same exit to be reported twice.
        preferences.edit()
            .putLong(EXIT_REPORT_LAST_TIMESTAMP_KEY, latestExit.timestamp)
            .apply()

        // Resolve the user directory exactly like the crash handler
        // above does, with the same fallbacks.
        val userDirectory = try {
            DirectoryInitialization.getUserDirectoryPath(context)
        } catch (ignored: Throwable) {
            null
        } ?: context.getExternalFilesDir(null) ?: context.filesDir

        val logFile = File(File(userDirectory, "Logs"), "dolphin.log")
        logFile.parentFile?.mkdirs()

        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val reportedAt = dateFormat.format(Date())
        val exitedAt = dateFormat.format(Date(latestExit.timestamp))
        val trace = readExitTrace(latestExit)

        FileOutputStream(logFile, true).bufferedWriter().use { writer ->
            writer.write("\n")
            writer.write("============================================================\n")
            writer.write("=== PREVIOUS EXIT (reported at startup $reportedAt) ===\n")
            writer.write(
                "=== Reason: ${exitReasonName(latestExit.reason)} (${latestExit.reason}) ===\n"
            )
            writer.write("=== Description: ${latestExit.description ?: "(none)"} ===\n")
            writer.write("=== Exited: $exitedAt ===\n")
            writer.write("=== PID: ${latestExit.pid} | Process: ${latestExit.processName} ===\n")
            writer.write("============================================================\n")
            if (trace != null) {
                writer.write(trace)
                writer.write("\n")
            }
            writer.flush()
        }
    }

    /**
     * Reads the trace Android recorded for an exit (a Java crash trace or
     * an ANR trace), capped so a huge trace cannot flood the log. Native
     * crashes have no trace stream on Android, so this returns null for
     * them and the reason/description lines above are all that can be
     * recorded.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun readExitTrace(exitInfo: ApplicationExitInfo): String? {
        val stream = try {
            exitInfo.traceInputStream
        } catch (ignored: Throwable) {
            null
        } ?: return null

        val output = ByteArrayOutputStream()
        var truncated = false
        stream.use { input ->
            val chunk = ByteArray(8192)
            var remaining = MAX_EXIT_TRACE_BYTES
            while (remaining > 0) {
                val read = input.read(chunk, 0, minOf(chunk.size, remaining))
                if (read < 0) {
                    break
                }
                output.write(chunk, 0, read)
                remaining -= read
            }
            truncated = remaining == 0 && input.read() >= 0
        }
        if (truncated) {
            val note = "\n=== (trace truncated at $MAX_EXIT_TRACE_BYTES bytes) ===\n"
            output.write(note.toByteArray(Charsets.UTF_8))
        }
        return String(output.toByteArray(), Charsets.UTF_8).takeIf { it.isNotBlank() }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun exitReasonName(reason: Int): String {
        return when (reason) {
            ApplicationExitInfo.REASON_EXIT_SELF -> "REASON_EXIT_SELF"
            ApplicationExitInfo.REASON_SIGNALED -> "REASON_SIGNALED"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "REASON_LOW_MEMORY"
            ApplicationExitInfo.REASON_CRASH -> "REASON_CRASH"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "REASON_CRASH_NATIVE"
            ApplicationExitInfo.REASON_ANR -> "REASON_ANR"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "REASON_INITIALIZATION_FAILURE"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "REASON_PERMISSION_CHANGE"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "REASON_EXCESSIVE_RESOURCE_USAGE"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "REASON_USER_REQUESTED"
            ApplicationExitInfo.REASON_USER_STOPPED -> "REASON_USER_STOPPED"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "REASON_DEPENDENCY_DIED"
            ApplicationExitInfo.REASON_OTHER -> "REASON_OTHER"
            else -> "REASON_UNKNOWN"
        }
    }

    companion object {
        // CryOfAbyssTEAM: previous-exit reporting (see reportPreviousExit).
        private const val EXIT_REPORT_PREFERENCE_FILE = "CryOfAbyssExitReport"
        private const val EXIT_REPORT_LAST_TIMESTAMP_KEY = "lastReportedExitTimestamp"
        private const val MAX_EXIT_TRACE_BYTES = 64 * 1024

        @JvmStatic
        lateinit var instance: DolphinApplication
            private set

        @JvmStatic
        fun getAppContext(): Context = instance.applicationContext

        @JvmStatic
        fun getAppActivity(): Activity? = instance.activityTracker.currentActivity
    }
}
