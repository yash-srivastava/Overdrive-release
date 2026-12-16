package com.overdrive.app.receiver

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import com.overdrive.app.launcher.AdbDaemonLauncher
import com.overdrive.app.launcher.AdbShellExecutor
import com.overdrive.app.server.ServiceModeAppRecovery
import com.overdrive.app.storage.StorageSetup
import com.overdrive.app.ui.daemon.DaemonStartupManager
import com.overdrive.app.updater.AppUpdater
import com.overdrive.app.updater.UpdateLifecycle
import com.overdrive.app.util.BydDataCacheWhitelist
import com.overdrive.app.util.DeviceIdGenerator
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MainActivity's boot work without MainActivity, for a hidden Service Mode visit ("Hide OverDrive"): the visit turns
 * MainActivity off, and no OverDrive screen may appear. BootReceiver runs [run] where it would open MainActivity
 * minimized at boot, and [afterUpdate] where it would open it again after an update. Each step calls what
 * MainActivity calls, without its screens: no permission dialog, no settings screen, no message on the head unit.
 * The daemons, the keep-alive service and the revival alarm start without MainActivity already.
 */
object HeadlessAppInit {
    private const val TAG = "HeadlessAppInit"

    /** How long MainActivity waits for the post-update reset to answer before it starts the daemons anyway. */
    private const val RESET_WATCHDOG_MS = 30_000L

    // This process's shell and launcher for the steps below, each made once and kept, as MainActivity keeps its own.
    @Volatile
    private var shell: AdbShellExecutor? = null

    @Volatile
    private var launcher: AdbDaemonLauncher? = null

    // Each one-shot step runs once per boot burst ([BootStep]): the broadcasts of one boot, one inside the restart
    // debounce among them, never run it twice, and the next boot broadcast (a DiLink 5 quickboot wake, whose launch is
    // kept to re-apply the background grants) runs it again. A step is done only once it really succeeded.
    private val deviceIdStep = BootStep()
    private val storageStep = BootStep()
    private val whitelistStep = BootStep()
    private val sidecarStep = BootStep()

    /**
     * What MainActivity.onCreate does at boot that needs no screen: the device ID (before the daemons start; they read
     * its file), the storage directories, BYD's background whitelist (with DiLink 5's app-boot entry), the location
     * sidecar and the Service Mode recovery. Returns at once; the work goes on in the background. Each step once per
     * boot burst, after the user is unlocked ([BootStep]); the recovery at every call.
     */
    @JvmStatic
    fun run(context: Context) {
        val app = context.applicationContext ?: context
        // Before the user is unlocked (LOCKED_BOOT_COMPLETED) MainActivity can't run either, and these steps would meet
        // locked storage: they wait for the boot broadcast after the unlock, inside the restart debounce or after it.
        if (userUnlocked(app)) {
            val now = now()
            val adb = shell(app)
            val id = deviceIdStep.claim(now)
            val dirs = storageStep.claim(now)
            if (id || dirs) {
                Thread({
                    if (id) {
                        var done = false
                        try {
                            done = deviceId(app, adb)
                        } finally {
                            deviceIdStep.finish(done, now())
                        }
                    }
                    if (dirs) storage(app, adb)
                }, "HeadlessAppInit").start()
            }
            // ActivityThread.systemMain() can block for a minute, and DiLink 5's app-boot bind refuses the main thread.
            if (whitelistStep.claim(now)) {
                Thread({
                    var done = false
                    try {
                        done = whitelist(app)
                    } finally {
                        whitelistStep.finish(done, now())
                    }
                }, "HeadlessAppInit-whitelist").start()
            }
            if (sidecarStep.claim(now)) locationSidecar(app)
        } else {
            Log.i(TAG, "The user isn't unlocked yet: the boot work waits for the boot broadcast after the unlock")
        }
        // Its own in-flight guard; it checks the visit again at every call.
        ServiceModeAppRecovery.tryRestore(app)
    }

