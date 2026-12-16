package com.overdrive.app.rails.bundle

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import com.overdrive.app.R
import com.overdrive.app.config.ServiceVisit
import com.overdrive.app.util.AppLocaleContext
import com.overdrive.app.util.DaemonHttpClient
import com.overdrive.rails.ProjectionApps
import com.overdrive.rails.bundle.BundleContract
import org.json.JSONObject

/**
 * lv2-fixcore: the home notice's one tap. "Restore OverDrive home" asks core to make the launcher the default HOME
 * again (the bundle's make-default path, which the owner chose before), then closes the shade and brings that home to
 * the front; when that fails the recovery screen opens. Not exported: only the app's own notification reaches it.
 */
class HomeActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RESTORE) return
        val app = context.applicationContext
        // Service Mode: during a hidden visit the notice only goes; nothing of OverDrive opens and HOME stays put.
        if (ServiceVisit.isHiddenInConfig()) {
            HomeNotices.cancel(app)
            return
        }
        val pending = goAsync()
        // carplay: what is in front of the head unit under the shade (only the daemon can see it), asked while core
        // restores HOME: CarPlay there is told the head unit took the screen once our home is up, as BYD's bar does
        val front = java.util.concurrent.atomic.AtomicReference<String?>()
        Thread({ front.set(frontOfHeadUnit()) }, "HomeRestoreFront").start()
        val client = BundleClient(app)
        client.request(BundleContract.ACTION_MAKE_DEFAULT) { code, _, _ ->
            try {
                if (code == BundleContract.RESULT_OK) {
                    HomeNotices.cancel(app)
                    val leaving = front.get()
                    // The tap came from the shade, over the home that had taken over: close the shade and bring
                    // OverDrive's home to the front, so the owner lands on it rather than on a second HOME press.
                    showHome(app)
                    handOverCarPlay(app, leaving)
                    Toast.makeText(app, AppLocaleContext.of(app).getString(R.string.home_notice_restored),
                        Toast.LENGTH_SHORT).show()
                } else {
                    app.startActivity(Intent(app, HomeRecoveryActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(HomeRecoveryActivity.EXTRA_RESTORE_FAILED, true))
                }
            } catch (_: Throwable) {
                // The notice stays; its body opens the recovery screen.
            } finally {
                client.close()
                pending.finish()
            }
        }
    }

    private fun showHome(app: Context) {
        try {
            @Suppress("DEPRECATION")
            app.sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS))
        } catch (_: Throwable) {
            // The shade stays; the home still comes forward under it.
        }
        try {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            // lv2-qaux: implicit while HOME resolves to the launcher, so Android starts it as the home task. Named
            // explicitly by an app, HomeAlias opens in an ordinary task instead: a Recents card that kept the HOME presses.
            val resolved = app.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
            if (resolved != BundleContract.LAUNCHER_PACKAGE) {
                home.component = ComponentName(BundleContract.LAUNCHER_PACKAGE, BundleContract.LAUNCHER_HOME_ALIAS)
            }
            app.startActivity(home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        } catch (_: Throwable) {
            // HOME is ours again either way; the next Home press shows it.
        }
    }

    /**
     * carplay: CarPlay was in front ([leaving]) when our home took the screen: it hears what BYD's bar tells it, so it
     * hands the screen back to the head unit and Siri, calls and navigation prompts can bring it back.
     */
    private fun handOverCarPlay(app: Context, leaving: String?) {
        if (!ProjectionApps.needsHandOver(leaving, BundleContract.LAUNCHER_PACKAGE)) return
        try {
            app.sendBroadcast(ProjectionApps.handOver(BundleContract.LAUNCHER_PACKAGE))
        } catch (_: Throwable) {
            // CarPlay keeps its screen; its icon still brings it back.
        }
    }

    /** carplay: the app in front of the head unit (display 0), as the daemon sees it; null when it can't say. */
    private fun frontOfHeadUnit(): String? = try {
        val c = DaemonHttpClient.open("/api/widgets/foreground", "GET", 800, 1500)
        try {
            if (c.responseCode != 200) null else {
                val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                if (o.isNull("pkg")) null else o.optString("pkg").takeIf { it.isNotEmpty() }
            }
        } finally {
            c.disconnect()
        }
    } catch (_: Throwable) {
        null
    }

    companion object {
        const val ACTION_RESTORE = "com.overdrive.app.action.RESTORE_OVERDRIVE_HOME"
    }
}
