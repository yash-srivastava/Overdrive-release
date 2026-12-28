package com.overdrive.app.rails.bundle

import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.overdrive.app.BuildConfig
import com.overdrive.app.R
import com.overdrive.app.config.ServiceVisit
import com.overdrive.app.rails.bar.BarAppRepair
import com.overdrive.rails.bar.BarContract
import com.overdrive.rails.bundle.BundleContract

/**
 * lv2-fixcore: "Home didn't start". The OverDrive launcher's recovery screen, opened from the home notice, from
 * Settings → Appearance → Home launcher, and when the restore from the notice failed. It says what has HOME now and
 * offers, gentlest first: Restore OverDrive home (while something else has HOME), Restart launcher, Reset launcher
 * (asks first: it clears the launcher's layouts and settings), Restore BYD home (which also puts BYD's bar back), and
 * Keep the home that took over. Core runs each through its bundle extension; the screen only asks and shows.
 */
class HomeRecoveryActivity : AppCompatActivity() {
    private lateinit var title: TextView
    private lateinit var body: TextView
    private lateinit var home: TextView
    private lateinit var core: TextView
    private lateinit var progress: View
    private lateinit var restoreOurs: MaterialButton
    private lateinit var restart: MaterialButton
    private lateinit var reset: MaterialButton
    private lateinit var restoreByd: MaterialButton
    private lateinit var keep: MaterialButton
    private lateinit var result: TextView

    private var client: BundleClient? = null
    private var last: BundleClient.Report? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Service Mode: nothing of OverDrive shows during a hidden visit; the notice that opened this goes too.
        if (ServiceVisit.isHiddenInConfig()) {
            HomeNotices.cancel(applicationContext)
            finish()
            overridePendingTransition(0, 0)
            return
        }
        setContentView(R.layout.activity_home_recovery)
        title = findViewById(R.id.tvRecoveryTitle)
        body = findViewById(R.id.tvRecoveryBody)
        home = findViewById(R.id.tvRecoveryHome)
        core = findViewById(R.id.tvRecoveryCore)
        progress = findViewById(R.id.progressRecovery)
        restoreOurs = findViewById(R.id.btnRecoveryRestoreOurs)
        restart = findViewById(R.id.btnRecoveryRestart)
        reset = findViewById(R.id.btnRecoveryReset)
        restoreByd = findViewById(R.id.btnRecoveryRestoreByd)
        keep = findViewById(R.id.btnRecoveryKeep)
        result = findViewById(R.id.tvRecoveryResult)

