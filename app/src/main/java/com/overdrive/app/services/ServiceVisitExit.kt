package com.overdrive.app.services

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.overdrive.app.auth.PinManager
import com.overdrive.app.config.ServiceVisit
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.ui.PinLockActivity
import com.overdrive.app.util.DaemonHttpClient
import org.json.JSONObject
import java.net.HttpURLConnection
import java.util.concurrent.Executors

/**
 * The on-car way out of a hidden Service Mode visit ("Hide OverDrive"), for when the phone can't reach the car.
 *
 * While a hidden visit is on, KeyMapDispatcher hands every hardware key here before anything else and then passes
 * it on untouched, so the technician's keys keep working. When the preset's exit combo ([ExitCombo]) is pressed the
 * visit ends: after the owner PIN on PinLockActivity's pad when one is set, at once otherwise. Ending is the phone
 * page's own End: POST [END_PATH] with [END_BODY], through the authenticated daemon client.
 *
 * The key path reads memory only (KeyMapDispatcher must never block it). Whether a visit is on is ServiceVisit's state
 * in this process: the daemon's push, or the last config read. ServiceVisit.isHiddenInConfig() may read the config file
 * and wait for its lock, so it runs off the key path, with the read of the preset's combo: at the accessibility
 * service's connect, when a visit starts, then every [CHECK_VISIT_MS] of key presses during one and every
 * [CHECK_IDLE_MS] otherwise. With no hidden visit nothing else happens: every key goes on to key mapping as before.
 */
internal object ServiceVisitExit {
    private const val TAG = "ServiceVisitExit"

    internal const val END_PATH = "/api/service-mode/end"
    /** Exactly the on-car combo's End reason (ServiceModeManager.END_COMBO). */
    internal const val END_BODY = "{\"reason\":\"combo\"}"
    /** PinLockActivity opened by the combo: the right PIN ends the visit. */
    internal const val EXTRA_SERVICE_EXIT = "com.overdrive.app.extra.SERVICE_VISIT_EXIT"
    // ServiceVisit's config cache: a read sooner would not see anything newer.
    private const val CHECK_VISIT_MS = 2_000L
    // Without a visit only a backstop (the daemon pushes a visit's start): as rare as key mapping's re-enable poll.
    private const val CHECK_IDLE_MS = 30_000L
    private const val PRESET_SECTION = "serviceModePreset"

    /** What the watcher needs from the head unit; JVM tests use a fake. */
    internal interface Car {
        /** Monotonic, ms. */
        fun nowMs(): Long

        /** Whether a hidden visit is on as this process knows it now: memory only, read on the key path. */
        fun hidden(): Boolean

        /** Whether a hidden visit is on, from the config when its cache is due: off the key path only. */
        fun hiddenInConfig(): Boolean

        /** The preset's combo, or null when the config can't be read. */
        fun exitKeys(): IntArray?

        fun hasPin(): Boolean

        /** Opens the PIN pad; false when it could not. */
        fun showPinPad(): Boolean

        /** Ends the visit; true once the daemon has ended it or is restoring what it changed. */
        fun end(): Boolean

        /** Runs [task] off the key path. */
        fun submit(task: () -> Unit)

        fun log(message: String)
    }

    @Volatile private var car: Car = Device
    private val lock = Any()
    // Guarded by lock; fed on the key path.
    private var combo = ExitCombo()
    @Volatile private var watching = false
    // The first key checks at once.
    @Volatile private var checkedAtMs = -CHECK_IDLE_MS

    /**
     * KeyMapDispatcher.onKey's first step. False when no hidden visit is on: the key goes on to key mapping as
     * before. True when one is, after the key went to the exit combo; the caller then passes the key on untouched.
     */
    fun watch(keyCode: Int, isDown: Boolean, repeatCount: Int): Boolean {
        return try {
            val c = car
            val now = c.nowMs()
            val hidden = c.hidden()
            val every = if (hidden) CHECK_VISIT_MS else CHECK_IDLE_MS
            if (hidden != watching || now - checkedAtMs >= every) recheck(c, now, hidden)
            if (!hidden) return false
            val matched = synchronized(lock) { combo.feed(keyCode, isDown, now, repeatCount) }
            if (matched) c.submit { onMatched(c) }
            true
        } catch (t: Throwable) {
            // A watcher fault must never take a key from key mapping.
            false
        }
    }

