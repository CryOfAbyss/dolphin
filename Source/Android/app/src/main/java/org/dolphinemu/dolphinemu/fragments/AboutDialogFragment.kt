// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.fragments

import android.graphics.Color
import android.os.Bundle
import android.text.method.LinkMovementMethod
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import org.dolphinemu.dolphinemu.BuildConfig
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.databinding.DialogAboutBinding
import org.dolphinemu.dolphinemu.databinding.DialogAboutTvBinding

class AboutDialogFragment : BottomSheetDialogFragment() {
    private var _bindingMobile: DialogAboutBinding? = null
    private var _bindingTv: DialogAboutTvBinding? = null

    private val bindingMobile get() = _bindingMobile!!
    private val bindingTv get() = _bindingTv!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        if (activity is AppCompatActivity) {
            _bindingMobile = DialogAboutBinding.inflate(layoutInflater)
            return bindingMobile.root
        }
        _bindingTv = DialogAboutTvBinding.inflate(layoutInflater)
        return bindingTv.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        BottomSheetBehavior.from<View>(view.parent as View).state =
            BottomSheetBehavior.STATE_EXPANDED

        // CryOfAbyssTEAM: the stock bottom-sheet container paints a
        // near-black background in this theme (user screenshot
        // 2026-12-08), clashing with the Midnight Navy HOME behind
        // it. Make the container transparent; the sheet content
        // paints the flat navy surface itself (bg_about_sheet).
        (view.parent as? View)?.setBackgroundColor(Color.TRANSPARENT)

        val wark = resources.getString(R.string.wark)
        val branch = String.format(
            resources.getString(R.string.about_branch),
            BuildConfig.BRANCH
        )
        // CryOfAbyssTEAM: the revision is shown as the SHORT hash in
        // the tidied About (the full 40 characters wasted a whole
        // line of the old layout).
        val shortRevision = BuildConfig.GIT_HASH.take(7)
        val revision = String.format(
            resources.getString(R.string.about_revision),
            shortRevision
        )
        if (activity is AppCompatActivity) {
            // CryOfAbyssTEAM: flat Midnight Navy sheet (user decision
            // 2026-12-08: no glass anywhere in the app theme), tidied
            // layout: smaller real logo, one compact Versi / Branch /
            // Revision row with bare values (the labels live in the
            // layout), description + legal line, CREDITS block, and
            // the stock links at the bottom.

            bindingMobile.dolphinLogo.setOnLongClickListener {
                Toast.makeText(requireContext(), wark, Toast.LENGTH_SHORT).show()
                true
            }

            bindingMobile.websiteText.movementMethod = LinkMovementMethod.getInstance()
            bindingMobile.githubText.movementMethod = LinkMovementMethod.getInstance()
            bindingMobile.supportText.movementMethod = LinkMovementMethod.getInstance()

            bindingMobile.versionText.text = BuildConfig.VERSION_NAME
            bindingMobile.branchText.text = BuildConfig.BRANCH
            bindingMobile.revisionText.text = shortRevision
        } else {
            bindingTv.dolphinLogo.setOnLongClickListener {
                Toast.makeText(requireContext(), wark, Toast.LENGTH_SHORT).show()
                true
            }

            bindingTv.websiteText.movementMethod = LinkMovementMethod.getInstance()
            bindingTv.githubText.movementMethod = LinkMovementMethod.getInstance()
            bindingTv.supportText.movementMethod = LinkMovementMethod.getInstance()

            bindingTv.versionText.text = BuildConfig.VERSION_NAME
            bindingTv.branchText.text = branch
            bindingTv.revisionText.text = revision

            bindingTv.dolphinLogo.setImageDrawable(ContextCompat.getDrawable(requireContext(), R.drawable.ic_dolphin))
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _bindingMobile = null
    }

    companion object {
        const val TAG = "AboutDialogFragment"
    }
}
