package com.overdrive.app.ui.fragment

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.commitNow

/** Hosts one canonical screen inside a native pane, retaining restored child fragments. */
abstract class InlinePaneFragment(
    private val hostId: Int,
    private val childTag: String,
) : Fragment() {

    final override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = FrameLayout(requireContext()).apply {
        id = hostId
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
    }

    final override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (childFragmentManager.findFragmentById(hostId) != null) return
        val child = createChildFragment()
        childFragmentManager.commitNow {
            replace(hostId, child, childTag)
        }
    }

    protected abstract fun createChildFragment(): Fragment
}

/** Native pane backed by the daemon's canonical web page. */
abstract class InlineWebPaneFragment(
    hostId: Int,
    childTag: String,
    private val pagePath: String,
) : InlinePaneFragment(hostId, childTag) {

    final override fun createChildFragment(): Fragment = WebViewFragment().apply {
        arguments = Bundle().apply {
            putString(WebViewFragment.ARG_PAGE_PATH, pagePath)
        }
    }
}
