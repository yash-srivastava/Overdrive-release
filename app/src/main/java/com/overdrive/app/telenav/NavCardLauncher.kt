package com.overdrive.app.telenav

import android.app.ActivityOptions
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import com.overdrive.app.briefing.app.TripBriefingLauncher
import com.overdrive.app.navmap.nav.NavApps
import com.overdrive.app.voice.TripBriefingAsk
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Opens a destination card's place in the app process, after the driver tapped Accept: the apps
 * in the order the daemon chose (the default navigation app first, then the others, as voice
 * navigation tries them), each given the same VIEW link voice navigation sends, until one takes
 * it. The place and its coordinates never reach the log.
 */
object NavCardLauncher {

    private const val TAG = "NavCard"

    /** The app id that took the place, or null. Blocking (Telenav waits on its service): not on the main thread. */
    @JvmStatic
    fun open(ctx: Context, name: String, lat: Double, lng: Double, apps: List<String>): String? {
        val c = ctx.applicationContext ?: ctx
        for (app in apps) {
            val ok = try {
                when (app) {
                    NavApps.APP_OVERDRIVE -> onMain {
                        TripBriefingLauncher.start(c, TripBriefingAsk.APP_OVERDRIVE, name, lat, lng)
                    }
                    NavApps.APP_TELENAV -> TelenavActions.navigate(c, name, lat, lng, true)
                    NavApps.APP_GOOGLE -> view(c, NavApps.GOOGLE_MAPS, NavApps.uriFor(NavApps.GOOGLE_MAPS, name, lat, lng))
                    NavApps.APP_WAZE -> view(c, NavApps.WAZE, NavApps.uriFor(NavApps.WAZE, name, lat, lng))
                    NavApps.APP_GEO -> view(c, null, NavApps.uriFor(null, name, lat, lng))
                    else -> false
                }
            } catch (t: Throwable) {
                // the message can hold the place
                Log.w(TAG, "$app did not take the destination: ${t.javaClass.simpleName}")
                false
            }
            Log.i(TAG, "destination via $app: ok=$ok")
            if (ok) return app
        }
        return null
    }

    // am start -a VIEW -f 0x10000000 -d <uri> [-p <pkg>], as voice navigation starts it
    private fun view(c: Context, pkg: String?, uri: String): Boolean {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (pkg != null) i.setPackage(pkg)
        return try {
            c.startActivity(i, mainDisplay())
            true
        } catch (e: ActivityNotFoundException) {
            false
        }
    }

    private fun onMain(block: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val task = FutureTask(Callable { block() })
        if (!Handler(Looper.getMainLooper()).post(task)) return false
        return task.get(5, TimeUnit.SECONDS)
    }

    // the head unit's own screen, never the cluster
    private fun mainDisplay(): Bundle? = try {
        ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
    } catch (_: Throwable) {
        null
    }
}
