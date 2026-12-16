package com.overdrive.app.rails.bundle

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import com.overdrive.app.rails.broker.RailsBroker
import com.overdrive.rails.ILauncherRails
import com.overdrive.rails.bundle.BundleContract
import com.overdrive.rails.bundle.BundleStatus
import com.overdrive.rails.bundle.IBundleListener
import com.overdrive.rails.bundle.IRailsBundle
import java.util.Properties

/**
 * The main app's side of core's bundle extension, for Settings → Home launcher. Binder calls run on its own thread
 * and answers come back on the main thread. Without core (not running, or not registered yet) it reports what the
 * app can see by itself, marked not live, and keeps trying to reach core while started.
 */
class BundleClient(context: Context) {
    /** What the screen shows: core's status (or the app's own reading) and the labels of the homes it names. */
    class Report(val status: BundleStatus, val live: Boolean, val homeLabel: String?, val stockLabel: String?)

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("BundleClient").apply { start() }
    private val worker = Handler(thread.looper)

    // Worker thread only.
    private var rails: IBinder? = null
    private var bundle: IRailsBundle? = null
    private var listening = false

    @Volatile private var onView: ((Report) -> Unit)? = null
    @Volatile private var started = false

    private val listener = object : IBundleListener.Stub() {
        override fun onStatus(status: BundleStatus?) {
            if (status != null) worker.post { deliver(status, true) }
        }

        override fun onResult(action: Int, result: Int, detail: String?, status: BundleStatus?) {
            // Requests answer through their own listener; this one only follows the status.
        }
    }

    private val reattach = object : Runnable {
        override fun run() {
            if (!started) return
            if (attach()) refreshNow() else worker.postDelayed(this, RETRY_MS)
        }
    }

    /** Main thread: starts following the status; [onView] hears every change on the main thread. */
    fun start(onView: (Report) -> Unit) {
        this.onView = onView
        started = true
        worker.post {
            attach()
            refreshNow()
            if (bundle == null) worker.postDelayed(reattach, RETRY_MS)
        }
    }

    /** Main thread: stops following; calls in flight still answer their own callbacks. */
    fun stop() {
        started = false
        onView = null
        worker.post {
            worker.removeCallbacks(reattach)
            detach()
        }
    }

    /** Main thread: ends the client for good. */
    fun close() {
        stop()
        worker.post { thread.quitSafely() }
    }

    /** Main thread: reads the status again. */
    fun refresh() {
        worker.post { refreshNow() }
    }

    /**
     * Main thread: asks core for [action] (BundleContract.ACTION_*). [done] hears the result code, core's English
     * detail and the status after it on the main thread, or RESULT_UNAVAILABLE when core cannot be reached.
     */
    fun request(action: Int, done: (result: Int, detail: String?, view: Report?) -> Unit) {
        worker.post {
            val b = if (attach()) bundle else null
            if (b == null) {
                val v = view(localStatus(), false)
                main.post { done(BundleContract.RESULT_UNAVAILABLE, null, v) }
                return@post
            }
            val answer = object : IBundleListener.Stub() {
                override fun onStatus(status: BundleStatus?) {}

                override fun onResult(action: Int, result: Int, detail: String?, status: BundleStatus?) {
                    worker.post {
                        val v = status?.let { view(it, true) }
                        main.post {
                            done(result, detail, v)
                            if (v != null) onView?.invoke(v)
                        }
                    }
                }
            }
            try {
                b.request(action, answer)
            } catch (t: Throwable) {
                drop()
                val v = view(localStatus(), false)
                main.post { done(BundleContract.RESULT_UNAVAILABLE, t.message, v) }
            }
        }
    }

    // ── Worker thread ────────────────────────────────────────────────────────────────────────────────────────────

    private fun refreshNow() {
        val b = if (attach()) bundle else null
        val s = try {
            b?.status()
        } catch (t: Throwable) {
            drop()
            null
        }
        if (s != null) deliver(s, true) else deliver(localStatus(), false)
    }