    /**
     * MainActivity's post-update work without it, in this order: the boot work above, UpdateLifecycle.hardResetDaemons,
     * the daemon start, then the update markers ([startAfterReset]), those in MainActivity's own order. MainActivity
     * clears the markers before it starts the daemons; here they come after, so a marker that can't be cleared never
     * holds the daemons back.
     * After an update the daemons stay down until this runs: the keep-alive service leaves them to it while the
     * markers are set. As MainActivity does, the daemons start anyway when the reset has not answered within
     * [RESET_WATCHDOG_MS].
     */
    @JvmStatic
    fun afterUpdate(context: Context) {
        val app = context.applicationContext ?: context
        run(app)
        val main = Handler(Looper.getMainLooper())
        val started = AtomicBoolean(false)
        val watchdog = Runnable {
            if (started.compareAndSet(false, true)) {
                Log.w(TAG, "The post-update reset did not answer within ${RESET_WATCHDOG_MS / 1000} s; " +
                    "starting the daemons anyway")
                startAfterReset(app)
            }
        }
        val reset = Runnable {
            main.removeCallbacks(watchdog)
            if (started.compareAndSet(false, true)) startAfterReset(app)
        }
        main.postDelayed(watchdog, RESET_WATCHDOG_MS)
        try {
            // It answers on the shell's thread; every startOnBoot caller runs on the main thread.
            UpdateLifecycle.hardResetDaemons(app) { main.post(reset) }
        } catch (e: Exception) {
            Log.w(TAG, "Post-update reset failed (${e.message}); starting the daemons")
            main.post(reset)
        }
    }

