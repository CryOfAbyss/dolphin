// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.dialogs

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.widget.Toast
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.dolphinemu.dolphinemu.DolphinApplication
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.activities.ConvertActivity
import org.dolphinemu.dolphinemu.databinding.DialogGamePropertiesBinding
import org.dolphinemu.dolphinemu.databinding.ListItemGamePropertyBinding
import org.dolphinemu.dolphinemu.features.cheats.ui.CheatsActivity
import org.dolphinemu.dolphinemu.features.riivolution.ui.RiivolutionBootActivity
import org.dolphinemu.dolphinemu.features.settings.model.Settings
import org.dolphinemu.dolphinemu.features.settings.model.StringSetting
import org.dolphinemu.dolphinemu.features.settings.ui.MenuTag
import org.dolphinemu.dolphinemu.features.settings.ui.SettingsActivity
import org.dolphinemu.dolphinemu.model.GameFile
import org.dolphinemu.dolphinemu.ui.main.MainPresenter
import org.dolphinemu.dolphinemu.ui.platform.Platform
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import org.dolphinemu.dolphinemu.utils.KeyButtonEffect
import org.dolphinemu.dolphinemu.utils.Log
import java.io.File

class GamePropertiesDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val path = requireArguments().getString(ARG_PATH)!!
        val gameId = requireArguments().getString(ARG_GAME_ID)!!
        val gameTdbId = requireArguments().getString(ARG_GAMETDB_ID)!!
        val revision = requireArguments().getInt(ARG_REVISION)
        val discNumber = requireArguments().getInt(ARG_DISC_NUMBER)
        val platform = requireArguments().getInt(ARG_PLATFORM)
        val shouldAllowConversion = requireArguments().getBoolean(ARG_SHOULD_ALLOW_CONVERSION)

        val isDisc =
            platform == Platform.GAMECUBE.toInt() || platform == Platform.TRIFORCE.toInt() || platform == Platform.WII.toInt()
        val isWii = platform == Platform.WII.toInt() || platform == Platform.WIIWARE.toInt()

        // CryOfAbyssTEAM: the entries are collected exactly as before
        // (same order, same conditions, same actions), but they are no
        // longer handed to the stock Material items list — that list
        // rendered as bare text rows stretched across a near-black
        // dynamic-color panel (user screenshot, run 30). They are now
        // inflated as text-only entries with the press-glow feedback
        // (KeyButtonEffect) inside a self-painted navy panel whose
        // entry list scrolls (dialog_game_properties.xml).
        val items = ArrayList<Pair<String, () -> Unit>>()

        fun addItem(stringId: Int, action: () -> Unit) {
            items.add(requireContext().getString(stringId) to action)
        }

        addItem(R.string.properties_details) {
            GameDetailsDialog.newInstance(path)
                .show(requireActivity().supportFragmentManager, "game_details")
        }

        if (isDisc) {
            addItem(R.string.properties_start_with_riivolution) {
                RiivolutionBootActivity.launch(requireContext(), path, gameId, revision, discNumber)
            }

            addItem(R.string.properties_set_default_iso) {
                Settings().use { settings ->
                    settings.loadSettings()
                    StringSetting.MAIN_DEFAULT_ISO.setString(settings, path)
                    settings.saveSettings()
                }
            }
        }

        if (shouldAllowConversion) {
            addItem(R.string.properties_convert) {
                ConvertActivity.launch(requireContext(), path)
            }
        }

        if (isDisc && isWii) {
            addItem(R.string.properties_system_update) {
                MainPresenter.launchDiscUpdate(path, requireActivity())
            }
        }

        addItem(R.string.properties_edit_game_settings) {
            SettingsActivity.launch(requireContext(), MenuTag.SETTINGS, gameId, revision, isWii)
        }

        addItem(R.string.properties_edit_cheats) {
            CheatsActivity.launch(requireContext(), gameId, gameTdbId, revision, isWii)
        }

        addItem(R.string.properties_clear_game_settings) {
            clearGameSettingsWithConfirmation(gameId)
        }

        val binding = DialogGamePropertiesBinding.inflate(layoutInflater)
        binding.textPropertiesTitle.text = requireContext().getString(
            R.string.preferences_game_properties_with_game_id, gameId
        )
        for ((label, action) in items) {
            val button = ListItemGamePropertyBinding.inflate(
                layoutInflater, binding.itemsContainer, true
            ).root
            button.text = label
            KeyButtonEffect.applyToButton(button)
            button.setOnClickListener {
                action()
                dismiss()
            }
        }

        return MaterialAlertDialogBuilder(requireContext()).setView(binding.root).create()
    }

    override fun onStart() {
        super.onStart()

        // CryOfAbyssTEAM: same pattern as the About sheet — the stock
        // Material container behind the content is made transparent;
        // the content paints the flat navy surface itself
        // (bg_dialog_surface), edge to edge including the corners.
        dialog?.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }

    private fun clearGameSettingsWithConfirmation(gameId: String) {
        MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.properties_clear_game_settings)
            .setMessage(R.string.properties_clear_game_settings_confirmation)
            .setPositiveButton(R.string.yes) { _, _ -> clearGameSettings(gameId) }
            .setNegativeButton(R.string.no, null).show()
    }

    private fun clearGameSettings(gameId: String) {
        val context: Context = DolphinApplication.getAppContext()
        val gameSettingsPath =
            DirectoryInitialization.getUserDirectory() + "/GameSettings/$gameId.ini"
        val gameProfilesPath = DirectoryInitialization.getUserDirectory() + "/Config/Profiles/"
        val gameSettingsFile = File(gameSettingsPath)
        val gameProfilesDirectory = File(gameProfilesPath)
        val hadGameProfiles = recursivelyDeleteGameProfiles(gameProfilesDirectory, gameId)

        if (gameSettingsFile.exists() || hadGameProfiles) {
            if (gameSettingsFile.delete() || hadGameProfiles) {
                Toast.makeText(
                    context,
                    context.resources.getString(R.string.properties_clear_success, gameId),
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(
                    context,
                    context.resources.getString(R.string.properties_clear_failure, gameId),
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            Toast.makeText(context, R.string.properties_clear_missing, Toast.LENGTH_SHORT).show()
        }
    }

    private fun recursivelyDeleteGameProfiles(file: File, gameId: String): Boolean {
        var hadGameProfiles = false

        if (file.isDirectory) {
            val files = file.listFiles() ?: return false

            for (child in files) {
                if (child.name.startsWith(gameId) && child.isFile) {
                    if (!child.delete()) {
                        Log.error("[GamePropertiesDialog] Failed to delete ${child.absolutePath}")
                    }
                    hadGameProfiles = true
                }
                hadGameProfiles = hadGameProfiles or recursivelyDeleteGameProfiles(child, gameId)
            }
        }
        return hadGameProfiles
    }

    companion object {
        const val TAG = "GamePropertiesDialog"
        private const val ARG_PATH = "path"
        private const val ARG_GAME_ID = "game_id"
        private const val ARG_GAMETDB_ID = "gametdb_id"
        const val ARG_REVISION = "revision"
        const val ARG_DISC_NUMBER = "disc_number"
        private const val ARG_PLATFORM = "platform"
        private const val ARG_SHOULD_ALLOW_CONVERSION = "should_allow_conversion"

        @JvmStatic
        fun newInstance(gameFile: GameFile?): GamePropertiesDialog {
            val fragment = GamePropertiesDialog()
            val nonNullGameFile = gameFile!!

            val arguments = Bundle()
            arguments.putString(ARG_PATH, nonNullGameFile.getPath())
            arguments.putString(ARG_GAME_ID, nonNullGameFile.getGameId())
            arguments.putString(ARG_GAMETDB_ID, nonNullGameFile.getGameTdbId())
            arguments.putInt(ARG_REVISION, nonNullGameFile.getRevision())
            arguments.putInt(ARG_DISC_NUMBER, nonNullGameFile.getDiscNumber())
            arguments.putInt(ARG_PLATFORM, nonNullGameFile.getPlatform())
            arguments.putBoolean(
                ARG_SHOULD_ALLOW_CONVERSION, nonNullGameFile.shouldAllowConversion()
            )
            fragment.arguments = arguments

            return fragment
        }
    }
}