    private fun deliver(status: BundleStatus, live: Boolean) {
        val v = view(status, live)
        main.post { onView?.invoke(v) }
    }

    private fun view(status: BundleStatus, live: Boolean) =
        Report(status, live, label(status.homePackage), label(status.stockHomePackage))

    /** Whether core's bundle extension is reachable now; attaches the status listener while started. */
    private fun attach(): Boolean {
        val current = RailsBroker.get().coreRails()
        if (current == null || !current.isBinderAlive) {
            drop()
            return false
        }
        if (current !== rails || bundle?.asBinder()?.isBinderAlive != true) {
            drop()
            val ext = try {
                ILauncherRails.Stub.asInterface(current).extension(BundleContract.EXTENSION)
            } catch (t: Throwable) {
                null
            } ?: return false
            rails = current
            bundle = IRailsBundle.Stub.asInterface(ext)
            try {
                ext.linkToDeath({ worker.post { drop(); if (started) worker.postDelayed(reattach, RETRY_MS) } }, 0)
            } catch (t: Throwable) {
                drop()
                return false
            }
        }
        if (started && !listening) {
            try {
                bundle?.addListener(listener)
                listening = true
            } catch (t: Throwable) {
                drop()
                return false
            }
        }
        return bundle != null
    }

    private fun detach() {
        if (listening) {
            try {
                bundle?.removeListener(listener)
            } catch (t: Throwable) {
                // Core went away; it forgets dead listeners itself.
            }
        }
        listening = false
    }

    private fun drop() {
        listening = false
        bundle = null
        rails = null
    }

    /** What the app can see without core: the bundle in its own APK, the installed launcher and the HOME default. */
    private fun localStatus(): BundleStatus {
        val s = BundleStatus()
        val pm = app.packageManager
        try {
            app.assets.open(BundleContract.ASSET_INFO).use { input ->
                val p = Properties().apply { load(input) }
                val code = p.getProperty(BundleContract.INFO_VERSION_CODE)?.trim()?.toIntOrNull() ?: 0
                if (code > 0) {
                    s.bundled = true
                    s.bundledVersionCode = code
                    s.bundledVersionName = p.getProperty(BundleContract.INFO_VERSION_NAME)?.trim()
                }
            }
        } catch (_: Throwable) {
            // The open-source build carries no launcher.
        }
        try {
            val pi = pm.getPackageInfo(BundleContract.LAUNCHER_PACKAGE, 0)
            s.installed = true
            s.installedVersionCode = pi.longVersionCode
            s.installedVersionName = pi.versionName
            s.enabled = pi.applicationInfo?.enabled == true
            s.homeEligible = pm.getComponentEnabledSetting(
                ComponentName(BundleContract.LAUNCHER_PACKAGE, BundleContract.LAUNCHER_HOME_ALIAS)
            ) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            val same = pm.checkSignatures(app.packageName, BundleContract.LAUNCHER_PACKAGE) == PackageManager.SIGNATURE_MATCH
            // lv2-contribcore: as core reads it
            s.installedSigner = LauncherSigner.of(same, s.bundled,
                !same && !s.bundled && LauncherSettingsCard.officialInstalled(app))
        } catch (_: Throwable) {
            s.installed = false
        }
        try {
            val home = pm.resolveActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
            if (home != null && home != "android") {
                s.homePackage = home
                s.defaultHome = home == BundleContract.LAUNCHER_PACKAGE
            }
        } catch (_: Throwable) {
            // Unknown home.
        }
        return s
    }

    private fun label(pkg: String?): String? {
        if (pkg == null) return null
        return try {
            val pm = app.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().takeIf { it.isNotBlank() } ?: pkg
        } catch (_: Throwable) {
            pkg
        }
    }

    private companion object {
        const val RETRY_MS = 2_000L
    }
}
