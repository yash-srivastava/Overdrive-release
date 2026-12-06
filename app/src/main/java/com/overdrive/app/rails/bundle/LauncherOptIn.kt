package com.overdrive.app.rails.bundle

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.navigation.NavController
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.overdrive.app.R
import com.overdrive.app.onboarding.OnboardingState
import com.overdrive.app.overlay.SetupGuideDialog
import com.overdrive.app.util.AppLocaleContext
import com.overdrive.rails.bundle.BundleContract
import com.overdrive.rails.bundle.BundleStatus

/**
 * lv2-optin: the main app's one-time invitation to try OverDrive Launcher, on the Dashboard. It shows once, and only:
 * - in builds that carry the launcher, once core has installed it, while it is off and has never been on (core
 *   remembers that: [BundleStatus.everOn]);
 * - once the first-run Getting Started guide is done, with neither it nor the setup guide on screen;
 * - while the car is parked as far as core can tell ([BundleStatus.driving]); an ignition-on edge closes it unanswered.
 *
 * Turn on takes Settings → Home launcher's own steps: core turns the launcher on (ACTION_ENABLE), then Make default
 * home (Android's HOME role dialog, core's silent path as the fallback), and Home opens it. Not now, or Back, is final;
 * Settings keeps the way in. The answer is kept in the app's own preferences, which updates keep.
 *
 * Builds without the launcher do nothing here; once answered, a resume costs one preference read. Until then it follows
 * core's status (no polling) only while the Dashboard is in front and nothing else is in the way.
 */
