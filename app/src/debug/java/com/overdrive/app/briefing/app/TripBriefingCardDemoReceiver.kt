package com.overdrive.app.briefing.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.overdrive.app.R
import com.overdrive.app.util.AppLocaleContext

/**
 * Debug builds only: shows a sample Trip Briefing card for [SHOW_MS], themed as a real one (the app's look, or
 * OverDrive's home's while it is in front), for screenshots on an emulator.
 * `am broadcast -a com.overdrive.app.debug.TRIP_CARD_DEMO -n com.overdrive.app/.briefing.app.TripBriefingCardDemoReceiver`
 */
class TripBriefingCardDemoReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val ctx = AppLocaleContext.of(app)
        val keys = listOf(
            CardKey("com.overdrive.app", "OverDrive", primary = true),
            CardKey(TripBriefingCard.KEY_NO, ctx.getString(R.string.trip_briefing_no), primary = false),
        )
        val spec = CardSpec("Heading to work?", "Office", "24 min", false, keys, TripBriefingPrompt.night(app))
        val main = Handler(Looper.getMainLooper())
        main.post {
            card?.close()
            card = TripBriefingCard.show(app, ctx, spec, SHOW_MS) { card?.close() }
            main.postDelayed({ card?.close(); card = null }, SHOW_MS)
        }
    }

    private companion object {
        const val SHOW_MS = 10_000L
        var card: TripBriefingCard? = null
    }
}
