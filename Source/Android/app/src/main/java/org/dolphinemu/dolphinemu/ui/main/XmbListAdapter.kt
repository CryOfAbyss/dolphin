// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.ui.main

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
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
import org.dolphinemu.dolphinemu.utils.CoilUtils

/**
 * CryOfAbyssTEAM: rows of the XMB home list. Game rows behave exactly
 * like the old grid's GameAdapter (tap launches, including second-disc
 * paths; long-press opens GamePropertiesDialog; covers load through
 * CoilUtils with a null holder), entry rows run an action, and the
 * currently selected row is highlighted with the flat theme surface
 * colour (#16294A) — no glass, no elevation tricks.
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
        }

        fun bind(game: GameFile, selected: Boolean) {
            gameFile = game
            binding.textGameTitle.text = game.getTitle()
            binding.textGameCaption.text =
                if (GameFileCacheManager.findSecondDisc(game) != null) {
                    binding.root.context.getString(
                        R.string.disc_number, game.getDiscNumber() + 1
                    )
                } else {
                    game.getCompany()
                }
            CoilUtils.loadGameCover(null, binding.imageGameCover, game)
            applySelectionBackground(binding.root, selected)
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
    }
}
