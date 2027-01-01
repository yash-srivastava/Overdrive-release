package com.overdrive.app.ui.home

import android.os.Bundle
import android.view.View
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.overdrive.app.R
import com.overdrive.app.ui.fragment.DashboardFragment
import com.overdrive.app.ui.util.NavOptionsExt
import com.overdrive.app.ui.util.PreferencesManager

/** The Home destination: the simple screen in the new interface, the dashboard in classic and with advanced options. */
class HomeFragment : Fragment(R.layout.fragment_home) {

    /** The dashboard on screen, if any: the guided tours point at its views. */
    val dashboard: DashboardFragment?
        get() = if (isAdded) childFragmentManager.findFragmentById(R.id.homeContent) as? DashboardFragment else null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        childFragmentManager.addOnBackStackChangedListener { showBack() }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<View>(R.id.homeBack).setOnClickListener { closeTop() }
        view.findViewById<View>(R.id.homeRemoteOn).setOnClickListener {
            findNavController().navigate(R.id.daemonsFragment, null, NavOptionsExt.m3FadeThrough())
        }
        showBack()
        showMode(PreferencesManager.isSimpleHome())
    }

    private fun showBack() {
        val fm = childFragmentManager
        view?.findViewById<View>(R.id.homeRemoteBar)?.isVisible =
            (0 until fm.backStackEntryCount).any { fm.getBackStackEntryAt(it).name == DashboardFragment.ONLY_REMOTE }
    }

    /** Back to the simple screen, from the menu or the button. */
    fun closeTop() {
        if (isAdded && !childFragmentManager.isStateSaved) childFragmentManager.popBackStack()
    }

    /** Without a running remote access there is no link and no code to scan: the way to turn it on instead. */
    fun offerRemote(off: Boolean) {
        view?.findViewById<View>(R.id.homeRemoteOn)?.isVisible = off
    }

    /** Also called when the interface changes while Home is on screen. */
    fun showMode(simple: Boolean) {
        val fm = childFragmentManager
        if (view == null || fm.isStateSaved) return
        // One-shot, so that a rotation does not open it again.
        val remote = arguments?.getBoolean(DashboardFragment.ARG_EXPAND_REMOTE, false) == true
        arguments?.remove(DashboardFragment.ARG_EXPAND_REMOTE)
        val base = fm.findFragmentByTag(BASE)
        if (base == null || (base is SimpleHomeFragment) != simple) {
            fm.popBackStackImmediate(null, androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE)
            val next = if (simple) SimpleHomeFragment() else DashboardFragment().apply {
                if (remote) arguments = bundleOf(DashboardFragment.ARG_EXPAND_REMOTE to true)
            }
            fm.beginTransaction().replace(R.id.homeContent, next, BASE).commitNow()
        }
        if (simple && remote) openRemote()
    }

    /** QR code, link and access token: the dashboard's own card, alone on the screen. */
    fun openRemote() = open(DashboardFragment.ONLY_REMOTE) {
        replace(R.id.homeContent, DashboardFragment().apply {
            arguments = bundleOf(DashboardFragment.ARG_ONLY to DashboardFragment.ONLY_REMOTE, DashboardFragment.ARG_EXPAND_REMOTE to true)
        })
    }

    /** The dashboard's model and battery dialog, over whichever Home is shown. */
    fun openVehicleProfile(onFinished: (() -> Unit)? = null): Boolean {
        dashboard?.let { return it.showVehicleCapacityDialog(onFinished) }
        return open(DashboardFragment.ONLY_VEHICLE) {
            add(R.id.homeContent, DashboardFragment().apply {
                arguments = bundleOf(DashboardFragment.ARG_ONLY to DashboardFragment.ONLY_VEHICLE)
                onVehicleClosed = onFinished
            })
        }
    }

    private fun open(name: String, change: androidx.fragment.app.FragmentTransaction.() -> Unit): Boolean {
        val fm = childFragmentManager
        if (fm.isStateSaved || fm.backStackEntryCount > 0) return false
        fm.beginTransaction().setReorderingAllowed(true).apply(change).addToBackStack(name).commit()
        return true
    }

    private companion object {
        const val BASE = "home"
    }
}
