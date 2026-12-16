package com.overdrive.app.server

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.util.Log
import com.overdrive.app.config.ServiceVisit
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.rails.RailsContract
import org.json.JSONObject

/**
 * OverDrive's own launcher entry (MainActivity) during a hidden Service Mode visit ("Hide OverDrive"). Android lets
 * the shell turn whole packages on and off but not one component, so the camera daemon asks the app through
 * RailsRegistrationProvider, as LauncherBundle asks the launcher for its HOME alias:
 * `content call --uri content://com.overdrive.app.rails --method serviceVisit --arg hide|show|state
 * [--extra state:i:N] [--extra keep:s:JSON]`. Only the shell and root may ask. The answer is a Bundle
 * `{ok, state, error?}`: whether it was done, MainActivity's component state now, and why not.
 *
 * - `hide`: finishes the app's tasks and removes them from Recents, then turns MainActivity off;
 * - `show`: sets it back to `state`, an enabled state (DEFAULT when none is given);
 * - `state`: reports it.
 *
 * Every change keeps the app running (DONT_KILL_APP). Each call also tells this process's [ServiceVisit] at once
 * (hide: hidden, with its keep options; show: over; state: the saved visit, read again), so the app's surfaces follow
 * even when no overlay service runs. At every app start, [selfHeal] turns an entry left off with no hidden visit back
 * on.
 */
object ServiceVisitEntry {
    private const val TAG = "ServiceVisitEntry"
    private const val HIDE = "hide"
    private const val SHOW = "show"
    private const val STATE = "state"
    private const val EXTRA_STATE = "state"
    private const val EXTRA_KEEP = "keep"
    private const val ROOT_UID = 0
    private const val MAIN_ACTIVITY = "com.overdrive.app.ui.MainActivity"
    private const val SECTION = "serviceMode"
    private const val DEFAULT = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
    private const val ENABLED = PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    private const val DISABLED = PackageManager.COMPONENT_ENABLED_STATE_DISABLED

    private val lock = Any()

    /** Every hide, show and self-heal so far (guarded by [lock]): a check that read the config before one yields to it. */
    private var changes = 0L

    @Volatile
    private var refusedLogged = false

    /** What the app's package and activity managers and its saved config do for this; JVM tests install a fake. */
    internal interface Host {
        /** Finishes every task of this app and removes it from Recents. */
        fun removeTasks()

        /** MainActivity's component enabled state. */
        fun entryState(): Int

        /** Sets MainActivity's component enabled state, with PackageManager.setComponentEnabledSetting's [flags]. */
        fun setEntryState(state: Int, flags: Int)

        /** The saved serviceMode section read straight from the config, null when there is none; throws when unreadable. */
        fun readVisit(): JSONObject?

        /** Wall clock, ms. */
        fun now(): Long
    }

    /** The answer the daemon gets: whether it was done, MainActivity's state now (-1: unknown), and why not. */
    class Answer(val ok: Boolean, val state: Int, val error: String?)

