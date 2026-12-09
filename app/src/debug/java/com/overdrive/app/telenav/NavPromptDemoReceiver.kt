package com.overdrive.app.telenav

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Debug builds only: shows the "Navigate in the car?" prompt for a sample place, for screenshots on an emulator. Its
 * Yes starts a real navigation: don't tap it.
 * `am broadcast -a com.overdrive.app.debug.NAV_PROMPT_DEMO -n com.overdrive.app/.telenav.NavPromptDemoReceiver`
 */
class NavPromptDemoReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.getBooleanExtra("dismiss", false)) NavPromptOverlay.dismiss()
        else NavPromptOverlay.show(context, "Office", 51.5074, -0.1278)
    }
}
