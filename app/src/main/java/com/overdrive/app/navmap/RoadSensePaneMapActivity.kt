package com.overdrive.app.navmap

import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import com.google.android.material.appbar.MaterialToolbar
import com.overdrive.app.R

/**
 * OverDrive Map in an OverDrive Launcher pane: the interactive head-unit map (search, routes, follow, its theme), started
 * by the daemon on a pane's display. A real subclass, not an alias (an alias ignores launchMode and taskAffinity), with
 * its own affinity and singleInstance: it runs in a task of its own, so OverDrive's main task never moves into the pane
 * and opening OverDrive full screen never pulls the map out of it. In a pane, the pane's menu changes or closes the map:
 * Back doesn't finish it, and the toolbar's back pill goes.
 */
class RoadSensePaneMapActivity : RoadSenseMapActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        findViewById<MaterialToolbar>(R.id.mapToolbar)?.visibility = View.GONE
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = Unit
        })
    }
}
