// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.databinding.ActivityBackgroundBinding
import org.dolphinemu.dolphinemu.utils.ThemeHelper

/**
 * CryOfAbyssTEAM: the Background settings screen behind the XMB
 * Pengaturan -> Background entry. Pure presentation over
 * [XmbBackground]: choose Default (the bundled navy waves
 * recording) or Kustom (the user's own image/GIF), and how a
 * custom image fills the screen. MainActivity re-reads the choice
 * in onResume, so changes apply as soon as the user comes back.
 */
class BackgroundActivity : AppCompatActivity() {
    private lateinit var binding: ActivityBackgroundBinding

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (ignored: SecurityException) {
                    // Some providers do not grant persistable permissions;
                    // the URI is still stored and MainActivity falls back
                    // to the Default recording if it becomes unreadable.
                }
                XmbBackground.setCustomUri(this, uri)
                XmbBackground.setMode(this, XmbBackground.MODE_CUSTOM)
                refreshUi()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.setTheme(this)

        super.onCreate(savedInstanceState)

        binding = ActivityBackgroundBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.rowDefault.setOnClickListener {
            XmbBackground.setMode(this, XmbBackground.MODE_DEFAULT)
            refreshUi()
        }
        binding.rowCustom.setOnClickListener {
            if (XmbBackground.customUri(this) == null) {
                pickImage.launch(arrayOf("image/*"))
            } else {
                XmbBackground.setMode(this, XmbBackground.MODE_CUSTOM)
                refreshUi()
            }
        }
        binding.buttonPick.setOnClickListener {
            pickImage.launch(arrayOf("image/*"))
        }

        binding.rowFill.setOnClickListener {
            XmbBackground.setDisplayMode(this, XmbBackground.DISPLAY_FILL)
            refreshUi()
        }
        binding.rowFit.setOnClickListener {
            XmbBackground.setDisplayMode(this, XmbBackground.DISPLAY_FIT)
            refreshUi()
        }
        binding.rowStretch.setOnClickListener {
            XmbBackground.setDisplayMode(this, XmbBackground.DISPLAY_STRETCH)
            refreshUi()
        }

        refreshUi()
    }

    override fun onResume() {
        ThemeHelper.setCorrectTheme(this)
        super.onResume()
        refreshUi()
    }

    private fun refreshUi() {
        val mode = XmbBackground.mode(this)
        binding.radioDefault.isChecked = mode == XmbBackground.MODE_DEFAULT
        binding.radioCustom.isChecked = mode == XmbBackground.MODE_CUSTOM

        val uri = XmbBackground.customUri(this)
        binding.textCustomFile.text =
            if (uri != null) {
                displayName(uri) ?: uri.lastPathSegment ?: uri.toString()
            } else {
                getString(R.string.xmb_background_no_file)
            }
        binding.buttonPick.visibility = View.VISIBLE

        val display = XmbBackground.displayMode(this)
        binding.radioFill.isChecked = display == XmbBackground.DISPLAY_FILL
        binding.radioFit.isChecked = display == XmbBackground.DISPLAY_FIT
        binding.radioStretch.isChecked = display == XmbBackground.DISPLAY_STRETCH
    }

    private fun displayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
        } catch (ignored: Exception) {
            null
        }
    }
}