    /** The accessibility service connected: learn a visit that is already on before the first key. */
    fun warmUp() {
        val c = car
        try {
            checkedAtMs = c.nowMs()
            c.submit { check(c) }
        } catch (t: Throwable) {
            c.log("visit check failed: ${t.message}")
        }
    }

    /** PinLockActivity's service exit: the owner PIN was right, so end the visit. */
    fun endAfterPin() {
        val c = car
        c.submit {
            try {
                if (!c.end()) c.log("the visit could not be ended after the PIN")
            } catch (t: Throwable) {
                c.log("ending after the PIN failed: ${t.message}")
            }
        }
    }

    private fun recheck(c: Car, now: Long, hidden: Boolean) {
        synchronized(lock) {
            // Each visit starts with a fresh combo: no press from before it counts.
            if (hidden != watching) {
                watching = hidden
                combo.reset()
            }
            checkedAtMs = now
        }
        c.submit { check(c) }
    }

    /** Off the key path: whether a visit is on (ServiceVisit keeps it for the key path) and its combo. */
    private fun check(c: Car) {
        try {
            if (!c.hiddenInConfig()) return
            // Unreadable: keep the combo in use.
            val keys = c.exitKeys() ?: return
            synchronized(lock) { combo.setKeys(keys) }
        } catch (t: Throwable) {
            c.log("visit check failed: ${t.message}")
        }
    }

    private fun onMatched(c: Car) {
        try {
            // Ended meanwhile, from the phone or by its end date: nothing to end.
            if (!c.hiddenInConfig()) return
            if (c.hasPin()) {
                if (!c.showPinPad()) c.log("exit combo: the PIN pad could not open")
            } else if (!c.end()) {
                c.log("exit combo: the visit could not be ended")
            }
        } catch (t: Throwable) {
            c.log("exit combo failed: ${t.message}")
        }
    }

    /** [car] for a JVM test (null: the head unit's), with a fresh watcher. */
    internal fun carForTest(testCar: Car?) {
        synchronized(lock) {
            car = testCar ?: Device
            combo = ExitCombo()
            watching = false
            checkedAtMs = -CHECK_IDLE_MS
        }
    }

    /** The head unit. */
    private object Device : Car {
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "ServiceVisitExit").apply { isDaemon = true }
        }

        override fun nowMs(): Long = SystemClock.elapsedRealtime()

        override fun hidden(): Boolean = ServiceVisit.isHidden()

        override fun hiddenInConfig(): Boolean = ServiceVisit.isHiddenInConfig()

        override fun exitKeys(): IntArray? = try {
            ExitCombo.keysFrom(UnifiedConfigManager.loadConfig().optJSONObject(PRESET_SECTION))
        } catch (t: Throwable) {
            null
        }

        override fun hasPin(): Boolean = PinManager.hasPin()

        override fun showPinPad(): Boolean {
            // The accessibility service may start it from the background; a new task of its own, never one of
            // OverDrive's, off Recents, and closed as soon as it is left.
            val context = KeepAliveAccessibilityService.getInstance() ?: return false
            context.startActivity(Intent(context, PinLockActivity::class.java)
                    .putExtra(EXTRA_SERVICE_EXIT, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                            or Intent.FLAG_ACTIVITY_NO_HISTORY or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
            return true
        }

        override fun end(): Boolean {
            var connection: HttpURLConnection? = null
            return try {
                // End restores everything before it answers, so give it time.
                val conn = DaemonHttpClient.open(END_PATH, "POST", 3000, 30_000)
                connection = conn
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(END_BODY.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = try {
                    stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                val response = try {
                    JSONObject(text)
                } catch (_: Throwable) {
                    null
                }
                // Ended, or restoring: the daemon then retries what is left until everything is back.
                val ending = (code in 200..299 && response?.optBoolean("success", false) == true)
                        || response?.optBoolean("restoring", false) == true
                if (ending) {
                    Log.i(TAG, "exit combo: Service Mode is ending (HTTP $code)")
                } else {
                    Log.w(TAG, "exit combo: End HTTP $code ${response?.optString("error").orEmpty()}")
                }
                ending
            } catch (t: Throwable) {
                Log.w(TAG, "exit combo: End failed: ${t.message}")
                false
            } finally {
                try {
                    connection?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }

        override fun submit(task: () -> Unit) {
            pool.execute(task)
        }

        override fun log(message: String) {
            Log.w(TAG, message)
        }
    }
}