        restoreOurs.setOnClickListener { request(BundleContract.ACTION_MAKE_DEFAULT) }
        restart.setOnClickListener { request(BundleContract.ACTION_RESTART_LAUNCHER) }
        reset.setOnClickListener {
            MaterialAlertDialogBuilder(this, R.style.Theme_Overdrive_M3_Dialog)
                .setTitle(R.string.home_recovery_reset_confirm_title)
                // lv2-contribaudit: a build that carries no launcher can't activate its licence again; it says so
                .setMessage(if (BuildConfig.CARRIES_LAUNCHER) R.string.home_recovery_reset_confirm_text
                    else R.string.home_recovery_reset_confirm_contributor)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.home_recovery_reset) { _, _ -> request(BundleContract.ACTION_RESET_LAUNCHER) }
                .show()
        }
        restoreByd.setOnClickListener { request(BundleContract.ACTION_RESTORE_HOME) }
        keep.setOnClickListener { request(BundleContract.ACTION_KEEP_CURRENT_HOME) }
        if (intent?.getBooleanExtra(EXTRA_RESTORE_FAILED, false) == true) {
            showResult(getString(R.string.home_recovery_restore_failed))
        }
    }

    override fun onStart() {
        super.onStart()
        client = BundleClient(this).also { it.start(::render) }
    }

    override fun onStop() {
        client?.close()
        client = null
        super.onStop()
    }

    private fun request(action: Int) {
        val c = client ?: return
        busy = true
        result.visibility = View.GONE
        last?.let { render(it) }
        c.request(action) { code, _, view ->
            if (view != null) last = view
            if (code == BundleContract.RESULT_OK && action == BundleContract.ACTION_RESTORE_HOME &&
                Build.VERSION.SDK_INT < 30
            ) {
                // BYD's home is back: BYD's bar too (its journal, then factory settings), off the main thread.
                val app = applicationContext
                Thread({
                    val ok = try {
                        BarAppRepair.repair(app).status != BarContract.REPAIR_FAILED
                    } catch (_: Throwable) {
                        false
                    }
                    runOnUiThread { done(action, code, view, ok) }
                }, "HomeRecoveryBar").start()
                return@request
            }
            done(action, code, view, barOk = true)
        }
    }

    private fun done(action: Int, code: Int, view: BundleClient.Report?, barOk: Boolean) {
        busy = false
        last?.let { render(it) }
        val stock = view?.stockLabel ?: getString(R.string.settings_launcher_byd_home)
        val text = when (code) {
            BundleContract.RESULT_OK -> when (action) {
                BundleContract.ACTION_MAKE_DEFAULT -> getString(R.string.settings_launcher_done_default)
                BundleContract.ACTION_RESTART_LAUNCHER -> getString(R.string.home_recovery_done_restarted)
                BundleContract.ACTION_RESET_LAUNCHER -> getString(R.string.home_recovery_done_reset)
                BundleContract.ACTION_RESTORE_HOME -> getString(
                    if (barOk) R.string.settings_launcher_done_restored
                    else R.string.settings_launcher_done_restored_bar_failed, stock
                )
                BundleContract.ACTION_KEEP_CURRENT_HOME -> getString(R.string.home_recovery_done_kept)
                else -> getString(R.string.settings_launcher_done_checked)
            }
            else -> getString(LauncherResultText.failure(action, code, recovery = true))
        }
        showResult(text)
        if (code == BundleContract.RESULT_OK) HomeNotices.cancel(applicationContext)
    }

    private fun showResult(text: String) {
        result.text = text
        result.visibility = View.VISIBLE
    }

    private fun render(v: BundleClient.Report) {
        last = v
        val s = v.status
        val working = busy || s.phase != BundleContract.PHASE_IDLE && s.phase != BundleContract.PHASE_RETRY_WAIT
        val ours = s.installed && s.installedSigner != BundleContract.SIGNER_FOREIGN
        val recovery = s.coreVersion >= 2
        when {
            s.homeTaken -> {
                title.setText(R.string.home_recovery_title_taken)
                body.text = v.homeLabel?.let { getString(R.string.home_notice_taken_text, it) }
                    ?: getString(R.string.home_notice_taken_text_unset)
            }
            s.homeFailing -> {
                title.setText(R.string.home_recovery_title_failing)
                body.setText(R.string.home_notice_failing_text)
            }
            else -> {
                title.setText(R.string.home_recovery_title)
                body.setText(R.string.home_recovery_body)
            }
        }
        home.text = getString(R.string.home_recovery_home_now, when {
            s.defaultHome -> getString(R.string.settings_launcher_home_ours)
            s.homePackage == null -> getString(R.string.settings_launcher_home_unset)
            else -> v.homeLabel ?: s.homePackage
        })
        core.visibility = if (v.live) View.GONE else View.VISIBLE
        progress.visibility = if (working) View.VISIBLE else View.GONE
        val can = v.live && !working && ours
        restoreOurs.visibility = if (ours && !s.defaultHome) View.VISIBLE else View.GONE
        restoreOurs.isEnabled = can
        restart.isEnabled = can && recovery
        reset.isEnabled = can && recovery
        restoreByd.isEnabled = v.live && !working
        keep.visibility = if (s.homeTaken && recovery) View.VISIBLE else View.GONE
        keep.text = v.homeLabel?.let { getString(R.string.home_recovery_keep, it) }
            ?: getString(R.string.home_recovery_keep_unset)
        keep.isEnabled = v.live && !working
    }

    companion object {
        const val EXTRA_RESTORE_FAILED = "restoreFailed"
    }
}
