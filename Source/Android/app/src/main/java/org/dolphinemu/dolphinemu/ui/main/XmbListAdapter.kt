// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.provider.DocumentsContract
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.activities.EmulationActivity
import org.dolphinemu.dolphinemu.databinding.ItemXmbEmptyBinding
import org.dolphinemu.dolphinemu.databinding.ItemXmbEntryBinding
import org.dolphinemu.dolphinemu.databinding.ItemXmbGameBinding
import org.dolphinemu.dolphinemu.dialogs.GamePropertiesDialog
import org.dolphinemu.dolphinemu.model.GameFile
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import org.dolphinemu.dolphinemu.ui.platform.Platform
import org.dolphinemu.dolphinemu.utils.CoilUtils
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * CryOfAbyssTEAM: rows of the XMB home list. Game rows behave exactly
 * like the old grid's GameAdapter (tap launches, including second-disc
 * paths; long-press opens GamePropertiesDialog; covers load through
 * CoilUtils with a null holder), entry rows run an action, and the
 * currently selected entry row is highlighted with the flat theme
 * surface colour (#16294A) — no glass, no elevation tricks.
 *
 * Game rows follow the PS3 XMB (user-approved design 2026-12-08): no
 * panel at all — cover and text sit directly on the HOME wave
 * background, the line under the title shows the date and time the
 * game file arrived on the device instead of the company, and the
 * only boxed element is the platform tag at the right end. The
 * selected game row is marked by a tight glow on its text only.
 */
sealed class XmbRow {
    class Game(val gameFile: GameFile) : XmbRow()

    class Entry(
        @DrawableRes val iconRes: Int,
        val title: String,
        val subtitle: String? = null,
        val onClick: (() -> Unit)? = null
    ) : XmbRow()

    class Empty(val message: String) : XmbRow()
}

class XmbListAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private var rows: List<XmbRow> = emptyList()
    private var selectedPosition = 0

    @SuppressLint("NotifyDataSetChanged")
    fun swapRows(newRows: List<XmbRow>) {
        rows = newRows
        selectedPosition = 0
        notifyDataSetChanged()
    }

    fun refetchMetadata() {
        notifyItemRangeChanged(0, itemCount)
    }

    private fun setSelected(position: Int) {
        if (position == selectedPosition || position !in rows.indices) {
            return
        }
        val old = selectedPosition
        selectedPosition = position
        notifyItemChanged(old)
        notifyItemChanged(position)
    }

    // XMB-style: while the list scrolls, the selection (and with it the
    // text glow) follows the first fully visible row.
    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            val layoutManager = recyclerView.layoutManager as? LinearLayoutManager ?: return
            var position = layoutManager.findFirstCompletelyVisibleItemPosition()
            if (position == RecyclerView.NO_POSITION) {
                position = layoutManager.findFirstVisibleItemPosition()
            }
            if (position != RecyclerView.NO_POSITION) {
                setSelected(position)
            }
        }
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        recyclerView.addOnScrollListener(scrollListener)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        recyclerView.removeOnScrollListener(scrollListener)
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is XmbRow.Game -> VIEW_TYPE_GAME
        is XmbRow.Entry -> VIEW_TYPE_ENTRY
        is XmbRow.Empty -> VIEW_TYPE_EMPTY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_GAME -> GameRowHolder(ItemXmbGameBinding.inflate(inflater, parent, false))
            VIEW_TYPE_ENTRY -> EntryRowHolder(ItemXmbEntryBinding.inflate(inflater, parent, false))
            else -> EmptyRowHolder(ItemXmbEmptyBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val selected = position == selectedPosition
        when (val row = rows[position]) {
            is XmbRow.Game -> (holder as GameRowHolder).bind(row.gameFile, selected)
            is XmbRow.Entry -> (holder as EntryRowHolder).bind(row, selected)
            is XmbRow.Empty -> (holder as EmptyRowHolder).bind(row.message)
        }
    }

    override fun getItemCount(): Int = rows.size

    private val fileDateCache = HashMap<String, Long>()

    /**
     * The date line of a game row: when the game file arrived on the
     * device, from the file itself — the documents provider's
     * last-modified column for SAF (content://) paths,
     * File.lastModified() for plain paths. Returns null when no date
     * can be obtained; the caller hides the line rather than showing
     * a fake date.
     */
    private fun gameFileDateText(root: View, game: GameFile): String? {
        val path = game.getPath()
        val millis = fileDateCache.getOrPut(path) { queryFileDateMillis(root, path) }
        if (millis <= 0L) {
            return null
        }
        return FILE_DATE_FORMAT.format(Date(millis))
    }

    private fun queryFileDateMillis(root: View, path: String): Long {
        return try {
            if (path.startsWith("content://")) {
                val projection = arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                root.context.contentResolver.query(
                    Uri.parse(path), projection, null, null, null
                )?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else 0L
                } ?: 0L
            } else {
                File(path).lastModified()
            }
        } catch (e: Exception) {
            0L
        }
    }

    private fun platformTagText(game: GameFile): String? {
        return try {
            when (Platform.fromInt(game.getPlatform())) {
                Platform.GAMECUBE -> "GameCube"
                Platform.WII -> "Wii"
                Platform.WIIWARE -> "WiiWare"
                Platform.TRIFORCE -> "Triforce"
                Platform.ELF_DOL -> "ELF/DOL"
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun applySelectionBackground(root: View, selected: Boolean) {
        if (selected) {
            root.setBackgroundColor(
                MaterialColors.getColor(root, R.attr.colorSurface)
            )
        } else {
            root.setBackgroundColor(ContextCompat.getColor(root.context, android.R.color.transparent))
        }
    }

    inner class GameRowHolder(private val binding: ItemXmbGameBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private var gameFile: GameFile? = null

        init {
            binding.root.setOnClickListener {
                val game = gameFile ?: return@setOnClickListener
                setSelected(bindingAdapterPosition)
                val paths = GameFileCacheManager.findSecondDiscAndGetPaths(game)
                EmulationActivity.launch(it.context as FragmentActivity, paths, false)
            }
            binding.root.setOnLongClickListener {
                val game = gameFile ?: return@setOnLongClickListener false
                setSelected(bindingAdapterPosition)
                val fragment = GamePropertiesDialog.newInstance(game)
                (it.context as FragmentActivity).supportFragmentManager.beginTransaction()
                    .add(fragment, GamePropertiesDialog.TAG).commit()
                true
            }
            binding.root.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    setSelected(bindingAdapterPosition)
                }
            }
        }

        fun bind(game: GameFile, selected: Boolean) {
            gameFile = game
            binding.textGameTitle.text = game.getTitle()

            // PS3 XMB: the line under the title is the date and time the
            // game file arrived on the device, replacing the company. It
            // falls back to the second-disc label, and is hidden when
            // neither is available -- never a fake date.
            val dateText = gameFileDateText(binding.root, game)
            when {
                dateText != null -> {
                    binding.textGameCaption.text = dateText
                    binding.textGameCaption.visibility = View.VISIBLE
                }
                GameFileCacheManager.findSecondDisc(game) != null -> {
                    binding.textGameCaption.text = binding.root.context.getString(
                        R.string.disc_number, game.getDiscNumber() + 1
                    )
                    binding.textGameCaption.visibility = View.VISIBLE
                }
                else -> binding.textGameCaption.visibility = View.GONE
            }

            val tagText = platformTagText(game)
            if (tagText != null) {
                binding.textGamePlatform.text = tagText
                binding.textGamePlatform.visibility = View.VISIBLE
            } else {
                binding.textGamePlatform.visibility = View.GONE
            }

            CoilUtils.loadGameCover(null, binding.imageGameCover, game)

            // No panel for game rows, selected or not: the row stays
            // transparent over the wave background. The selection is
            // marked by a tight glow on the text only -- pure white
            // letters with a small-radius white shadow hugging the
            // letterforms, never a halo over the cover or background.
            binding.root.setBackgroundColor(Color.TRANSPARENT)
            binding.root.alpha = if (selected) 1.0f else 0.6f
            if (selected) {
                binding.textGameTitle.setTextColor(Color.WHITE)
                binding.textGameTitle.setShadowLayer(4f, 0f, 0f, Color.WHITE)
                binding.textGameCaption.setTextColor(Color.WHITE)
                binding.textGameCaption.setShadowLayer(3f, 0f, 0f, Color.WHITE)
            } else {
                binding.textGameTitle.setTextColor(
                    MaterialColors.getColor(binding.textGameTitle, R.attr.colorOnSurface)
                )
                binding.textGameTitle.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                binding.textGameCaption.setTextColor(
                    MaterialColors.getColor(binding.textGameCaption, R.attr.colorOnSurfaceVariant)
                )
                binding.textGameCaption.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            }
        }
    }

    inner class EntryRowHolder(private val binding: ItemXmbEntryBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private var entry: XmbRow.Entry? = null

        init {
            binding.root.setOnClickListener {
                setSelected(bindingAdapterPosition)
                entry?.onClick?.invoke()
            }
            binding.root.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    setSelected(bindingAdapterPosition)
                }
            }
        }

        fun bind(row: XmbRow.Entry, selected: Boolean) {
            entry = row
            binding.imageEntryIcon.setImageResource(row.iconRes)
            binding.textEntryTitle.text = row.title
            if (row.subtitle.isNullOrEmpty()) {
                binding.textEntrySubtitle.visibility = View.GONE
            } else {
                binding.textEntrySubtitle.text = row.subtitle
                binding.textEntrySubtitle.visibility = View.VISIBLE
            }
            applySelectionBackground(binding.root, selected)
        }
    }

    inner class EmptyRowHolder(private val binding: ItemXmbEmptyBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(message: String) {
            binding.root.text = message
        }
    }

    private companion object {
        const val VIEW_TYPE_GAME = 0
        const val VIEW_TYPE_ENTRY = 1
        const val VIEW_TYPE_EMPTY = 2

        // "29/6/2021  20:05" -- the PS3 XMB date/time shape.
        val FILE_DATE_FORMAT = SimpleDateFormat("d/M/yyyy  HH:mm", Locale.US)
    }
}
