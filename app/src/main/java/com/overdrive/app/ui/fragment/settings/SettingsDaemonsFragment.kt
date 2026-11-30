package com.overdrive.app.ui.fragment.settings

import com.overdrive.app.ui.fragment.DaemonsFragment
import com.overdrive.app.ui.fragment.InlinePaneFragment

/** Settings pane hosting the canonical native daemon management screen. */
class SettingsDaemonsFragment : InlinePaneFragment(
    0x0F100003, "settings_daemons_inner"
) {
    override fun createChildFragment() = DaemonsFragment()
}
