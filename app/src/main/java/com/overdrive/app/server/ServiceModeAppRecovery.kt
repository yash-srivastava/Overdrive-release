package com.overdrive.app.server

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.launcher.AdbShellExecutor
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App-UID recovery fallback when the shell-UID camera daemon is down.
 *
 * The app cannot toggle other packages itself; it requests the *same* PM
 * restore operations through its already-supported authenticated ADB bridge,
 * and for a hidden visit the app-info icons setting too. OverDrive's own
 * entry it turns back on itself (ServiceVisitEntry): the shell may not.
 * This does not modify the daemon-owned serviceMode configuration, which the
 * daemon will clear when it next reconciles. A failed ADB connection is safe:
 * package states are retained for the next daemon/boot attempt.
 */
object ServiceModeAppRecovery {
    private const val TAG = "ServiceModeRecovery"
    private val inFlight = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { job ->
        Thread(job, "ServiceModeAppRecovery").apply { isDaemon = true }
    }
    private val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")

    /** Safe to invoke on every boot or activity start. Does no disk/ADB work on the caller. */
    @JvmStatic
    fun tryRestore(context: Context) {
        if (!inFlight.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        executor.execute {
            try {
                val state = UnifiedConfigManager.forceReload().optJSONObject("serviceMode")
                if (state == null || !state.optBoolean("enabled", false) || !isDue(appContext, state)) {
                    inFlight.set(false)
                    return@execute
                }
                val commands = restoreCommands(state) { wanted ->
                    val shown = ServiceVisitEntry.show(appContext, wanted)
                    if (shown.ok) Log.i(TAG, "OverDrive's launcher entry is back (app side)")
                    else Log.w(TAG, "OverDrive's launcher entry not restored yet: ${shown.error}")
                }
                if (commands.isEmpty()) {
                    inFlight.set(false)
                    return@execute
                }
                // Execute every restore even when an earlier package has been removed.
                val shell = "code=0; " + commands.joinToString("; ") { "$it || code=1" } + "; exit \$code"
                val adb = AdbShellExecutor(appContext)
                adb.execute(shell, object : AdbShellExecutor.ShellCallback {
                    override fun onSuccess(output: String) {
                        Log.i(TAG, "App-side package restoration requested; daemon will finalize state")
                        adb.shutdown()
                        inFlight.set(false)
                    }
                    override fun onError(error: String) {
                        Log.w(TAG, "App-side package restoration deferred: $error")
                        adb.shutdown()
                        inFlight.set(false)
                    }
                })
            } catch (error: Throwable) {
                Log.w(TAG, "App-side restoration check failed", error)
                inFlight.set(false)
            }
        }
    }

    /**
     * What a due visit needs from the app, in End's order: a hidden visit's own entry through [showEntry] (as its
     * snapshot recorded it), then the shell commands for the rest. Those are the app-info icons setting when the
     * visit recorded it (deleted again when it was unset), then each captured app.
     */
    internal fun restoreCommands(state: JSONObject, showEntry: (Int) -> Unit): List<String> {
        val commands = ArrayList<String>()
        if (state.optBoolean("hidden", false)) {
            showEntry(ServiceModeManager.snapshotEntryState(state))
            if (ServiceModeManager.hasIconSnapshot(state)) {
                val setting = ServiceModeManager.SHOW_HIDDEN_ICON_APPS
                val previous = ServiceModeManager.iconSnapshot(state)
                commands.add(if (previous == null) "settings delete global $setting"
                    else "settings put global $setting ${ServiceModeManager.shellQuote(previous)}")
            }
        }
        val original = state.optJSONArray("originalStates")
        if (original != null) for (index in 0 until original.length()) {
            val entry = original.optJSONObject(index) ?: continue
            val name = entry.optString("package", "")
            val previous = entry.optInt("state", -1)
            if (!PACKAGE_NAME.matches(name) || name == "com.overdrive.app"
                || (previous != 0 && previous != 1)) continue
            val operation = if (previous == 0) "default-state" else "enable"
            commands.add("pm $operation ${ServiceModeManager.userFlag(ServiceModeManager.targetUser(state))} '$name'")
        }
        return commands
    }

    private fun isDue(context: Context, state: JSONObject): Boolean {
        if (state.optBoolean("ending", false)) return true
        val currentBoot = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1).toLong()
        } catch (_: Throwable) { -1L }
        val savedBoot = state.optLong("bootCount", -1L)
        val started = state.optLong("startedAtElapsedMs", -1L)
        val deadline = state.optLong("endsAtElapsedMs", -1L)
        if (currentBoot >= 0 && currentBoot == savedBoot && started >= 0 && deadline >= started) {
            return SystemClock.elapsedRealtime() >= deadline
        }
        return System.currentTimeMillis() >= state.optLong("endsAtEpochMs", 0L)
    }
}