internal class LauncherOptIn private constructor(
    private val activity: AppCompatActivity,
    private val nav: NavController,
    private val dashboardId: Int,
    private val blocked: () -> Boolean,
) : DefaultLifecycleObserver {
    private val main = Handler(Looper.getMainLooper())
    private val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val carried = LauncherSettingsCard.carriesLauncher(activity)
    private var resumed = false
    private var client: BundleClient? = null
    private var listening = false
    private var listenSince = 0L
    private var dialog: AlertDialog? = null
    private var answered = false
    private var role: HomeRoleRequest? = null
    private var accReceiver: BroadcastReceiver? = null

    private val check = Runnable { lookLocally() }
    private val destinations = NavController.OnDestinationChangedListener { _, d, _ ->
        if (d.id == dashboardId) recheck()
    }
    private val focus = ViewTreeObserver.OnWindowFocusChangeListener { has -> if (has) recheck() }

    private fun pending(): Boolean = carried && !prefs.getBoolean(KEY_DONE, false)

    // ── Lifecycle (main thread) ──────────────────────────────────────────────────────────────────────────────────

    override fun onResume(owner: LifecycleOwner) {
        resumed = true
        if (!pending()) return
        main.removeCallbacks(check)
        // After the setup guide's own start (2 s) and the onboarding that follows it.
        main.postDelayed(check, RESUME_DELAY_MS)
    }

    override fun onPause(owner: LifecycleOwner) {
        resumed = false
        main.removeCallbacks(check)
        stopListening()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        main.removeCallbacksAndMessages(null)
        nav.removeOnDestinationChangedListener(destinations)
        try {
            activity.window?.decorView?.viewTreeObserver?.removeOnWindowFocusChangeListener(focus)
        } catch (_: Throwable) {
            // The window is gone already.
        }
        role?.release()
        role = null
        dialog?.dismiss()
        dialog = null
        client?.close()
        client = null
    }

    /** Looks again soon: the guide ended, the Dashboard came back, a dialog closed. Main thread. */
    fun recheck() {
        if (!resumed || dialog != null || !pending()) return
        main.removeCallbacks(check)
        main.postDelayed(check, RECHECK_DELAY_MS)
    }

    // ── Deciding (main thread) ───────────────────────────────────────────────────────────────────────────────────

    /** The Getting Started guide (or the first-run tour) is not done for this install yet, or something is on screen. */
    private fun inTheWay(): Boolean =
        blocked() || !OnboardingState.get(activity).onboardingComplete ||
            !SetupGuideDialog.isDoneForCurrentInstall(activity) ||
            nav.currentDestination?.id != dashboardId || activity.isFinishing || activity.isDestroyed

    /** The cheap part here, then core's status for the rest. */
    private fun lookLocally() {
        if (!resumed || dialog != null || !pending() || inTheWay()) return
        // A launcher that is on is past inviting to (core marks it as having been on once it is used).
        val on = try {
            activity.packageManager.getApplicationInfo(BundleContract.LAUNCHER_PACKAGE, 0).enabled
        } catch (_: Throwable) {
            false
        }
        if (on) return
        listen()
    }

    private fun listen() {
        if (listening) {
            client?.refresh()
            return
        }
        val c = client ?: BundleClient(activity).also { client = it }
        listening = true
        listenSince = SystemClock.elapsedRealtime()
        c.start(::onStatus)
    }

    private fun stopListening() {
        if (!listening) return
        listening = false
        client?.stop()
    }

    /** Core's status (or the app's own reading while core can't be reached). Main thread. */
    private fun onStatus(v: BundleClient.Report) {
        if (!resumed || dialog != null || !listening) return
        if (!v.live) {
            // Core isn't reachable: try again at the next resume rather than waiting on it here.
            if (SystemClock.elapsedRealtime() - listenSince > CORE_WAIT_MS) stopListening()
            return
        }
        val s = v.status
        when {
            s.everOn -> {
                remember("it was on before")
                stopListening()
            }
            !s.bundled || (s.installed && s.installedSigner != BundleContract.SIGNER_MATCH) -> stopListening()
            // Core installs it a little after it starts: its status follows when it is done.
            !s.installed || s.phase != BundleContract.PHASE_IDLE -> Unit
            s.enabled -> stopListening()
            s.driving -> {
                stopListening()
                main.removeCallbacks(check)
                main.postDelayed(check, DRIVING_RECHECK_MS)
            }
            inTheWay() -> stopListening()
            else -> {
                stopListening()
                prepare()
            }
        }
    }

    // ── The dialog (main thread) ─────────────────────────────────────────────────────────────────────────────────

    /** Reads the launcher's icon and its preview picture (from its APK; it stays off), then shows the dialog. */
    private fun prepare() {
        val app = activity.applicationContext
        Thread({
            val icon = try {
                app.packageManager.getApplicationIcon(BundleContract.LAUNCHER_PACKAGE)
            } catch (_: Throwable) {
                null
            }
            val preview = previewOf(app)
            main.post {
                if (resumed && dialog == null && pending() && !inTheWay()) show(icon, preview) else preview?.recycle()
            }
        }, "LauncherOptIn").start()
    }

    private fun show(icon: android.graphics.drawable.Drawable?, preview: Bitmap?) {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_launcher_optin, null)
        view.findViewById<ImageView>(R.id.ivLauncherOptinIcon).apply {
            if (icon != null) {
                setImageDrawable(icon)
                visibility = View.VISIBLE
            }
        }
        view.findViewById<ImageView>(R.id.ivLauncherOptinPreview).apply {
            if (preview != null) {
                setImageBitmap(preview)
                visibility = View.VISIBLE
            }
        }
        val notNow = view.findViewById<MaterialButton>(R.id.btnLauncherOptinNotNow)
        val turnOn = view.findViewById<MaterialButton>(R.id.btnLauncherOptinTurnOn)
        val d = MaterialAlertDialogBuilder(activity, R.style.Theme_Overdrive_M3_Dialog)
            .setView(view)
            .setCancelable(true)
            .create()
        answered = false
        d.setCanceledOnTouchOutside(false)
        d.setOnCancelListener {
            remember("not now (back)")
            toast(R.string.launcher_optin_later)
        }
        notNow.setOnClickListener {
            remember("not now")
            d.dismiss()
            toast(R.string.launcher_optin_later)
        }
        turnOn.setOnClickListener {
            remember("turn on")
            turnOn(d, view)
        }
        d.setOnDismissListener {
            if (dialog === d) dialog = null
            unwatchIgnition()
            if (!answered) Log.i(TAG, "closed unanswered; asks again later")
        }
        dialog = d
        watchIgnition(d)
        d.show()
        Log.i(TAG, "shown")
    }

    /** Settings → Home launcher's steps: on, then Make default home; Home opens it. */
    private fun turnOn(d: AlertDialog, view: View) {
        view.findViewById<View>(R.id.progressLauncherOptin).visibility = View.VISIBLE
        view.findViewById<View>(R.id.btnLauncherOptinNotNow).isEnabled = false
        view.findViewById<View>(R.id.btnLauncherOptinTurnOn).isEnabled = false
        view.findViewById<android.widget.TextView>(R.id.tvLauncherOptinNote).setText(R.string.launcher_optin_working)
        d.setCancelable(false)
        val c = client ?: BundleClient(activity).also { client = it }
        c.request(BundleContract.ACTION_ENABLE) { code, detail, v ->
            if (code != BundleContract.RESULT_OK) {
                Log.w(TAG, "turn on: ${BundleContract.resultName(code)} ($detail)")
                finished(d, R.string.launcher_optin_failed, home = false)
                return@request
            }
            makeDefault(d, c, v?.status)
        }
    }

    private fun makeDefault(d: AlertDialog, c: BundleClient, s: BundleStatus?) {
        if (!HomeRoleRequest.applies(s, activity)) {
            silentDefault(d, c)
            return
        }
        c.request(BundleContract.ACTION_PREPARE_DEFAULT) { code, _, _ ->
            if (code != BundleContract.RESULT_OK) {
                silentDefault(d, c)
                return@request
            }
            val r = role ?: HomeRoleRequest(activity, ROLE_KEY).also { role = it }
            // Refused, or no role dialog on this head unit: core's own path, as Settings does it.
            if (!r.launch { held -> if (held) finished(d, R.string.launcher_optin_done, home = true) else silentDefault(d, c) }) {
                silentDefault(d, c)
            }
        }
    }

    private fun silentDefault(d: AlertDialog, c: BundleClient) {
        c.request(BundleContract.ACTION_MAKE_DEFAULT) { code, detail, _ ->
            if (code == BundleContract.RESULT_OK) {
                finished(d, R.string.launcher_optin_done, home = true)
            } else {
                Log.w(TAG, "make default: ${BundleContract.resultName(code)} ($detail)")
                finished(d, R.string.launcher_optin_on_not_home, home = false)
            }
        }
    }

    private fun finished(d: AlertDialog, message: Int, home: Boolean) {
        try {
            d.dismiss()
        } catch (_: Throwable) {
            // The activity went meanwhile.
        }
        toast(message)
        if (home) openHome()
    }

    /** OverDrive Launcher in front, as a Home press would show it now. */
    private fun openHome() {
        try {
            activity.startActivity(Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .setComponent(ComponentName(BundleContract.LAUNCHER_PACKAGE, BundleContract.LAUNCHER_HOME_ALIAS))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        } catch (t: Throwable) {
            Log.w(TAG, "open home: $t")
        }
    }

    /** The answer, for good (updates keep app preferences). */
    private fun remember(answer: String) {
        answered = true
        prefs.edit().putBoolean(KEY_DONE, true).putString(KEY_ANSWER, answer)
            .putLong(KEY_AT, System.currentTimeMillis()).apply()
        Log.i(TAG, "answered: $answer")
    }

    private fun toast(message: Int) {
        try {
            // The app's language: below Android 13 the application context keeps the system's.
            val app = activity.applicationContext
            Toast.makeText(app, AppLocaleContext.of(app).getString(message), Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {
            // No toast; the Settings card tells the same.
        }
    }

    /** Never while driving: an ignition-on edge closes the dialog, unanswered (it asks again when parked). */
    private fun watchIgnition(d: AlertDialog) {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!answered) {
                    Log.i(TAG, "ignition on (${intent?.action}); closed unanswered")
                    try {
                        d.dismiss()
                    } catch (_: Throwable) {
                        // Gone already.
                    }
                }
            }
        }
        try {
            // Cross-UID vendor broadcasts, as the onboarding gate and the PIN screen hear them.
            @Suppress("UnspecifiedRegisterReceiverFlag")
            activity.registerReceiver(r, IntentFilter().apply {
                addAction("com.byd.action.ACC_ON")
                addAction("com.byd.action.IGN_ON")
            })
            accReceiver = r
        } catch (t: Throwable) {
            Log.w(TAG, "ignition receiver: ${t.message}")
        }
    }

    private fun unwatchIgnition() {
        val r = accReceiver ?: return
        accReceiver = null
        try {
            activity.unregisterReceiver(r)
        } catch (_: Throwable) {
            // Not registered any more.
        }
    }

    companion object {
        private const val TAG = "LauncherOptIn"
        private const val PREFS = "launcher_optin"
        private const val KEY_DONE = "answered"
        private const val KEY_ANSWER = "answer"
        private const val KEY_AT = "answered_at"
        private const val ROLE_KEY = "lv2-optin-home-role"
        /** The launcher's picture of its home screen, in its APK's assets; optional. */
        private const val PREVIEW_ASSET = "optin/preview.webp"
        private const val RESUME_DELAY_MS = 3_500L
        private const val RECHECK_DELAY_MS = 800L
        private const val DRIVING_RECHECK_MS = 60_000L
        private const val CORE_WAIT_MS = 60_000L
        private const val PREVIEW_MAX_PX = 1600

        /**
         * Attaches the invitation to [activity] (the main app's, after its navigation is set up). [blocked] says when
         * something else of the app's own is in the way (the Getting Started guide). Returns null in builds that
         * carry no launcher, and for an invitation already answered.
         */
        @JvmStatic
        fun attach(activity: AppCompatActivity, nav: NavController, dashboardId: Int, blocked: () -> Boolean): LauncherOptIn? {
            val o = LauncherOptIn(activity, nav, dashboardId, blocked)
            if (!o.pending()) return null
            activity.lifecycle.addObserver(o)
            nav.addOnDestinationChangedListener(o.destinations)
            try {
                activity.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener(o.focus)
            } catch (_: Throwable) {
                // Rechecks still come from resumes and the Dashboard.
            }
            return o
        }

        /** The preview from the launcher's APK, scaled for the dialog; null when it ships none. Background thread. */
        private fun previewOf(app: Context): Bitmap? = try {
            val assets = app.createPackageContext(BundleContract.LAUNCHER_PACKAGE, 0).assets
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            assets.open(PREVIEW_ASSET).use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= PREVIEW_MAX_PX) sample *= 2
            assets.open(PREVIEW_ASSET).use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        } catch (_: Throwable) {
            null
        }
    }
}
