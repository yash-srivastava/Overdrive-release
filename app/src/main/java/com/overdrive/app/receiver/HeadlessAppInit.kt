package com.overdrive.app.receiver

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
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

    /**
     * What MainActivity.onCreate does at boot that needs no screen: the device ID (before the daemons start; they read
     * its file), the storage directories, BYD's background whitelist (with DiLink 5's app-boot entry), the location
     * sidecar and the Service Mode recovery. Returns at once; the work goes on in the background.
     */
    @JvmStatic
    fun run(context: Context) {
        val app = context.applicationContext ?: context
        val adb = shell(app)
        Thread({
            deviceId(app, adb)
            storage(app, adb)
        }, "HeadlessAppInit").start()
        // ActivityThread.systemMain() can block for a minute, and DiLink 5's app-boot bind refuses the main thread.
        Thread({ whitelist(app) }, "HeadlessAppInit-whitelist").start()
        locationSidecar(app)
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

    private fun shell(app: Context): AdbShellExecutor =
        shell ?: synchronized(this) { shell ?: AdbShellExecutor(app).also { shell = it } }

    private fun launcher(app: Context): AdbDaemonLauncher =
        launcher ?: synchronized(this) { launcher ?: AdbDaemonLauncher(app).also { launcher = it } }

    /** MainActivity's device ID: read or made, and written to the file the daemons read. */
    private fun deviceId(app: Context, adb: AdbShellExecutor) {
        try {
            DeviceIdGenerator.init(adb)
            val id = DeviceIdGenerator.generateDeviceId(app)
            Log.i(TAG, "Device ID initialized: ${DeviceIdGenerator.forLog(id)}")
        } catch (e: Exception) {
            Log.e(TAG, "Device ID setup failed: ${e.message}")
        }
    }

    /** MainActivity.setupStorageDirectories, without the permission dialog and the All-files settings screen. */
    private fun storage(app: Context, adb: AdbShellExecutor) {
        try {
            if (StorageSetup.checkStoragePermission(app)) {
                StorageSetup.setupDirectories()
                return
            }
            // Below Android 11 only the runtime permission dialog grants it, and the visit shows none.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                Log.w(TAG, "No storage permission; it is not asked for during a hidden Service Mode visit")
                return
            }
            // Android 11+: the directories in legacy mode now, as MainActivity makes them, then the silent grant.
            StorageSetup.setupDirectories()
            StorageSetup.tryGrantViaAppOps(app, adb) { granted ->
                try {
                    if (granted) StorageSetup.setupDirectories()
                    else Log.w(TAG, "All-files access not granted; it is not asked for during a hidden Service Mode visit")
                } catch (e: Exception) {
                    Log.e(TAG, "Storage setup after the grant failed: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Storage setup failed: ${e.message}")
        }
    }

    /** MainActivity's BYD background whitelist: ACC whitelist and data cache, or DiLink 5's grants through the daemon. */
    private fun whitelist(app: Context) {
        try {
            if (!BydDataCacheWhitelist.applyAll(app)) {
                Log.e(TAG, "Background access was not applied: " +
                    (BydDataCacheWhitelist.getLastApplyFailure() ?: "unknown failure"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "BYD whitelist error: ${e.message}")
        }
    }

    /** MainActivity's location sidecar: the location grants, power settings and ACC whitelist, then the service. */
    private fun locationSidecar(app: Context) {
        try {
            launcher(app).startLocationSidecarService(object : AdbDaemonLauncher.LaunchCallback {
                override fun onLog(message: String) = Unit

                override fun onLaunched() = Unit

                override fun onError(error: String) {
                    Log.w(TAG, "Location sidecar not started: $error")
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "Location sidecar not started: ${e.message}")
        }
    }
}
