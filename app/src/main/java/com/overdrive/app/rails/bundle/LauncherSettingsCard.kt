package com.overdrive.app.rails.bundle

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.text.format.DateFormat
import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.overdrive.app.R
import com.overdrive.app.rails.bar.BarAppRepair
import com.overdrive.rails.bar.BarContract
import com.overdrive.rails.bundle.BundleContract
import com.overdrive.rails.bundle.BundleStatus
import java.util.Date

/**
 * Settings → Appearance: the Home launcher card, right above Repair BYD bar. Shows what core reports about the
 * launcher the app carries (installed version, bundled version, the home screen), turns it on and off, makes it the
 * default home and restores BYD's home (and BYD's bar). Hidden in builds that carry no launcher.
 */
object LauncherSettingsCard {
    @JvmStatic
    fun bind(root: View) {
        val card = root.findViewById<View>(R.id.cardLauncher) ?: return
        if (!carriesLauncher(root.context)) return
        card.visibility = View.VISIBLE
        Binding(card).attach()
    }

    /** Whether this build carries the launcher: one asset lookup in the app's own APK. */
    internal fun carriesLauncher(context: Context): Boolean = try {
        context.assets.open(BundleContract.ASSET_INFO).close()
        true
    } catch (_: Throwable) {
        false
    }

