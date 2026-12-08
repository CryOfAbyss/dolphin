// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import android.content.Context
import android.net.Uri
import android.os.Build
import coil.ImageLoader
import coil.decode.GifDecoder
import coil.decode.ImageDecoderDecoder

/**
 * CryOfAbyssTEAM: state for the XMB home Background setting
 * (Pengaturan -> Background). The choice lives in the same
 * SharedPreferences file as the rest of the XMB home state
 * (MainActivity's "xmb_home"), so all HOME persistence stays in
 * one place.
 *
 * Modes: Default (the PPSSPP-style waves drawn in code by
 * XmbWaveView -- no picture is loaded at all) or Kustom (the user's
 * own image/GIF, picked with the system document picker and held
 * through a persistable URI permission, loaded into the ImageView
 * over the waves). The display mode (Penuhi Layar / Pas di Layar /
 * Regangkan) only applies to Kustom.
 */
object XmbBackground {
    const val MODE_DEFAULT = 0
    const val MODE_CUSTOM = 1

    const val DISPLAY_FILL = 0
    const val DISPLAY_FIT = 1
    const val DISPLAY_STRETCH = 2

    private const val PREFS_XMB = "xmb_home"
    private const val KEY_BG_MODE = "bg_mode"
    private const val KEY_BG_URI = "bg_uri"
    private const val KEY_BG_DISPLAY = "bg_display"

    fun mode(context: Context): Int =
        prefs(context).getInt(KEY_BG_MODE, MODE_DEFAULT)

    fun setMode(context: Context, mode: Int) {
        prefs(context).edit().putInt(KEY_BG_MODE, mode).apply()
    }

    fun customUri(context: Context): Uri? =
        prefs(context).getString(KEY_BG_URI, null)?.let { Uri.parse(it) }

    fun setCustomUri(context: Context, uri: Uri) {
        prefs(context).edit().putString(KEY_BG_URI, uri.toString()).apply()
    }

    fun displayMode(context: Context): Int =
        prefs(context).getInt(KEY_BG_DISPLAY, DISPLAY_FILL)

    fun setDisplayMode(context: Context, displayMode: Int) {
        prefs(context).edit().putInt(KEY_BG_DISPLAY, displayMode).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_XMB, Context.MODE_PRIVATE)

    @Volatile
    private var loader: ImageLoader? = null

    /**
     * ImageLoader with an animated-image decoder, used for the
     * Kustom background only. The stock Coil setup only decodes
     * static images, so this loader adds ImageDecoderDecoder
     * (API 28+, handles animated GIF and animated WebP) or
     * GifDecoder below that. Built once and shared by MainActivity
     * and BackgroundActivity.
     */
    fun imageLoader(context: Context): ImageLoader {
        return loader ?: synchronized(this) {
            loader ?: ImageLoader.Builder(context.applicationContext)
                .components {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        add(ImageDecoderDecoder.Factory())
                    } else {
                        add(GifDecoder.Factory())
                    }
                }
                .build()
                .also { loader = it }
        }
    }
}