    /**
     * RailsRegistrationProvider's [ServiceVisit.PROVIDER_METHOD], asked by [uid] with the provider's [action] and
     * extras. Null for anyone but the shell and root.
     */
    @JvmStatic
    @Suppress("DEPRECATION") // Bundle.get: content call may hand the state over as an int or a long.
    fun onProviderCall(context: Context?, uid: Int, action: String?, extras: Bundle?): Bundle? {
        if (!trusted(uid)) {
            if (!refusedLogged) {
                refusedLogged = true
                Log.w(TAG, "Refused ${ServiceVisit.PROVIDER_METHOD} from uid $uid")
            }
            return null
        }
        val app = context ?: return null
        var answer: Answer? = null
        // The change is the app's own: made as this app, not as the calling shell, which Android would refuse.
        val identity = Binder.clearCallingIdentity()
        try {
            answer = call(Device(app), uid, action, extras?.get(EXTRA_STATE), extras?.get(EXTRA_KEEP))
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        val done = answer ?: return null
        Log.i(TAG, "$action: ok=${done.ok} state=${done.state}" + (done.error?.let { " ($it)" } ?: ""))
        return Bundle().apply {
            putBoolean("ok", done.ok)
            putInt("state", done.state)
            done.error?.let { putString("error", it) }
        }
    }

    /**
     * ServiceModeAppRecovery, the camera daemon being down past the visit's end: sets MainActivity back to [state]
     * as the app itself, and tells this process the visit is over.
     */
    @JvmStatic
    fun show(context: Context, state: Int): Answer =
        show(Device(context.applicationContext ?: context), enabledState(state) ?: DEFAULT)

    /**
     * At every app start, off the caller's thread: MainActivity left off with no hidden visit on (one whose state was
     * lost) is turned back on, so the owner is never locked out. Nothing is read or changed while it is on.
     */
    @JvmStatic
    fun selfHeal(context: Context) {
        val app = context.applicationContext ?: context
        Thread({
            try {
                if (selfHeal(Device(app))) Log.i(TAG, "MainActivity was off with no hidden visit on; it is back on")
            } catch (error: Throwable) {
                Log.w(TAG, "Entry check skipped: ${error.message}")
            }
        }, TAG).apply { isDaemon = true }.start()
    }

    /** The provider method for a caller [uid]; null for anyone but the shell and root. */
    internal fun call(host: Host, uid: Int, action: String?, state: Any?, keep: Any?): Answer? {
        if (!trusted(uid)) return null
        return when (action) {
            HIDE -> hide(host, keepOptions(keep))
            SHOW -> {
                val wanted = enabledState(state)
                    ?: return Answer(false, readState(host), "show restores an enabled state, not $state")
                show(host, wanted)
            }
            STATE -> state(host)
            else -> Answer(false, readState(host), "unknown action: $action")
        }
    }

    /**
     * MainActivity off with no hidden visit on: back to DEFAULT. Only a successful config read that shows no hidden
     * visit may turn it on; a failed read does nothing, and so does a hide or show that comes in meanwhile.
     */
    internal fun selfHeal(host: Host): Boolean {
        val seen = synchronized(lock) { changes }
        // The normal case: MainActivity is on, and nothing is read or changed.
        val now = try { host.entryState() } catch (unreadable: Throwable) { return false }
        if (now != DISABLED) return false
        val section = try { host.readVisit() } catch (unreadable: Throwable) { return false }
        if (hiddenVisitOn(section, host.now())) return false
        synchronized(lock) {
            // A hide since (a new visit, saved before its hide) or a show has the last word.
            if (changes != seen) return false
            return try {
                host.setEntryState(DEFAULT, PackageManager.DONT_KILL_APP)
                changes++
                true
            } catch (failed: Throwable) {
                false
            }
        }
    }

    private fun trusted(uid: Int): Boolean = uid == RailsContract.SHELL_UID || uid == ROOT_UID

    private fun hide(host: Host, keep: JSONObject?): Answer = synchronized(lock) {
        // This process hears of the visit first: its surfaces pause even if the entry can't change.
        ServiceVisit.applyInApp(true, keep)
        changes++
        // Recents first, while MainActivity is still on; then MainActivity itself.
        val tasks = try {
            host.removeTasks()
            null
        } catch (failed: Throwable) {
            "tasks: " + describe(failed)
        }
        change(host, DISABLED, tasks)
    }

    private fun show(host: Host, wanted: Int): Answer = synchronized(lock) {
        ServiceVisit.applyInApp(false, null)
        changes++
        change(host, wanted, null)
    }

    /**
     * Reports MainActivity's state, and tells this process again what the saved visit is: read straight from the
     * config, and not at all when it can't be read or when a hide or show came in meanwhile (theirs is newer).
     */
    private fun state(host: Host): Answer {
        val seen = synchronized(lock) { changes }
        val now = try { host.entryState() } catch (unreadable: Throwable) { return Answer(false, -1, describe(unreadable)) }
        val section = try { host.readVisit() } catch (unreadable: Throwable) { return Answer(true, now, null) }
        synchronized(lock) {
            if (changes == seen) ServiceVisit.applyInApp(hiddenVisitOn(section, host.now()), section?.optJSONObject("keep"))
        }
        return Answer(true, now, null)
    }

    /** Sets MainActivity to [wanted] without killing the app, and reads it back. */
    private fun change(host: Host, wanted: Int, note: String?): Answer {
        try {
            host.setEntryState(wanted, PackageManager.DONT_KILL_APP)
        } catch (failed: Throwable) {
            return Answer(false, readState(host), describe(failed))
        }
        val now = readState(host)
        return if (now == wanted) Answer(true, now, note)
        else Answer(false, now, note ?: "MainActivity is in state $now, not $wanted")
    }

    /** Whether [section] is a hidden visit still on, judged as ServiceVisit.isHiddenInConfig judges it. */
    private fun hiddenVisitOn(section: JSONObject?, now: Long): Boolean =
        section != null && section.optBoolean("enabled", false) && section.optBoolean("hidden", false) &&
            !section.optBoolean("ending", false) && section.optLong("endsAtEpochMs", 0L) > now

    /** The keep options a hide carries, null (ServiceVisit's defaults) when there are none or they can't be read. */
    private fun keepOptions(keep: Any?): JSONObject? = (keep as? String)?.let {
        try {
            JSONObject(it)
        } catch (unreadable: Exception) {
            null
        }
    }

    /** The state a show restores: DEFAULT when none is given, else DEFAULT or ENABLED (an int or a long); null else. */
    private fun enabledState(state: Any?): Int? {
        val value = when (state) {
            null -> return DEFAULT
            is Int -> state.toLong()
            is Long -> state
            else -> return null
        }
        return when (value) {
            DEFAULT.toLong() -> DEFAULT
            ENABLED.toLong() -> ENABLED
            else -> null
        }
    }

    private fun readState(host: Host): Int = try { host.entryState() } catch (unreadable: Throwable) { -1 }

    private fun describe(error: Throwable): String {
        val message = error.message
        return if (message.isNullOrBlank()) error.javaClass.simpleName else "${error.javaClass.simpleName}: $message"
    }

    /** The app's own package and activity managers, and the config read under its lock (no cache, defaults or repair). */
    private class Device(private val context: Context) : Host {
        private val entry = ComponentName(context, MAIN_ACTIVITY)

        override fun removeTasks() {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            var failure: Throwable? = null
            for (task in manager.appTasks) {
                try {
                    task.finishAndRemoveTask()
                } catch (failed: Throwable) {
                    if (failure == null) failure = failed
                }
            }
            failure?.let { throw it }
        }

        override fun entryState(): Int = context.packageManager.getComponentEnabledSetting(entry)

        override fun setEntryState(state: Int, flags: Int) =
            context.packageManager.setComponentEnabledSetting(entry, state, flags)

        override fun readVisit(): JSONObject? = UnifiedConfigManager.readDurableConfigStrict().optJSONObject(SECTION)

        override fun now(): Long = System.currentTimeMillis()
    }
}