    private class Binding(private val card: View) : View.OnAttachStateChangeListener,
        ViewTreeObserver.OnWindowFocusChangeListener {
        private val context = card.context
        private val core = card.findViewById<TextView>(R.id.tvLauncherCore)
        private val installed = card.findViewById<TextView>(R.id.tvLauncherInstalled)
        private val bundled = card.findViewById<TextView>(R.id.tvLauncherBundled)
        private val home = card.findViewById<TextView>(R.id.tvLauncherHome)
        private val note = card.findViewById<TextView>(R.id.tvLauncherNote)
        private val progress = card.findViewById<View>(R.id.progressLauncher)
        private val check = card.findViewById<MaterialButton>(R.id.btnLauncherCheck)
        private val row = card.findViewById<View>(R.id.rowLauncherEnabled)
        private val toggleDesc = card.findViewById<TextView>(R.id.tvLauncherToggleDesc)
        private val toggle = card.findViewById<MaterialSwitch>(R.id.swLauncherEnabled)
        private val makeDefault = card.findViewById<MaterialButton>(R.id.btnLauncherMakeDefault)
        private val restore = card.findViewById<MaterialButton>(R.id.btnLauncherRestore)
        private val result = card.findViewById<TextView>(R.id.tvLauncherResult)
        private val homeSettings = card.findViewById<MaterialButton>(R.id.btnLauncherHomeSettings)
        // lv2-fixcore: HOME taken or failing, and the recovery screen.
        private val homeAlert = card.findViewById<TextView>(R.id.tvLauncherHomeAlert)
        private val recovery = card.findViewById<MaterialButton>(R.id.btnLauncherRecovery)
        private var role: HomeRoleRequest? = null

        private var client: BundleClient? = null
        private var last: BundleClient.Report? = null
        /** A request is in flight: the controls wait for its answer, so repeated taps never race it. */
        private var busy = false
        private var applying = false
        /** The recorded time of the action whose outcome the result line shows; a newer one hides it. */
        private var resultAt = 0L

        fun attach() {
            card.addOnAttachStateChangeListener(this)
            if (card.isAttachedToWindow) onViewAttachedToWindow(card)
            toggle.setOnCheckedChangeListener { _, on ->
                if (!applying) request(if (on) BundleContract.ACTION_ENABLE else BundleContract.ACTION_DISABLE)
            }
            row.setOnClickListener { if (toggle.isEnabled) toggle.toggle() }
            makeDefault.setOnClickListener { makeDefault() } // lv2-fixcore: Android's own HOME role request first
            recovery.setOnClickListener {
                context.startActivity(Intent(context, HomeRecoveryActivity::class.java))
            }
            restore.setOnClickListener { request(BundleContract.ACTION_RESTORE_HOME) }
            check.setOnClickListener { request(BundleContract.ACTION_CHECK) }
            homeSettings.setOnClickListener { openHomeSettings() }
        }

        override fun onViewAttachedToWindow(v: View) {
            if (client == null) client = BundleClient(context).also { it.start(::render) }
            v.viewTreeObserver.addOnWindowFocusChangeListener(this)
        }

        override fun onViewDetachedFromWindow(v: View) {
            role?.release()
            role = null
            v.viewTreeObserver.removeOnWindowFocusChangeListener(this)
            client?.close()
            client = null
        }

        // Back from Android's home settings, or anywhere else that may have moved HOME.
        override fun onWindowFocusChanged(hasFocus: Boolean) {
            if (hasFocus && !busy) client?.refresh()
        }

        // ── lv2-fixcore: Make default as the owner's own choice ─────────────────────────────────────────────────────

        /**
         * Make default home: one tap puts the launcher back when something took HOME from it (the owner chose it
         * before). Otherwise core makes the launcher a home candidate and the launcher asks Android for the HOME role
         * (Android's own dialog, the owner's choice); refused or unavailable, core's silent path makes it the default.
         */
        private fun makeDefault() {
            if (!HomeRoleRequest.applies(last?.status, HomeRoleRequest.activityOf(context))) {
                request(BundleContract.ACTION_MAKE_DEFAULT)
                return
            }
            request(BundleContract.ACTION_PREPARE_DEFAULT) { code ->
                if (code != BundleContract.RESULT_OK || !askRole()) request(BundleContract.ACTION_MAKE_DEFAULT)
            }
        }

        /** Starts the launcher's HOME role request; false when it can't (then the silent path runs). */
        private fun askRole(): Boolean {
            val a = HomeRoleRequest.activityOf(context) ?: return false
            val r = role ?: HomeRoleRequest(a, "lv2-fixcore-home-role").also { role = it }
            busy = true
            last?.let { render(it) }
            val started = r.launch { held ->
                busy = false
                if (held) {
                    client?.refresh()
                    showResult(BundleContract.ACTION_MAKE_DEFAULT, BundleContract.RESULT_OK, null, last, barOk = true)
                } else {
                    // Refused, or the head unit has no role dialog: core's own path.
                    request(BundleContract.ACTION_MAKE_DEFAULT)
                }
            }
            // An older launcher without the role request, or the request can't start.
            if (!started) busy = false
            return started
        }

        private fun request(action: Int, then: ((Int) -> Unit)? = null) {
            val c = client ?: return
            // lv2-optin: only a launcher that was on can have left BYD's bar changed; one that never ran leaves it be.
            val wasOn = last?.status?.let { it.installed && it.enabled } ?: true
            busy = true
            result.visibility = View.GONE
            homeSettings.visibility = View.GONE
            last?.let { render(it) }
            c.request(action) { code, detail, view ->
                if (view != null) last = view
                if (then != null) {
                    // A step of a longer flow (lv2-fixcore): the flow shows the outcome.
                    busy = false
                    last?.let { render(it) }
                    then(code)
                    return@request
                }
                if (code == BundleContract.RESULT_OK && view != null && Build.VERSION.SDK_INT < 30 && wasOn &&
                    (action == BundleContract.ACTION_RESTORE_HOME || action == BundleContract.ACTION_DISABLE)
                ) {
                    repairBar(action, view)
                    return@request
                }
                busy = false
                last?.let { render(it) }
                showResult(action, code, detail, view, barOk = true)
            }
        }

        /** BYD's home is back: make sure BYD's bar is too (its journal, then factory settings), off the main thread. */
        private fun repairBar(action: Int, view: BundleClient.Report) {
            val app = context.applicationContext
            Thread({
                val ok = try {
                    BarAppRepair.repair(app).status != BarContract.REPAIR_FAILED
                } catch (_: Throwable) {
                    false
                }
                card.post {
                    busy = false
                    last?.let { render(it) }
                    showResult(action, BundleContract.RESULT_OK, null, view, ok)
                }
            }, "LauncherBarRepair").start()
        }

        private fun render(v: BundleClient.Report) {
            last = v
            val s = v.status
            val foreign = s.installed && s.installedSigner == BundleContract.SIGNER_FOREIGN
            val working = busy || s.phase == BundleContract.PHASE_INSTALLING || s.phase == BundleContract.PHASE_CHECKING ||
                s.phase == BundleContract.PHASE_WORKING

            core.visibility = if (v.live) View.GONE else View.VISIBLE
            if (!busy && result.visibility == View.VISIBLE && v.live && s.lastAtMs != resultAt) {
                result.visibility = View.GONE
                homeSettings.visibility = View.GONE
            }
            installed.text = when {
                s.phase == BundleContract.PHASE_INSTALLING -> context.getString(R.string.settings_launcher_working)
                s.installed -> version(s.installedVersionName, s.installedVersionCode)
                else -> context.getString(R.string.settings_launcher_not_installed)
            }
            bundled.text = if (s.bundled) version(s.bundledVersionName, s.bundledVersionCode.toLong())
            else context.getString(R.string.settings_launcher_none_bundled)
            home.text = when {
                s.defaultHome -> context.getString(R.string.settings_launcher_home_ours)
                s.homePackage == null -> context.getString(R.string.settings_launcher_home_unset)
                else -> v.homeLabel ?: s.homePackage
            }

            val noteText: String?
            var action: Int? = null
            when {
                s.phase == BundleContract.PHASE_INSTALLING -> noteText = context.getString(R.string.settings_launcher_installing)
                s.phase == BundleContract.PHASE_CHECKING -> noteText = context.getString(R.string.settings_launcher_checking)
                foreign -> noteText = context.getString(R.string.settings_launcher_foreign)
                s.phase == BundleContract.PHASE_RETRY_WAIT && s.nextRetryAtMs > 0 -> {
                    noteText = context.getString(R.string.settings_launcher_retry_at,
                        DateFormat.getTimeFormat(context).format(Date(s.nextRetryAtMs)))
                    action = R.string.settings_launcher_try_again
                }
                s.updateDue() && s.lastAction == BundleContract.ACTION_CHECK &&
                    s.lastResult != BundleContract.RESULT_OK -> {
                    noteText = context.getString(R.string.settings_launcher_refused, s.lastDetail ?: "")
                    action = R.string.settings_launcher_try_again
                }
                s.installed && s.bundled && s.installedVersionCode > s.bundledVersionCode ->
                    noteText = context.getString(R.string.settings_launcher_newer)
                s.updateDue() && s.installed -> {
                    noteText = context.getString(R.string.settings_launcher_update_due,
                        s.bundledVersionName ?: s.bundledVersionCode.toString())
                    action = R.string.settings_launcher_update_now
                }
                s.updateDue() -> {
                    noteText = context.getString(R.string.settings_launcher_not_yet)
                    action = R.string.settings_launcher_install_now
                }
                else -> noteText = null
            }
            note.text = noteText
            note.visibility = if (noteText == null) View.GONE else View.VISIBLE
            progress.visibility = if (working) View.VISIBLE else View.GONE
            check.visibility = if (action != null && !working) View.VISIBLE else View.GONE
            if (action != null) check.setText(action)
            check.isEnabled = v.live && !busy

            applying = true
            toggle.isChecked = s.installed && s.enabled
            applying = false
            toggle.isEnabled = v.live && !working && !foreign && (s.installed || s.bundled)
            row.isEnabled = toggle.isEnabled
            toggleDesc.setText(
                if (toggle.isChecked) R.string.settings_launcher_toggle_desc_on else R.string.settings_launcher_toggle_desc_off
            )
            makeDefault.isEnabled = v.live && !working && !foreign && (s.installed || s.bundled) &&
                !(s.defaultHome && s.enabled)
            // lv2-fixcore: something took HOME (one tap puts it back), or the launcher keeps stopping.
            makeDefault.setText(if (s.homeTaken) R.string.home_notice_restore else R.string.settings_launcher_make_default)
            val alert = when {
                s.homeTaken -> v.homeLabel?.let { context.getString(R.string.home_notice_taken_text, it) }
                    ?: context.getString(R.string.home_notice_taken_text_unset)
                s.homeFailing -> context.getString(R.string.home_notice_failing_text)
                else -> null
            }
            homeAlert.text = alert
            homeAlert.visibility = if (alert == null) View.GONE else View.VISIBLE
            recovery.visibility = if (s.installed && !foreign) View.VISIBLE else View.GONE
            // Back to stock: there is something to restore while the launcher is on, is a home, or HOME is unset.
            restore.isEnabled = v.live && !working && !foreign &&
                ((s.installed && s.enabled) || s.defaultHome || s.homeEligible || s.homePackage == null)
        }

        private fun showResult(action: Int, code: Int, detail: String?, view: BundleClient.Report?, barOk: Boolean) {
            val stock = view?.stockLabel ?: context.getString(R.string.settings_launcher_byd_home)
            val text = when (code) {
                BundleContract.RESULT_OK -> when (action) {
                    BundleContract.ACTION_ENABLE -> context.getString(R.string.settings_launcher_done_on)
                    BundleContract.ACTION_DISABLE -> context.getString(R.string.settings_launcher_done_off, stock)
                    BundleContract.ACTION_MAKE_DEFAULT -> context.getString(R.string.settings_launcher_done_default)
                    BundleContract.ACTION_RESTORE_HOME -> context.getString(
                        if (barOk) R.string.settings_launcher_done_restored
                        else R.string.settings_launcher_done_restored_bar_failed, stock
                    )
                    else -> installedText(view?.status)
                }
                BundleContract.RESULT_NO_STOCK_HOME -> context.getString(R.string.settings_launcher_no_stock)
                BundleContract.RESULT_FOREIGN -> context.getString(R.string.settings_launcher_foreign)
                BundleContract.RESULT_NEWER_INSTALLED -> context.getString(R.string.settings_launcher_newer)
                BundleContract.RESULT_UNAVAILABLE -> context.getString(R.string.settings_launcher_failed_core)
                else -> context.getString(R.string.settings_launcher_failed, detail ?: BundleContract.resultName(code))
            }
            result.text = text
            result.visibility = View.VISIBLE
            resultAt = view?.status?.lastAtMs ?: 0L
            homeSettings.visibility = if (action == BundleContract.ACTION_MAKE_DEFAULT &&
                code != BundleContract.RESULT_OK && code != BundleContract.RESULT_UNAVAILABLE
            ) View.VISIBLE else View.GONE
        }

        private fun installedText(s: BundleStatus?): String =
            if (s != null && s.installed && !s.updateDue()) {
                if (s.installedVersionCode == s.bundledVersionCode.toLong()) context.getString(R.string.settings_launcher_done_checked)
                else context.getString(R.string.settings_launcher_done_installed, s.installedVersionName ?: "")
            } else context.getString(R.string.settings_launcher_done_checked)

        private fun version(name: String?, code: Long): String =
            context.getString(R.string.settings_launcher_version, name ?: code.toString(), code.toInt())

        /** Android's own home picker, when the head unit has one; else the HOME chooser. */
        private fun openHomeSettings() {
            val intents = listOf(
                Intent(Settings.ACTION_HOME_SETTINGS),
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            )
            for (i in intents) {
                try {
                    context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    return
                } catch (_: ActivityNotFoundException) {
                    // Try the next one.
                } catch (_: SecurityException) {
                    // Try the next one.
                }
            }
        }
    }
}