    /**
     * On the main thread, after the reset: the daemons, then the update markers. The markers are cleared in
     * MainActivity's own order (its post-update path): the failed install's error before the just-updated flag, so a
     * failed install clears the flag first. After a successful update the Telegram hint is planted as MainActivity
     * plants it, so the bot's next tunnel message says OverDrive was updated.
     */
    private fun startAfterReset(app: Context) {
        try {
            DaemonStartupManager.startOnBoot(app)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start daemons: ${e.message}")
        }
        // The markers live in files and preferences: read and cleared off the main thread.
        Thread({
            try {
                val failure = AppUpdater.consumeFailedUpdateError(app)
                if (failure != null) Log.w(TAG, "The update did not install: $failure")
                val updated = AppUpdater.consumeJustUpdatedVersion(app)
                if (updated != null) {
                    // The installed label, else the shown version, as MainActivity's post-update path writes it.
                    val shown = if (updated.isNotEmpty()) updated else AppUpdater.getDisplayVersion(app)
                    val hintFile = UpdateLifecycle.TELEGRAM_POST_UPDATE_HINT_FILE
                    launcher(app).executeShellCommand(
                        "echo '$shown' > $hintFile",
                        object : AdbDaemonLauncher.LaunchCallback {
                            override fun onLog(message: String) = Unit

                            override fun onLaunched() = Unit

                            override fun onError(error: String) {
                                Log.w(TAG, "Telegram post-update hint not planted: $error")
                            }
                        },
                    )
                    Log.i(TAG, "Post-update markers cleared")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Post-update markers not cleared: ${e.message}")
            }
        }, "HeadlessAppInit-markers").start()
    }

    /**
     * One of [run]'s one-shot steps: run once per boot burst, never twice at once. The broadcasts of one boot
     * (LOCKED_BOOT_COMPLETED, BOOT_COMPLETED, QUICKBOOT_POWERON, one inside the restart debounce among them) come
     * within [BURST_MS] and run it once; a boot broadcast after that (a DiLink 5 quickboot wake reaching a process
     * that survived) runs it again. A run that failed gives it back at once. Times are elapsed ms.
     */
    class BootStep {
        private var running = false
        private var doneAtMs = NEVER

        /** Whether a call at [nowMs] runs the step; when true it is the caller's until [finish]. */
        @Synchronized
        fun claim(nowMs: Long): Boolean {
            if (running) return false
            if (doneAtMs != NEVER && nowMs >= doneAtMs && nowMs - doneAtMs < BURST_MS) return false
            running = true
            return true
        }

        /** The run is over at [nowMs]: [done] when it really succeeded, which then stands for this boot burst. */
        @Synchronized
        fun finish(done: Boolean, nowMs: Long) {
            running = false
            doneAtMs = if (done) nowMs else NEVER
        }

        companion object {
            /** A step done less than this ago isn't run again: the same boot's later broadcasts come within it. */
            const val BURST_MS = 30_000L
            private const val NEVER = Long.MIN_VALUE
        }
    }

    private fun now(): Long = SystemClock.elapsedRealtime()

    /** The user's credential-encrypted storage is open, as for any MainActivity start; true when it can't be told. */
    private fun userUnlocked(app: Context): Boolean = try {
        app.getSystemService(UserManager::class.java)?.isUserUnlocked != false
    } catch (_: Throwable) {
        true
    }

    private fun shell(app: Context): AdbShellExecutor =
        shell ?: synchronized(this) { shell ?: AdbShellExecutor(app).also { shell = it } }

    private fun launcher(app: Context): AdbDaemonLauncher =
        launcher ?: synchronized(this) { launcher ?: AdbDaemonLauncher(app).also { launcher = it } }

    /** MainActivity's device ID: read or made, and written to the file the daemons read. True when done. */
    private fun deviceId(app: Context, adb: AdbShellExecutor): Boolean {
        return try {
            DeviceIdGenerator.init(adb)
            val id = DeviceIdGenerator.generateDeviceId(app)
            Log.i(TAG, "Device ID initialized: ${DeviceIdGenerator.forLog(id)}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Device ID setup failed: ${e.message}")
            false
        }
    }

    /**
     * MainActivity.setupStorageDirectories, without the permission dialog and the All-files settings screen. Its step
     * is done once the directories are there: with the permission now, else when the silent grant (Android 11 on) has
     * answered and they could be made.
     */
    private fun storage(app: Context, adb: AdbShellExecutor) {
        try {
            if (StorageSetup.checkStoragePermission(app)) {
                storageStep.finish(StorageSetup.setupDirectories(), now())
                return
            }
            // Below Android 11 only the runtime permission dialog grants it, and the visit shows none.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                Log.w(TAG, "No storage permission; it is not asked for during a hidden Service Mode visit")
                storageStep.finish(false, now())
                return
            }
            // Android 11+: the directories in legacy mode now, as MainActivity makes them, then the silent grant.
            StorageSetup.setupDirectories()
            StorageSetup.tryGrantViaAppOps(app, adb) { granted ->
                var done = false
                try {
                    if (granted) {
                        done = StorageSetup.setupDirectories()
                    } else {
                        Log.w(TAG, "All-files access not granted; it is not asked for during a hidden Service Mode visit")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Storage setup after the grant failed: ${e.message}")
                } finally {
                    storageStep.finish(done, now())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Storage setup failed: ${e.message}")
            storageStep.finish(false, now())
        }
    }

    /**
     * MainActivity's BYD background whitelist: ACC whitelist and data cache, or DiLink 5's grants through the daemon.
     * True when applied.
     */
    private fun whitelist(app: Context): Boolean {
        return try {
            val applied = BydDataCacheWhitelist.applyAll(app)
            if (!applied) {
                Log.e(TAG, "Background access was not applied: " +
                    (BydDataCacheWhitelist.getLastApplyFailure() ?: "unknown failure"))
            }
            applied
        } catch (e: Exception) {
            Log.e(TAG, "BYD whitelist error: ${e.message}")
            false
        }
    }

    /**
     * MainActivity's location sidecar: the location grants, power settings and ACC whitelist, then the service. Its
     * step is done once the service has started.
     */
    private fun locationSidecar(app: Context) {
        try {
            launcher(app).startLocationSidecarService(object : AdbDaemonLauncher.LaunchCallback {
                override fun onLog(message: String) = Unit

                override fun onLaunched() = sidecarStep.finish(true, now())

                override fun onError(error: String) {
                    sidecarStep.finish(false, now())
                    Log.w(TAG, "Location sidecar not started: $error")
                }
            })
        } catch (e: Exception) {
            sidecarStep.finish(false, now())
            Log.w(TAG, "Location sidecar not started: ${e.message}")
        }
    }
}
