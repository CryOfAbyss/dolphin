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

class DolphinApplication : Application() {
    private val activityTracker = ActivityTracker()

    override fun onCreate() {
        super.onCreate()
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
