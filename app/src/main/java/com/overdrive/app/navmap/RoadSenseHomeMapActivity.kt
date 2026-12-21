package com.overdrive.app.navmap

import android.content.Intent
import android.os.Bundle
import com.overdrive.app.overlay.HomeFront

/**
 * OverDrive Map as an app of its own, full screen: what OverDrive Launcher's dock, bar and drawer open. A real subclass,
 * not an alias (an alias ignores launchMode and taskAffinity), with its own affinity and singleTask: it never shares
 * OverDrive's main task, shows in recents as OverDrive Map, Back finishes it (back to where it was opened from, the
 * home), and opening it again brings back the same map. It keeps the toolbar's back pill.
 *
 * Exported with no permission, as a launcher's entry is, and with no launcher icon of its own. Any app may start it, so
 * it takes nothing from its intent but the launcher's theme ([HomeFront.themeOf], validated as the launcher's broadcast
 * is), which a fresh process draws in until the launcher itself says its theme.
 */
class RoadSenseHomeMapActivity : RoadSenseMapActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        intent = clean(intent)
        super.onCreate(savedInstanceState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(clean(intent))
        followLauncherTheme()
    }

    /** A start of this map with nothing in it; the launcher's theme it carried, read and validated, is [launchSpec]. */
    private fun clean(start: Intent?): Intent {
        start?.let { HomeFront.themeOf(it) }?.let { launchSpec = it.spec }
        return Intent(this, RoadSenseHomeMapActivity::class.java)
    }
}
