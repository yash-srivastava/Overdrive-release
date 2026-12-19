package com.overdrive.app.services

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import com.overdrive.app.R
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
 * service's connect, when a visit starts, then every [CHECK_VISIT_MS] of key presses during one. With no hidden visit
 * nothing else happens: every key goes on to key mapping as before, with no lock, no allocation and no config read.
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
    // Right after a visit, while a press of it is under way: as rare as key mapping's re-enable poll. Without a visit
    // nothing is read at all (the daemon pushes a visit's start).
    private const val CHECK_IDLE_MS = 30_000L
    // Longer than a hold of a wheel key: a press whose UP was lost is decided again this long after its DOWN.
    private const val PRESS_TTL_MS = 10_000L
    private const val PRESET_SECTION = "serviceModePreset"
    // Key codes up to Key Mapping's own limit (1000) have an idle slot; a higher one is decided by its visit alone.
    private const val IDLE_SLOTS = 1024
    private const val NO_PRESS = Long.MIN_VALUE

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

        /** A pad the combo opened is still on screen: the combo opens no second one over it. */
        fun padOpen(): Boolean

        /** Opens the PIN pad; false when it could not. */
        fun showPinPad(): Boolean

        /** Ends the visit; true once the daemon has ended it or is restoring what it changed. */
        fun end(): Boolean

        /** Tells the owner on the car that End failed, so they try again; nothing else shows that. */
        fun sayEndFailed()

        /** Runs [task] off the key path. */
        fun submit(task: () -> Unit)

        fun log(message: String, error: Throwable? = null)
    }

    /** A key's press under way: whether its DOWN went to the watcher, and when. */
    private class Press(val watched: Boolean, val atMs: Long)

    @Volatile private var car: Car = Device
    private val lock = Any()
    // Guarded by lock; fed on the key path.
    private var combo = ExitCombo()
    // Guarded by lock: each key's press under way, so its repeats and UP go where its DOWN went.
    private val presses = HashMap<Int, Press>()
    @Volatile private var watching = false
    // Guarded by lock for writes: some press under way went to the watcher (a visit that just ended still has it).
    @Volatile private var pressWatched = false
    // Outside a visit, the key path's only note: each key's DOWN under way (when), NO_PRESS when none. One slot per
    // key code, written by the key path alone and allocated once: a visit that starts mid-press leaves that press to
    // key mapping, as a press goes one way whole (see [routeLocked]).
    private val idleDownAt = LongArray(IDLE_SLOTS).also { it.fill(NO_PRESS) }
    // The first key checks at once.
    @Volatile private var checkedAtMs = -CHECK_IDLE_MS
    // A fault on the key path is logged once per process: keys then go to key mapping and the on-car exit is off.
    @Volatile private var faultLogged = false

    /**
     * KeyMapDispatcher.onKey's first step. False when no hidden visit is on: the key goes on to key mapping as
     * before. True when one is, after the key went to the exit combo; the caller then passes the key on untouched.
     * A press goes one way whole: its repeats and UP follow its DOWN (see [routeLocked]).
     */
    fun watch(keyCode: Int, isDown: Boolean, repeatCount: Int): Boolean {
        return try {
            val c = car
            val hidden = c.hidden()
            val now = c.nowMs()
            if (!hidden && !watching && !pressWatched) {
                // No visit on, none just over, and no press of one under way: key mapping's, with no lock, nothing
                // allocated and no config read (a visit's start comes with the daemon's push, or warmUp's read).
                if (keyCode in 0 until IDLE_SLOTS) idleDownAt[keyCode] = if (isDown) now else NO_PRESS
                return false
            }
            val every = if (hidden) CHECK_VISIT_MS else CHECK_IDLE_MS
            if (hidden != watching || now - checkedAtMs >= every) recheck(c, now, hidden)
            var matched = false
            val watched = synchronized(lock) {
                val watched = routeLocked(keyCode, isDown, hidden, now)
                if (watched) matched = combo.feed(keyCode, isDown, now, repeatCount)
                watched
            }
            if (matched) c.submit { onMatched(c) }
            watched
        } catch (t: Throwable) {
            // A watcher fault must never take a key from key mapping. Logged once: it would repeat on every key.
            if (!faultLogged) {
                faultLogged = true
                try {
                    car.log("exit combo watcher failed, keys go to key mapping: $t", t)
                } catch (_: Throwable) {
                }
            }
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
            c.log("visit check failed", t)
        }
    }

    /** PinLockActivity's service exit: the owner PIN was right, so end the visit. */
    fun endAfterPin() {
        val c = car
        try {
            c.submit { endForOwner(c) }
        } catch (t: Throwable) {
            c.log("exit combo: End failed", t)
        }
    }

    /** The accessibility service went away (KeyMapDispatcher.teardown): the presses under way are over. */
    fun teardown() {
        synchronized(lock) {
            presses.clear()
            pressWatched = false
            combo.reset()
        }
        idleDownAt.fill(NO_PRESS)
    }

    /**
     * Guarded by lock. Where [keyCode]'s event goes: a press goes where its first DOWN went, decided by [hidden] then,
     * and its repeats and UP follow. So a visit that starts or ends mid-press (the config read its DOWN started lands
     * before its UP) never splits it between the watcher and key mapping, which would leave the OEM a DOWN without its
     * UP. The UP ends the press; one whose UP was lost is decided again [PRESS_TTL_MS] after its DOWN.
     */
    private fun routeLocked(keyCode: Int, isDown: Boolean, hidden: Boolean, now: Long): Boolean {
        val press = presses[keyCode]?.takeIf { now - it.atMs in 0..PRESS_TTL_MS } ?: startedIdle(keyCode, now)
        val watched = press?.watched ?: hidden
        if (!isDown) {
            presses.remove(keyCode)
        } else if (press == null) {
            presses[keyCode] = Press(watched, now)
        } else if (presses[keyCode] !== press) {
            presses[keyCode] = press
        }
        // Presses whose UP was lost go once they are decided again; what is left says whether any is the watcher's.
        presses.values.removeAll { now - it.atMs !in 0..PRESS_TTL_MS }
        pressWatched = presses.values.any { it.watched }
        return watched
    }

    /** A press whose DOWN came with no visit (noted by the key path alone): key mapping's whole. Guarded by lock. */
    private fun startedIdle(keyCode: Int, now: Long): Press? {
        if (keyCode !in 0 until IDLE_SLOTS) return null
        val at = idleDownAt[keyCode]
        if (at == NO_PRESS) return null
        idleDownAt[keyCode] = NO_PRESS
        return if (now - at in 0..PRESS_TTL_MS) Press(false, at) else null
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
            c.log("visit check failed", t)
        }
    }

    private fun onMatched(c: Car) {
        try {
            // Ended meanwhile, from the phone or by its end date: nothing to end.
            if (!c.hiddenInConfig()) return
            if (c.hasPin()) {
                // One pad at a time: pressing the combo again while its pad is up opens none over it.
                if (c.padOpen()) c.log("exit combo: its PIN pad is already open")
                else if (!c.showPinPad()) c.log("exit combo: the PIN pad could not open")
            } else {
                endForOwner(c)
            }
        } catch (t: Throwable) {
            c.log("exit combo failed", t)
        }
    }

    /** End for the owner at the car. Nothing else shows a failure there, so it is told; success brings OD back. */
    private fun endForOwner(c: Car) {
        val ended = try {
            c.end()
        } catch (t: Throwable) {
            c.log("exit combo: End failed", t)
            false
        }
        if (ended) return
        // On the pool thread: a throw here would end the app, so a notice that can't be shown is only logged.
        try {
            c.sayEndFailed()
        } catch (t: Throwable) {
            c.log("exit combo: the owner could not be told End failed", t)
        }
    }

    /** [car] for a JVM test (null: the head unit's), with a fresh watcher. */
    internal fun carForTest(testCar: Car?) {
        synchronized(lock) {
            car = testCar ?: Device
            combo = ExitCombo()
            presses.clear()
            pressWatched = false
            watching = false
            checkedAtMs = -CHECK_IDLE_MS
            faultLogged = false
        }
        idleDownAt.fill(NO_PRESS)
    }

    /** The presses the watcher keeps now, for a JVM test. */
    internal fun pressesForTest(): Int = synchronized(lock) { presses.size }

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

        override fun padOpen(): Boolean = PinLockActivity.serviceExitPadOpen()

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
                // End restores everything before it answers, after any tick holding Service Mode: give it time.
                val conn = DaemonHttpClient.open(END_PATH, "POST", 3000, 60_000)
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

        override fun sayEndFailed() {
            // The pad may be gone already: a toast from the app's context, on the main thread.
            val context = KeepAliveAccessibilityService.getInstance()?.applicationContext ?: return
            Handler(Looper.getMainLooper()).post {
                try {
                    Toast.makeText(context, R.string.service_exit_end_failed, Toast.LENGTH_SHORT).show()
                } catch (t: Throwable) {
                    Log.w(TAG, "exit combo: the End failure could not be shown: ${t.message}")
                }
            }
        }

        override fun submit(task: () -> Unit) {
            pool.execute(task)
        }

        override fun log(message: String, error: Throwable?) {
            Log.w(TAG, message, error)
        }
    }
}
