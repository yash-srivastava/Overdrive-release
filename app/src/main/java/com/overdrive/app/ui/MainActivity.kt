package com.overdrive.app.ui

import com.overdrive.app.diagnostics.bindDebugIndicator

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Gravity
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.ImageButton
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.doOnLayout
import androidx.core.view.doOnPreDraw
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.AppBarConfiguration
import androidx.navigation.ui.navigateUp
import androidx.navigation.ui.setupActionBarWithNavController
// import com.overdrive.app.shell.PrivilegedShellSetup
import com.overdrive.app.storage.StorageSetup
import com.overdrive.app.ui.daemon.DaemonStartupManager
import com.overdrive.app.ui.model.DaemonType
import com.overdrive.app.ui.model.NavigationRailSwipePolicy
import com.overdrive.app.ui.model.TunnelDisplayPolicy
import com.overdrive.app.ui.fragment.SettingsFragment
import com.overdrive.app.ui.navigation.NavigationRailCatalog
import com.overdrive.app.ui.privacy.ScreenshotPrivacyController
import com.overdrive.app.ui.util.NavigationVisibilityPolicy
import com.overdrive.app.ui.util.PreferencesManager
import com.overdrive.app.ui.widget.RailPlateDrawable
import com.overdrive.app.ui.widget.SwipeExpandableRailScrollView
import com.overdrive.app.ui.viewmodel.DaemonsViewModel
import com.overdrive.app.ui.viewmodel.MainViewModel
import com.overdrive.app.launcher.AdbDaemonLauncher
import com.google.android.material.appbar.MaterialToolbar
import android.widget.ImageView
import android.widget.LinearLayout
import com.overdrive.app.R
import com.overdrive.app.util.BydDataCacheWhitelist
import com.overdrive.app.byd.TrafficMonitorPolicy

/**
 * Main activity hosting the M3 navigation-rail shell.
 *
 * Top-level destinations are wired via the rail in setupNavigation(). The
 * old drawer-action handlers (check-update, reset, battery-health,
 * camera-probe, traffic-monitor) are kept private but exposed via
 * `invoke*Action` thin wrappers that the new SettingsFragment / Diagnostics
 * fragment call.
 */
open class MainActivity : AppCompatActivity(), com.overdrive.app.overlay.SetupGuideDialog.Host {

    private lateinit var navController: NavController
    private lateinit var appBarConfiguration: AppBarConfiguration

    private val mainViewModel: MainViewModel by viewModels()
    private val daemonsViewModel: DaemonsViewModel by viewModels()
    private var appUpdater: com.overdrive.app.updater.AppUpdater? = null
    private var updateProgressHandle:
        com.overdrive.app.updater.UpdateDialog.ProgressHandle? = null
    // Every manual check owns one generation from daemon-progress probe through
    // release lookup. A later tap supersedes the older async callbacks so an
    // out-of-order "idle" reply cannot replace a newly reopened progress view.
    private val manualUpdateCheckGeneration =
        java.util.concurrent.atomic.AtomicLong(0L)
    private val activeUpdatePhases = setOf(
        "queued",
        "downloading",
        "verifying",
        "stopping_daemons",
        "installing",
    )

    // Daemon startup manager
    private lateinit var daemonStartupManager: DaemonStartupManager
    private var onboardingHost: com.overdrive.app.onboarding.OnboardingHost? = null
    // lv2-optin: the invitation to try OverDrive Launcher; null once answered and in builds without it.
    private var launcherOptIn: com.overdrive.app.rails.bundle.LauncherOptIn? = null
    private var vehicleSetupAssistant: com.overdrive.app.setup.VehicleSetupAssistant? = null
    // Bounded poll while waiting for an onboarding navigation to commit (~2s total).
    private val NAV_POLL_INTERVAL_MS = 100L
    private val NAV_POLL_MAX_ATTEMPTS = 20
    private val RAIL_COMPACT_WIDTH_DP = 80
    private val RAIL_EXPANDED_WIDTH_DP = 216
    // Rubber-band limits past the expanded and compact widths while dragging.
    private val RAIL_STRETCH_ABOVE_DP = 24
    private val RAIL_STRETCH_BELOW_DP = 12
    private val RAIL_RUBBER_BAND = 0.55f
    private val RAIL_SPRING_STIFFNESS = 500f
    private val RAIL_FLING_DP_PER_S = 800f
    // Labels stay hidden for the first 40% of the slide, then fade in linearly.
    private val RAIL_LABEL_FADE_START = 0.4f
    private val RAIL_SECTION_LABEL_ALPHA = 0.85f
    private val RAIL_SCRIM_ALPHA = 0.32f
    private val RAIL_MARK_COMPACT_SCALE = 0.75f
    private val REMOTE_ROW_TINT_ALPHA = 26
    private val REMOTE_POPOVER_ENTER_MS = 220L
    private val REMOTE_POPOVER_EXIT_MS = 120L
    // The always-pinned rows. Every other key lives in NavigationRailCatalog,
    // which is the set the user can hide.
    private val RAIL_KEY_DASHBOARD = "dashboard"
    private val RAIL_KEY_SETTINGS = "settings"
    private val RAIL_KEY_ABOUT = "about"
    // Docked (landscape) expanded preference; the overlay rail always starts compact.
    private val KEY_RAIL_EXPANDED = "navigation_rail_expanded"
    private val KEY_RAIL_AUTO_OVERRIDE = "navigation_rail_auto_override"

    // Handler + runnable owned by the activity so they can be cancelled in
    // onDestroy() — prevents the periodic update check from leaking the
    // activity instance after recreate.
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // Reuse one Activity-owned worker for the legacy SOH/reset actions. Creating
    // a newSingleThreadExecutor per dialog/action left its core thread alive after
    // each task completed; repeated visits accumulated idle threads.
    private val actionIoExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MainActivity-ActionIO").apply { isDaemon = true }
    }
    // DiLink 5: the RoadSense overlay's config reads, alone, so a contended config lock (up to 10 s) holds up no
    // other work. Its one thread ends when idle.
    private val roadSenseSyncExecutor by lazy {
        java.util.concurrent.ThreadPoolExecutor(1, 1, 10L, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue()) { runnable ->
            Thread(runnable, "MainActivity-RoadSenseSync").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }
    private var updateCheckRunnable: Runnable? = null

    // True while a system-driven boot/update launch is being moved behind
    // the user's current task. The marker is consumed from both cold and
    // singleTop warm intents so a later launcher tap gates normally.
    private var headlessBootSilenceGate: Boolean = false
    private var pinCover: android.view.View? = null
    private var remoteDevSession: Boolean = false

    // UI elements
    private lateinit var toolbar: MaterialToolbar
    private lateinit var navigationRail: LinearLayout
    private lateinit var navigationRailScroll: SwipeExpandableRailScrollView
    // The rail's outer column: brand, scrolling destinations, pinned footer.
    private lateinit var navigationRailContainer: LinearLayout
    private var navigationRailBrand: TextView? = null
    private var navigationRailCollapseRow: LinearLayout? = null
    // Target state; railCommittedExpanded is what the layout currently holds.
    private var navigationRailExpanded = false
    private var railCommittedExpanded: Boolean? = null
    // Docked = landscape push; otherwise the rail overlays the stage over shellRailScrim.
    private var railDockedMode = true
    private var railUserExpanded = true
    private var railAutoCollapsed = false
    private var railAutoCollapseOverridden = false
    private var railSliding = false
    // A finger is driving the rail; any programmatic toggle clears it and wins.
    private var railDragInProgress = false
    private var railVisualWidth = 0f
    private var railDragOrigin = 0f
    private var railPlateVisibleWidth = Int.MAX_VALUE
    private var railLabelsShown: Boolean? = null
    private var railRevealAnimated = false
    private val railSpringValue = FloatValueHolder()
    private var railSpring: SpringAnimation? = null
    private val railClipRect = Rect()
    private var railBackCallback: OnBackPressedCallback? = null
    private var railStage: View? = null
    private var railScrim: View? = null
    private var railBrandMark: View? = null
    private var railDivider: View? = null
    private var railCollapseIcon: View? = null
    private var railRemoteText: View? = null
    private var railLabelViews: List<View> = emptyList()
    private var railSectionViews: List<Pair<View, View>> = emptyList()
    private var railTooltipRows: List<Pair<View, String>> = emptyList()
    private var railPlateRows: List<View> = emptyList()
    private var appBarLayout: View? = null
    private var subPageHeaderVisible = false
    private var contentImmersive = false
    private var remoteHalo: View? = null
    private var remotePopoverContent: View? = null
    private var remotePopover: PopupWindow? = null
    private var remoteProviderLabel: String? = null
    private var themeSnapshotView: ImageView? = null
    private var railItems: List<RailItem> = emptyList()
    private var railActionItems: List<RailActionItem> = emptyList()
    // New interface in Simple mode, read by refreshUiMode(); destination changes reuse it.
    private var railSimple = false
    // Order here must track the include order in both activity_main_new.xml
    // variants; the layouts are what actually place headers among the rows.
    private val railSections = listOf(
        RailSection(
            R.id.railSectionCameras, R.string.rail_section_cameras,
            setOf(
                NavigationRailCatalog.LIVE,
                NavigationRailCatalog.RECORDINGS,
                NavigationRailCatalog.PARKING,
            )
        ),
        RailSection(
            R.id.railSectionControls, R.string.rail_section_controls,
            setOf(
                NavigationRailCatalog.VEHICLE,
                NavigationRailCatalog.PROXIMITY,
                NavigationRailCatalog.SEAT_POSITIONS,
                NavigationRailCatalog.PROJECTION,
                NavigationRailCatalog.CUSTOM_LAYOUTS,
                NavigationRailCatalog.CHARGING,
                NavigationRailCatalog.MAINTENANCE,
            )
        ),
        RailSection(
            R.id.railSectionDriving, R.string.rail_section_driving,
            setOf(
                NavigationRailCatalog.TRIPS,
                NavigationRailCatalog.ROAD_SENSE,
                NavigationRailCatalog.MAP,
                NavigationRailCatalog.WIDGETS,
            )
        ),
        RailSection(
            R.id.railSectionAutomation, R.string.rail_section_automation,
            setOf(
                NavigationRailCatalog.AUTOMATIONS,
                NavigationRailCatalog.KEY_MAPPING,
                NavigationRailCatalog.INTEGRATIONS,
            )
        ),
        RailSection(
            R.id.railSectionSystem, R.string.rail_section_system,
            setOf(
                NavigationRailCatalog.NOTIFICATIONS,
                NavigationRailCatalog.MODULE_FAULTS,
                NavigationRailCatalog.NETWORK,
                NavigationRailCatalog.DIAGNOSTICS,
                RAIL_KEY_SETTINGS,
                RAIL_KEY_ABOUT,
            )
        ),
    )
    private lateinit var tvCurrentUrl: TextView
    private lateinit var urlBar: View
    private lateinit var statusPill: View
    private lateinit var statusIndicator: View
    private lateinit var urlStatusDot: View
    private lateinit var btnCopyUrl: ImageButton
    private var screenshotPrivacyController: ScreenshotPrivacyController? = null
    
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        remoteDevSession = this is RemoteMainActivity &&
            intent?.getBooleanExtra(EXTRA_REMOTE_DEV_SESSION, false) == true

        // The main app must run on the HEAD UNIT (display 0), never the driver
        // cluster. When the OEM cluster projection opens a secondary display, AMS
        // auto-launches the LAUNCHER activity (this one) onto it. If we land on a
        // non-default display, relaunch HEADLESS on display 0 and finish — BEFORE
        // any setContentView / startup work, so nothing partially initialises on
        // the wrong display or steals the foreground from the BYD home screen.
        // Copy the original intent so boot/post-update markers survive the redirect.
        try {
            val did = display?.displayId ?: android.view.Display.DEFAULT_DISPLAY
            if (did != android.view.Display.DEFAULT_DISPLAY && !remoteDevSession) {
                android.util.Log.w(
                    "MainActivity",
                    "launched on display $did — relaunching headlessly on display 0",
                )
                val opts = android.app.ActivityOptions.makeBasic().apply {
                    launchDisplayId = android.view.Display.DEFAULT_DISPLAY
                }
                startActivity(
                    android.content.Intent(this, MainActivity::class.java).apply {
                        action = intent.action
                        putExtras(intent)
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        putExtra(EXTRA_MINIMIZE_ON_START, true)
                    },
                    opts.toBundle()
                )
                finish()
                return
            }
            if (did == android.view.Display.DEFAULT_DISPLAY && remoteDevSession) {
                android.util.Log.w("MainActivity", "refusing RemoteMainActivity on display 0")
                finish()
                return
            }
        } catch (error: Throwable) {
            if (remoteDevSession) {
                android.util.Log.w(
                    "MainActivity",
                    "refusing RemoteMainActivity when display identity is unavailable",
                    error,
                )
                finish()
                return
            }
            // Physical MainActivity keeps the existing best-effort behavior.
        }

        // Consume the marker before any UI work so a cold boot/update launch
        // leaves the foreground immediately while initialization continues.
        val requestedHeadlessLaunch = consumeHeadlessLaunchIntent(intent)
        headlessBootSilenceGate = !remoteDevSession && requestedHeadlessLaunch
        if (headlessBootSilenceGate) {
            android.util.Log.i("MainActivity", "Cold system launch — minimizing to background")
            moveTaskToBack(true)
        }

        setContentView(R.layout.activity_main_new)
        bindDebugIndicator(com.overdrive.app.diagnostics.DebugSessions)
        showThemeSnapshot()

        // Storage setup is posted off the onCreate critical path so a failure
        // (e.g. ROM lacking the All-Files-Access Settings activity on BYD SL7)
        // cannot abort activity launch. See setupStorageDirectories().
        if (!remoteDevSession) window.decorView.post {
            try {
                if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                    // DiLink 5: shared storage can be slow at boot; keep its file I/O off the main thread.
                    Thread({
                        try {
                            setupStorageDirectories()
                        } catch (e: Exception) {
                            android.util.Log.e("MainActivity", "Deferred storage setup failed: ${e.message}", e)
                        }
                    }, "StorageSetup").start()
                } else {
                    setupStorageDirectories()
                }
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "Deferred storage setup failed: ${e.message}", e)
            }
        }

        // Initialize DeviceIdGenerator with ADB executor for file sync
        if (!remoteDevSession) {
            val adbExecutor = com.overdrive.app.launcher.AdbShellExecutor(this)
            com.overdrive.app.util.DeviceIdGenerator.init(adbExecutor)

            // Generate device ID early - this syncs to file for daemon compatibility
            // Must happen BEFORE any daemon starts
            val deviceId = com.overdrive.app.util.DeviceIdGenerator.generateDeviceId(this)
            android.util.Log.i("MainActivity", "Device ID initialized: ${com.overdrive.app.util.DeviceIdGenerator.forLog(deviceId)}")

            // Apply BYD whitelist (ACC + data cache) to prevent background killing
            // CRITICAL: Run on background thread to avoid blocking UI on boot
            // ActivityThread.systemMain() can block for 1+ minute waiting for system services
            Thread {
                try {
                    val applied = BydDataCacheWhitelist.applyAll(this)
                    if (!applied) {
                        android.util.Log.e(
                            "MainActivity",
                            "Background access was not applied: " +
                                (BydDataCacheWhitelist.getLastApplyFailure()
                                    ?: "unknown failure"),
                        )
                    }
                } catch (e: Exception) {
                    android.util.Log.e("MainActivity", "BYD whitelist error: ${e.message}")
                }
            }.start()
        }
        
        // Register the screen-off receiver that locks the PIN session as
        // soon as the panel sleeps. Idempotent — safe to call again on
        // config-change recreate. The receiver is held by the application
        // process so it survives Activity destruction.
        com.overdrive.app.auth.PinSession.ensureScreenOffReceiverRegistered(applicationContext)

        // Gate before any visible state appears. If the PIN is enabled and
        // the session isn't fresh, push PinLockActivity on top right away
        // so MainActivity never paints first. Daemons / surveillance /
        // DeterrentActivity are unaffected — this only governs MainActivity.
        maybeShowPinLock()

        initViews()
        screenshotPrivacyController = ScreenshotPrivacyController(this).also { it.start() }
        setupNavigation(savedInstanceState)
        // A restore (even after process death) replays the original launch intent; only a fresh start obeys it.
        if (savedInstanceState == null) handleNavigateExtra(intent)
        setupCopyButton()
        observeViewModels()
        
        // Initialize daemon startup manager
        daemonStartupManager = DaemonStartupManager(this, daemonsViewModel)
        daemonsViewModel.setStartupManager(daemonStartupManager)
        // A second restore path independent of CameraDaemon.start(): if the
        // daemon is unavailable past the deadline, try authenticated app-side ADB.
        com.overdrive.app.server.ServiceModeAppRecovery.tryRestore(applicationContext)
        
        // Setup ADB auth callback to re-initialize when auth is granted
        if (!remoteDevSession) setupAdbAuthCallback()
        
        // Seed out-of-process revival watchdog so the process gets resurrected
        // if it ever gets force-stopped or OOM-killed without an external event.
        if (!remoteDevSession) try {
            com.overdrive.app.receiver.ProcessRevivalReceiver.schedule(applicationContext)
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "ProcessRevivalReceiver.schedule failed: ${e.message}")
        }
        
        // Start daemons and services
        // Device ID is already synced above via generateDeviceId() which writes to file async
        // The daemon will reload from file when getState() is called
        
        // Start Location Sidecar service (establishes ADB connection)
        if (!remoteDevSession) startLocationSidecarService()
        
        // Initialize daemons after a short delay to allow ADB connection.
        // If this is a post-update launch, run UpdateLifecycle.hardResetDaemons
        // FIRST so any zombie daemons / watchdogs from the previous install are
        // dead before the new daemon launcher starts. See UpdateLifecycle for
        // the sentinel handshake details.
        if (!remoteDevSession) runDaemonStartup(intent, fromOnCreate = true)
        
        // Check traffic monitor status early so drawer shows correct state
        checkTrafficMonitorStatus()
        
        // Check for app updates (delayed to not block startup)
        if (!remoteDevSession) android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            // Clean up any leftover update APK from previous install. Use the
            // shared daemonStartupManager.adbLauncher — allocating a fresh
            // AdbDaemonLauncher here would leak its non-daemon executor + a
            // tunnel-poll scheduler thread on every postDelayed firing.
            daemonStartupManager.adbLauncher.executeShellCommand("rm -f /data/local/tmp/overdrive_update.apk", object : com.overdrive.app.launcher.AdbDaemonLauncher.LaunchCallback {
                override fun onLog(message: String) {}
                override fun onLaunched() {}
                override fun onError(error: String) {}
            })

            // Post-update toasts are consumed by EXACTLY ONE path. On a
            // post-update launch the hardResetDaemons callback drives
            // showPostUpdateToasts(); consuming the same one-shot markers here
            // too could double-fire the toast (the markers clear via async
            // apply()). So only consume here on a NORMAL launch (where the
            // post-update path won't run). The markers survive to the next
            // launch if neither path ran.
            if (!com.overdrive.app.updater.UpdateLifecycle.isPostUpdateLaunch(this, intent)) {
                // Surface failed-install errors first (consumeJustUpdatedVersion
                // returns null when a failure marker is present, so the success
                // toast never fires on a failed install).
                val installError = com.overdrive.app.updater.AppUpdater.consumeFailedUpdateError(this)
                if (installError != null) {
                    Toast.makeText(this, getString(R.string.toast_update_install_failed, updateErrorText(installError)), Toast.LENGTH_LONG).show()
                }

                // Show post-update message if app was just updated.
                // consumeJustUpdatedVersion is the success MARKER and ALSO
                // carries the GitHub label that was installed (PREF_UPDATED_VERSION
                // = remoteVersion). Prefer that label so this toast matches the
                // About row (getDisplayVersion) and /status (getDisplayVersionFromFile),
                // both VERSION_FILE-first. getInstalledVersion() is the BuildConfig
                // identity (braveheart-v26.0 today — versionName is pinned), which
                // would make THIS toast the lone surface showing a stale 26.0 on a
                // braveheart in-place re-upload. Empty marker (remoteVersion was
                // "unknown") → fall through getDisplayVersion (still VERSION_FILE-
                // first, only drops to BuildConfig on a fresh sideload).
                val justUpdated = com.overdrive.app.updater.AppUpdater.consumeJustUpdatedVersion(this)
                if (justUpdated != null) {
                    val shown = if (justUpdated.isNotEmpty()) justUpdated
                                else com.overdrive.app.updater.AppUpdater.getDisplayVersion(this)
                    Toast.makeText(this, getString(R.string.toast_updated_to, shown), Toast.LENGTH_LONG).show()
                }
            }

            checkForAppUpdate()
        }, 10000) // 10 seconds after launch
        
        // Schedule periodic update checks (every 6 hours)
        if (!remoteDevSession) schedulePeriodicUpdateCheck()
        
        // Status overlay: start immediately if permission granted, show guide if not
        if (!remoteDevSession) startStatusOverlay()

        // lv2-optin: the one-time invitation to try OverDrive Launcher (builds that carry it), never over the guide.
        if (!remoteDevSession) {
            launcherOptIn = com.overdrive.app.rails.bundle.LauncherOptIn.attach(
                this, navController, R.id.dashboardFragment,
            ) { onboardingHost?.isRunning == true }
        }
    }
    
    /**
     * Start the status overlay service if overlay permission is granted, and
     * show the setup guide whenever the install/update marker has advanced.
     * The guide must reappear on every install/replace because BYD wipes the
     * autostart whitelist on each install.
     */
    private fun startStatusOverlay() {
        val hasPermission = com.overdrive.app.overlay.StatusOverlayService.hasOverlayPermission(this)
        android.util.Log.i("MainActivity", "Overlay permission: $hasPermission")

        if (hasPermission) {
            com.overdrive.app.overlay.StatusOverlayService.startIfPermitted(this)
        }

        // RoadSense floating overlay (D-024): start only when the feature is enabled.
        // It's a separate window from the status overlay and renders the pill/card.
        syncRoadSenseOverlay()

        // Blind Spot overlay: native hardware-decoded stream view 7/8, shown on
        // turn indicator. Started only when the blindspot feature is enabled.
        syncBlindSpotOverlay()

        // showIfNeeded is no-op when the seen install-time matches the current
        // PackageInfo.lastUpdateTime, so it's safe to call on every launch.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            val guideShown = com.overdrive.app.overlay.SetupGuideDialog.showIfNeeded(this)
            // Sequence the onboarding guide AFTER the setup-guide perms dialog. If the
            // setup guide was shown this launch, wait for the user to clear it before
            // starting onboarding (SetupGuideDialog has no completion callback, so we
            // post on a further delay); otherwise start once the dialog window is free.
            // The host self-gates on OnboardingState.shouldAutoRunNovice() + the parked
            // ACC broadcast, and is sequenced after the PIN gate because startStatusOverlay
            // runs in onCreate after maybeShowPinLock.
            maybeStartOnboarding(if (guideShown) 1500L else 0L)
        }, 2000)
    }

    /** A setup guide that waited on the automatic re-apply doesn't open over the running tour. */
    override fun isGuideHeldOff(): Boolean = onboardingHost?.isRunning == true

    private fun maybeStartOnboarding(delayMs: Long) {
        val runner = Runnable {
            if (isFinishing || isDestroyed) return@Runnable
            // An accepted vehicle setup survives the storage-switch restart; finish it before
            // the guide resumes so the guide sees the applied state. One the car's ignition
            // interrupted waits for the guide's vehicle step or the Diagnostics card instead.
            if (com.overdrive.app.setup.VehicleSetupJournal.isPending(this) &&
                !com.overdrive.app.setup.VehicleSetupJournal.deferred(this) &&
                startVehicleSetup(fromOnboarding = false) { maybeStartOnboarding(0L) }) {
                return@Runnable
            }
            val host = ensureOnboardingHost()
            host.startIfNeeded()
        }
        if (delayMs <= 0L) runOnUiThread(runner)
        else android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(runner, delayMs)
    }

    /**
     * Consume the one-shot marker shared by cold and singleTop warm launches.
     * Stripping it before storing the intent prevents a later task restore from
     * silently treating a real user open as another headless boot.
     */
    private fun consumeHeadlessLaunchIntent(newIntent: android.content.Intent?): Boolean {
        val headless =
            newIntent?.getBooleanExtra(EXTRA_MINIMIZE_ON_START, false) == true
        if (headless) newIntent?.removeExtra(EXTRA_MINIMIZE_ON_START)
        if (newIntent != null) setIntent(newIntent)
        return headless
    }
    
    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        val requestedHeadlessLaunch = consumeHeadlessLaunchIntent(intent)
        val headlessLaunch = !remoteDevSession && requestedHeadlessLaunch
        headlessBootSilenceGate = headlessLaunch

        // Notification/launcher taps carry no headless marker and still gate
        // immediately. Boot/update re-entries keep the gate suppressed until
        // moveTaskToBack drives the matching onPause below.
        if (!headlessLaunch) maybeShowPinLock()
        intent?.let {
            handleNavigateExtra(it)
            // Critical: when MainActivity is already running and the install
            // script's `am start --ez post_update true` re-delivers the
            // intent (singleTop launchMode → onNewIntent, not onCreate), the
            // post-update hard-reset would otherwise be skipped, leaving
            // zombie daemons from the old install alive. Re-run the same
            // flow onCreate uses; runDaemonStartup is idempotent (guarded
            // by daemonStartupRequested + by the sentinel/intent-extra
            // checks inside isPostUpdateLaunch — once the sentinels are
            // consumed, subsequent calls become no-ops).
            if (!remoteDevSession) runDaemonStartup(it, fromOnCreate = false)
        }
        if (headlessLaunch) {
            android.util.Log.i(
                "MainActivity",
                "Warm system launch — minimizing to background",
            )
            moveTaskToBack(true)
        }
    }

    /**
     * Deep-link entry for external surfaces (the OverDrive launcher's glance
     * widgets, notifications). A plain string extra keeps the contract stable
     * across both APKs without sharing code: `--es navigate_to trips`.
     * The extra is STRIPPED once consumed, and onCreate skips it on a restore (which
     * replays the original launch intent), so it never replays over the user's later state.
     * Unknown values are ignored (forward/backward compatible).
     */
    private fun handleNavigateExtra(intent: android.content.Intent) {
        val raw = intent.getStringExtra(EXTRA_NAVIGATE_TO) ?: return
        intent.removeExtra(EXTRA_NAVIGATE_TO)
        setIntent(intent)
        val parsed = NavigateTarget.parse(raw) ?: return
        val target = parsed.page
        if (target == "assistant_briefing" || target == "assistant_voice") {
            // Trip Briefing's "Name this place": the Assistant page, opened on its Trip Briefing tab. The home's MIC chip
            // while only the voice assistant has the microphone: the same page at the voice assistant's settings (its
            // "voice" tab is the Provider tab scrolled to that card).
            val tab = if (target == "assistant_voice") "voice" else "briefing"
            val open = currentNavFragment() as? com.overdrive.app.ui.fragment.WebViewFragment
            if (navController.currentDestination?.id == R.id.genAiFragment &&
                open?.view != null && open.isForPagePath("/assistant")
            ) {
                open.showPagePath("/assistant#$tab")
                return
            }
            // The tab goes in its own argument so no #briefing pins later reloads to it.
            navigateToRailDestination(
                R.id.genAiFragment,
                android.os.Bundle().apply {
                    putString("page_path", "/assistant")
                    putString(com.overdrive.app.ui.fragment.WebViewFragment.ARG_PAGE_TAB, tab)
                },
            )
            return
        }
        // The home's MIC chip while the web console listens to the cabin: Settings at its Status overlay section, whose
        // Remote communication card has the listener's switch.
        if (target == "remote_communication") {
            navigateToRailDestination(
                R.id.settingsFragment,
                android.os.Bundle().apply {
                    putString(
                        com.overdrive.app.ui.fragment.SettingsFragment.KEY_SECTION,
                        com.overdrive.app.ui.fragment.SettingsFragment.SECTION_OVERLAY,
                    )
                },
            )
            return
        }
        // lv2-fixmisc: the launcher's Departure card: the vehicle page with its Climate panel open on the
        // preconditioning schedule (the booking the card shows).
        if (target == "departure") {
            val open = currentNavFragment() as? com.overdrive.app.ui.fragment.WebViewFragment
            if (navController.currentDestination?.id == R.id.vehicleControlFragment &&
                open?.view != null && open.isForPagePath("/vehicle-control")
            ) {
                open.showPagePath("/vehicle-control#schedule")
                return
            }
            navigateToRailDestination(
                R.id.vehicleControlFragment,
                android.os.Bundle().apply {
                    putString("page_path", "/vehicle-control")
                    putString(com.overdrive.app.ui.fragment.WebViewFragment.ARG_PAGE_TAB, "schedule")
                },
            )
            return
        }
        // lv2-fixux: the launcher's Customise > Units: the notifications page's Vehicle tab, where the tyre
        // pressure unit is set.
        if (target == "notifications") {
            val open = currentNavFragment() as? com.overdrive.app.ui.fragment.WebViewFragment
            if (navController.currentDestination?.id == R.id.notificationsFragment &&
                open?.view != null && open.isForPagePath("/notifications")
            ) {
                open.showPagePath("/notifications#vehicle")
                return
            }
            navigateToRailDestination(
                R.id.notificationsFragment,
                android.os.Bundle().apply {
                    putString("page_path", "/notifications")
                    putString(com.overdrive.app.ui.fragment.WebViewFragment.ARG_PAGE_TAB, "vehicle")
                },
            )
            return
        }
        // lv2-fixmisc: the launcher's Sentry card: the recordings on their Surveillance (sentry events) segment.
        // lv2-sentry: with an event ("sentry:<id>"), that event's clip in the player over them; the list stays as the
        // fallback when the clip can't be found.
        if (target == "sentry") {
            navigateToRailDestination(R.id.recordingsFragment, android.os.Bundle().apply { putString("filter", "sentry") })
            parsed.clipId?.let(::openSentryClip)
            return
        }
        val destinationId = when (target) {
            "trips" -> R.id.tripsFragment
            "charging" -> R.id.chargingFragment
            "maintenance" -> R.id.maintenanceFragment
            "roadsense" -> R.id.roadSenseFragment
            "widgets" -> R.id.widgetsFragment
            "custom_layouts" -> R.id.customLayoutsFragment
            "recordings" -> R.id.recordingsFragment
            "parking" -> R.id.parkingFragment
            "live" -> R.id.liveViewFragment
            "vehicle" -> R.id.vehicleControlFragment
            "dashboard" -> R.id.dashboardFragment
            "assistant" -> R.id.genAiFragment
            "automations" -> R.id.automationsFragment // lv2-fixmisc: the launcher's Shortcuts card
            "seats" -> R.id.seatPositionsFragment // lv2-fixmisc: the launcher's Seats card
            else -> return
        }
        // navigateToRailDestination self-defers via pendingRailDestination when
        // FragmentManager state is saved, so this is safe from onCreate/onNewIntent.
        navigateToRailDestination(destinationId)
    }

    // ── lv2-sentry: the launcher's Sentry card's event clip ─────────────────────────────────────────────────────

    private var sentryClipRequest = 0
    private var pendingSentryClip: android.os.Bundle? = null

    /**
     * Plays recording [clipId] in the player, once the recordings index names it among the newest Sentry and proximity
     * clips; the Sentry list under it is the fallback. The newest request wins; a late answer is dropped.
     */
    private fun openSentryClip(clipId: String) {
        val request = ++sentryClipRequest
        Thread({
            val clip = findSentryClip(clipId)
            runOnUiThread {
                if (request != sentryClipRequest || isFinishing || isDestroyed || clip == null) return@runOnUiThread
                showSentryClip(android.os.Bundle().apply {
                    putString(com.overdrive.app.ui.fragment.VideoPlayerFragment.ARG_VIDEO_PATH, clip.playbackSource)
                    putString(
                        com.overdrive.app.ui.fragment.VideoPlayerFragment.ARG_VIDEO_TITLE,
                        com.overdrive.app.ui.util.RecordingUiText.headline(this@MainActivity, clip),
                    )
                })
            }
        }, "OpenSentryClip").start()
    }

    /** The clip [clipId] among the newest Sentry and proximity clips, or null. Blocks: a background thread only. */
    private fun findSentryClip(clipId: String): com.overdrive.app.ui.model.RecordingFile? {
        val filter = com.overdrive.app.ui.util.RecordingsApiClient.Filter(types = setOf("sentry", "proximity"))
        for (attempt in 0 until 3) {
            val page = com.overdrive.app.ui.util.RecordingsApiClient.fetchRecordings(filter, 1, 50)
            page?.recordings?.firstOrNull { it.recordingId == clipId }?.let { return it }
            // a warming, reconciling or reconnecting index may name it a moment later
            if (page != null && !page.warming && !page.reconciling && !page.indexUnavailable) return null
            if (attempt < 2) {
                try {
                    Thread.sleep(1_200L)
                } catch (_: InterruptedException) {
                    return null
                }
            }
        }
        return null
    }

    private fun showSentryClip(args: android.os.Bundle) {
        // Navigation can't commit once state is saved: onResume plays it.
        if (supportFragmentManager.isStateSaved) {
            pendingSentryClip = args
            return
        }
        pendingSentryClip = null
        try {
            navController.navigate(
                R.id.action_global_videoPlayer,
                args,
                com.overdrive.app.ui.util.NavOptionsExt.m3SharedAxisZ(),
            )
        } catch (_: IllegalArgumentException) {
            // Destination not in graph: defensive only.
        } catch (_: IllegalStateException) {
            if (supportFragmentManager.isStateSaved) pendingSentryClip = args
        }
    }

    /**
     * Single source of truth for "MainActivity wants daemons running."
     * Idempotent across onCreate / onNewIntent / ADB-auth-granted callbacks:
     *   - daemonStartupCoordinator guards against duplicate concurrent runs
     *   - the underlying UpdateLifecycle sentinels are one-shot so a second
     *     call after the post-update reset becomes a normal startup
     *
     * The 1-second postDelayed gives ADB / device-id sync time to settle.
     */
    private fun runDaemonStartup(intent: android.content.Intent?, fromOnCreate: Boolean) {
        val marked = com.overdrive.app.updater.UpdateLifecycle
            .isPostUpdateLaunch(this, intent)
        if (intent?.getBooleanExtra(
                com.overdrive.app.updater.UpdateLifecycle.EXTRA_POST_UPDATE,
                false,
            ) == true
        ) {
            intent.removeExtra(com.overdrive.app.updater.UpdateLifecycle.EXTRA_POST_UPDATE)
            setIntent(intent)
        }
        // Skip the postDelayed boilerplate when called from onNewIntent for
        // a non-post-update intent — daemons are already up from onCreate
        // and re-running initializeOnAppLaunch() in that case just churns.
        if (!fromOnCreate && !marked) {
            android.util.Log.d("MainActivity",
                "runDaemonStartup: onNewIntent without post-update marker — no-op")
            return
        }

        synchronized (daemonStartupCoordinator) {
            if (daemonStartupCoordinator.inFlight) {
                android.util.Log.i("MainActivity",
                    "runDaemonStartup: another startup pass is in flight — skipping")
                return
            }
            daemonStartupCoordinator.inFlight = true
        }

        // Defensive sentinel cleanup. Gated by the inFlight guard above so
        // duplicate onNewIntent calls don't fire redundant ADB rms while
        // another startup pass is already running. Routes through
        // daemonStartupManager's shared AdbDaemonLauncher — see
        // DaemonStartupManager.clearStaleSentinels for the contract.
        daemonStartupManager.clearStaleSentinels()

        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            Thread {
                try {
                    try {
                        val synced = com.overdrive.app.util.DeviceIdGenerator
                            .syncDeviceIdToFileSync(this)
                        android.util.Log.i("MainActivity", "Device ID sync result: $synced")
                    } catch (e: Exception) {
                        android.util.Log.e("MainActivity", "Device ID sync error: ${e.message}")
                    }

                    val startDaemons = Runnable {
                        runOnUiThread {
                            daemonStartupManager.initializeOnAppLaunch()
                            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                daemonStartupManager.checkAllDaemonStatuses()
                            }, 3000)
                        }
                    }

                    val isPostUpdate = marked || com.overdrive.app.updater.UpdateLifecycle
                        .claimManualInstall(this)
                    if (isPostUpdate) {
                        // Watchdog: if hardResetDaemons silently drops its
                        // callback (synchronous throw inside the launcher,
                        // unexpected shell exec failure mode), the inFlight
                        // flag would otherwise stay true forever and block
                        // every subsequent runDaemonStartup call from
                        // onNewIntent. 30s is well past hardResetDaemons'
                        // observed worst-case (~5-8s for the shell sweep
                        // plus the 1s settle) so this only fires on a
                        // real silent-drop bug, not on slow happy paths.
                        //
                        // The watchdog Runnable is captured into
                        // daemonStartupCoordinator.pendingWatchdog so
                        // onDestroy can cancel it — otherwise the lambda
                        // captures `this@MainActivity` and leaks the
                        // activity for up to 30s after a backout.
                        val callbackFired = java.util.concurrent.atomic.AtomicBoolean(false)
                        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                        val watchdog = Runnable {
                            if (isFinishing || isDestroyed) {
                                if (callbackFired.compareAndSet(false, true)) {
                                    synchronized (daemonStartupCoordinator) {
                                        daemonStartupCoordinator.inFlight = false
                                        daemonStartupCoordinator.pendingWatchdog = null
                                    }
                                }
                                return@Runnable
                            }
                            if (callbackFired.compareAndSet(false, true)) {
                                android.util.Log.w("MainActivity",
                                    "runDaemonStartup: hardResetDaemons callback never fired " +
                                    "within 30s — proceeding with daemon startup anyway")
                                try { showPostUpdateToasts() } catch (_: Exception) {}
                                startDaemons.run()
                                synchronized (daemonStartupCoordinator) {
                                    daemonStartupCoordinator.inFlight = false
                                    daemonStartupCoordinator.pendingWatchdog = null
                                }
                            }
                        }
                        synchronized (daemonStartupCoordinator) {
                            daemonStartupCoordinator.pendingWatchdog = watchdog
                            daemonStartupCoordinator.watchdogHandler = mainHandler
                        }
                        mainHandler.postDelayed(watchdog, 30_000)
                        com.overdrive.app.updater.UpdateLifecycle.hardResetDaemons(this) {
                            if (callbackFired.compareAndSet(false, true)) {
                                synchronized (daemonStartupCoordinator) {
                                    daemonStartupCoordinator.pendingWatchdog?.let {
                                        daemonStartupCoordinator.watchdogHandler
                                            ?.removeCallbacks(it)
                                    }
                                    daemonStartupCoordinator.pendingWatchdog = null
                                }
                                if (isFinishing || isDestroyed) {
                                    synchronized (daemonStartupCoordinator) {
                                        daemonStartupCoordinator.inFlight = false
                                    }
                                    return@hardResetDaemons
                                }
                                try {
                                    showPostUpdateToasts()
                                } finally {
                                    startDaemons.run()
                                    synchronized (daemonStartupCoordinator) {
                                        daemonStartupCoordinator.inFlight = false
                                    }
                                }
                            }
                        }
                    } else {
                        startDaemons.run()
                        synchronized (daemonStartupCoordinator) {
                            daemonStartupCoordinator.inFlight = false
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("MainActivity",
                        "runDaemonStartup error: ${e.message}", e)
                    synchronized (daemonStartupCoordinator) {
                        daemonStartupCoordinator.inFlight = false
                    }
                }
            }.start()
        }, 1000)
    }

    /**
     * Show "updated to vX" / "install failed" toasts after a post-update
     * hard-reset. Plants the Telegram hint file when an update succeeded
     * so the next tunnel-URL message includes the new version.
     *
     * Both consume* methods clear their backing markers, so calling this
     * twice in one process lifetime fires toasts only once.
     */
    // The detached install script records the storage error in English.
    private fun updateErrorText(error: String): String =
        if (com.overdrive.app.updater.AppUpdater.isStorageError(error)) getString(R.string.update_storage_low) else error

    private fun showPostUpdateToasts() {
        val installError = com.overdrive.app.updater.AppUpdater
            .consumeFailedUpdateError(this)
        if (installError != null) {
            runOnUiThread {
                Toast.makeText(this,
                    getString(R.string.toast_update_install_failed, updateErrorText(installError)),
                    Toast.LENGTH_LONG).show()
            }
        }
        val justUpdated = com.overdrive.app.updater.AppUpdater
            .consumeJustUpdatedVersion(this)
        if (justUpdated != null) {
            // Marker non-null = update succeeded; DISPLAY the installed GitHub
            // label the marker carries (PREF_UPDATED_VERSION = remoteVersion) so
            // this toast — and the Telegram post-update hint planted from `shown`
            // below — match the About row (getDisplayVersion) and /status
            // (getDisplayVersionFromFile), both VERSION_FILE-first. The old
            // getInstalledVersion() returns the pinned BuildConfig identity
            // (braveheart-v26.0), which is stale on a braveheart in-place
            // re-upload. Empty marker → getDisplayVersion (VERSION_FILE-first).
            val shown = if (justUpdated.isNotEmpty()) justUpdated
                        else com.overdrive.app.updater.AppUpdater.getDisplayVersion(this)
            runOnUiThread {
                Toast.makeText(this,
                    getString(R.string.toast_updated_to, shown),
                    Toast.LENGTH_LONG).show()
            }
            try {
                // Reuse the shared adbLauncher; see comment at the rm site
                // for why allocating a fresh one here leaks resources.
                val hintFile = com.overdrive.app.updater
                    .UpdateLifecycle.TELEGRAM_POST_UPDATE_HINT_FILE
                daemonStartupManager.adbLauncher.executeShellCommand(
                    "echo '$shown' > $hintFile",
                    object : com.overdrive.app.launcher
                        .AdbDaemonLauncher.LaunchCallback {
                        override fun onLog(message: String) {}
                        override fun onLaunched() {}
                        override fun onError(error: String) {}
                    }
                )
            } catch (e: Exception) {
                android.util.Log.w("MainActivity",
                    "Failed to plant Telegram post-update hint: ${e.message}")
            }
        }
    }

    /** Coordinator object shared by onCreate / onNewIntent so concurrent
     *  startup attempts collapse into one. inFlight is reset in every
     *  terminal branch (success, hard-reset done, error path).
     *  pendingWatchdog/watchdogHandler are tracked so onDestroy can
     *  cancel an in-flight 30s watchdog and avoid leaking the Activity. */
    private val daemonStartupCoordinator = DaemonStartupCoordinator()
    private class DaemonStartupCoordinator {
        @Volatile var inFlight: Boolean = false
        var pendingWatchdog: Runnable? = null
        var watchdogHandler: android.os.Handler? = null
    }

    
    override fun onStart() {
        super.onStart()
        com.overdrive.app.ui.fragment.WebViewTimers.activityStarted()
    }

    override fun onStop() {
        com.overdrive.app.ui.fragment.WebViewTimers.activityStopped()
        super.onStop()
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_UP) {
            com.overdrive.app.diagnostics.DebugTrace.active?.event(
                "ui", "touchUp", 1, "ui.MainActivity#dispatchTouchEvent")
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        screenshotPrivacyController?.refresh()
        com.overdrive.app.diagnostics.DebugTrace.active?.event("ui", "resume", site = "ui.MainActivity#onResume")
        // PIN gate: if Settings → Security has the app lock enabled and the
        // session isn't currently unlocked (or the auto-lock timeout has
        // elapsed since last pause), bring up the lock screen on top of
        // this Activity. We don't finish() — MainActivity remains behind
        // PinLockActivity so unlock returns straight to the user's nav
        // destination. Daemons / surveillance / DeterrentActivity are
        // never affected by this gate.
        maybeShowPinLock()

        // The setup guide stays away when auto-start was re-applied by itself after an update:
        // say so once, on the first real open (not the minimized boot/update launch).
        if (!remoteDevSession && !headlessBootSilenceGate &&
            com.overdrive.app.services.AutoStartReapply.takeDoneNotice(this)) {
            Toast.makeText(this, R.string.setup_autostart_reapplied_notice, Toast.LENGTH_LONG).show()
        }

        // BYD100F drive mode window (#1002): let the daemon float this screen before the car
        // leaves P. Off the main thread; a no-op unless the user opted in.
        if (!remoteDevSession && com.overdrive.app.camera.DiLink100Platform.isByd100f()) {
            Thread({ com.overdrive.app.ui.util.DriveModeWindowClient.notifyResumed() },
                "DriveModeWindowResume").start()
        }

        // Try to start overlay if permission was just granted (user returned from settings)
        if (!remoteDevSession) {
            com.overdrive.app.overlay.StatusOverlayService.startIfPermitted(this)
        }

        // Re-sync the RoadSense overlay on resume: the user may have just toggled
        // RoadSense on/off in the web UI and returned to the app, or granted the
        // overlay permission. Cheap — a no-op if the state already matches.
        if (!remoteDevSession) syncRoadSenseOverlay()
        // The new-interface flags may have changed from the web UI while we were away.
        refreshUiMode()

        // Daemon-ready flush of any pending onboarding operating-mode choice. The
        // auth-granted callback fires BEFORE the user reaches the MODE step (and only
        // once on a stable ADB connection), so it can't be the sole trigger — onResume
        // runs on every return to the app, reliably after the daemon has bound :8080 on
        // any non-first launch. Idempotent + no-op when nothing is pending, and it
        // reconciles against the live config so it never clobbers a later Settings
        // change (see flushPendingOperatingMode).
        if (!remoteDevSession) {
            com.overdrive.app.onboarding.OnboardingHost
                .flushPendingOperatingMode(applicationContext)
        }

        // Re-drive a rail tap that was deferred because it raced Activity state saving. Now
        // resumed, FragmentManager can commit. navigateToRailDestination re-checks isStateSaved
        // and clears the pending value, so this can't loop or fire a stale destination.
        pendingRailDestination?.let { dest ->
            pendingRailDestination = null
            navigateToRailDestination(dest, pendingRailArgs, pendingRailReselect)
        }
        // lv2-sentry: then the Sentry card's clip over it, if its answer came while state was saved
        pendingSentryClip?.let(::showSentryClip)
    }

    /**
     * Start the RoadSense floating overlay when the feature is enabled (and overlay
     * permission is granted), or stop it when disabled. RoadSense persists its
     * `enabled` flag in the UnifiedConfigManager `roadSense` section (cross-UID with
     * the daemon); we forceReload so a just-written daemon/web change is seen. The
     * overlay itself only RENDERS daemon-published state, so starting it while the
     * daemon isn't producing hazards simply shows the idle "scanning" pill.
     */
    private fun syncRoadSenseOverlay() {
        // DiLink 5: this config read (disk and parse) moves off the main thread the cluster HUD may share; the
        // service's own start check still reads there. The start or stop stays on the UI thread.
        if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
            val app = applicationContext
            try {
                roadSenseSyncExecutor.execute {
                    val shouldShow = try {
                        com.overdrive.app.roadsense.config.RoadSenseConfig.snapshot(forceReload = true).overlayShouldShow()
                    } catch (t: Throwable) {
                        // As syncWithConfig(context): an unreadable config stops the overlay.
                        android.util.Log.w("MainActivity", "RoadSense visibility config unavailable - stopping: ${t.message}")
                        false
                    }
                    runOnUiThread {
                        try {
                            com.overdrive.app.roadsense.overlay.RoadSenseOverlayService.syncWithConfig(app, shouldShow)
                        } catch (t: Throwable) {
                            android.util.Log.w("MainActivity", "syncRoadSenseOverlay failed: ${t.message}")
                        }
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.w("MainActivity", "syncRoadSenseOverlay failed: ${t.message}")
            }
            return
        }
        try {
            // One policy owns both the RoadSense master gate and the user's
            // display-only overlay preference.
            com.overdrive.app.roadsense.overlay.RoadSenseOverlayService
                .syncWithConfig(this)
        } catch (t: Throwable) {
            android.util.Log.w("MainActivity", "syncRoadSenseOverlay failed: ${t.message}")
        }
    }

    /**
     * Arm/disarm the NATIVE blind-spot lane to match the `blindspot.enabled` flag.
     * The visual is daemon-side (SurfaceControl layer); the app just POSTs the
     * daemon control surface — no app-process overlay/decoder. The daemon owns
     * show/hide (turn-trigger) and positioning.
     */
    private fun syncBlindSpotOverlay() {
        com.overdrive.app.roadsense.overlay.BlindSpotControl.sync(this)
    }

    override fun onPause() {
        super.onPause()
        com.overdrive.app.diagnostics.DebugTrace.active?.event("ui", "pause", site = "ui.MainActivity#onPause")
        // Consume the one-shot headless-boot silence latch here rather than at
        // the end of onCreate. A minimized boot/post-update launch goes
        // onCreate (latch set, maybeShowPinLock suppressed) → onResume (still
        // suppressed) → onPause (this, as moveTaskToBack backgrounds us). By the
        // time onPause fires the launch's own first onResume has already passed
        // without flashing the PIN, and the NEXT foreground entry — a genuine
        // user open — finds the latch cleared and gates normally. Clearing in
        // onCreate would let that first onResume surface the keypad over the BYD
        // home screen (see the minimize block in onCreate).
        if (headlessBootSilenceGate) {
            headlessBootSilenceGate = false
            android.util.Log.i("MainActivity", "Boot-silence latch consumed on first onPause")
        }
        if (!remoteDevSession) com.overdrive.app.auth.PinSession.notePaused()
        if (isChangingConfigurations) captureThemeSnapshot()
        else if (!remoteDevSession) coverForPinLock()
    }

    /** Leaving with PIN lock on: secure the window and cover it, so recents and the return frame show nothing. */
    private fun coverForPinLock() {
        try {
            if (!com.overdrive.app.auth.PinManager.isEnabled()) return
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            setPinCover(true)
        } catch (t: Throwable) {
            android.util.Log.w("MainActivity", "PIN cover failed: ${t.message}")
        }
    }

    /** Opaque, touch-swallowing view over the whole window while the PIN lock is due. */
    private fun setPinCover(show: Boolean) {
        val root = window.decorView as? android.view.ViewGroup ?: return
        val existing = pinCover
        if (!show) {
            if (existing != null) root.removeView(existing)
            pinCover = null
            return
        }
        if (existing != null) {
            existing.bringToFront()
            return
        }
        val value = android.util.TypedValue()
        val color = if (theme.resolveAttribute(android.R.attr.colorBackground, value, true)
                && value.type >= android.util.TypedValue.TYPE_FIRST_COLOR_INT
                && value.type <= android.util.TypedValue.TYPE_LAST_COLOR_INT) value.data
            else android.graphics.Color.BLACK
        val cover = android.view.View(this).apply {
            setBackgroundColor(color)
            isClickable = true
            isFocusable = true
        }
        root.addView(cover, android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        pinCover = cover
    }

    /**
     * Single source of truth for PIN gating. Called from onCreate, onResume,
     * and onNewIntent; bails fast when the lock is disabled.
     *
     * Two extra side-effects beyond launching PinLockActivity:
     *  1. While the lock is active, FLAG_SECURE is applied to MainActivity's
     *     window. The BYD launcher's recents thumbnail / OS task switcher
     *     would otherwise capture whatever fragment was on screen — which
     *     leaks live-camera, vehicle-control, and dashboard data while
     *     the app is supposedly "locked." FLAG_SECURE causes the
     *     framework to render a black snapshot.
     *  2. The flag is cleared once the session is unlocked (called from
     *     onResume after PinLockActivity returns RESULT_OK).
     *
     * The {@code minimize_on_start} intent extra is set by BootReceiver
     * for headless boot launches that immediately moveTaskToBack to keep
     * the process alive without showing UI. In that path the user isn't
     * present, so we skip the gate — otherwise the lock screen would
     * flash up on top of the BYD home screen at every boot.
     */
    private fun maybeShowPinLock() {
        // Remote Dev View never launches the PIN Activity or mutates the
        // process-wide PinSession. The bridge admits a remote session only
        // while the physical UI is already unlocked.
        if (remoteDevSession) return
        try {
            val pinEnabled = com.overdrive.app.auth.PinManager.isEnabled()
            if (!pinEnabled) {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                setPinCover(false)
                return
            }

            // Headless boot: BootReceiver may launch us with minimize_on_start
            // so the app process exists for daemon stability, but the user
            // isn't there. Skip the lock-screen flash for that one launch —
            // the gate will fire on the user's next foreground entry. The
            // flag is one-shot per Activity instance (latched in onCreate
            // from the original launch intent) and explicitly cleared on
            // any subsequent user-driven foreground entry below.
            //
            // Decide the gate before securing the window: shouldGate re-locks a timed-out session,
            // and the window must already be secure and covered while the PIN screen comes up.
            val gate = !headlessBootSilenceGate && com.overdrive.app.auth.PinSession.shouldGate(
                com.overdrive.app.auth.PinManager.getAutoLockMs())
            val locked = gate || !com.overdrive.app.auth.PinSession.isUnlocked()
            if (locked) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            }
            setPinCover(locked)
            if (gate) {
                val pinIntent = android.content.Intent(this, com.overdrive.app.ui.PinLockActivity::class.java)
                pinIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                startActivity(pinIntent)
            }
        } catch (t: Throwable) {
            android.util.Log.w("MainActivity", "PIN gate check failed: ${t.message}")
        }
    }
    
    /**
     * Setup ADB auth callback to re-initialize daemons when auth is granted.
     * This handles the case where user grants ADB auth after the initial connection attempt failed.
     */
    private fun setupAdbAuthCallback() {
        com.overdrive.app.launcher.AdbShellExecutor.setAuthCallback(object : com.overdrive.app.launcher.AdbShellExecutor.AdbAuthCallback {
            override fun onAuthPending() = Unit
            
            override fun onAuthGranted() {
                runOnUiThread {
                    // Advance the onboarding Step-0 (daemon auth) if it's waiting. This
                    // is the SINGLE process-wide auth callback slot, so we notify the
                    // host here rather than registering a second callback.
                    onboardingHost?.onDaemonAuthGranted()
                        ?: run { com.overdrive.app.onboarding.OnboardingState.get(this@MainActivity).daemonAuthorized = true }
                    
                    // Re-run daemon initialization now that ADB is authorized
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        daemonStartupManager.initializeOnAppLaunch()

                        // Flush any pending operating-mode choice the first-run dialog
                        // couldn't persist before the daemon bound :8080. Decoupled from
                        // the onboarding step lifecycle (survives onboardingComplete), so
                        // an "On only" pick is never silently lost. No-op when nothing is
                        // pending; has its own retry+backoff to tolerate daemon bring-up.
                        com.overdrive.app.onboarding.OnboardingHost
                            .flushPendingOperatingMode(applicationContext)

                        // Check daemon statuses after startup
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            daemonStartupManager.checkAllDaemonStatuses()
                        }, 3000)
                    }, 500)
                    
                    // Re-check traffic monitor now that ADB is available
                    checkTrafficMonitorStatus()
                }
            }
            
            override fun onAuthFailed(error: String) = Unit
        })
    }
    
    /**
     * Check GitHub for app updates and show dialog if available.
     */
    private fun checkForAppUpdate() {
        val updater = com.overdrive.app.updater.AppUpdater(this)
        appUpdater = updater
        updater.checkForUpdate(object : com.overdrive.app.updater.AppUpdater.UpdateCallback {
            override fun onUpdateAvailable(currentVersion: String, newVersion: String, releaseNotes: String) {
                // Don't close updater here — performAppUpdate will use it.
                com.overdrive.app.updater.UpdateDialog.showUpdateAvailable(
                    this@MainActivity, currentVersion, newVersion, releaseNotes,
                    { performAppUpdate(updater) },
                    { updater.close() }  // Dismiss path: release executor + scheduler.
                )
            }

            override fun onNoUpdate(currentVersion: String) {
                // No further use — release per-instance executor.
                updater.close()
            }

            override fun onError(error: String) {
                updater.close()
            }
        })
    }

    /**
     * Manual update check — shows toast if already up to date.
     *
     * Forks on the resolved channel: braveheart keeps the timestamp-based
     * "is an update available?" flow; alpha opens the pick-any version
     * catalog (there is no single "the update" on the archive channel).
     */
    fun checkForAppUpdateManual() {
        Toast.makeText(this, getString(R.string.toast_checking_for_updates), Toast.LENGTH_SHORT).show()
        val checkGeneration = manualUpdateCheckGeneration.incrementAndGet()
        reopenActiveUpdateProgressOr(checkGeneration) {
            checkForAppUpdateManualFresh(checkGeneration)
        }
    }

    /**
     * Query the daemon before starting a new release check. The update itself
     * survives this dialog and even this Activity, so the daemon's progress
     * file is the source of truth—not whether an app-side dialog is visible.
     */
    private fun reopenActiveUpdateProgressOr(
        checkGeneration: Long,
        onNoActiveUpdate: () -> Unit,
    ) {
        Thread({
            val resp = com.overdrive.app.server.DaemonIpcClient.send(
                org.json.JSONObject().put("command", "GET_UPDATE_PROGRESS"),
                5_000,
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (manualUpdateCheckGeneration.get() != checkGeneration) {
                    return@runOnUiThread
                }
                val phase = if (resp?.optBoolean("success", false) == true) {
                    resp.optString("phase", "")
                } else {
                    ""
                }
                if (phase in activeUpdatePhases) {
                    val progress = showUpdateProgressDialog()
                    renderUpdateProgress(progress, resp!!)
                    startUpdateProgressPolling(progress, phase)
                } else {
                    onNoActiveUpdate()
                }
            }
        }, "update-progress-probe").start()
    }

    private fun isCurrentManualUpdateCheck(checkGeneration: Long): Boolean =
        !isFinishing &&
            !isDestroyed &&
            manualUpdateCheckGeneration.get() == checkGeneration

    /** The original release/version lookup, reached only when no install is active. */
    private fun checkForAppUpdateManualFresh(checkGeneration: Long) {
        val updater = com.overdrive.app.updater.AppUpdater(this)
        appUpdater = updater

        val channel = com.overdrive.app.config.UnifiedConfigManager.let {
            it.forceReload(); it.getUpdateChannel()
        }
        if (channel == com.overdrive.app.updater.AppUpdater.CHANNEL_ALPHA) {
            checkAlphaVersions(updater, checkGeneration)
            return
        }

        updater.checkForUpdate(object : com.overdrive.app.updater.AppUpdater.UpdateCallback {
            override fun onUpdateAvailable(currentVersion: String, newVersion: String, releaseNotes: String) {
                if (!isCurrentManualUpdateCheck(checkGeneration)) {
                    updater.close()
                    return
                }
                com.overdrive.app.updater.UpdateDialog.showUpdateAvailable(
                    this@MainActivity, currentVersion, newVersion, releaseNotes,
                    {
                        if (isCurrentManualUpdateCheck(checkGeneration)) {
                            performAppUpdate(updater)
                        } else {
                            updater.close()
                        }
                    },
                    { updater.close() }  // Dismiss path: release executor + scheduler.
                )
            }

            override fun onNoUpdate(currentVersion: String) {
                if (!isCurrentManualUpdateCheck(checkGeneration)) {
                    updater.close()
                    return
                }
                Toast.makeText(this@MainActivity, getString(R.string.toast_app_up_to_date, currentVersion), Toast.LENGTH_LONG).show()
                updater.close()
            }

            override fun onError(error: String) {
                if (!isCurrentManualUpdateCheck(checkGeneration)) {
                    updater.close()
                    return
                }
                Toast.makeText(this@MainActivity, getString(R.string.toast_update_check_failed, updateCheckErrorText(error)), Toast.LENGTH_LONG).show()
                updater.close()
            }
        })
    }

    /**
     * Alpha channel: list the archive, show the single-choice picker, then
     * resolve the chosen tag SERVER-SIDE (prepareInstall, off the UI thread —
     * it does network I/O) before handing off to the shared install flow.
     */
    private fun checkAlphaVersions(
        updater: com.overdrive.app.updater.AppUpdater,
        checkGeneration: Long,
    ) {
        updater.listVersions(object : com.overdrive.app.updater.AppUpdater.VersionListCallback {
            override fun onResult(
                versions: MutableList<com.overdrive.app.updater.AppUpdater.VersionEntry>,
                currentVersion: String
            ) {
                if (!isCurrentManualUpdateCheck(checkGeneration)) {
                    updater.close()
                    return
                }
                com.overdrive.app.updater.UpdateDialog.showVersionPicker(
                    this@MainActivity, versions,
                    object : com.overdrive.app.updater.UpdateDialog.VersionPickListener {
                        override fun onPick(entry: com.overdrive.app.updater.AppUpdater.VersionEntry) {
                            // Pass the chosen tag straight to performAppUpdate —
                            // the daemon's INSTALL_UPDATE resolves it server-side
                            // (prepareInstall) before downloading, so no app-side
                            // prepareInstall is needed (and the app UID's resolve
                            // would just be redundant work the daemon repeats).
                            if (isCurrentManualUpdateCheck(checkGeneration)) {
                                performAppUpdate(updater, entry.tag)
                            } else {
                                updater.close()
                            }
                        }
                        override fun onDismiss() { updater.close() }
                    })
            }

            override fun onError(error: String) {
                if (!isCurrentManualUpdateCheck(checkGeneration)) {
                    updater.close()
                    return
                }
                Toast.makeText(this@MainActivity,
                    getString(R.string.toast_update_check_failed, updateCheckErrorText(error)), Toast.LENGTH_LONG).show()
                updater.close()
            }
        })
    }

    /** AppUpdater reports check failures in English for the log; show them in the app language. */
    private fun updateCheckErrorText(error: String): String {
        val status = com.overdrive.app.updater.AppUpdater.githubHttpStatus(error)
        return when {
            status > 0 -> getString(R.string.update_check_error_github_http, status)
            com.overdrive.app.updater.AppUpdater.isNoApkError(error) ->
                getString(R.string.update_check_error_no_apk)
            com.overdrive.app.updater.AppUpdater.isNetworkError(error) ->
                getString(R.string.update_check_error_unreachable)
            else -> error
        }
    }

    /**
     * Schedule periodic update checks (every 6 hours).
     */
    private fun schedulePeriodicUpdateCheck() {
        // AUTO-UPDATE DISABLED — the periodic 6h check called checkForAppUpdate()
        // which can downloadAndInstall a newer release and silently overwrite a
        // locally-patched build. Turned off so the device stays on the build you
        // flashed. Manual updates still work (Settings → About → Check for
        // updates / invokeCheckForUpdates()). To restore auto-update, revert
        // this method to the periodic postDelayed scheduling.
        updateCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        updateCheckRunnable = null
    }

    /** Show one progress dialog, or reuse the currently visible one. */
    private fun showUpdateProgressDialog():
        com.overdrive.app.updater.UpdateDialog.ProgressHandle {
        updateProgressHandle?.takeIf { it.isShowing }?.let { return it }

        val progress = com.overdrive.app.updater.UpdateDialog.showProgress(this) {
            // "Hide" stops only this Activity's polling. The daemon owns the
            // update and keeps going; pressing Check for updates later queries
            // GET_UPDATE_PROGRESS and reopens this surface.
            updatePollRunnable?.let { mainHandler.removeCallbacks(it) }
            updatePollRunnable = null
            updateProgressHandle = null
        }
        updateProgressHandle = progress
        return progress
    }

    /**
     * Run the install in the DAEMON (UID 2000) via IPC, then poll progress —
     * the same INSTALL_UPDATE → /overdrive_update_progress.json path the webapp
     * and Telegram already use. Why not download in-process: the app UID can't
     * write /data/local/tmp/, so the old in-process path fell back to a shell
     * `wget` that emits no parseable progress — the bar pinned at 15% for the
     * whole download ("stuck at 15%"). The daemon's OkHttp download streams real
     * percent into the shared progress file. This unifies app/web/Telegram on
     * one download+install engine.
     *
     * @param versionTag alpha-pick tag (e.g. "alpha-v26.1"), or null for the
     *                   braveheart available-check install.
     */
    private fun performAppUpdate(updater: com.overdrive.app.updater.AppUpdater,
                                 versionTag: String? = null) {
        // The whole flow runs in the daemon now, so this app-side AppUpdater is
        // only here for its lifecycle (close releases the lazily-allocated ADB
        // executor + tunnel scheduler). Release it once the IPC handoff is done.
        val progress = showUpdateProgressDialog()
        progress.setStep(R.string.update_step_queued, R.drawable.ic_update, 0)

        // Kick off the install via IPC OFF the main thread (DaemonIpcClient.send
        // is synchronous: connect + up to 20s read for the pre-install check).
        Thread {
            val req = org.json.JSONObject().apply {
                put("command", "INSTALL_UPDATE")
                if (!versionTag.isNullOrEmpty()) put("version", versionTag)
            }
            // 25s > daemon's 20s pre-install checkForUpdate wait, so the IPC read
            // doesn't time out before INSTALL_UPDATE replies {status:"scheduled"}.
            val resp = com.overdrive.app.server.DaemonIpcClient.send(req, 25_000)
            runOnUiThread {
                // Activity tore down during the ~25s IPC window (rotation,
                // back-out, recreate) — runOnUiThread does NOT auto-cancel, so
                // bail before touching the progress dialog whose window token is
                // gone (showError on a detached window throws/leaks). Mirrors
                // startUpdateProgressPolling and onReconfigureCameraClicked.
                // Close the updater so its lazy ADB executor/scheduler doesn't
                // leak; the daemon-side install gate self-recovers regardless.
                if (isFinishing || isDestroyed) {
                    updater.close()
                    return@runOnUiThread
                }
                // Hide may have been pressed during the daemon's pre-install
                // check (up to ~25s), and the user may already have reopened a
                // newer dialog. A late reply from this older handoff must not
                // restart a hidden poll or replace the newer dialog's poll.
                if (updateProgressHandle !== progress) {
                    updater.close()
                    return@runOnUiThread
                }
                if (resp == null) {
                    // Daemon down / IPC refused — can't delegate. Surface clearly.
                    progress.showError(getString(R.string.update_error_daemon_down))
                    updater.close()
                    return@runOnUiThread
                }
                val ok = resp.optBoolean("success", false)
                    || "scheduled" == resp.optString("status")
                if (!ok) {
                    val err = resp.optString("error", getString(R.string.errors_network))
                    // The daemon tags the install-gate race with a code (its text is
                    // localized); the English match covers an older daemon.
                    if (resp.optString("code") == "update_in_progress" ||
                        err.contains("already in progress", ignoreCase = true)) {
                        // Race: the preflight saw idle just before another
                        // surface scheduled the update. Attach this dialog to
                        // the daemon's existing job instead of presenting the
                        // install gate as a failure.
                        updater.close()
                        startUpdateProgressPolling(progress)
                        return@runOnUiThread
                    }
                    progress.showError(getString(R.string.update_error_start_failed, err))
                    updater.close()
                    return@runOnUiThread
                }
                // Scheduled. The app-side updater has no more work — the daemon
                // owns download+install. Release its per-instance resources now.
                updater.close()
                startUpdateProgressPolling(progress)
            }
        }.start()
    }

    /** Handle for the active update progress poll loop (so Hide can stop it). */
    private var updatePollRunnable: Runnable? = null

    /**
     * Render one daemon progress snapshot. Returns false for a terminal error,
     * allowing the polling loop to stop without duplicating phase mapping in
     * the "reopen existing update" path.
     */
    private fun renderUpdateProgress(
        progress: com.overdrive.app.updater.UpdateDialog.ProgressHandle,
        resp: org.json.JSONObject,
    ): Boolean {
        val phase = resp.optString("phase", "")
        val percent = resp.optInt("percent", -1)
        when (phase) {
            "error" -> {
                progress.showError(resp.optString("error",
                    resp.optString("message", getString(R.string.errors_network))))
                return false
            }
            "downloading" -> {
                if (percent < 0) {
                    // No Content-Length (CDN/proxy) → indeterminate rather
                    // than a frozen 15%.
                    progress.setIndeterminate(getString(R.string.update_step_downloading))
                } else {
                    // Map 0..100 download into the bar's [15,75].
                    val mapped = 15 + (percent.coerceIn(0, 100) * 60 / 100)
                    progress.setStep(
                        R.string.update_step_downloading,
                        R.drawable.ic_arrow_down,
                        mapped,
                    )
                }
            }
            "verifying" -> progress.setStep(
                R.string.update_step_verifying, R.drawable.ic_check_circle, 75)
            "stopping_daemons" -> progress.setStep(
                R.string.update_step_stopping, R.drawable.ic_update, 85)
            "installing" -> progress.setStep(
                R.string.update_step_installing,
                R.drawable.ic_download_log,
                if (percent == 100) 100 else 95,
            )
            "queued" -> progress.setStep(
                R.string.update_step_queued, R.drawable.ic_update, 0)
            "idle" -> { /* install gate may be ahead of its first progress write */ }
        }
        return true
    }

    /**
     * Poll GET_UPDATE_PROGRESS every 1.5s and drive the progress dialog.
     * Mirrors the webapp's startProgressPolling: render {phase, percent},
     * treat `error` as a hard failure, and treat a daemon disconnect AFTER a
     * terminal phase (stopping_daemons / installing) as success — the install
     * is underway and pm install is tearing the daemon (and soon us) down.
     */
    private fun startUpdateProgressPolling(
        progress: com.overdrive.app.updater.UpdateDialog.ProgressHandle,
        initialPhase: String? = null,
    ) {
        updatePollRunnable?.let { mainHandler.removeCallbacks(it) }
        var consecutiveFailures = 0
        var sawTerminalPhase =
            initialPhase == "stopping_daemons" || initialPhase == "installing"

        val poll = object : Runnable {
            override fun run() {
                Thread {
                    val resp = com.overdrive.app.server.DaemonIpcClient.send(
                        org.json.JSONObject().put("command", "GET_UPDATE_PROGRESS"), 5_000)
                    runOnUiThread {
                        // Activity gone (rotation/finish) — stop, don't touch the
                        // dialog (would leak / throw on a dead window).
                        if (isFinishing || isDestroyed) {
                            updatePollRunnable = null
                            return@runOnUiThread
                        }
                        // If Hide stopped us between dispatch and reply, or a
                        // later reopen replaced this poll with a new generation,
                        // drop the stale reply. Checking only for null is not
                        // enough: Hide → immediate reopen makes the field
                        // non-null again while this old IPC call is still in
                        // flight, allowing the old loop to overwrite/stop the
                        // newly-visible dialog.
                        if (updatePollRunnable !== this) return@runOnUiThread

                        if (resp == null || !resp.optBoolean("success", false)) {
                            consecutiveFailures++
                            // Daemon dying mid-install → after a terminal phase
                            // (stopping_daemons/installing) a disconnect IS the
                            // success signal: pm install is tearing the daemon
                            // (and soon this app) down. 2 failures (~3s) is enough.
                            if (consecutiveFailures >= 2 && sawTerminalPhase) {
                                updatePollRunnable = null
                                progress.setStep(R.string.update_step_installing, R.drawable.ic_download_log, 100)
                                mainHandler.postDelayed({
                                    if (updateProgressHandle === progress) {
                                        updateProgressHandle = null
                                    }
                                    progress.dismiss()
                                }, 2000)
                                return@runOnUiThread
                            }
                            // Non-terminal disconnect (still queued/downloading/
                            // verifying): give up at 4 failures (~6s), matching
                            // the web poller's threshold (update-flow.js
                            // startProgressPolling) so both surfaces declare the
                            // failure at the same point. Unlike the web client
                            // (a separate device that can outlive the head unit's
                            // reinstall and watch for a version bump), this poller
                            // runs ON the head unit — a SUCCESSFUL update kills
                            // this very process, so a non-terminal disconnect that
                            // leaves us alive can only mean the install did NOT
                            // complete. Surface the head-unit-lost copy, aligned
                            // with the web's cannot_reach_headunit message.
                            if (consecutiveFailures >= 4) {
                                updatePollRunnable = null
                                progress.showError(getString(R.string.update_error_lost_headunit))
                                return@runOnUiThread
                            }
                            mainHandler.postDelayed(this, 1500)
                            return@runOnUiThread
                        }
                        consecutiveFailures = 0

                        val phase = resp.optString("phase", "")
                        if (phase == "stopping_daemons" || phase == "installing") sawTerminalPhase = true

                        if (!renderUpdateProgress(progress, resp)) {
                            updatePollRunnable = null
                            return@runOnUiThread
                        }
                        mainHandler.postDelayed(this, 1500)
                    }
                }.start()
            }
        }
        updatePollRunnable = poll
        mainHandler.post(poll)
    }

    /**
     * SOTA: Setup storage directories from the App so it becomes the owner.
     * This ensures both app and daemon can read/write to the directories.
     * On Android 11+, requires MANAGE_EXTERNAL_STORAGE permission.
     * On Android 10 and below, requires WRITE_EXTERNAL_STORAGE runtime permission.
     */
    private fun setupStorageDirectories() {
        android.util.Log.i("MainActivity", "========== CHECKING STORAGE PERMISSION ==========")
        val hasPermission = StorageSetup.checkStoragePermission(this)
        android.util.Log.i("MainActivity", "checkStoragePermission() = $hasPermission")

        if (hasPermission) {
            android.util.Log.i("MainActivity", "Permission OK - calling setupDirectories()")
            val success = StorageSetup.setupDirectories()
            if (success) {
                android.util.Log.i("MainActivity", "Storage directories ready (App is owner)")
            } else {
                android.util.Log.w("MainActivity", "Some storage directories could not be created")
            }
            return
        }

        // On Android 10 and below, the only path is the standard runtime
        // permission dialog for WRITE_EXTERNAL_STORAGE. No MES, no app-ops.
        // Preserve the original behaviour exactly.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            android.util.Log.i("MainActivity", "Pre-R: requesting runtime WRITE_EXTERNAL_STORAGE")
            requestStoragePermissionUi()
            return
        }

        // Android 11+: best-effort directory creation in legacy mode regardless
        // of MES state, so recordings still work on this launch even if MES
        // never lands. With requestLegacyExternalStorage="true" + targetSdk 25,
        // WRITE_EXTERNAL_STORAGE is enough for our own paths under
        // /storage/emulated/0/Overdrive.
        val legacySuccess = StorageSetup.setupDirectories()
        android.util.Log.i("MainActivity", "Legacy-mode setupDirectories success=$legacySuccess")

        // Try the silent app-ops path first (only viable route on BYD SL7 which
        // lacks the All-Files-Access Settings activity). Settings intent is only
        // opened if the app-ops grant fails to land.
        android.util.Log.i("MainActivity", "MES missing - attempting silent app-ops grant via ADB")
        try {
            val adb = com.overdrive.app.launcher.AdbShellExecutor(this)
            StorageSetup.tryGrantViaAppOps(this, adb) { granted ->
                if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                    onAppOpsGrantResult(granted)
                } else {
                    runOnUiThread { onAppOpsGrantResult(granted) }
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "app-ops pre-grant threw, falling back to Settings: ${e.message}")
            requestStoragePermissionUi()
        }
    }

    private fun onAppOpsGrantResult(granted: Boolean) {
        if (granted) {
            android.util.Log.i("MainActivity", "MES granted via app-ops; refreshing directories")
            val success = StorageSetup.setupDirectories()
            android.util.Log.i("MainActivity", "Post-grant setupDirectories success=$success")
            return
        }
        android.util.Log.w("MainActivity", "app-ops grant did not take; falling back to Settings UI")
        requestStoragePermissionUi()
    }

    /** The permission UI needs the main thread; the DiLink 5 storage setup runs off it. */
    private fun requestStoragePermissionUi() {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            fallbackToSettingsRequest()
            return
        }
        runOnUiThread { if (!isFinishing && !isDestroyed) fallbackToSettingsRequest() }
    }

    private fun fallbackToSettingsRequest() {
        when (StorageSetup.requestStoragePermission(this)) {
            StorageSetup.RequestOutcome.REQUESTED_RUNTIME,
            StorageSetup.RequestOutcome.OPENED_SETTINGS -> {
                // Result delivered to onRequestPermissionsResult / onActivityResult.
            }
            StorageSetup.RequestOutcome.UNAVAILABLE -> {
                android.util.Log.w(
                    "MainActivity",
                    "All-Files-Access UI unavailable; staying in legacy storage mode"
                )
            }
        }
    }
    
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        
        if (requestCode == StorageSetup.REQUEST_CODE_STORAGE_PERMISSION) {
            // Android 11+ Settings result
            if (StorageSetup.checkStoragePermission(this)) {
                android.util.Log.i("MainActivity", "Storage permission granted! Creating directories...")
                StorageSetup.setupDirectories()
            } else {
                android.util.Log.e("MainActivity", "Storage permission denied by user")
                Toast.makeText(this, getString(R.string.toast_storage_permission_required), Toast.LENGTH_LONG).show()
            }
        }
    }
    
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        
        if (requestCode == StorageSetup.REQUEST_CODE_RUNTIME_PERMISSION) {
            // Android 10 and below runtime permission result
            val granted = grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            android.util.Log.i("MainActivity", "Runtime permission result: granted=$granted")
            
            if (granted) {
                android.util.Log.i("MainActivity", "Storage permission granted! Creating directories...")
                StorageSetup.setupDirectories()
            } else {
                android.util.Log.e("MainActivity", "Storage permission denied by user")
                Toast.makeText(this, getString(R.string.toast_storage_permission_required), Toast.LENGTH_LONG).show()
            }
        }
    }
    
    /**
     * Auto-start Location Sidecar service for GPS tracking.
     * Uses daemonsViewModel's adbLauncher to avoid multiple ADB auth popups.
     * This runs silently in the background and is monitored by SentryDaemon.
     */
    private fun startLocationSidecarService() {
        daemonsViewModel.startLocationSidecarService(object : AdbDaemonLauncher.LaunchCallback {
            override fun onLog(message: String) = Unit
            
            override fun onLaunched() = Unit
            
            override fun onError(error: String) = Unit
        })
    }
    
    private fun initViews() {
        toolbar = findViewById(R.id.toolbar)
        navigationRail = findViewById(R.id.navigationRail)
        navigationRailScroll = findViewById(R.id.navigationRailScroll)
        navigationRailContainer = findViewById(R.id.navigationRailContainer)
        navigationRailBrand = findViewById(R.id.railBrand)
        navigationRailCollapseRow = findViewById(R.id.railCollapseRow)
        tvCurrentUrl = findViewById(R.id.tvCurrentUrl)
        urlBar = findViewById(R.id.urlBar)
        statusPill = findViewById(R.id.statusPill)
        statusIndicator = findViewById(R.id.statusIndicator)
        urlStatusDot = findViewById(R.id.urlStatusDot)
        btnCopyUrl = findViewById(R.id.btnCopyUrl)
        appBarLayout = findViewById(R.id.appBarLayout)
        railStage = findViewById(R.id.shellStage)
        // shellRailScrim only exists in the overlay (portrait) variant.
        railScrim = findViewById(R.id.shellRailScrim)
        railDockedMode = railScrim == null
        railBrandMark = findViewById(R.id.shellBrandMark)
        railDivider = findViewById(R.id.shellRailDivider)
        railRemoteText = findViewById(R.id.shellRemoteText)
        remoteHalo = findViewById(R.id.shellRemoteHalo)
        // The popover body ships inside the footer; it is shown in a PopupWindow instead.
        remotePopoverContent = findViewById<View>(R.id.shellRemotePopover)?.also { content ->
            (content.parent as? ViewGroup)?.removeView(content)
            content.visibility = View.VISIBLE
        }

        // Brand version + device id used to live in the drawer header; in the
        // rail-based shell they're surfaced on the Dashboard card instead.
    }

    /** Apply a persisted screenshot-privacy change without recreating the activity. */
    fun applyScreenshotPrivacyMode(enabled: Boolean) {
        screenshotPrivacyController?.setEnabled(enabled)
    }

    /** Hide the rail and app bar while a screen fills the window. Any navigation restores them. */
    fun setContentImmersive(immersive: Boolean) {
        if (!::navigationRailContainer.isInitialized) return
        contentImmersive = immersive
        if (immersive) {
            dismissRemotePopover()
            if (!railDockedMode && navigationRailExpanded) {
                setNavigationRailExpanded(false, animate = false)
            } else if (railSliding) {
                settleRailNow()
            }
        }
        navigationRailContainer.visibility = if (immersive) View.GONE else View.VISIBLE
        // The overlay stage reserves the compact rail's slot with a margin.
        val stage = railStage
        val params = stage?.layoutParams as? ViewGroup.MarginLayoutParams
        if (!railDockedMode && stage != null && params != null) {
            val start = if (immersive) 0 else dp(RAIL_COMPACT_WIDTH_DP)
            if (params.marginStart != start) {
                params.marginStart = start
                stage.layoutParams = params
            }
        }
        applySubPageHeader()
    }

    private fun applySubPageHeader() {
        appBarLayout?.visibility =
            if (subPageHeaderVisible && !contentImmersive) View.VISIBLE else View.GONE
    }

    private fun setupNavigation(savedInstanceState: Bundle?) {
        setSupportActionBar(toolbar)

        val navHostFragment = supportFragmentManager
            .findFragmentById(R.id.navHostFragment) as NavHostFragment
        navController = navHostFragment.navController

        // Top-level destinations on the rail — no back arrow on these.
        appBarConfiguration = AppBarConfiguration(
            setOf(
                R.id.dashboardFragment,
                R.id.genAiFragment,
                R.id.liveViewFragment,
                R.id.recordingsFragment,
                R.id.parkingFragment,
                R.id.vehicleControlFragment,
                R.id.remoteAccessFragment,
                R.id.notificationsFragment,
                R.id.seatPositionsFragment,
                R.id.projectionFragment,
                R.id.customLayoutsFragment,
                R.id.tripsFragment,
                R.id.chargingFragment,
                R.id.maintenanceFragment,
                R.id.automationsFragment,
                R.id.keyMappingFragment,
                R.id.integrationsFragment,
                R.id.roadSenseFragment,
                R.id.widgetsFragment,
                R.id.networkFragment,
                R.id.diagnosticsFragment,
                R.id.settingsFragment,
                R.id.settingsAboutFragment
            )
        )

        // The ActionBar wrapper marks the title as explicitly set, which stops
        // AppCompat re-applying the activity label over the destination label.
        setupActionBarWithNavController(navController, appBarConfiguration)

        // Settings is a top-level rail destination, so NavigationUI hides the
        // up caret; it has to be restored when Recordings opens it as a child.
        // The toolbar is a sub-page header: shown only where there is an up caret.
        navController.addOnDestinationChangedListener { _, destination, arguments ->
            com.overdrive.app.diagnostics.DebugTrace.active?.event(
                "ui", "destination", site = "ui.MainActivity#onDestinationChanged"
            ) { put("destinationId", destination.id) }
            val fromRecordings = destination.id == R.id.settingsFragment &&
                arguments?.getBoolean(SettingsFragment.KEY_FROM_RECORDINGS) == true
            if (fromRecordings) {
                supportActionBar?.setDisplayHomeAsUpEnabled(true)
            }
            subPageHeaderVisible = fromRecordings ||
                destination.id !in appBarConfiguration.topLevelDestinations
            setContentImmersive(false)
        }

        setupCustomRail(savedInstanceState)
    }

    /**
     * Bind the custom navigation rail (LinearLayout of @layout/item_rail_destination
     * includes). Material's NavigationRailView caps menu items at 7 in
     * collapsed mode, so we use a plain vertical list of icon+label rows
     * instead. Each row's destination, icon, and label are wired here.
     *
     * Selection sync is driven from the NavController so deep links and
     * code-driven nav also light up the right rail item.
     */
    private fun setupCustomRail(savedInstanceState: Bundle?) {
        // Order mirrors the include order in activity_main_new.xml, which is
        // where the category headers sit between these rows.
        val items = listOf(
            RailItem(RAIL_KEY_DASHBOARD, R.id.railDestDashboard, R.id.dashboardFragment,
                R.drawable.ic_dashboard, R.string.rail_dashboard),
            RailItem(NavigationRailCatalog.ASSISTANT, R.id.railDestAssistant,
                R.id.genAiFragment, R.drawable.ic_smart_toy, R.string.rail_assistant),
            RailItem(NavigationRailCatalog.LIVE, R.id.railDestLive, R.id.liveViewFragment,
                R.drawable.ic_live, R.string.rail_live),
            RailItem(NavigationRailCatalog.RECORDINGS, R.id.railDestRecordings,
                R.id.recordingsFragment, R.drawable.ic_recording, R.string.rail_recordings,
                ownedDestinationIds = setOf(
                    R.id.videoPlayerFragment,
                    R.id.factoryDvrFragment,
                    R.id.surveillanceSettingsWebFragment,
                    R.id.recordingSettingsWebFragment,
                )),
            RailItem(NavigationRailCatalog.PARKING, R.id.railDestParking,
                R.id.parkingFragment, R.drawable.ic_parking, R.string.rail_parking),
            RailItem(NavigationRailCatalog.VEHICLE, R.id.railDestVehicle,
                R.id.vehicleControlFragment,
                R.drawable.ic_vehicle_control, R.string.rail_vehicle),
            RailItem(NavigationRailCatalog.PROXIMITY, R.id.railDestProximity,
                R.id.remoteAccessFragment,
                R.drawable.ic_overlay_mode_proximity, R.string.nav_page_remote_access),
            RailItem(NavigationRailCatalog.SEAT_POSITIONS, R.id.railDestSeatPositions,
                R.id.seatPositionsFragment,
                R.drawable.ic_seat_positions, R.string.rail_seat_positions),
            RailItem(NavigationRailCatalog.PROJECTION, R.id.railDestProjection,
                R.id.projectionFragment,
                R.drawable.ic_projection, R.string.rail_projection),
            RailItem(NavigationRailCatalog.CUSTOM_LAYOUTS, R.id.railDestCustomLayouts,
                R.id.customLayoutsFragment,
                R.drawable.ic_custom_layouts, R.string.rail_custom_layouts),
            RailItem(NavigationRailCatalog.CHARGING, R.id.railDestCharging,
                R.id.chargingFragment,
                R.drawable.ic_charging, R.string.rail_charging),
            RailItem(NavigationRailCatalog.MAINTENANCE, R.id.railDestMaintenance,
                R.id.maintenanceFragment,
                R.drawable.ic_maintenance, R.string.rail_maintenance),
            RailItem(NavigationRailCatalog.TRIPS, R.id.railDestTrips, R.id.tripsFragment,
                R.drawable.ic_trips, R.string.rail_trips),
            RailItem(NavigationRailCatalog.ROAD_SENSE, R.id.railDestRoadSense,
                R.id.roadSenseFragment,
                R.drawable.ic_roadsense, R.string.rail_roadsense),
            // Hazard Map is a standalone Activity, not a nav-graph fragment,
            // so it launches via startActivity (destinationId = 0).
            RailItem(NavigationRailCatalog.MAP, R.id.railDestMap, 0,
                R.drawable.ic_roadsense_map, R.string.rail_hazard_map,
                launchActivity = com.overdrive.app.navmap.RoadSenseMapActivity::class.java),
            RailItem(NavigationRailCatalog.WIDGETS, R.id.railDestWidgets,
                R.id.widgetsFragment,
                R.drawable.ic_widgets, R.string.rail_widgets),
            RailItem(NavigationRailCatalog.AUTOMATIONS, R.id.railDestAutomations,
                R.id.automationsFragment,
                R.drawable.ic_automations, R.string.rail_automations),
            RailItem(NavigationRailCatalog.KEY_MAPPING, R.id.railDestKeyMapping,
                R.id.keyMappingFragment,
                R.drawable.ic_key_mapping, R.string.rail_key_mapping),
            RailItem(NavigationRailCatalog.INTEGRATIONS, R.id.railDestIntegrations,
                R.id.integrationsFragment, R.drawable.ic_integrations,
                R.string.rail_integrations,
                ownedDestinationIds = setOf(
                    R.id.telegramSettingsFragment,
                    R.id.abrpSettingsFragment,
                    R.id.mqttFragment,
                    R.id.bydCloudFragment,
                    R.id.safeKeepFragment,
                    R.id.museFragment,
                )),
            RailItem(NavigationRailCatalog.NOTIFICATIONS, R.id.railDestNotifications,
                R.id.notificationsFragment,
                R.drawable.ic_notifications, R.string.rail_notifications),
            RailItem(NavigationRailCatalog.MODULE_FAULTS, R.id.railDestModuleFaults,
                R.id.moduleFaultsFragment,
                R.drawable.ic_diagnostics, R.string.diagnostics_section_module_faults,
                simpleOnly = true),
            RailItem(NavigationRailCatalog.NETWORK, R.id.railDestNetwork,
                R.id.networkFragment,
                R.drawable.ic_hotspot, R.string.rail_network),
            RailItem(NavigationRailCatalog.DIAGNOSTICS, R.id.railDestDiagnostics,
                R.id.diagnosticsFragment,
                R.drawable.ic_diagnostics, R.string.rail_diagnostics,
                ownedDestinationIds = setOf(R.id.adbConsoleFragment, R.id.moduleFaultsFragment)),
            RailItem(RAIL_KEY_SETTINGS, R.id.railDestSettings, R.id.settingsFragment,
                R.drawable.ic_settings, R.string.rail_settings,
                ownedDestinationIds = setOf(
                    R.id.daemonsFragment,
                    R.id.settingsAdbFragment,
                    R.id.settingsSecurityFragment,
                    R.id.serviceModeFragment,
                )),
            RailItem(RAIL_KEY_ABOUT, R.id.railDestAbout, R.id.settingsAboutFragment,
                R.drawable.ic_update, R.string.settings_section_about)
        )
        railItems = items

        val helpClick = View.OnClickListener {
            collapseRailOverlay()
            startOnboardingReplay()
        }
        val actions = listOf(
            RailActionItem(
                R.id.railHelpButton,
                R.drawable.ic_help,
                R.string.onboarding_help_cd,
                helpClick
            )
        )
        railActionItems = actions

        // Bind icon + label and click handler per row.
        items.forEach { item ->
            val row = navigationRail.findViewById<View>(item.rowId) ?: return@forEach
            row.findViewById<ImageView>(R.id.railItemIcon)?.setImageResource(item.iconRes)
            row.findViewById<TextView>(R.id.railItemLabel)?.setText(item.labelRes)
            val label = getString(item.labelRes)
            row.contentDescription = label
            TooltipCompat.setTooltipText(row, label)
            row.setOnClickListener {
                collapseRailOverlay()
                val activity = item.launchActivity
                if (activity != null) {
                    startActivity(Intent(this, activity))
                } else {
                    navigateToRailDestination(item.destinationId)
                }
            }
        }

        actions.forEach { item ->
            val row = navigationRail.findViewById<View>(item.rowId) ?: return@forEach
            row.findViewById<ImageView>(R.id.railItemIcon)?.setImageResource(item.iconRes)
            row.findViewById<TextView>(R.id.railItemLabel)?.setText(item.labelRes)
            val label = getString(item.labelRes)
            row.contentDescription = label
            TooltipCompat.setTooltipText(row, label)
            row.setOnClickListener(item.onClick)
        }

        railSections.forEach { section ->
            navigationRail.findViewById<View>(section.headerId)
                ?.findViewById<TextView>(R.id.railSectionLabel)
                ?.setText(section.labelRes)
        }

        navigationRailCollapseRow?.let { row ->
            row.findViewById<ImageView>(R.id.railItemIcon)
                ?.setImageResource(R.drawable.ic_chevron_right)
            // The label is only visible while the rail is expanded; the
            // collapsed state names the action via tooltip and contentDescription.
            row.findViewById<TextView>(R.id.railItemLabel)
                ?.setText(R.string.rail_collapse_label)
            row.setOnClickListener {
                val expand = !navigationRailExpanded
                onUserRailChoice(expand)
                setNavigationRailExpanded(expand, animate = true)
            }
        }
        railScrim?.setOnClickListener { collapseRailOverlay() }
        if (!railDockedMode) {
            railBackCallback = object : OnBackPressedCallback(false) {
                override fun handleOnBackPressed() = collapseRailOverlay()
            }.also { onBackPressedDispatcher.addCallback(this, it) }
        }
        bindRailViews()
        navigationRailScroll.railDragListener = railDragListener
        railUserExpanded = savedInstanceState?.getBoolean(KEY_RAIL_EXPANDED, true) ?: true
        railAutoCollapseOverridden = savedInstanceState?.getBoolean(KEY_RAIL_AUTO_OVERRIDE, false) ?: false
        setNavigationRailExpanded(railDockedMode && railUserExpanded, animate = false)
        refreshNavigationRailVisibility()

        // Selection sync — light up the row whose destinationId matches
        // the current nav destination (or any of its ancestors).
        // Only fragment-backed rows participate in sync. Activity-launch
        // rows (launchActivity != null, destinationId == 0) never become the
        // NavController's current destination, so they are excluded here to
        // avoid a spurious highlight and to keep destinationId == 0 from
        // colliding with the matcher.
        val syncItems = items.filter { it.launchActivity == null && it.destinationId != 0 }
        navController.addOnDestinationChangedListener { _, destination, _ ->
            dismissRemotePopover()
            collapseRailOverlay()
            updateSettingsRailCollapse(destination)
            var match: RailItem? = null
            var node: NavDestination? = destination
            while (node != null && match == null) {
                val nodeId = node.id
                // A Simple-only row owns its page only in Simple; Advanced highlights the hub that owns it.
                match = syncItems.firstOrNull {
                    (!it.simpleOnly || railSimple)
                        && (it.destinationId == nodeId || nodeId in it.ownedDestinationIds)
                }
                node = node.parent
            }
            val activeKey = match?.key
            applyNavigationRailVisibility(activeKey)
            syncItems.forEach { item ->
                navigationRail.findViewById<View>(item.rowId)?.isSelected = item.key == activeKey
            }
            match?.let { navigationRail.findViewById<View>(it.rowId) }
                ?.let(::revealRailRowWhenLaidOut)
        }

    }

    private data class RailItem(
        val key: String,
        val rowId: Int,
        val destinationId: Int,
        val iconRes: Int,
        val labelRes: Int,
        val ownedDestinationIds: Set<Int> = emptySet(),
        val simpleOnly: Boolean = false,
        // When non-null, the row launches this Activity via startActivity()
        // instead of navigating to a nav-graph fragment. Such rows have no
        // NavController destination (destinationId == 0) and are skipped by
        // the selection-sync matcher.
        val launchActivity: Class<*>? = null
    )

    /**
     * Re-applies persisted pin/unpin choices. A hidden destination opened by a
     * deep link is shown temporarily while active so selection and navigation
     * context remain visible without silently changing the user's preference.
     */
    fun refreshNavigationRailVisibility() {
        if (!::navigationRail.isInitialized || !::navController.isInitialized) return
        val destinationId = navController.currentDestination?.id
        val activeKey = destinationId?.let { id ->
            railItems.firstOrNull {
                (!it.simpleOnly || railSimple)
                    && (it.destinationId == id || id in it.ownedDestinationIds)
            }?.key
        }
        applyNavigationRailVisibility(activeKey)
    }

    /**
     * Re-reads the new-interface flags (on resume, after Appearance saved them, or from the
     * WebView's syncUiMode bridge) off the main thread, since a stale cache re-parses the config
     * file, then redraws the rail.
     * shortcut: a change from a phone browser while the app stays in front shows at the next
     * resume or WebView page load; re-read on destination change if needed.
     */
    fun refreshUiMode() {
        actionIoExecutor.execute {
            val simple = runCatching {
                NavigationVisibilityPolicy.isSimple(com.overdrive.app.config.UnifiedConfigManager.getAppearance())
            }.getOrNull() ?: return@execute
            runOnUiThread {
                railSimple = simple
                refreshNavigationRailVisibility()
            }
        }
    }

    private fun applyNavigationRailVisibility(activeKey: String?) {
        val customizableKeys = NavigationRailCatalog.customizableKeys
        val visibleKeys = PreferencesManager.getVisibleNavigationKeys(customizableKeys)
        val shownKeys = mutableSetOf<String>()
        railItems.forEach { item ->
            if (item.simpleOnly && !railSimple) {
                navigationRail.findViewById<View>(item.rowId)?.visibility = View.GONE
                return@forEach
            }
            val fixed = item.key !in customizableKeys
            val visible = NavigationVisibilityPolicy.isRowVisible(
                fixed, item.key in visibleKeys, item.key == activeKey,
                railSimple && item.key in NavigationRailCatalog.advancedKeys,
            )
            if (visible) shownKeys += item.key
            navigationRail.findViewById<View>(item.rowId)?.visibility =
                if (visible) View.VISIBLE else View.GONE
        }
        // Unpinning every row in a group would otherwise leave its header
        // titling nothing.
        railSections.forEach { section ->
            navigationRail.findViewById<View>(section.headerId)?.visibility =
                if (section.itemKeys.any { it in shownKeys }) View.VISIBLE else View.GONE
        }
    }

    private data class RailActionItem(
        val rowId: Int,
        val iconRes: Int,
        val labelRes: Int,
        val onClick: View.OnClickListener
    )

    /**
     * A category header and the destination keys filed under it. [itemKeys]
     * drives nothing but the header's own visibility — row order lives in the
     * layouts, so a header and its rows are only associated by position.
     */
    private data class RailSection(
        val headerId: Int,
        val labelRes: Int,
        val itemKeys: Set<String>
    )

    /**
     * Moves the rail to [expanded]. Docked (landscape) pushes the stage by translation; overlay
     * (portrait) slides over the scrim. Widths commit once the spring settles, and a call during a
     * slide re-targets the running spring from its current value and velocity.
     */
    private fun setNavigationRailExpanded(
        expanded: Boolean,
        animate: Boolean,
        velocity: Float = 0f,
    ) {
        navigationRailExpanded = expanded
        railDragInProgress = false
        updateRailExpandButton(expanded)
        railBackCallback?.isEnabled = expanded && !railDockedMode
        if (!railSliding && railCommittedExpanded == expanded) return
        val container = navigationRailContainer
        if (!animate || !ValueAnimator.areAnimatorsEnabled() || !container.isLaidOut ||
            container.visibility != View.VISIBLE
        ) {
            railSpring?.cancel()
            commitRail(expanded)
            return
        }
        beginRailSlide()
        val spring = railSpring ?: createRailSpring().also { railSpring = it }
        if (!spring.isRunning) {
            railSpringValue.value = railVisualWidth
            spring.setStartVelocity(velocity)
        } else if (velocity != 0f) {
            spring.setStartVelocity(velocity)
        }
        val target = dp(if (expanded) RAIL_EXPANDED_WIDTH_DP else RAIL_COMPACT_WIDTH_DP)
        spring.animateToFinalPosition(target.toFloat())
    }

    private fun createRailSpring(): SpringAnimation =
        SpringAnimation(railSpringValue).apply {
            setSpring(
                SpringForce()
                    .setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY)
                    .setStiffness(RAIL_SPRING_STIFFNESS)
            )
            setMinimumVisibleChange(DynamicAnimation.MIN_VISIBLE_CHANGE_PIXELS)
            addUpdateListener { _, value, _ -> applyRailFrame(value) }
            addEndListener { _, canceled, _, _ ->
                if (!canceled) commitRail(navigationRailExpanded)
            }
        }

    /** Lays the rail out at its widest once; frames then move only the clip and transforms. */
    private fun beginRailSlide() {
        if (railSliding) return
        railSliding = true
        val container = navigationRailContainer
        container.layoutParams = container.layoutParams.apply {
            width = dp(RAIL_EXPANDED_WIDTH_DP + RAIL_STRETCH_ABOVE_DP)
        }
        setRailTextSlack(dp(RAIL_STRETCH_ABOVE_DP))
        setRailLabelsShown(true)
        if (railDockedMode) {
            pinRailStage()
        } else {
            railScrim?.visibility = View.VISIBLE
        }
        applyRailFrame(railVisualWidth)
    }

    /** End padding for the stretch slack, so text ellipsizes exactly as in the settled rail. */
    private fun setRailTextSlack(extra: Int) {
        val rowEnd = resources.getDimensionPixelSize(R.dimen.shell_rail_content_inset) + extra
        railPlateRows.forEach { row ->
            if (row.paddingEnd != rowEnd) {
                row.setPaddingRelative(row.paddingStart, row.paddingTop, rowEnd, row.paddingBottom)
            }
        }
        val sectionEnd = resources.getDimensionPixelSize(R.dimen.shell_rail_plate_inset_h) + extra
        railSectionViews.forEach { (label, _) ->
            if (label.paddingEnd != sectionEnd) {
                label.setPaddingRelative(
                    label.paddingStart, label.paddingTop, sectionEnd, label.paddingBottom,
                )
            }
        }
    }

    /** Holds the stage at its widest during a docked slide, so it reflows at most once. */
    private fun pinRailStage() {
        val stage = railStage ?: return
        val body = stage.parent as? View ?: return
        val params = stage.layoutParams as? LinearLayout.LayoutParams ?: return
        params.width = (body.width - body.paddingLeft - body.paddingRight -
            dp(RAIL_COMPACT_WIDTH_DP)).coerceAtLeast(0)
        params.weight = 0f
        stage.layoutParams = params
    }

    private fun unpinRailStage() {
        val stage = railStage ?: return
        stage.translationX = 0f
        val params = stage.layoutParams as? LinearLayout.LayoutParams ?: return
        if (params.width == 0 && params.weight == 1f) return
        params.width = 0
        params.weight = 1f
        stage.layoutParams = params
    }

    private fun applyRailFrame(width: Float) {
        val compact = dp(RAIL_COMPACT_WIDTH_DP)
        val expanded = dp(RAIL_EXPANDED_WIDTH_DP)
        val container = navigationRailContainer
        val layoutWidth = container.layoutParams.width
        val visual = width.coerceIn(
            (compact - dp(RAIL_STRETCH_BELOW_DP)).toFloat(),
            layoutWidth.toFloat(),
        )
        railVisualWidth = visual
        val visible = kotlin.math.ceil(visual).toInt().coerceIn(0, layoutWidth)
        val rtl = isRailRtl()
        if (rtl) {
            railClipRect.set(layoutWidth - visible, 0, layoutWidth, container.height)
        } else {
            railClipRect.set(0, 0, visible, container.height)
        }
        container.clipBounds = railClipRect
        val progress = ((visual - compact) / (expanded - compact)).coerceIn(0f, 1f)
        if (railDockedMode) {
            railStage?.translationX = (visual - layoutWidth) * (if (rtl) -1f else 1f)
        } else {
            railScrim?.alpha = progress * RAIL_SCRIM_ALPHA
        }
        applyRailProgress(progress, visible)
    }

    /** Cross-fades labels and moves the brand, chevron and divider for [progress] 0 (compact)..1. */
    private fun applyRailProgress(progress: Float, visibleWidth: Int) {
        val labelAlpha = ((progress - RAIL_LABEL_FADE_START) / (1f - RAIL_LABEL_FADE_START))
            .coerceIn(0f, 1f)
        railLabelViews.forEach { it.alpha = labelAlpha }
        railSectionViews.forEach { (label, rule) ->
            label.alpha = labelAlpha * RAIL_SECTION_LABEL_ALPHA
            rule.alpha = 1f - labelAlpha
        }
        navigationRailBrand?.alpha = labelAlpha
        railRemoteText?.alpha = labelAlpha
        // ic_chevron_right auto-mirrors in RTL, so rotation only tracks the slide.
        railCollapseIcon?.rotation = 180f * progress
        applyRailBrandMark(progress)
        applyRailDivider(visibleWidth)
        if (railPlateVisibleWidth != visibleWidth) {
            railPlateVisibleWidth = visibleWidth
            railPlateRows.forEach { row ->
                if (row.isSelected || row.isPressed || row.isFocused || row.isHovered ||
                    row === navigationRailCollapseRow || row === statusPill
                ) {
                    row.invalidate()
                }
            }
        }
    }

    /** Mark at 24dp beside the wordmark when expanded; centred at 75% scale when compact. */
    private fun applyRailBrandMark(progress: Float) {
        val mark = railBrandMark ?: return
        val markWidth = mark.layoutParams.width.toFloat()
        val inset = resources.getDimension(R.dimen.shell_rail_brand_inset)
        val compactStart = (dp(RAIL_COMPACT_WIDTH_DP) - markWidth * RAIL_MARK_COMPACT_SCALE) / 2f
        val start = compactStart + (inset - compactStart) * progress
        val scale = RAIL_MARK_COMPACT_SCALE + (1f - RAIL_MARK_COMPACT_SCALE) * progress
        val rtl = isRailRtl()
        mark.pivotX = if (rtl) markWidth else 0f
        mark.pivotY = mark.layoutParams.height / 2f
        mark.scaleX = scale
        mark.scaleY = scale
        mark.translationX = (start - inset) * (if (rtl) -1f else 1f)
    }

    /** The divider keeps its 28dp side margins at every visible width. */
    private fun applyRailDivider(visibleWidth: Int) {
        val divider = railDivider ?: return
        val margins = 2 * resources.getDimensionPixelSize(R.dimen.shell_rail_content_inset)
        val laidOut = navigationRailContainer.layoutParams.width - margins
        if (laidOut <= 0) return
        divider.pivotX = if (isRailRtl()) laidOut.toFloat() else 0f
        divider.scaleX = ((visibleWidth - margins).toFloat() / laidOut).coerceIn(0f, 1f)
    }

    private fun setRailLabelsShown(shown: Boolean) {
        if (railLabelsShown == shown) return
        railLabelsShown = shown
        val visibility = if (shown) View.VISIBLE else View.GONE
        railLabelViews.forEach { it.visibility = visibility }
        // INVISIBLE keeps the fixed header height and the hidden label out of the a11y tree.
        railSectionViews.forEach { (label, _) ->
            label.visibility = if (shown) View.VISIBLE else View.INVISIBLE
        }
        navigationRailBrand?.visibility = visibility
        railRemoteText?.visibility = visibility
        railTooltipRows.forEach { (row, label) ->
            TooltipCompat.setTooltipText(row, if (shown) null else label)
        }
    }

    private fun commitRail(expanded: Boolean) {
        val container = navigationRailContainer
        val target = dp(if (expanded) RAIL_EXPANDED_WIDTH_DP else RAIL_COMPACT_WIDTH_DP)
        railSliding = false
        railCommittedExpanded = expanded
        railVisualWidth = target.toFloat()
        container.clipBounds = null
        if (container.layoutParams.width != target) {
            container.layoutParams = container.layoutParams.apply { width = target }
        }
        setRailTextSlack(0)
        if (railDockedMode) {
            unpinRailStage()
        } else {
            railScrim?.alpha = if (expanded) RAIL_SCRIM_ALPHA else 0f
            railScrim?.visibility = if (expanded) View.VISIBLE else View.GONE
            // The open overlay is modal for accessibility, like a drawer.
            railStage?.importantForAccessibility =
                if (expanded) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            (railStage as? ViewGroup)?.descendantFocusability =
                if (expanded) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
            if (expanded) {
                // Keys and typing must not reach the page behind the scrim.
                railStage?.findFocus()?.let { focused ->
                    (getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                        ?.hideSoftInputFromWindow(focused.windowToken, 0)
                    focused.clearFocus()
                }
            }
        }
        setRailLabelsShown(expanded)
        applyRailProgress(if (expanded) 1f else 0f, Int.MAX_VALUE)
    }

    private fun settleRailNow() {
        railSpring?.cancel()
        commitRail(navigationRailExpanded)
    }

    private fun isRailRtl(): Boolean =
        resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL

    private val railDragListener = object : SwipeExpandableRailScrollView.RailDragListener {
        override fun onRailDragStart() {
            dismissRemotePopover()
            railSpring?.cancel()
            beginRailSlide()
            railDragOrigin = railVisualWidth
            railDragInProgress = true
        }

        override fun onRailDrag(delta: Float) {
            // Something committed or retargeted the rail mid-drag; stop tracking.
            if (!railSliding || !railDragInProgress) return
            val compact = dp(RAIL_COMPACT_WIDTH_DP).toFloat()
            val expanded = dp(RAIL_EXPANDED_WIDTH_DP).toFloat()
            var width = railDragOrigin + delta
            if (width > expanded) {
                width = expanded + rubberBand(width - expanded, dp(RAIL_STRETCH_ABOVE_DP).toFloat())
            } else if (width < compact) {
                width = compact - rubberBand(compact - width, dp(RAIL_STRETCH_BELOW_DP).toFloat())
            }
            applyRailFrame(width)
        }

        override fun onRailDragEnd(velocity: Float) {
            if (!railSliding || !railDragInProgress) return
            railDragInProgress = false
            val expand = NavigationRailSwipePolicy.settleExpanded(
                railVisualWidth,
                dp(RAIL_COMPACT_WIDTH_DP).toFloat(),
                dp(RAIL_EXPANDED_WIDTH_DP).toFloat(),
                velocity,
                RAIL_FLING_DP_PER_S * resources.displayMetrics.density,
            )
            // A drag released toward the state already targeted is not a new preference.
            if (expand != navigationRailExpanded) onUserRailChoice(expand)
            setNavigationRailExpanded(expand, animate = true, velocity = velocity)
        }
    }

    /** Resistance past an edge: about half the finger travel at first, never beyond [limit]. */
    private fun rubberBand(overshoot: Float, limit: Float): Float =
        overshoot * limit * RAIL_RUBBER_BAND / (limit + RAIL_RUBBER_BAND * overshoot)

    /** Docked toggles and drags are the user's preference; the overlay rail never persists. */
    private fun onUserRailChoice(expanded: Boolean) {
        if (!railDockedMode) return
        railUserExpanded = expanded
        if (railAutoCollapsed) railAutoCollapseOverridden = true
    }

    private fun collapseRailOverlay() {
        if (!railDockedMode && navigationRailExpanded) {
            setNavigationRailExpanded(false, animate = true)
        }
    }

    /** Docked rail collapses while Settings (or a page drilled from it) shows its own sub-rail. */
    private fun updateSettingsRailCollapse(destination: NavDestination) {
        val inSettings = destination.id == R.id.settingsFragment ||
            (destination.id !in appBarConfiguration.topLevelDestinations &&
                navController.previousBackStackEntry?.destination?.id == R.id.settingsFragment)
        // Leaving Settings ends the override in every mode, so it can't resurface after a rotation.
        if (!inSettings) railAutoCollapseOverridden = false
        if (!railDockedMode) return
        if (inSettings == railAutoCollapsed) return
        railAutoCollapsed = inSettings
        val target = !(railAutoCollapsed && !railAutoCollapseOverridden) && railUserExpanded
        if (target != navigationRailExpanded) setNavigationRailExpanded(target, animate = true)
    }

    /** Caches the views each slide frame touches and clips every row plate to the visible rail. */
    private fun bindRailViews() {
        val rows = ArrayList<View>()
        val tooltips = ArrayList<Pair<View, String>>()
        railItems.forEach { item ->
            navigationRail.findViewById<View>(item.rowId)?.let { row ->
                rows += row
                tooltips += row to getString(item.labelRes)
            }
        }
        railActionItems.forEach { item ->
            navigationRail.findViewById<View>(item.rowId)?.let { row ->
                rows += row
                tooltips += row to getString(item.labelRes)
            }
        }
        navigationRailCollapseRow?.let { row ->
            rows += row
            tooltips += row to getString(R.string.rail_expand)
        }
        tooltips += statusPill to getString(R.string.dashboard_metric_tunnel)
        railTooltipRows = tooltips
        railLabelViews = rows.mapNotNull { it.findViewById<View>(R.id.railItemLabel) }
        railSectionViews = railSections.mapNotNull { section ->
            val header = navigationRail.findViewById<View>(section.headerId)
            val label = header?.findViewById<View>(R.id.railSectionLabel)
            val rule = header?.findViewById<View>(R.id.railSectionRule)
            if (label != null && rule != null) label to rule else null
        }
        railCollapseIcon = navigationRailCollapseRow?.findViewById(R.id.railItemIcon)
        (statusPill.background?.mutate() as? LayerDrawable)?.let { plate ->
            for (index in 0 until plate.numberOfLayers) {
                if (plate.getId(index) != android.R.id.mask) {
                    plate.getDrawable(index)?.alpha = REMOTE_ROW_TINT_ALPHA
                }
            }
        }
        railPlateRows = rows + statusPill
        railPlateRows.forEach { row ->
            val background = row.background
            if (background != null && background !is RailPlateDrawable) {
                // Detach first so the platform does not clear the wrapped drawable's callback.
                row.background = null
                row.background = RailPlateDrawable(
                    background,
                    { railPlateVisibleWidth },
                    { isRailRtl() },
                )
            }
        }
    }

    private fun revealRailRowWhenLaidOut(row: View) {
        val smooth = railRevealAnimated && ValueAnimator.areAnimatorsEnabled()
        railRevealAnimated = true
        navigationRail.doOnLayout { revealRailRow(row, smooth) }
    }

    /** Scrolls [row] fully clear of the rail's fading edges. */
    private fun revealRailRow(row: View, smooth: Boolean) {
        val scroll = navigationRailScroll
        val viewport = scroll.height - scroll.paddingTop - scroll.paddingBottom
        if (row.visibility != View.VISIBLE || viewport <= 0) return
        val margin = scroll.verticalFadingEdgeLength
        val current = scroll.scrollY
        val target = when {
            row.top - margin < current -> row.top - margin
            row.bottom + margin > current + viewport -> row.bottom + margin - viewport
            else -> return
        }.coerceIn(0, (navigationRail.height - viewport).coerceAtLeast(0))
        if (smooth) scroll.smoothScrollTo(0, target) else scroll.scrollTo(0, target)
    }

    private fun updateRailExpandButton(expanded: Boolean) {
        navigationRailCollapseRow?.contentDescription =
            getString(if (expanded) R.string.rail_collapse else R.string.rail_expand)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    /**
     * Navigate to a rail destination, popping any sub-pages so the tab
     * resets to its root, with the peer crossfade. [reselect] re-delivers
     * [args] to a destination that is already showing.
     */
    private fun navigateToRailDestination(
        destinationId: Int,
        args: android.os.Bundle? = null,
        reselect: Boolean = false,
    ) {
        // A newer request always supersedes a deferred one.
        pendingRailDestination = null
        pendingRailArgs = null
        pendingRailReselect = false
        // Reselecting an already-visible top-level screen is a no-op. Besides avoiding a
        // pointless transition, this prevents Surface-backed screens such as Projection from
        // being torn down and recreated while a resize transaction is still settling.
        if (!reselect && navController.currentDestination?.id == destinationId) return
        // A late click can race Activity state saving (for example while a configuration
        // transition is settling). Navigation cannot commit after that point; FragmentManager
        // would throw. Stash the target and re-drive it from onResume (once the Activity is
        // resumed and state is no longer saved) so the user's tap isn't silently dropped.
        if (supportFragmentManager.isStateSaved) {
            pendingRailDestination = destinationId
            pendingRailArgs = args
            pendingRailReselect = reselect
            return
        }
        pendingRailDestination = null
        pendingRailArgs = null
        pendingRailReselect = false
        val options = androidx.navigation.NavOptions.Builder()
            .setLaunchSingleTop(true)
            .setRestoreState(false)
            .setPopUpTo(destinationId, /* inclusive = */ false, /* saveState = */ false)
            .setEnterAnim(R.anim.m3_fade_through_enter)
            .setExitAnim(R.anim.m3_fade_through_exit)
            .setPopEnterAnim(R.anim.m3_fade_through_enter)
            .setPopExitAnim(R.anim.m3_fade_through_exit)
            .build()
        try {
            navController.navigate(destinationId, args, options)
        } catch (_: IllegalArgumentException) {
            // Destination not in graph — defensive only.
        } catch (_: IllegalStateException) {
            // FragmentManager state may have been saved between the guard and navigate().
            if (supportFragmentManager.isStateSaved) {
                pendingRailDestination = destinationId
                pendingRailArgs = args
                pendingRailReselect = reselect
            }
        }
    }
    
    private fun setupCopyButton() {
        val copyUrl = View.OnClickListener {
            val url = mainViewModel.currentUrl.value ?: return@OnClickListener
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText(getString(R.string.clip_label_url), url)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, getString(R.string.toast_url_copied_short), Toast.LENGTH_SHORT).show()
            dismissRemotePopover()
        }
        btnCopyUrl.setOnClickListener(copyUrl)
        statusPill.setOnClickListener { toggleRemotePopover() }
        remotePopoverContent?.findViewById<View>(R.id.shellRemoteDetails)?.setOnClickListener {
            dismissRemotePopover()
            collapseRailOverlay()
            navigateToRailDestination(
                R.id.dashboardFragment,
                Bundle().apply { putBoolean(ARG_EXPAND_REMOTE, true) },
                reselect = true,
            )
        }
    }

    private fun toggleRemotePopover() {
        if (remotePopover?.isShowing == true) dismissRemotePopover() else showRemotePopover()
    }

    /** Popover above the Remote access row, scaling in from the row's leading corner. */
    private fun showRemotePopover() {
        val content = remotePopoverContent ?: return
        // A popover still fading out keeps the body until its exit transition ends.
        if (isFinishing || isDestroyed || !statusPill.isAttachedToWindow || content.parent != null) return
        refreshRemotePopover()
        val decorWidth = window.decorView.width
        val edge = resources.getDimensionPixelSize(R.dimen.shell_rail_plate_inset_h)
        val width = minOf(
            resources.getDimensionPixelSize(R.dimen.shell_popover_width),
            (decorWidth - 2 * edge).coerceAtLeast(0),
        )
        val animated = ValueAnimator.areAnimatorsEnabled()
        val popup = remotePopover ?: PopupWindow(
            content, width, ViewGroup.LayoutParams.WRAP_CONTENT, true,
        ).apply {
            setBackgroundDrawable(
                AppCompatResources.getDrawable(this@MainActivity, R.drawable.shell_popover_bg)
            )
            elevation = resources.getDimension(R.dimen.shell_popover_elevation)
            isOutsideTouchable = true
            animationStyle = 0
        }.also { remotePopover = it }
        popup.width = width
        popup.exitTransition =
            if (animated) android.transition.Fade().setDuration(REMOTE_POPOVER_EXIT_MS) else null
        content.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val anchor = IntArray(2).also { statusPill.getLocationInWindow(it) }
        val rtl = isRailRtl()
        val x = if (rtl) anchor[0] + statusPill.width - edge - width else anchor[0] + edge
        val gap = resources.getDimensionPixelSize(R.dimen.shell_popover_gap)
        val y = anchor[1] - content.measuredHeight - gap
        popup.showAtLocation(
            statusPill, Gravity.TOP or Gravity.LEFT,
            x.coerceIn(0, (decorWidth - width).coerceAtLeast(0)), y.coerceAtLeast(0),
        )
        if (!animated) return
        val surface = content.parent as? View ?: content
        surface.pivotX = width * (if (rtl) 0.8f else 0.2f)
        surface.pivotY = content.measuredHeight.toFloat()
        surface.alpha = 0f
        surface.scaleX = 0.92f
        surface.scaleY = 0.92f
        surface.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(REMOTE_POPOVER_ENTER_MS)
            .setInterpolator(PathInterpolator(0.2f, 0.9f, 0.25f, 1f))
            .start()
    }

    private fun refreshRemotePopover() {
        val content = remotePopoverContent ?: return
        val title = getString(R.string.dashboard_metric_tunnel)
        val provider = remoteProviderLabel
        content.findViewById<TextView>(R.id.shellRemotePopoverTitle)?.text =
            if (provider == null) title
            else getString(R.string.shell_title_with_detail, title, provider)
        content.findViewById<TextView>(R.id.shellRemotePopoverUrl)?.let { url ->
            url.text = mainViewModel.currentUrl.value ?: tvCurrentUrl.text
            // This window is outside the screenshot-privacy overlay, so cover the URL here.
            url.foreground =
                if (com.overdrive.app.config.UnifiedConfigManager.isScreenshotPrivacyModeEnabled()) {
                    AppCompatResources.getDrawable(this, R.drawable.shell_privacy_cover)
                } else {
                    null
                }
        }
        remotePopover?.takeIf { it.isShowing && statusPill.isAttachedToWindow }?.let { popup ->
            content.measure(
                View.MeasureSpec.makeMeasureSpec(popup.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            val anchor = IntArray(2).also { statusPill.getLocationInWindow(it) }
            val edge = resources.getDimensionPixelSize(R.dimen.shell_rail_plate_inset_h)
            val gap = resources.getDimensionPixelSize(R.dimen.shell_popover_gap)
            val decorWidth = window.decorView.width
            val x = if (isRailRtl()) anchor[0] + statusPill.width - edge - popup.width else anchor[0] + edge
            val y = anchor[1] - content.measuredHeight - gap
            popup.update(
                x.coerceIn(0, (decorWidth - popup.width).coerceAtLeast(0)), y.coerceAtLeast(0), -1, -1,
            )
        }
    }

    private fun dismissRemotePopover() {
        remotePopover?.takeIf { it.isShowing }?.let { popup ->
            // No exit fade while finishing, so the popup window never outlives the activity.
            if (isFinishing) popup.exitTransition = null
            popup.dismiss()
        }
    }
    
    private fun observeViewModels() {
        // Observe tunnel URL from cloudflared controller
        daemonsViewModel.cloudflaredController.tunnelUrl.observe(this) { url ->
            mainViewModel.setTunnelUrl(url)
            updateUrlDisplay()
        }
        
        // Observe tunnel URL from zrok controller
        daemonsViewModel.zrokController.tunnelUrl.observe(this) { url ->
            // Zrok URL takes precedence if available
            if (!url.isNullOrEmpty()) {
                mainViewModel.setTunnelUrl(url)
            }
            updateUrlDisplay()
        }

        // Observe tunnel URL from tailscale controller
        daemonsViewModel.tailscaleController.tunnelUrl.observe(this) { url ->
            // Tailscale is lowest priority — only adopt its URL when no higher-priority tunnel has one
            val zrokUrl = daemonsViewModel.zrokController.tunnelUrl.value
            val cloudflaredUrl = daemonsViewModel.cloudflaredController.tunnelUrl.value
            if (zrokUrl.isNullOrEmpty() && cloudflaredUrl.isNullOrEmpty() && !url.isNullOrEmpty()) {
                mainViewModel.setTunnelUrl(url)
            }
            updateUrlDisplay()
        }
        
        // Observe daemon states for tunnel status (cloudflared, zrok or tailscale)
        daemonsViewModel.daemonStates.observe(this) { states ->
            // A daemon transition must update the label as well as the dot.
            // Previously STOPPED initial state changed only the dot, leaving
            // the XML placeholder "Connecting..." visible indefinitely.
            updateUrlDisplay()
        }
        updateUrlDisplay()
    }
    
    private fun updateUrlDisplay() {
        val zrokUrl = daemonsViewModel.zrokController.tunnelUrl.value
        val cloudflaredUrl = daemonsViewModel.cloudflaredController.tunnelUrl.value
        val tailscaleUrl = daemonsViewModel.tailscaleController.tunnelUrl.value
        val states = daemonsViewModel.daemonStates.value
        val display = TunnelDisplayPolicy.resolve(
            zrokUrl,
            cloudflaredUrl,
            tailscaleUrl,
            states?.get(DaemonType.ZROK_TUNNEL)?.status,
            states?.get(DaemonType.CLOUDFLARED_TUNNEL)?.status,
            states?.get(DaemonType.TAILSCALE_TUNNEL)?.status,
        )

        statusPill.visibility = if (display.isVisible) View.VISIBLE else View.GONE
        btnCopyUrl.visibility = if (display.isOnline) View.VISIBLE else View.GONE
        tvCurrentUrl.text = when (display.kind) {
            TunnelDisplayPolicy.Kind.STARTING_ZROK ->
                getString(R.string.dashboard_starting_zrok)
            TunnelDisplayPolicy.Kind.STARTING_CLOUDFLARED ->
                getString(R.string.dashboard_starting_cloudflared)
            TunnelDisplayPolicy.Kind.STARTING_TAILSCALE ->
                getString(R.string.dashboard_starting_tailscale)
            TunnelDisplayPolicy.Kind.WAITING_FOR_URL ->
                getString(R.string.dashboard_waiting_url)
            TunnelDisplayPolicy.Kind.STOPPING ->
                getString(R.string.dashboard_tunnel_stopping)
            TunnelDisplayPolicy.Kind.FAILED ->
                getString(R.string.dashboard_tunnel_failed)
            // The rail row shows the host; the popover carries the full URL.
            TunnelDisplayPolicy.Kind.ONLINE ->
                display.url?.removePrefix("https://")?.removePrefix("http://")
            TunnelDisplayPolicy.Kind.HIDDEN -> getString(R.string.dashboard_no_tunnel)
        }
        remoteProviderLabel = when {
            display.kind == TunnelDisplayPolicy.Kind.STARTING_ZROK ||
                (display.isOnline && display.url == zrokUrl) ->
                getString(R.string.tunnel_label_zrok)
            display.kind == TunnelDisplayPolicy.Kind.STARTING_CLOUDFLARED ||
                (display.isOnline && display.url == cloudflaredUrl) ->
                getString(R.string.tunnel_label_cloudflared)
            display.kind == TunnelDisplayPolicy.Kind.STARTING_TAILSCALE ||
                (display.isOnline && display.url == tailscaleUrl) ->
                getString(R.string.tunnel_label_tailscale)
            else -> null
        }
        statusPill.contentDescription =
            getString(R.string.dashboard_metric_tunnel) + ", " + tvCurrentUrl.text
        val drawableRes = when (display.kind) {
            TunnelDisplayPolicy.Kind.ONLINE -> R.drawable.status_dot_online
            TunnelDisplayPolicy.Kind.STARTING_ZROK,
            TunnelDisplayPolicy.Kind.STARTING_CLOUDFLARED,
            TunnelDisplayPolicy.Kind.STARTING_TAILSCALE,
            TunnelDisplayPolicy.Kind.WAITING_FOR_URL,
            TunnelDisplayPolicy.Kind.STOPPING -> R.drawable.status_dot_starting
            TunnelDisplayPolicy.Kind.FAILED,
            TunnelDisplayPolicy.Kind.HIDDEN -> R.drawable.status_dot_offline
        }
        statusIndicator.setBackgroundResource(drawableRes)
        urlStatusDot.setBackgroundResource(drawableRes)
        remoteHalo?.setBackgroundResource(drawableRes)
        mainViewModel.setCurrentUrl(display.url)
        if (!display.isVisible) {
            dismissRemotePopover()
        } else if (remotePopover?.isShowing == true) {
            refreshRemotePopover()
        }
    }
    
    override fun onSupportNavigateUp(): Boolean {
        val fromRecordings = navController.currentDestination?.id == R.id.settingsFragment &&
            navController.currentBackStackEntry?.arguments
                ?.getBoolean(SettingsFragment.KEY_FROM_RECORDINGS) == true
        if (fromRecordings) {
            return navController.popBackStack()
        }
        return navController.navigateUp(appBarConfiguration) || super.onSupportNavigateUp()
    }
    
    @Deprecated("Default back behavior is handled by NavController + the activity")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }
    
    // ==================== Camera Mapping data model ====================

    private data class CameraRoleOption(val key: String, val label: String)

    private data class CameraPreviewCandidate(
        val id: String,
        val kind: String,
        val label: String,
        val cameraId: Int?,
        val slice: String?,
        val view: String?,
        val width: Int,
        val height: Int
    ) {
        fun toJson(): org.json.JSONObject = org.json.JSONObject().apply {
            put("kind", kind)
            cameraId?.let { put("cameraId", it) }
            slice?.let { put("slice", it) }
            view?.let { put("view", it) }
        }
    }

    private data class CameraMappingState(
        val summary: String,
        val roles: List<CameraRoleOption>,
        val candidates: List<CameraPreviewCandidate>,
        val currentMappings: Map<String, String>,
        // Currently-saved manual camera ID, or null when auto / unset.
        // Drives the manual-camera-ID radio group's initial selection.
        val manualCameraId: Int?,
        val isManualOverride: Boolean,
        // Persisted ingestion mode. "default" = legacy ImageReader + 4-strip,
        // "dilink4" = OEM SurfaceTexture, "dilink5" = native QCarCam.
        // Absent in older config → "default".
        val cameraMode: String,
        // Optional native camera-ID order in front,right,rear,left order.
        // Empty keeps the model/property auto-detection path.
        val dilink5CameraMapping: String,
        // Camera2 360 slice order such as "B;L;R;F"; empty is Auto (the camera's own order).
        val camera2SliceOrder: String = "",
        // DiLink 4-only path that leaves APA output untouched and consumes
        // preview port 0 exactly as supplied by the HAL.
        val dilink4PassiveApaMode: Boolean,
        // GL fragment-shader red-pixel suppression for the HAL "calibration
        // failed" overlay. Cosmetic mitigation only.
        val dilink4RedMask: Boolean,
        // Resolved pano camera id (from /api/surveillance/config). Drives the
        // "Auto — currently using id N (pano is id M)" sub-label on the OEM
        // Dashcam card; -1 when probing or unconfigured.
        val panoCameraId: Int,
        // OEM Dashcam camera id (camera.oemDashcamCameraId). -1 when unset
        // (Auto). Used as initial radio selection when manualOverride is true.
        val oemDashcamCameraId: Int,
        // Whether the user has manually overridden the OEM dashcam id
        // (camera.oemDashcamManualOverride). false = Auto = infer pano^1.
        val oemDashcamManualOverride: Boolean,
        // Opt-in for the destructive dual-camera concurrency probe
        // (camera.concurrentAvmProbeEnabled). Default false = never auto-probe.
        val concurrentAvmProbeEnabled: Boolean,
        // Opt-in for the decoupled encoder pipeline
        // (camera.decoupledEncoderLane) — the native-AVM reverse-camera
        // starvation fix. Legacy camera mode only; applied at the next
        // camera restart. Unset = platform default (on for BYD100F, else off).
        val decoupledEncoderLaneEnabled: Boolean,
        // Recording engine preference (camera.recordingEngine, default CPU on
        // DiLink 3) and what the running pipeline uses ("cpu"/"gpu"/"") + why.
        val recordingEngineCpu: Boolean,
        val recordingEngineActive: String,
        val recordingEngineWhy: String,
        // camera.fastAiFrameCopy (default on): native copy of the AI lane's frames.
        val fastAiFrameCopy: Boolean
    )

    /**
     * Diagnostics → Camera mapping entry point. Pulls resolved camera state
     * from the daemon and shows the mapping dialog. Falls back to a toast on
     * fetch failure rather than opening an empty dialog.
     */
    private fun onReconfigureCameraClicked() {
        Thread {
            val state = fetchCameraMappingState()
            runOnUiThread {
                // Bail if the activity tore down during the 4-7 s fetch
                // window — without this guard the captured `this@MainActivity`
                // reference would hold the destroyed activity in memory and
                // showCameraMappingDialog could crash with
                // "Activity has been destroyed" on layoutInflater.
                if (isFinishing || isDestroyed) {
                    // Don't strand a pending onboarding coach attached to a dead fetch.
                    pendingCameraOnboardingCoach = null
                    return@runOnUiThread
                }
                if (state == null) {
                    Toast.makeText(
                        this,
                        getString(R.string.toast_failed_to_save_short),
                        Toast.LENGTH_SHORT
                    ).show()
                    // Fetch failed → the dialog won't open → the coach's attachToDialog
                    // never fires. Clear it so it can't attach to a later manual open;
                    // the coach's own failsafe timeout will defer the onboarding chapter.
                    pendingCameraOnboardingCoach = null
                    return@runOnUiThread
                }
                showCameraMappingDialog(state)
            }
        }.start()
    }

    // The daemon's "label" fields are English; build them from the stable keys instead.
    private fun cameraRoleLabel(key: String): String? = when (key) {
        "windshield" -> getString(R.string.camera_role_windshield)
        "cabin" -> getString(R.string.camera_role_cabin)
        "panoFront" -> getString(R.string.camera_role_pano_front)
        "panoRear" -> getString(R.string.camera_role_pano_rear)
        "panoLeft" -> getString(R.string.camera_role_pano_left)
        "panoRight" -> getString(R.string.camera_role_pano_right)
        else -> null
    }

    private fun cameraCandidateLabel(item: org.json.JSONObject): String? = when (item.optString("kind")) {
        "direct" -> if (item.has("cameraId")) getString(R.string.camera_candidate_direct, item.optInt("cameraId")) else null
        "panoramicSlice" -> item.optString("slice").removePrefix("slice").toIntOrNull()
            ?.let { getString(R.string.camera_candidate_slice, it) }
        else -> null
    }

    /**
     * Single GET against /api/surveillance/config — server merges the
     * resolved camera summary into the response so the dialog can render
     * roles, candidates, and current mappings without a second round-trip.
     */
    private fun fetchCameraMappingState(): CameraMappingState? {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = com.overdrive.app.util.DaemonHttpClient.open(
                "/api/surveillance/config", "GET", 3000, 4000)
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val config = org.json.JSONObject(body).optJSONObject("config") ?: return null

            val panoCameraId = config.optInt("panoCameraId", config.optInt("cameraId", -1))
            val panoWidth = config.optInt("panoWidth", -1)
            val panoHeight = config.optInt("panoHeight", -1)
            val summary = if (panoCameraId >= 0 && panoWidth > 0 && panoHeight > 0) {
                getString(
                    R.string.camera_mapping_summary_format,
                    panoCameraId, panoWidth, panoHeight
                )
            } else {
                getString(R.string.camera_mapping_summary_probing)
            }

            val roles = mutableListOf<CameraRoleOption>()
            val roleArray = config.optJSONArray("cameraRoleOptions") ?: org.json.JSONArray()
            for (i in 0 until roleArray.length()) {
                val item = roleArray.optJSONObject(i) ?: continue
                roles += CameraRoleOption(
                    item.optString("key", ""),
                    cameraRoleLabel(item.optString("key", ""))
                        ?: item.optString("label", item.optString("key", "Role"))
                )
            }

            val candidates = mutableListOf<CameraPreviewCandidate>()
            val candidateArray = config.optJSONArray("cameraPreviewCandidates") ?: org.json.JSONArray()
            for (i in 0 until candidateArray.length()) {
                val item = candidateArray.optJSONObject(i) ?: continue
                candidates += CameraPreviewCandidate(
                    id = item.optString("id", "candidate-$i"),
                    kind = item.optString("kind", "panoramicSlice"),
                    label = cameraCandidateLabel(item)
                        ?: item.optString("label", item.optString("id", "Candidate")),
                    cameraId = if (item.has("cameraId")) item.optInt("cameraId") else null,
                    slice = if (item.has("slice")) item.optString("slice") else null,
                    view = if (item.has("view")) item.optString("view") else null,
                    width = item.optInt("previewWidth", 1280),
                    height = item.optInt("previewHeight", 720)
                )
            }

            val mappings = mutableMapOf<String, String>()
            val mappingsJson = config.optJSONObject("cameraRoleMappings")
            roles.forEach { role ->
                val source = mappingsJson?.optJSONObject(role.key)
                val sourceId = if (source != null && source.has("id")) source.optString("id") else null
                if (!sourceId.isNullOrEmpty()) {
                    mappings[role.key] = sourceId
                }
            }

            // Manual override state — daemon merges these into the same
            // /api/surveillance/config response (see SurveillanceApiHandler:546).
            // cameraId == -1 + manualOverride==false is the "auto" state.
            val rawManualId = config.optInt("cameraId", -1)
            val manualOverride = config.optBoolean("cameraManualOverride", false)
            val manualCameraId = if (manualOverride && rawManualId in 0..5) rawManualId else null

            val cameraMode = config.optString("cameraMode", "default")
                .lowercase(java.util.Locale.US)
                .let { if (it == "dilink4" || it == "dilink5") it else "default" }
                .let { if (com.overdrive.app.camera.camera2.Camera2Platform.isMode(config.optString("cameraMode", ""))) "camera2" else it }
                .let { if (com.overdrive.app.camera.AvmSurfaceTexturePlatform.isMode(config.optString("cameraMode", ""))) com.overdrive.app.camera.AvmSurfaceTexturePlatform.MODE else it }

            // OEM Dashcam state lives in the same camera.* UCM section but is
            // not (yet) merged into /api/surveillance/config. Read it directly
            // from UnifiedConfigManager — the daemon writes these from shell
            // UID, so app-side reads need a forceReload to dodge the stale
            // per-UID cache (see feedback_unified_config_force_reload.md).
            com.overdrive.app.config.UnifiedConfigManager.forceReload()
            val cameraSection = com.overdrive.app.config.UnifiedConfigManager
                .loadConfig().optJSONObject("camera") ?: org.json.JSONObject()
            val oemDashcamCameraId = cameraSection.optInt("oemDashcamCameraId", -1)
            val oemDashcamManualOverride = cameraSection.optBoolean(
                "oemDashcamManualOverride", false)
            val concurrentAvmProbeEnabled = cameraSection.optBoolean(
                "concurrentAvmProbeEnabled", false)
            val decoupledEncoderLaneEnabled = com.overdrive.app.camera
                .DecoupledEncoderLanePolicy.resolve(cameraSection)
            val recordingEngineCpu = com.overdrive.app.surveillance.RecordingEngine.prefersCpu()

            CameraMappingState(
                summary = summary,
                roles = roles,
                candidates = candidates,
                currentMappings = mappings,
                manualCameraId = manualCameraId,
                isManualOverride = manualOverride,
                cameraMode = cameraMode,
                dilink5CameraMapping = config.optString(
                    "dilink5CameraMapping", ""),
                camera2SliceOrder = config.optString("camera2SliceOrder", ""),
                dilink4PassiveApaMode = config.optBoolean(
                    "dilink4PassiveApaMode", false),
                dilink4RedMask = config.optBoolean("dilink4RedMask", false),
                panoCameraId = panoCameraId,
                oemDashcamCameraId = oemDashcamCameraId,
                oemDashcamManualOverride = oemDashcamManualOverride,
                concurrentAvmProbeEnabled = concurrentAvmProbeEnabled,
                decoupledEncoderLaneEnabled = decoupledEncoderLaneEnabled,
                recordingEngineCpu = recordingEngineCpu,
                recordingEngineActive = config.optString("recordingEngineActive", ""),
                recordingEngineWhy = config.optString("recordingEngineWhy", ""),
                fastAiFrameCopy = com.overdrive.app.camera.CameraConfigResolver
                    .isFastAiFrameCopyEnabled()
            )
        } catch (e: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun showCameraMappingDialog(state: CameraMappingState) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_camera_mapping, null)
        val summaryView = dialogView.findViewById<TextView>(R.id.tvCameraProfileSummary)
        val roleSpinner = dialogView.findViewById<android.widget.Spinner>(R.id.spinnerCameraRole)
        val currentMappingView = dialogView.findViewById<TextView>(R.id.tvCurrentRoleMapping)
        val candidateLabelView = dialogView.findViewById<TextView>(R.id.tvCandidateLabel)
        val previewImageView = dialogView.findViewById<ImageView>(R.id.ivCameraCandidatePreview)
        val previewPlaceholderView = dialogView.findViewById<TextView>(R.id.tvCameraPreviewPlaceholder)
        val prevButton = dialogView.findViewById<View>(R.id.btnPrevCandidate)
        val nextButton = dialogView.findViewById<View>(R.id.btnNextCandidate)
        val saveMappingButton = dialogView.findViewById<View>(R.id.btnSaveCameraRoleMapping)
        val clearMappingButton = dialogView.findViewById<View>(R.id.btnClearCameraRoleMapping)
        val manualCameraGroup = dialogView.findViewById<android.widget.RadioGroup>(R.id.rgManualCameraId)
        val currentManualCameraView = dialogView.findViewById<TextView>(R.id.tvCurrentManualCamera)
        val saveManualCameraButton = dialogView.findViewById<View>(R.id.btnSaveManualCameraId)
        val cameraModeGroup = dialogView.findViewById<android.widget.RadioGroup>(R.id.rgCameraMode)
        val currentCameraModeView = dialogView.findViewById<TextView>(R.id.tvCurrentCameraMode)
        val saveCameraModeButton = dialogView.findViewById<View>(R.id.btnSaveCameraMode)
        val dilink5MappingCard = dialogView.findViewById<View>(R.id.cardDiLink5CameraMapping)
        val dilink5MappingGroup = dialogView.findViewById<android.widget.RadioGroup>(R.id.rgDiLink5CameraMapping)
        val currentDilink5MappingView = dialogView.findViewById<TextView>(R.id.tvCurrentDiLink5CameraMapping)
        val saveDilink5MappingButton = dialogView.findViewById<View>(R.id.btnSaveDiLink5CameraMapping)
        val saveDilink4TweaksButton = dialogView.findViewById<View>(R.id.btnSaveCameraDilink4Tweaks)
        val dilink4PassiveApaSwitch = dialogView.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swCameraDilink4PassiveApaMode)
        val legacyMappingEditable = state.cameraMode != "dilink5"
            && state.cameraMode != "camera2"
        val dilink4RedMaskSwitch = dialogView.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swCameraDilink4RedMask)
        val oemDashcamGroup = dialogView.findViewById<android.widget.RadioGroup>(R.id.rgOemDashcamId)
        val currentOemDashcamView = dialogView.findViewById<TextView>(R.id.tvCurrentOemDashcam)
        val saveOemDashcamButton = dialogView.findViewById<View>(R.id.btnSaveOemDashcamId)
        val concurrentProbeSwitch = dialogView.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swConcurrentAvmProbe)
        val decoupledLaneSwitch = dialogView.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swDecoupledEncoderLane)
        val panoRadioIds = intArrayOf(
            R.id.rbManualCamera0, R.id.rbManualCamera1, R.id.rbManualCamera2,
            R.id.rbManualCamera3, R.id.rbManualCamera4, R.id.rbManualCamera5
        )
        val oemRadioIds = intArrayOf(
            R.id.rbOemDashcam0, R.id.rbOemDashcam1, R.id.rbOemDashcam2,
            R.id.rbOemDashcam3, R.id.rbOemDashcam4, R.id.rbOemDashcam5
        )
        fun radioIdForManualCameraId(id: Int): Int =
            panoRadioIds.getOrElse(id) { R.id.rbManualCameraAuto }
        fun radioIdForOemDashcamId(id: Int): Int =
            oemRadioIds.getOrElse(id) { R.id.rbOemDashcamAuto }
        fun selectedPanoId(): Int = panoRadioIds.indexOf(manualCameraGroup.checkedRadioButtonId)
        fun selectedOemId(): Int = oemRadioIds.indexOf(oemDashcamGroup.checkedRadioButtonId)
        summaryView.text = state.summary

        val roleAdapter = android.widget.ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            state.roles.map { it.label }
        )
        roleSpinner.adapter = roleAdapter

        var currentRoleIndex = 0
        var currentCandidateIndex = 0
        val previewHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var dialogClosed = false
        var activePreviewCandidateId: String? = null
        // Single in-flight preview at a time. The daemon gates direct opens
        // and panoramic-slice JPEG cache reads behind a single-flight
        // cold-start (returns 503 Retry-After=2s while warming up). Keeping
        // one outstanding request avoids stacking when the user holds Next.
        var fetchInFlight = false
        // The previously-displayed bitmap. ImageView keeps a reference via
        // its Drawable but won't recycle the old one when setImageBitmap
        // replaces it; without manual recycle a 2s polling cycle leaks
        // ~30+ ARGB_8888 1280×960 bitmaps per minute (4 MB each = 120 MB/min)
        // and OOMs the dialog on the BYD heap.
        var previousPreviewBitmap: android.graphics.Bitmap? = null

        fun mappedCandidateIndexForRole(roleKey: String): Int {
            val mappedId = state.currentMappings[roleKey] ?: return 0
            return state.candidates.indexOfFirst { it.id == mappedId }
                .let { if (it >= 0) it else 0 }
        }

        // Per-role explainer: this one spinner mixes two role families —
        // direct-camera roles (windshield / cabin: WHICH camera feeds a
        // layout view) and the four pano slice roles (WHERE each direction
        // lives inside the mosaic). The explainer keeps them distinct, and
        // for windshield explicitly decouples it from the Forward-dashcam
        // recorder ID picker. Null-safe: absent view = no behaviour change.
        val roleExplainerView = dialogView.findViewById<TextView>(R.id.tvRoleExplainer)
        fun updateRoleExplainer() {
            val key = state.roles.getOrNull(currentRoleIndex)?.key ?: return
            roleExplainerView?.setText(
                when {
                    key.equals("windshield", ignoreCase = true) ->
                        R.string.camera_role_explainer_windshield
                    key.equals("cabin", ignoreCase = true) ->
                        R.string.camera_role_explainer_cabin
                    else -> R.string.camera_role_explainer_slice
                }
            )
        }

        fun updateCurrentMappingText() {
            val role = state.roles.getOrNull(currentRoleIndex)
            val mappedId = role?.let { state.currentMappings[it.key] }
            val mappedLabel = state.candidates.firstOrNull { it.id == mappedId }?.label
            currentMappingView.text = if (mappedLabel.isNullOrEmpty()) {
                getString(R.string.camera_mapping_current_none)
            } else {
                getString(R.string.camera_mapping_current_format, mappedLabel)
            }
            updateRoleExplainer()
        }

        // Both preview paths call this on a worker thread, never the UI looper.
        fun fetchPreviewBitmap(path: String): android.graphics.Bitmap? {
            return try {
                val conn = com.overdrive.app.util.DaemonHttpClient.open(path, "GET", 2500, 4000)
                val bytes = if (conn.responseCode == 200) {
                    conn.inputStream.use { it.readBytes() }
                } else null
                conn.disconnect()
                if (bytes != null && bytes.isNotEmpty()) {
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                } else null
            } catch (_: Exception) {
                null
            }
        }

        fun refreshPreview(scheduleNext: Boolean) {
            if (dialogClosed || state.candidates.isEmpty()) return
            if (fetchInFlight) {
                // A previous fetch hasn't completed. Arm a single retry on the
                // poll cadence so we don't permanently lose the loop when the
                // user navigates Prev/Next mid-fetch (the in-flight result
                // discards itself when activePreviewCandidateId differs and
                // can't re-arm for the new candidate).
                if (scheduleNext) {
                    previewHandler.removeCallbacksAndMessages(null)
                    previewHandler.postDelayed({ refreshPreview(true) }, 2000)
                }
                return
            }
            val candidate = state.candidates[currentCandidateIndex]
            activePreviewCandidateId = candidate.id
            candidateLabelView.text = candidate.label
            val previewPath = buildCameraPreviewPath(candidate)
            if (previewPath == null) {
                // Malformed candidate — show placeholder, skip the fetch,
                // re-arm next poll.
                previewImageView.setImageDrawable(null)
                previewPlaceholderView.visibility = View.VISIBLE
                if (scheduleNext) {
                    previewHandler.removeCallbacksAndMessages(null)
                    previewHandler.postDelayed({ refreshPreview(true) }, 2000)
                }
                return
            }
            fetchInFlight = true
            Thread {
                val finalBitmap = fetchPreviewBitmap(previewPath)
                runOnUiThread {
                    fetchInFlight = false
                    if (dialogClosed || activePreviewCandidateId != candidate.id) {
                        // Result for an old candidate or the dialog closed.
                        // The bitmap is no longer needed; recycle.
                        finalBitmap?.recycle()
                        // The new candidate may have re-armed via
                        // selectCandidate → refreshPreview but bailed at
                        // fetchInFlight; now that the in-flight is done, kick
                        // a fresh fetch immediately so the user doesn't see
                        // a 2s blank period after Prev/Next.
                        if (!dialogClosed && scheduleNext) {
                            previewHandler.removeCallbacksAndMessages(null)
                            refreshPreview(true)
                        }
                        return@runOnUiThread
                    }
                    if (finalBitmap != null) {
                        // Recycle the previous frame before swapping in the
                        // new one — ImageView holds via Drawable and won't
                        // recycle the replaced bitmap on its own.
                        val oldBitmap = previousPreviewBitmap
                        previewImageView.setImageBitmap(finalBitmap)
                        previewPlaceholderView.visibility = View.GONE
                        previousPreviewBitmap = finalBitmap
                        oldBitmap?.recycle()
                    } else {
                        previewImageView.setImageDrawable(null)
                        previewPlaceholderView.visibility = View.VISIBLE
                        previousPreviewBitmap?.recycle()
                        previousPreviewBitmap = null
                    }
                    if (scheduleNext) {
                        // Cancel any pending poll callback first so we don't
                        // double-arm when the in-flight result coincides
                        // with selectCandidate() arming its own poll.
                        previewHandler.removeCallbacksAndMessages(null)
                        previewHandler.postDelayed({ refreshPreview(true) }, 2000)
                    }
                }
            }.start()
        }

        fun selectCandidate(index: Int) {
            if (state.candidates.isEmpty()) {
                candidateLabelView.text = getString(R.string.camera_preview_unavailable)
                previewImageView.setImageDrawable(null)
                previewPlaceholderView.visibility = View.VISIBLE
                activePreviewCandidateId = null
                return
            }
            currentCandidateIndex = when {
                index < 0 -> 0
                index >= state.candidates.size -> state.candidates.lastIndex
                else -> index
            }
            val newCandidate = state.candidates[currentCandidateIndex]
            candidateLabelView.text = newCandidate.label
            // Eagerly update the active id so an in-flight fetch result for
            // a previous candidate can no longer slip through and render
            // its image under the new candidate's label. The fetch path
            // sees activePreviewCandidateId != candidate.id and discards.
            activePreviewCandidateId = newCandidate.id
            // Cancel any pending poll for the previous candidate, then
            // re-arm with the new one.
            previewHandler.removeCallbacksAndMessages(null)
            refreshPreview(true)
        }

        // Spinner.setOnItemSelectedListener fires synchronously on the next
        // layout pass for position 0 even when the user hasn't interacted —
        // an Android quirk. Suppress the first auto-fire so we don't kick a
        // duplicate fetch that races dialog.show() and the explicit
        // selectCandidate() call below.
        var spinnerInitialFireSuppressed = false
        roleSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                if (!spinnerInitialFireSuppressed) {
                    spinnerInitialFireSuppressed = true
                    return
                }
                currentRoleIndex = position
                val newIdx = mappedCandidateIndexForRole(state.roles[position].key)
                updateCurrentMappingText()
                selectCandidate(newIdx)
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        prevButton.setOnClickListener {
            if (state.candidates.isEmpty()) return@setOnClickListener
            val idx = if (currentCandidateIndex <= 0) state.candidates.lastIndex
                      else currentCandidateIndex - 1
            selectCandidate(idx)
        }

        nextButton.setOnClickListener {
            if (state.candidates.isEmpty()) return@setOnClickListener
            val idx = if (currentCandidateIndex >= state.candidates.lastIndex) 0
                      else currentCandidateIndex + 1
            selectCandidate(idx)
        }

        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(
            this, R.style.Theme_Overdrive_M3_Dialog
        )
            .setView(dialogView)
            .setNegativeButton(getString(R.string.dialog_close), null)
            .create()

        fun showMappingSaveError(message: String? = null) {
            Toast.makeText(
                this, message ?: getString(R.string.toast_failed_to_save_short), Toast.LENGTH_SHORT
            ).show()
        }

        fun postMappingAndRestart(
            payload: String,
            successMessage: Int = R.string.camera_mapping_saved,
            beforeRestart: () -> Unit = {},
            onFailure: (String?) -> Unit
        ) {
            postSurveillanceConfig(payload) { success, message ->
                if (success) {
                    beforeRestart()
                    Toast.makeText(this, getString(successMessage), Toast.LENGTH_SHORT).show()
                    restartCameraDaemonForCameraSettings()
                    dialog.dismiss()
                } else {
                    onFailure(message)
                }
            }
        }

        // NOTE: the dismiss listener is registered ONCE at the end of this method (after
        // dialog.show()), so it can also unregister the ACC-dismiss receiver and notify
        // the onboarding coach. It preserves this same teardown (recycle bitmap, stop the
        // preview loop). Do not add a second setOnDismissListener here — it would replace
        // that combined one and drop the ACC-receiver cleanup.

        // Lock both Save and Clear after the first click on either. The
        // success path dismisses the dialog and SIGKILLs the daemon for a
        // 5-second relaunch; without this guard the user can spam-click,
        // each click POSTing to a dying daemon and toasting "failed to
        // save". The buttons are re-enabled only on a save *failure* (the
        // dialog stays open so the user can retry).
        fun setActionsEnabled(enabled: Boolean) {
            saveMappingButton.isEnabled = legacyMappingEditable && enabled
            clearMappingButton.isEnabled = legacyMappingEditable && enabled
        }
        roleSpinner.isEnabled = legacyMappingEditable
        manualCameraGroup.isEnabled = legacyMappingEditable
        for (index in 0 until manualCameraGroup.childCount) {
            manualCameraGroup.getChildAt(index).isEnabled = legacyMappingEditable
        }
        saveManualCameraButton.isEnabled = legacyMappingEditable
        dilink4PassiveApaSwitch.isEnabled = legacyMappingEditable
        dilink4RedMaskSwitch.isEnabled = legacyMappingEditable
        saveDilink4TweaksButton.isEnabled = legacyMappingEditable
        oemDashcamGroup.isEnabled = legacyMappingEditable
        for (index in 0 until oemDashcamGroup.childCount) {
            oemDashcamGroup.getChildAt(index).isEnabled = legacyMappingEditable
        }
        concurrentProbeSwitch?.isEnabled = legacyMappingEditable
        // Decoupled encoder lane applies to the LEGACY ImageReader path only —
        // PanoramicCameraGpu hard-gates the flag off on DiLink 4/5, so gray
        // the switch out there rather than accept writes that would be inert.
        decoupledLaneSwitch?.isEnabled = state.cameraMode == "default"
        saveOemDashcamButton.isEnabled = legacyMappingEditable
        setActionsEnabled(true)

        saveMappingButton.setOnClickListener {
            val role = state.roles.getOrNull(currentRoleIndex) ?: return@setOnClickListener
            val candidate = state.candidates.getOrNull(currentCandidateIndex) ?: return@setOnClickListener
            val payload = org.json.JSONObject().apply {
                put("cameraRoleMapping", org.json.JSONObject().apply {
                    put("role", role.key)
                    put("source", candidate.toJson())
                })
            }.toString()
            setActionsEnabled(false)
            postMappingAndRestart(payload) { message ->
                showMappingSaveError(message)
                setActionsEnabled(true)
            }
        }

        clearMappingButton.setOnClickListener {
            val role = state.roles.getOrNull(currentRoleIndex) ?: return@setOnClickListener
            val payload = org.json.JSONObject().apply {
                put("cameraRoleMapping", org.json.JSONObject().apply {
                    put("role", role.key)
                    put("clear", true)
                })
            }.toString()
            setActionsEnabled(false)
            postMappingAndRestart(payload, R.string.camera_mapping_cleared) { message ->
                showMappingSaveError(message)
                setActionsEnabled(true)
            }
        }

        // Manual camera ID picker. Independent from the role-mapping flow:
        // saves a single integer (or clears it) and skips prepare-restart so
        // it works even when the live preview pipeline is wedged. The
        // manualCameraId field is read on next pipeline init (typically the
        // next ACC OFF/ON cycle) — operators can also restart the daemon
        // manually from the Daemons screen if they want it to take effect now.
        manualCameraGroup.check(radioIdForManualCameraId(state.manualCameraId ?: -1))
        currentManualCameraView.text = state.manualCameraId?.let {
            getString(R.string.camera_mapping_current_format, getString(R.string.diagnostics_camera_value_camera_n, it))
        } ?: getString(R.string.camera_current_auto)

        saveManualCameraButton.setOnClickListener {
            val selectedId = selectedPanoId()
            val payload = org.json.JSONObject().apply {
                if (selectedId >= 0) {
                    put("manualCameraId", selectedId)
                } else {
                    put("clearManualCameraId", true)
                }
            }.toString()
            saveManualCameraButton.isEnabled = false
            postSurveillanceConfig(payload) { success, message ->
                saveManualCameraButton.isEnabled = legacyMappingEditable
                if (success) {
                    currentManualCameraView.text = if (selectedId >= 0) {
                        getString(R.string.camera_mapping_current_format, getString(R.string.diagnostics_camera_value_camera_n, selectedId))
                    } else {
                        getString(R.string.camera_current_auto)
                    }
                    Toast.makeText(
                        this,
                        getString(R.string.camera_mapping_saved),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        message ?: getString(R.string.toast_failed_to_save_short),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        // Camera ingestion mode. Pre-select from
        // saved config; if no value present the data class default is
        // "default" so the radio group defaults match the daemon's
        // resolveCameraModeFromConfig fallback.
        val initialModeRadioId = when (state.cameraMode) {
            "dilink4" -> R.id.rbCameraModeDilink4
            "dilink5" -> R.id.rbCameraModeDilink5
            "camera2" -> R.id.rbCameraModeCamera2
            com.overdrive.app.camera.AvmSurfaceTexturePlatform.MODE -> R.id.rbCameraModeSurfaceTexture
            else -> R.id.rbCameraModeDefault
        }
        cameraModeGroup.check(initialModeRadioId)
        fun cameraModeLabel(mode: String): Int = when (mode) {
            "dilink4" -> R.string.camera_mode_current_dilink4
            "dilink5" -> R.string.camera_mode_current_dilink5
            "camera2" -> R.string.camera_mode_current_camera2
            com.overdrive.app.camera.AvmSurfaceTexturePlatform.MODE -> R.string.camera_mode_current_surfacetexture
            else -> R.string.camera_mode_current_default
        }
        currentCameraModeView.text = getString(cameraModeLabel(state.cameraMode))

        // DiLink 5 hardware order override. This is deliberately separate
        // from legacy role/slice mapping: the native bridge consumes physical
        // IDs in front,right,rear,left order before it builds the mosaic.
        val dilink5MappingEditable = state.cameraMode == "dilink5"
        val savedDilink5Mapping = state.dilink5CameraMapping
            .split(',')
            .joinToString(",") { it.trim() }
            .takeIf { state.dilink5CameraMapping.isNotBlank() }
            .orEmpty()
        dilink5MappingCard.visibility =
            if (dilink5MappingEditable) View.VISIBLE else View.GONE
        currentDilink5MappingView.text = if (savedDilink5Mapping.isEmpty()) {
            getString(R.string.camera_dilink5_mapping_current_auto)
        } else {
            getString(
                R.string.camera_dilink5_mapping_current_format,
                savedDilink5Mapping
            )
        }
        when (savedDilink5Mapping) {
            "" -> dilink5MappingGroup.check(R.id.rbDiLink5MappingAuto)
            "0,1,2,3" -> dilink5MappingGroup.check(R.id.rbDiLink5MappingStandard)
            "2,3,0,1" -> dilink5MappingGroup.check(R.id.rbDiLink5MappingOpposite)
            "8,9,5,4" -> dilink5MappingGroup.check(R.id.rbDiLink5MappingShark)
            else -> dilink5MappingGroup.clearCheck()
        }
        fun selectedDilink5Mapping(): String? = when (
            dilink5MappingGroup.checkedRadioButtonId
        ) {
            R.id.rbDiLink5MappingAuto -> ""
            R.id.rbDiLink5MappingStandard -> "0,1,2,3"
            R.id.rbDiLink5MappingOpposite -> "2,3,0,1"
            R.id.rbDiLink5MappingShark -> "8,9,5,4"
            else -> null
        }
        fun refreshDilink5MappingAction() {
            saveDilink5MappingButton.isEnabled =
                dilink5MappingEditable && selectedDilink5Mapping() != null
        }
        dilink5MappingGroup.setOnCheckedChangeListener { _, _ ->
            refreshDilink5MappingAction()
        }
        refreshDilink5MappingAction()

        saveDilink5MappingButton.setOnClickListener {
            val selectedMapping =
                selectedDilink5Mapping() ?: return@setOnClickListener
            if (selectedMapping == savedDilink5Mapping) {
                Toast.makeText(
                    this,
                    getString(R.string.camera_dilink5_mapping_unchanged),
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            val payload = org.json.JSONObject().apply {
                put("dilink5CameraMapping", selectedMapping)
            }.toString()
            saveDilink5MappingButton.isEnabled = false
            postMappingAndRestart(payload) { message ->
                refreshDilink5MappingAction()
                showMappingSaveError(message)
            }
        }

        // Camera2 360 slice order; the daemon applies it at its next start.
        val camera2OrderCard = dialogView.findViewById<View>(R.id.cardCamera2SliceOrder)
        val camera2OrderGroup =
            dialogView.findViewById<android.widget.RadioGroup>(R.id.rgCamera2SliceOrder)
        val currentCamera2OrderView =
            dialogView.findViewById<TextView>(R.id.tvCurrentCamera2SliceOrder)
        val saveCamera2OrderButton = dialogView.findViewById<View>(R.id.btnSaveCamera2SliceOrder)
        val camera2OrderEditable = state.cameraMode == "camera2"
        val savedCamera2Order = state.camera2SliceOrder.trim()
        camera2OrderCard.visibility = if (camera2OrderEditable) View.VISIBLE else View.GONE
        currentCamera2OrderView.text = if (savedCamera2Order.isEmpty()) {
            getString(R.string.camera2_order_current_auto)
        } else {
            getString(R.string.camera2_order_current_format, savedCamera2Order)
        }
        when (savedCamera2Order) {
            "" -> camera2OrderGroup.check(R.id.rbCamera2OrderAuto)
            "F;R;L;B" -> camera2OrderGroup.check(R.id.rbCamera2OrderStandard)
            "B;L;R;F" -> camera2OrderGroup.check(R.id.rbCamera2OrderOpposite)
            else -> camera2OrderGroup.clearCheck()
        }
        fun selectedCamera2Order(): String? = when (camera2OrderGroup.checkedRadioButtonId) {
            R.id.rbCamera2OrderAuto -> ""
            R.id.rbCamera2OrderStandard -> "F;R;L;B"
            R.id.rbCamera2OrderOpposite -> "B;L;R;F"
            else -> null
        }
        fun refreshCamera2OrderAction() {
            saveCamera2OrderButton.isEnabled =
                camera2OrderEditable && selectedCamera2Order() != null
        }
        camera2OrderGroup.setOnCheckedChangeListener { _, _ -> refreshCamera2OrderAction() }
        refreshCamera2OrderAction()

        saveCamera2OrderButton.setOnClickListener {
            val selectedOrder = selectedCamera2Order() ?: return@setOnClickListener
            if (selectedOrder == savedCamera2Order) {
                Toast.makeText(
                    this,
                    getString(R.string.camera_dilink5_mapping_unchanged),
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            val payload = org.json.JSONObject().apply {
                put("camera2SliceOrder", selectedOrder)
            }.toString()
            saveCamera2OrderButton.isEnabled = false
            postMappingAndRestart(payload) { message ->
                refreshCamera2OrderAction()
                showMappingSaveError(message)
            }
        }

        saveCameraModeButton.setOnClickListener {
            val selectedMode = when (cameraModeGroup.checkedRadioButtonId) {
                R.id.rbCameraModeDilink4 -> "dilink4"
                R.id.rbCameraModeDilink5 -> "dilink5"
                R.id.rbCameraModeCamera2 -> "camera2"
                R.id.rbCameraModeSurfaceTexture -> com.overdrive.app.camera.AvmSurfaceTexturePlatform.MODE
                else -> "default"
            }
            // No-op when the user re-applies the already-saved mode — saves a
            // daemon restart and a "settings unchanged" toast.
            if (selectedMode == state.cameraMode) {
                Toast.makeText(
                    this,
                    getString(R.string.camera_mode_save),
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            val payload = org.json.JSONObject().apply {
                put("cameraMode", selectedMode)
            }.toString()
            saveCameraModeButton.isEnabled = false
            postMappingAndRestart(payload, beforeRestart = {
                currentCameraModeView.text = getString(cameraModeLabel(selectedMode))
            }) { message ->
                saveCameraModeButton.isEnabled = true
                showMappingSaveError(message)
            }
        }

        // DiLink 4 compatibility options. Both are ignored outside the
        // DiLink 4 ingestion path.
        dilink4PassiveApaSwitch.isChecked = state.dilink4PassiveApaMode
        dilink4RedMaskSwitch.isChecked = state.dilink4RedMask
        saveDilink4TweaksButton.setOnClickListener {
            val payload = org.json.JSONObject().apply {
                put("dilink4PassiveApaMode", dilink4PassiveApaSwitch.isChecked)
                put("dilink4RedMask", dilink4RedMaskSwitch.isChecked)
            }.toString()
            saveDilink4TweaksButton.isEnabled = false
            postMappingAndRestart(payload) { message ->
                saveDilink4TweaksButton.isEnabled = legacyMappingEditable
                showMappingSaveError(message)
            }
        }

        // OEM Dashcam camera ID picker. The shared config boundary rejects
        // this entire legacy control set while DiLink 5 is active. Auto means:
        // let resolveOemDashcamId() infer pano^1 at pipeline init.
        //
        // After save we invalidate ConcurrentAvmProbe so the next daemon
        // boot re-probes — the previous probe result was keyed against the
        // old (pano,dashcam) pair and could be stale once the user picks a
        // different dashcam id.
        val initialOemDashcamRadioId = if (state.oemDashcamManualOverride) {
            radioIdForOemDashcamId(state.oemDashcamCameraId)
        } else {
            R.id.rbOemDashcamAuto
        }
        oemDashcamGroup.check(initialOemDashcamRadioId)
        concurrentProbeSwitch?.isChecked = state.concurrentAvmProbeEnabled

        // Decoupled encoder lane: initialize BEFORE attaching the listener so
        // the programmatic set doesn't fire a save, then persist immediately
        // on user toggle (write-through switch — no Save button; the flag is
        // read at pipeline construction and goes live on the next camera
        // restart, which the subtitle spells out). UCM writes must stay off
        // the UI looper (feedback_no_unified_writes_on_ui_thread.md), same
        // pattern as the OEM-dashcam save above.
        decoupledLaneSwitch?.isChecked = state.decoupledEncoderLaneEnabled
        // Revert guard: a failed save flips the switch back programmatically;
        // this flag stops the revert from firing a second (doomed) save while
        // keeping the one listener permanently attached.
        val decoupledLaneReverting = java.util.concurrent.atomic.AtomicBoolean(false)
        decoupledLaneSwitch?.setOnCheckedChangeListener { switchView, checked ->
            if (decoupledLaneReverting.get()) return@setOnCheckedChangeListener
            switchView.isEnabled = false
            Thread {
                val ok = try {
                    com.overdrive.app.camera.CameraConfigResolver
                        .saveDecoupledEncoderLane(checked)
                } catch (e: Exception) {
                    false
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    switchView.isEnabled = state.cameraMode == "default"
                    if (ok) {
                        Toast.makeText(
                            this,
                            getString(R.string.camera_mapping_saved),
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        decoupledLaneReverting.set(true)
                        try {
                            (switchView as? android.widget.CompoundButton)
                                ?.isChecked = !checked
                        } finally {
                            decoupledLaneReverting.set(false)
                        }
                        Toast.makeText(
                            this,
                            getString(R.string.toast_failed_to_save_short),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }.start()
        }

        // Recording engine: write-through like the lane switch, then restart the
        // camera service so the camera reader and encoder switch together.
        val recordingEngineSwitch = dialogView.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swRecordingEngineCpu)
        dialogView.findViewById<TextView>(R.id.tvRecordingEngineStatus)?.text =
            recordingEngineStatusText(state.recordingEngineActive, state.recordingEngineWhy)
        recordingEngineSwitch?.isChecked = state.recordingEngineCpu
        fun bindRestartingSwitch(
            control: android.widget.CompoundButton?,
            save: (Boolean) -> Boolean
        ) {
            val reverting = java.util.concurrent.atomic.AtomicBoolean(false)
            control?.setOnCheckedChangeListener { switchView, checked ->
                if (reverting.get()) return@setOnCheckedChangeListener
                switchView.isEnabled = false
                Thread {
                    val ok = try {
                        save(checked)
                    } catch (e: Exception) {
                        false
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (ok) {
                            restartCameraDaemonForCameraSettings()
                            dialog.dismiss()
                        } else {
                            switchView.isEnabled = true
                            reverting.set(true)
                            try {
                                switchView.isChecked = !checked
                            } finally {
                                reverting.set(false)
                            }
                            showMappingSaveError()
                        }
                    }
                }.start()
            }
        }
        bindRestartingSwitch(recordingEngineSwitch) { checked ->
            com.overdrive.app.camera.CameraConfigResolver.saveRecordingEngine(checked)
        }

        // AI frame copy uses the same write-through and camera restart.
        val fastAiCopySwitch = dialogView.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swFastAiFrameCopy)
        fastAiCopySwitch?.isChecked = state.fastAiFrameCopy
        bindRestartingSwitch(fastAiCopySwitch) { checked ->
            com.overdrive.app.camera.CameraConfigResolver.saveFastAiFrameCopy(checked)
        }

        fun refreshOemDashcamSubLabel(
            isManual: Boolean,
            dashcamId: Int,
            panoId: Int
        ) {
            currentOemDashcamView.text = when {
                isManual && dashcamId in 0..5 ->
                    getString(R.string.camera_mapping_current_format, getString(R.string.diagnostics_camera_value_camera_n, dashcamId))
                isManual ->
                    getString(R.string.camera_current_auto)
                else -> {
                    val resolved = com.overdrive.app.config.UnifiedConfigManager
                        .resolveOemDashcamId()
                    if (resolved >= 0) {
                        getString(
                            R.string.camera_oem_dashcam_auto_resolved,
                            resolved, panoId
                        )
                    } else {
                        getString(
                            R.string.camera_oem_dashcam_auto_unavailable,
                            panoId
                        )
                    }
                }
            }
        }
        refreshOemDashcamSubLabel(
            state.oemDashcamManualOverride,
            state.oemDashcamCameraId,
            state.panoCameraId
        )

        saveOemDashcamButton.setOnClickListener {
            val selectedId = selectedOemId()
            val manualOverride = selectedId >= 0
            val probeOptIn = concurrentProbeSwitch?.isChecked ?: false
            saveOemDashcamButton.isEnabled = false
            // Keep the config write off the UI looper: the resolver updates
            // UnifiedConfigManager, which rewrites the complete JSON file.
            Thread {
                val ok = try {
                    com.overdrive.app.camera.CameraConfigResolver
                        .saveLegacyOemCameraSettings(
                            manualOverride,
                            selectedId,
                            probeOptIn
                        )
                } catch (e: Exception) {
                    false
                }
                // Invalidate the concurrent-AVM probe so the next daemon
                // boot re-probes against the new (pano, dashcam) pair.
                if (ok) {
                    try {
                        com.overdrive.app.camera.ConcurrentAvmProbe.invalidate()
                    } catch (_: Exception) {
                        // Best effort; the daemon can re-probe on restart.
                    }
                    // If OEM dashcam is currently running, the new id is in
                    // UCM but the live pipeline captured the OLD id at
                    // start(). Without an explicit restart the user's new
                    // pick is silent until the next toggle off+on. Hit the
                    // /api/oem-dashcam/config endpoint with restart:true so
                    // the daemon does the stop+start cycle on its worker.
                    try {
                        // openConnection() WITHOUT Proxy.NO_PROXY routes this
                        // loopback POST through the system HTTP proxy when
                        // sing-box is active (it sets 127.0.0.1:8119 as the
                        // global proxy), so the request to our own daemon fails.
                        // Force a direct connection — every other daemon call
                        // goes through DaemonHttpClient which already does this.
                        val daemon = java.net.URL("http://127.0.0.1:8080/api/oem-dashcam/config")
                            .openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection
                        daemon.requestMethod = "POST"
                        daemon.doOutput = true
                        daemon.connectTimeout = 2000
                        daemon.readTimeout = 2000
                        daemon.setRequestProperty("Content-Type", "application/json")
                        daemon.outputStream.use { it.write("{\"restart\":true}".toByteArray()) }
                        daemon.responseCode  // force send
                        daemon.disconnect()
                    } catch (_: Exception) {
                        // Daemon may not be running, or the endpoint is
                        // unreachable on this build — non-fatal. The user
                        // can toggle off+on as a fallback.
                    }
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    saveOemDashcamButton.isEnabled = legacyMappingEditable
                    if (ok) {
                        refreshOemDashcamSubLabel(
                            manualOverride,
                            if (manualOverride) selectedId else -1,
                            state.panoCameraId
                        )
                        Toast.makeText(
                            this,
                            getString(R.string.camera_mapping_saved),
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            this,
                            getString(R.string.toast_failed_to_save_short),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }.start()
        }

        // ---- Camera pairing card (additive visual mirror) ----
        // Reflects the two radio groups above into side-by-side role slots
        // with one-shot snapshot thumbnails and a one-tap Swap. Every view
        // is bound null-safely so the dialog degrades to the classic
        // pickers if the card is absent. Swap introduces NO new write path:
        // it re-checks the radio groups and drives the same Save buttons a
        // manual tap (and CameraWizardCoach.coachSaveIds) already uses, so
        // save semantics, failure handling, and restart behaviour are
        // byte-identical to the shipping flow.
        val pairPanoThumb = dialogView.findViewById<ImageView>(R.id.ivPairPanoThumb)
        val pairDashcamThumb = dialogView.findViewById<ImageView>(R.id.ivPairDashcamThumb)
        val pairPanoValue = dialogView.findViewById<TextView>(R.id.tvPairPanoValue)
        val pairDashcamValue = dialogView.findViewById<TextView>(R.id.tvPairDashcamValue)
        val swapButton = dialogView.findViewById<View>(R.id.btnSwapCameraIds)

        // Slot 0 = pano, slot 1 = dashcam. Same manual-recycle discipline as
        // the role-mapping preview above — ImageView won't recycle replaced
        // bitmaps on its own.
        val pairThumbBitmaps = arrayOfNulls<android.graphics.Bitmap>(2)
        val pairThumbInFlight = booleanArrayOf(false, false)
        val pairThumbShownId = intArrayOf(-1, -1)
        // Bounded per-slot retry. Both slots fetch at dialog open and the
        // daemon gates direct opens behind a single-flight cold start
        // (503 Retry-After=2s) — the losing slot (typically the dashcam)
        // would otherwise stay on the placeholder forever. Attempts reset
        // whenever the slot's target camera id changes. Dedicated handler:
        // the role-preview loop calls removeCallbacksAndMessages(null) on
        // previewHandler, which would nuke our retries if shared.
        val pairThumbAttempts = intArrayOf(0, 0)
        val pairThumbTargetId = intArrayOf(-1, -1)
        val pairRetryHandler = android.os.Handler(android.os.Looper.getMainLooper())

        // Displayed id = the checked manual id, or what Auto resolves to.
        // Auto-dashcam mirrors the daemon's pano XOR 1 inference so the
        // card previews what a save would actually produce.
        fun displayedPanoId(): Int {
            val sel = selectedPanoId()
            return if (sel >= 0) sel else state.panoCameraId
        }

        fun displayedDashcamId(): Int {
            val sel = selectedOemId()
            if (sel >= 0) return sel
            val pano = displayedPanoId()
            return if (pano in 0..1) pano xor 1 else -1
        }

        fun loadPairThumb(slot: Int, target: ImageView?, cameraId: Int) {
            if (target == null || dialogClosed) return
            if (cameraId < 0) return  // unresolvable — keep placeholder icon
            if (pairThumbTargetId[slot] != cameraId) {
                // New target for this slot — fresh retry budget.
                pairThumbTargetId[slot] = cameraId
                pairThumbAttempts[slot] = 0
            }
            if (pairThumbShownId[slot] == cameraId || pairThumbInFlight[slot]) return
            if (pairThumbAttempts[slot] >= 3) return  // budget exhausted — placeholder stays
            // Reuse the daemon-advertised direct candidate (and its preview
            // dimensions) — same endpoint contract as the role-mapping
            // preview. No candidate → placeholder stays; selection and Swap
            // remain fully usable, preserving the wedged-pipeline rescue
            // path the manual pickers were designed for.
            val candidate = state.candidates.firstOrNull {
                it.kind.equals("direct", ignoreCase = true) && it.cameraId == cameraId
            } ?: return
            val path = buildCameraPreviewPath(candidate) ?: return
            pairThumbAttempts[slot]++
            pairThumbInFlight[slot] = true
            Thread {
                val finalBitmap = fetchPreviewBitmap(path)
                runOnUiThread {
                    pairThumbInFlight[slot] = false
                    if (dialogClosed) {
                        finalBitmap?.recycle()
                        return@runOnUiThread
                    }
                    if (finalBitmap != null) {
                        val old = pairThumbBitmaps[slot]
                        target.setImageBitmap(finalBitmap)
                        pairThumbBitmaps[slot] = finalBitmap
                        pairThumbShownId[slot] = cameraId
                        old?.recycle()
                    } else if (pairThumbTargetId[slot] == cameraId) {
                        // Cold-start 503 / transient open failure — e.g. the
                        // other slot's fetch won the daemon's single-flight
                        // window. Bounded retry on the daemon's Retry-After
                        // cadence; loadPairThumb re-checks the budget.
                        pairRetryHandler.postDelayed({
                            if (!dialogClosed) loadPairThumb(slot, target, cameraId)
                        }, 2500)
                    }
                }
            }.start()
        }

        fun renderPairing() {
            if (pairPanoValue == null && pairDashcamValue == null) return
            val pano = displayedPanoId()
            val dash = displayedDashcamId()
            pairPanoValue?.text = when {
                selectedPanoId() >= 0 ->
                    getString(R.string.camera_pair_value_manual, pano)
                pano >= 0 -> getString(R.string.camera_pair_value_auto, pano)
                else -> getString(R.string.camera_option_auto)
            }
            pairDashcamValue?.text = when {
                selectedOemId() >= 0 ->
                    getString(R.string.camera_pair_value_manual, dash)
                dash >= 0 -> getString(R.string.camera_pair_value_auto, dash)
                else -> getString(R.string.camera_option_auto)
            }
            swapButton?.isEnabled = legacyMappingEditable
                    && pano in 0..5 && dash in 0..5 && pano != dash
            loadPairThumb(0, pairPanoThumb, pano)
            loadPairThumb(1, pairDashcamThumb, dash)
        }

        // Live mirror: any radio change (manual tap, coach, or Swap) updates
        // the pairing card. Neither group had a checked-change listener
        // before, so this adds behaviour without replacing any.
        manualCameraGroup.setOnCheckedChangeListener { _, _ -> renderPairing() }
        oemDashcamGroup.setOnCheckedChangeListener { _, _ -> renderPairing() }

        // Advanced expander around the two manual ID picker cards. Collapsed
        // by default (the pairing card covers the common cases), but auto-
        // expanded when a manual override is already saved so configured
        // devices see their state without hunting. CameraWizardCoach expands
        // it via btnToggleAdvancedIds.performClick() when the user opts into
        // manual picking. Null-safe: without these views the pickers are
        // simply always visible (legacy layout behaviour).
        val advancedIdSection = dialogView.findViewById<View>(R.id.advancedIdSection)
        val advancedIdsToggle = dialogView.findViewById<View>(R.id.btnToggleAdvancedIds)
        val advancedIdsChevron = dialogView.findViewById<ImageView>(R.id.ivAdvancedIdsChevron)
        advancedIdsToggle?.isEnabled = legacyMappingEditable
        fun setAdvancedIdsExpanded(expanded: Boolean) {
            advancedIdSection?.visibility = if (expanded) View.VISIBLE else View.GONE
            advancedIdsChevron?.rotation = if (expanded) 180f else 0f
        }
        setAdvancedIdsExpanded(state.isManualOverride || state.oemDashcamManualOverride)
        advancedIdsToggle?.setOnClickListener {
            setAdvancedIdsExpanded(advancedIdSection?.visibility != View.VISIBLE)
        }

        swapButton?.setOnClickListener {
            val pano = displayedPanoId()
            val dash = displayedDashcamId()
            if (pano !in 0..5 || dash !in 0..5 || pano == dash) return@setOnClickListener
            // Cross-assign, then persist through the existing Save buttons —
            // identical payloads, toasts, and failure recovery as manual
            // taps. Converting Auto → Manual here is intentional: the user
            // is explicitly overriding what Auto resolved to.
            manualCameraGroup.check(radioIdForManualCameraId(dash))
            oemDashcamGroup.check(radioIdForOemDashcamId(pano))
            saveManualCameraButton.performClick()
            saveOemDashcamButton.performClick()
        }

        renderPairing()

        updateCurrentMappingText()
        selectCandidate(mappedCandidateIndexForRole(
            state.roles.getOrNull(currentRoleIndex)?.key ?: ""))
        dialog.show()

        // SAFETY: the camera dialog shows a live 280dp preview that must NOT remain on
        // screen while driving. The dialog has no ACC guard of its own, so register an
        // ACC-ON/IGN-ON receiver (same vendor broadcast PinLockActivity uses) that
        // dismisses it on the ignition edge — protecting BOTH the onboarding-driven open
        // and a normal manual reconfigure. dialog.dismiss() drives the dismiss listener
        // below (which also notifies the onboarding coach), so this is the single point
        // that closes the dialog when the car starts moving.
        val accDismissReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: android.content.Context?, intent: android.content.Intent?) {
                when (intent?.action) {
                    "com.byd.action.ACC_ON", "com.byd.action.IGN_ON" -> {
                        android.util.Log.i("MainActivity", "ACC ON — dismissing camera mapping dialog")
                        try { dialog.dismiss() } catch (_: Throwable) {}
                    }
                }
            }
        }
        try {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(accDismissReceiver, android.content.IntentFilter().apply {
                addAction("com.byd.action.ACC_ON")
                addAction("com.byd.action.IGN_ON")
            })
        } catch (t: Throwable) {
            android.util.Log.w("MainActivity", "camera-dialog ACC receiver register failed: ${t.message}")
        }

        // If the onboarding camera wizard requested this dialog, hand it the dialog
        // window + inflated view so it can attach coachmarks ABOVE the dialog and
        // spotlight the real controls. Cleared on dismiss so a normal (non-onboarding)
        // open never triggers the coach.
        val onboardingCoach = pendingCameraOnboardingCoach
        pendingCameraOnboardingCoach = null
        val onboardingDecor = if (onboardingCoach != null) {
            (dialog.window?.decorView as? android.view.ViewGroup)?.also { decor ->
                onboardingCoach.attachToDialog(dialogView, decor)
            }
        } else null

        // Single dismiss listener: preserves the original teardown (recycle bitmap,
        // stop the preview loop), unregisters the ACC receiver, and notifies the coach.
        dialog.setOnDismissListener {
            dialogClosed = true
            previewHandler.removeCallbacksAndMessages(null)
            previewImageView.setImageDrawable(null)
            previousPreviewBitmap?.recycle()
            previousPreviewBitmap = null
            // Pairing-card thumbnails follow the same manual-recycle
            // discipline; in-flight fetches see dialogClosed and recycle
            // their own result. Pending retries are dropped with the
            // dedicated handler.
            pairRetryHandler.removeCallbacksAndMessages(null)
            pairPanoThumb?.setImageDrawable(null)
            pairDashcamThumb?.setImageDrawable(null)
            for (i in pairThumbBitmaps.indices) {
                pairThumbBitmaps[i]?.recycle()
                pairThumbBitmaps[i] = null
            }
            try { unregisterReceiver(accDismissReceiver) } catch (_: Throwable) {}
            if (onboardingCoach != null && onboardingDecor != null) onboardingCoach.onDialogDismissed()
        }
    }

    private fun postSurveillanceConfig(body: String, onComplete: (Boolean, String?) -> Unit) {
        Thread {
            var success = false
            var message: String? = null
            var conn: java.net.HttpURLConnection? = null
            try {
                conn = com.overdrive.app.util.DaemonHttpClient.open(
                    "/api/surveillance/config", "POST", 3000, 4000)
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val httpOk = conn.responseCode == 200
                if (httpOk) {
                    // Daemon's HttpResponse.sendJsonError returns HTTP 200 with
                    // a {success:false, error: "..."} body, so we can't trust
                    // the status code alone. Parse the body and check the
                    // explicit success field.
                    val bodyText = conn.inputStream.bufferedReader().use { it.readText() }
                    try {
                        val json = org.json.JSONObject(bodyText)
                        success = json.optBoolean("success", true)
                        if (!success) {
                            message = json.optString("error",
                                getString(R.string.toast_failed_to_save_short))
                        }
                    } catch (_: Exception) {
                        // Non-JSON body — assume success (legacy endpoints).
                        success = true
                    }
                } else {
                    // Only the daemon's own (localized) reason is shown; null falls back to "Failed to save".
                    val errorBody = conn.errorStream?.bufferedReader()?.use { it.readText() }
                    message = try {
                        org.json.JSONObject(errorBody ?: "").optString("error", "").ifBlank { null }
                    } catch (_: Exception) { null }
                    if (message == null) android.util.Log.w("MainActivity", "surveillance config HTTP ${conn.responseCode}: $errorBody")
                }
            } catch (e: Exception) {
                success = false
                android.util.Log.w("MainActivity", "surveillance config POST failed: ${e.message}")
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
            runOnUiThread { onComplete(success, message) }
        }.start()
    }

    /**
     * Save → restart pattern: camera mapping changes propagate through
     * GpuSurveillancePipeline.init() (foveated cropper, mosaic recorder,
     * downscaler, stream scaler all read the resolved layout at init time).
     * A bare config write doesn't reapply offsets to the running pipeline,
     * so we kill the daemon and let the watchdog relaunch.
     *
     * <p>Two-phase to avoid corrupting in-flight recordings:
     * <ol>
     *   <li>POST /api/surveillance/prepare-restart — daemon stops the pipeline
     *       gracefully (writes MP4 moov atom, flushes circular buffer,
     *       closes encoder + EGL surfaces). Bounded ~1-2 s.</li>
     *   <li>SIGKILL the daemon and relaunch. The 5 s relaunch delay gives the
     *       BYD camera HAL time to release the camera before the new daemon
     *       opens it (without that, the HAL emits event 1002).</li>
     * </ol>
     */
    /** "In use: CPU" / "In use: GPU (reason)" for the Camera probe's engine card. */
    private fun recordingEngineStatusText(active: String, why: String): String {
        val reason = when (why) {
            "camera_mode" -> R.string.camera_recording_engine_why_camera_mode
            "native_missing" -> R.string.camera_recording_engine_why_native_missing
            "codec_rejected" -> R.string.camera_recording_engine_why_codec_rejected
            "frames_unreadable" -> R.string.camera_recording_engine_why_frames_unreadable
            "restart_pending" -> R.string.camera_recording_engine_why_restart_pending
            "acc_off" -> R.string.camera_recording_engine_why_acc_off
            else -> 0
        }
        return when {
            active == "cpu" -> getString(R.string.camera_recording_engine_in_use_cpu)
            active == "gpu" && reason != 0 ->
                getString(R.string.camera_recording_engine_in_use_gpu_reason, getString(reason))
            active == "gpu" -> getString(R.string.camera_recording_engine_in_use_gpu)
            else -> getString(R.string.camera_recording_engine_in_use_unknown)
        }
    }

    private fun restartCameraDaemonForCameraSettings() {
        // Guard every continuation against an Activity that's destroyed mid-
        // restart. The chain is: Thread → runOnUiThread → AdbDaemonLauncher
        // callback → runOnUiThread → 5s postDelayed → 5s postDelayed —
        // total ~10s. If the user backgrounds or recreates the activity
        // during that window, the captured `this` would otherwise be a
        // dead reference to a torn-down Activity.
        fun activityAlive(): Boolean = !isFinishing && !isDestroyed

        Toast.makeText(
            this,
            getString(R.string.toast_camera_settings_saved_restarting),
            Toast.LENGTH_LONG
        ).show()

        Thread {
            // Phase 1: graceful flush. The daemon only returns 2xx after any
            // active trip is durably checkpointed. Killing after any other
            // result can discard the in-memory telemetry tail.
            // Retry a transient refusal. Most 503s here are few-second
            // conditions (a just-ended trip still draining to disk, trip
            // analytics still starting on its own thread), and a single attempt
            // meant saving camera settings shortly after parking failed with the
            // settings written but never applied.
            var prepared = false
            val restartRequestId =
                java.util.UUID.randomUUID().toString().replace("-", "")
            for (attempt in 1..6) {
                var retryable = false
                prepared = try {
                    val conn = com.overdrive.app.util.DaemonHttpClient.open(
                        "/api/surveillance/prepare-restart", "POST", 3000, 30000)
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    val requestBody = org.json.JSONObject()
                        .put("reason", "camera_settings")
                        .put("requestId", restartRequestId)
                        .toString()
                        .toByteArray(Charsets.UTF_8)
                    conn.outputStream.use { it.write(requestBody) }
                    val code = conn.responseCode
                    val detail = try {
                        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                        stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    } catch (_: Exception) {
                        ""
                    }
                    conn.disconnect()
                    if (code in 200..299) {
                        true
                    } else {
                        // The daemon's own verdict decides whether waiting can
                        // clear this; a failed teardown answers 503 too but is
                        // not fixable by retrying. Unreadable body ⇒ retry.
                        retryable = code == 503 && try {
                            if (detail.isBlank()) true
                            else org.json.JSONObject(detail)
                                .optBoolean("retryable", true)
                        } catch (_: Exception) {
                            true
                        }
                        false
                    }
                } catch (e: Exception) {
                    // A transport failure can mean the daemon prepared but the
                    // response was lost, so it is not retried blindly.
                    false
                }
                if (prepared || !retryable || attempt == 6) break
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (!prepared) {
                // The response may have been lost after the server set its
                // shutdown latch. Since no kill will follow, explicitly put
                // the surviving daemon back into its normal request state.
                try {
                    val abort = com.overdrive.app.util.DaemonHttpClient.open(
                        "/api/surveillance/abort-restart", "POST", 2000, 2000)
                    abort.doOutput = true
                    abort.outputStream.use { it.write(byteArrayOf()) }
                    abort.responseCode
                    abort.disconnect()
                } catch (_: Exception) {
                    // The failure toast below already directs a manual restart.
                }
            }

            // Phase 2: kill + relaunch on the UI thread.
            runOnUiThread {
                if (!activityAlive()) return@runOnUiThread
                if (!prepared) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.toast_camera_settings_restart_failed),
                        Toast.LENGTH_LONG
                    ).show()
                    return@runOnUiThread
                }
                // Reuse shared adbLauncher (avoids per-call leak).
                daemonStartupManager.adbLauncher.killDaemon(object : com.overdrive.app.launcher.AdbDaemonLauncher.LaunchCallback {
                    override fun onLog(message: String) = Unit

                    override fun onLaunched() {
                        runOnUiThread {
                            if (!activityAlive()) return@runOnUiThread
                            // 5 s delay: BYD camera HAL needs ~3-5 s to release
                            // the camera after process death; relaunching too
                            // early triggers event 1002 on the new daemon's open.
                            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                if (!activityAlive()) return@postDelayed
                                // Reinitialization is intentionally idempotent after first
                                // ADB auth. Restart this camera explicitly after HAL release.
                                daemonStartupManager.restartCameraAfterSettingsChange()
                                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                    if (!activityAlive()) return@postDelayed
                                    daemonStartupManager.checkAllDaemonStatuses()
                                }, 5000)
                            }, 5000)
                        }
                    }

                    override fun onError(error: String) {
                        // Kill failed. The daemon is still alive AND its
                        // shutdownInProgress latch is set (prepare-restart
                        // ran successfully). Without unsticking it, every
                        // future preview returns "Preview unavailable".
                        // Fire-and-forget POST to clear the latch.
                        Thread {
                            try {
                                val conn = com.overdrive.app.util.DaemonHttpClient.open(
                                    "/api/surveillance/abort-restart", "POST", 2000, 2000)
                                conn.doOutput = true
                                conn.outputStream.use { it.write(byteArrayOf()) }
                                conn.responseCode  // force send
                                conn.disconnect()
                            } catch (_: Exception) {
                                // Best-effort. Worst case the user must
                                // manually restart the daemon.
                            }
                        }.start()
                        runOnUiThread {
                            if (!activityAlive()) return@runOnUiThread
                            Toast.makeText(
                                this@MainActivity,
                                getString(R.string.toast_camera_settings_restart_failed),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                })
            }
        }.start()
    }

    private fun buildCameraPreviewPath(candidate: CameraPreviewCandidate): String? {
        // Build the preview URL with strict shape matching. A malformed
        // candidate (e.g. kind=direct without cameraId, kind=panoramicSlice
        // without slice) used to silently fall through to "panoramic
        // front", which would render the front camera under whatever role
        // the user was actually mapping — misleading. Now we return null
        // and the caller treats it as "Preview unavailable".
        return when {
            candidate.kind.equals("direct", ignoreCase = true) -> {
                if (candidate.cameraId == null) null
                else "/api/surveillance/camera-preview?kind=direct" +
                    "&cameraId=${candidate.cameraId}" +
                    "&width=${candidate.width}&height=${candidate.height}"
            }
            candidate.kind.equals("panoramicSlice", ignoreCase = true) -> {
                if (candidate.slice.isNullOrEmpty()) null
                else "/api/surveillance/camera-preview?kind=panoramicSlice" +
                    "&slice=${candidate.slice}" +
                    "&width=${candidate.width}&height=${candidate.height}"
            }
            candidate.kind.equals("panoramic", ignoreCase = true)
                    || candidate.kind.equals("panoramicVirtual", ignoreCase = true) -> {
                if (candidate.view.isNullOrEmpty()) null
                else "/api/surveillance/camera-preview?kind=panoramic" +
                    "&view=${candidate.view}"
            }
            else -> null
        }
    }

    // ==================== Battery Health (SOH) Dialog ====================

    /**
     * Shows a styled dialog with SOH status details and a reset button.
     * The headline value always comes from the daemon's canonical OEM-first resolver.
     * The properties file contains only estimator internals and must not be displayed.
     */
    private fun showBatteryHealthDialog() {
        actionIoExecutor.execute {
            var sohPercent = "--"
            var source = "--"
            var method = "--"
            var nominalKwh = "--"
            var samples = "--"
            var lastUpdated = "--"
            var hasEstimate = false
            var sohValue = 0.0

            // Vehicle section state. Populated from /api/performance/soh status JSON.
            // Non-SOH estimator metadata can still fall back to the properties file.
            var modelId: String? = null
            var nominalKwhValue = 0.0
            var nominalSourceVal = "unset"
            var estimatedKwhValue = 0.0
            var calibrationSoh = 0.0
            var calibrationTs = 0L
            // Frame anchor state (PHEV-only, hidden on BEV).
            var framePeakKwh = -1.0
            var frameSamples = 0
            var frameRequiredSamples = 3
            var frameMismatch = false

            try {
                val sohFile = java.io.File(com.overdrive.app.util.ScratchRoot.path("abrp_soh_estimate.properties"))
                if (sohFile.exists()) {
                    val props = java.util.Properties()
                    java.io.FileInputStream(sohFile).use { props.load(it) }

                    // Shape B: live formula + calibration anchor (separate, not blended).
                    val cal = props.getProperty("calibration_soh")?.toDoubleOrNull()
                    samples = if (cal != null && cal > 0) getString(R.string.soh_dialog_samples_calibration, cal) else "—"

                    val nominal = props.getProperty("nominal_capacity_kwh")?.toDoubleOrNull()
                    if (nominal != null && nominal > 0) {
                        nominalKwh = String.format("%.1f kWh", nominal)
                        nominalKwhValue = nominal
                    }

                    val ts = props.getProperty("last_updated")?.toLongOrNull()
                    if (ts != null && ts > 0) {
                        lastUpdated = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                            .format(java.util.Date(ts))
                    }

                    nominalSourceVal = props.getProperty("nominal_source") ?: "unset"
                }
            } catch (e: Exception) {
                android.util.Log.w("MainActivity", "SOH file read failed: ${e.message}")
            }

            // Fetch the canonical SOH plus model/capacity diagnostics. A daemon outage
            // leaves the headline unavailable rather than exposing the moving raw estimate.
            try {
                val conn = com.overdrive.app.util.DaemonHttpClient.open(
                    "/api/performance/soh", "GET", 2000, 3000)
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = org.json.JSONObject(body)
                    val canonicalSoh = json.optDouble("displaySoh", -1.0)
                    val canonicalSource = json.optString("displaySource", "unavailable")
                    if (canonicalSoh > 0.0 && canonicalSoh <= 100.0 &&
                        canonicalSource != "unavailable") {
                        sohValue = canonicalSoh
                        sohPercent = String.format("%.1f%%", canonicalSoh)
                        hasEstimate = true
                        source = when (canonicalSource) {
                            "oem" -> getString(R.string.soh_dialog_display_source_oem)
                            "frame_anchor" -> getString(R.string.soh_dialog_display_source_frame_anchor)
                            "calibration" -> getString(R.string.soh_dialog_display_source_calibration)
                            "live" -> getString(R.string.soh_dialog_display_source_live)
                            else -> canonicalSource
                        }
                        method = getString(if (canonicalSource == "oem") R.string.soh_dialog_method_vehicle
                            else R.string.soh_dialog_method_estimated)
                        lastUpdated = java.text.SimpleDateFormat(
                            "yyyy-MM-dd HH:mm", java.util.Locale.getDefault()
                        ).format(java.util.Date())
                    }
                    if (!json.isNull("modelId")) {
                        modelId = json.optString("modelId", "").ifEmpty { null }
                    }
                    nominalKwhValue = json.optDouble("nominalCapacityKwh", nominalKwhValue)
                    if (nominalKwhValue > 0.0) {
                        nominalKwh = String.format("%.1f kWh", nominalKwhValue)
                    }
                    nominalSourceVal = json.optString("nominalSource", nominalSourceVal)
                    val est = json.optDouble("estimatedCapacityKwh", -1.0)
                    if (est > 0) estimatedKwhValue = est
                    val calObj = json.optJSONObject("calibration")
                    if (calObj != null) {
                        calibrationSoh = calObj.optDouble("soh", -1.0)
                        calibrationTs = calObj.optLong("timestampMs", 0L)
                    }
                    val frameObj = json.optJSONObject("frameAnchor")
                    if (frameObj != null) {
                        framePeakKwh = frameObj.optDouble("peakKwh", -1.0)
                        frameSamples = frameObj.optInt("samples", 0)
                        frameRequiredSamples = frameObj.optInt("requiredSamples", 3)
                        frameMismatch = frameObj.optBoolean("mismatch", false)
                    }
                }
                conn.disconnect()
            } catch (_: Throwable) { /* keep non-SOH metadata fallbacks only */ }

            val finalSoh = sohPercent
            val finalSohValue = sohValue
            val finalSource = source
            val finalMethod = method
            val finalNominal = nominalKwh
            val finalSamples = samples
            val finalLastUpdated = lastUpdated
            val finalHasEstimate = hasEstimate
            val finalModelId = modelId
            val finalNominalKwh = nominalKwhValue
            val finalNominalSource = nominalSourceVal
            val finalEstimatedKwh = estimatedKwhValue
            val finalCalSoh = calibrationSoh
            val finalCalTs = calibrationTs
            val finalFramePeakKwh = framePeakKwh
            val finalFrameSamples = frameSamples
            val finalFrameRequiredSamples = frameRequiredSamples
            val finalFrameMismatch = frameMismatch

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val dialogView = layoutInflater.inflate(R.layout.dialog_battery_health, null)

                // Populate fields
                dialogView.findViewById<TextView>(R.id.tvSohPercent).text = finalSoh
                dialogView.findViewById<TextView>(R.id.tvSohSource).text = finalSource
                dialogView.findViewById<TextView>(R.id.tvSohMethod).text = finalMethod
                dialogView.findViewById<TextView>(R.id.tvSohCapacity).text = finalNominal
                dialogView.findViewById<TextView>(R.id.tvSohSamples).text = finalSamples
                dialogView.findViewById<TextView>(R.id.tvSohLastUpdated).text = finalLastUpdated

                // Vehicle section
                dialogView.findViewById<TextView>(R.id.tvSohModel).text =
                    if (finalModelId != null) modelDisplayName(finalModelId)
                    else getString(R.string.soh_dialog_model_not_selected)

                val packCapView = dialogView.findViewById<TextView>(R.id.tvSohPackCapacity)
                val packBadgeView = dialogView.findViewById<TextView>(R.id.tvSohPackCapacityBadge)
                if (finalNominalKwh > 0) {
                    packCapView.text = String.format("%.1f kWh", finalNominalKwh)
                    val badgeText = when (finalNominalSource) {
                        "user" -> getString(R.string.soh_dialog_source_user)
                        "auto" -> getString(R.string.soh_dialog_source_auto)
                        "user_model" -> getString(R.string.soh_dialog_source_model)
                        "user_model_variant" -> getString(R.string.soh_dialog_source_car)
                        else -> null
                    }
                    if (badgeText != null) {
                        packBadgeView.text = "(" + badgeText + ")"
                        packBadgeView.visibility = View.VISIBLE
                    } else {
                        packBadgeView.visibility = View.GONE
                    }
                } else {
                    packCapView.text = getString(R.string.soh_dialog_capacity_not_detected)
                    packBadgeView.visibility = View.GONE
                }

                val rowEst = dialogView.findViewById<View>(R.id.rowSohEstimatedCapacity)
                if (finalEstimatedKwh > 0) {
                    dialogView.findViewById<TextView>(R.id.tvSohEstimatedCapacity).text =
                        String.format("%.1f kWh", finalEstimatedKwh)
                    rowEst.visibility = View.VISIBLE
                } else {
                    rowEst.visibility = View.GONE
                }

                val rowCal = dialogView.findViewById<View>(R.id.rowSohCalibrationAnchor)
                if (finalCalSoh > 0 && finalCalTs > 0) {
                    val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
                        .format(java.util.Date(finalCalTs))
                    dialogView.findViewById<TextView>(R.id.tvSohCalibrationAnchor).text =
                        getString(R.string.soh_dialog_calibration_format, finalCalSoh, date)
                    rowCal.visibility = View.VISIBLE
                } else {
                    rowCal.visibility = View.GONE
                }

                // Frame anchor row: shown on PHEV once any peak observation
                // exists. Pending vs stable wording driven by samples<required.
                val rowFrame = dialogView.findViewById<View>(R.id.rowSohFrameAnchor)
                if (finalFramePeakKwh > 0) {
                    val pending = finalFrameSamples < finalFrameRequiredSamples
                    dialogView.findViewById<TextView>(R.id.tvSohFrameAnchor).text =
                        if (pending) getString(R.string.soh_dialog_frame_anchor_pending_format,
                            finalFramePeakKwh, finalFrameSamples, finalFrameRequiredSamples)
                        else getString(R.string.soh_dialog_frame_anchor_format,
                            finalFramePeakKwh, finalFrameSamples, finalFrameRequiredSamples)
                    rowFrame.visibility = View.VISIBLE
                } else {
                    rowFrame.visibility = View.GONE
                }

                // Frame mismatch warning card — only when the anchor has
                // stabilized AND the ratio is < 0.85. Daemon sets the boolean.
                val cardMismatch = dialogView.findViewById<View>(R.id.cardSohFrameMismatch)
                if (finalFrameMismatch && finalFramePeakKwh > 0 && finalNominalKwh > 0) {
                    dialogView.findViewById<TextView>(R.id.tvSohFrameMismatch).text =
                        getString(R.string.soh_dialog_frame_mismatch_format,
                            finalFramePeakKwh, finalNominalKwh)
                    cardMismatch.visibility = View.VISIBLE
                } else {
                    cardMismatch.visibility = View.GONE
                }

                // Status text
                val statusView = dialogView.findViewById<TextView>(R.id.tvSohStatus)
                if (finalHasEstimate) {
                    statusView.text = getString(R.string.soh_estimation_active)
                    statusView.setTextColor(resources.getColor(R.color.brand_primary, null))
                } else {
                    statusView.text = getString(R.string.soh_no_estimate_yet)
                    statusView.setTextColor(resources.getColor(R.color.text_muted, null))
                }

                // SOH percent color based on health
                val sohView = dialogView.findViewById<TextView>(R.id.tvSohPercent)
                if (finalHasEstimate) {
                    val sohVal = finalSohValue
                    val colorRes = when {
                        sohVal >= 85 -> R.color.brand_primary   // Good
                        sohVal >= 70 -> R.color.status_starting // Moderate
                        else -> R.color.status_error            // Degraded
                    }
                    sohView.setTextColor(resources.getColor(colorRes, null))
                }

                val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this, R.style.Theme_Overdrive_M3_Dialog)
                    .setView(dialogView)
                    .setPositiveButton(getString(R.string.dialog_close), null)
                    .create()

                // Wire up reset button
                dialogView.findViewById<TextView>(R.id.btnResetSoh).setOnClickListener {
                    dialog.dismiss()
                    confirmSohReset()
                }

                // One-tap "Use observed value" — POSTs the observed peak as
                // the new user nominal so the headline SOH updates without
                // the user navigating back to the input UI. Disable the
                // button while in flight to avoid double-submits, then close
                // the dialog so the next open shows the recomputed state.
                if (finalFrameMismatch && finalFramePeakKwh > 0) {
                    val btn = dialogView.findViewById<com.google.android.material.button.MaterialButton>(
                        R.id.btnSohUseObservedValue)
                    btn.setOnClickListener {
                        btn.isEnabled = false
                        btn.text = getString(R.string.soh_dialog_use_observed_value_pending)
                        applyObservedNominal(finalFramePeakKwh) { dialog.dismiss() }
                    }
                }

                dialog.show()
            }
        }
    }

    /**
     * POSTs the peak-anchor kWh value as the new user nominal so the SOH
     * headline reflects the BMS's full-charge frame. The daemon does the
     * floor / range validation; we just surface success/failure to a toast
     * and dismiss the dialog so a re-open paints the corrected numbers.
     */
    private fun applyObservedNominal(observedKwh: Double, onComplete: () -> Unit) {
        actionIoExecutor.execute {
            var ok = false
            var errMsg: String? = null
            try {
                val conn = com.overdrive.app.util.DaemonHttpClient.open(
                    "/api/performance/soh/nominal", "POST", 3000, 5000)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                // Round to 1 decimal so the persisted value matches the UI's
                // own precision; the API accepts arbitrary doubles but the
                // user-visible suggestion is one decimal. Locale.ROOT keeps a
                // '.' decimal: a comma locale would send invalid JSON (72,5).
                val payload = "{\"nominalKwh\":${String.format(java.util.Locale.ROOT, "%.1f", observedKwh)}}"
                conn.outputStream.use { it.write(payload.toByteArray()) }
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = org.json.JSONObject(body)
                    ok = json.optBoolean("success", true)
                    if (!ok) errMsg = json.optString("error", "")
                } else {
                    errMsg = "HTTP ${conn.responseCode}"
                }
                conn.disconnect()
            } catch (e: Throwable) {
                android.util.Log.w("MainActivity", "SOH nominal POST failed: ${e.message}")
                errMsg = getString(R.string.errors_network)
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (ok) {
                    Toast.makeText(this,
                        getString(R.string.toast_soh_observed_value_saved, observedKwh),
                        Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this,
                        getString(R.string.toast_soh_observed_value_failed, errMsg ?: ""),
                        Toast.LENGTH_LONG).show()
                }
                onComplete()
            }
        }
    }

    private fun modelDisplayName(modelId: String?): String {
        return when (modelId?.lowercase()) {
            null -> "—"
            "seal" -> "BYD Seal"
            "atto3", "atto-3" -> "BYD Atto 3"
            "atto3evo", "atto3-evo", "atto-3-evo" -> "BYD Atto 3 Evo"
            "atto2", "atto-2" -> "BYD Atto 2"
            "atto2-dmi-7-8" -> "BYD ATTO 2 DM-i Active"
            "atto2-dmi-18" -> "BYD ATTO 2 DM-i Boost"
            "atto1", "atto-1" -> "BYD Atto 1"
            "han" -> "BYD Han"
            "tang" -> "BYD Tang"
            "song" -> "BYD Song"
            "qin" -> "BYD Qin"
            "dolphin" -> "BYD Dolphin"
            "seagull" -> getString(R.string.vehicle_model_seagull)
            "sealion6" -> "BYD Sealion 6"
            "sealion7" -> "BYD Sealion 7"
            "shark" -> "BYD Shark"
            "sealu", "seal-u" -> "BYD Seal U"
            "seal6ev", "seal6-ev", "seal-6-ev" -> "BYD Seal 6 EV / Qin L EV"
            "qinldmi", "qin-l-dmi" -> "BYD Qin L DM-i"
            "songplusev", "song-plus-ev" -> "BYD Song Plus EV"
            "destroyer", "destroyer05", "king", "kinggs", "king-gs" ->
                "BYD King GS / Destroyer 05"
            else -> modelId.replaceFirstChar { it.uppercase() }
        }
    }
    
    /**
     * Confirmation dialog before resetting SOH estimation.
     */
    private fun confirmSohReset() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this, R.style.Theme_Overdrive_M3_Dialog)
            .setIcon(R.drawable.ic_warning)
            .setTitle(getString(R.string.dialog_reset_soh_title))
            .setMessage(getString(R.string.dialog_reset_soh_message))
            .setPositiveButton(getString(R.string.dialog_reset)) { _, _ ->
                performSohReset()
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .show()
    }
    
    /**
     * Ask the daemon to reset the SOH estimate. The daemon owns the estimate file and its
     * durability, so only its reply decides the toast: it answers HTTP 200 for its own failures
     * too, and a slow reset is not a failure until the read timeout.
     */
    private fun performSohReset() {
        actionIoExecutor.execute {
            var connected = false
            var daemonUnreachable = false
            var slowReply = false
            val failure: String? = try {
                val conn = com.overdrive.app.util.DaemonHttpClient.open(
                    "/api/performance/soh/reset", "POST", 5000, 15000)
                try {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.connect()
                    connected = true
                    conn.outputStream.use { it.write("{}".toByteArray()) }
                    val code = conn.responseCode
                    val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader()?.use { it.readText() }
                    DaemonActionReply.failureReason(code, body)
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                android.util.Log.w("MainActivity", "SOH reset failed: ${e.message}")
                // Unreachable only if the connection never opened: a slow reset can still be running.
                daemonUnreachable = !connected && e is java.io.IOException
                slowReply = connected && e is java.net.SocketTimeoutException
                // The exception text stays in the log; the toast shows catalog text.
                getString(R.string.error_unknown)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    failure == null -> Toast.makeText(this,
                        getString(R.string.toast_soh_reset_success), Toast.LENGTH_LONG).show()
                    daemonUnreachable -> Toast.makeText(this,
                        getString(R.string.toast_soh_reset_failed_daemon_unreachable),
                        Toast.LENGTH_LONG).show()
                    slowReply -> Toast.makeText(this,
                        getString(R.string.toast_soh_reset_slow_reply), Toast.LENGTH_LONG).show()
                    else -> Toast.makeText(this,
                        getString(R.string.toast_soh_reset_failed_with_message, failure),
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ==================== Reset Data Dialog ====================

    /** Map drawer menu category id → API category name (must match server). */
    private val resetCategoryMapping = listOf(
        R.id.cbResetTrips to "trips",
        R.id.cbResetSocHistory to "socHistory",
        R.id.cbResetSoh to "soh",
        R.id.cbResetAbrpToken to "abrpToken",
        R.id.cbResetBydCloud to "bydCloud",
        R.id.cbResetMediaRecordings to "mediaRecordings",
        R.id.cbResetMediaSurveillance to "mediaSurveillance",
        R.id.cbResetMediaProximity to "mediaProximity",
        R.id.cbResetMediaTrips to "mediaTrips"
    )

    private fun showResetDataDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_reset_data, null)

        val checkboxes: List<Pair<com.google.android.material.checkbox.MaterialCheckBox, String>> =
            resetCategoryMapping.map { (id, cat) ->
                dialogView.findViewById<com.google.android.material.checkbox.MaterialCheckBox>(id) to cat
            }

        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this, R.style.Theme_Overdrive_M3_Dialog)
            .setView(dialogView)
            .setPositiveButton(getString(R.string.dialog_reset_selected), null)  // Wired below to allow keep-open on validate
            .setNegativeButton(getString(R.string.action_cancel), null)
            .create()

        // Quick toggles
        dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnResetSelectAll)
            .setOnClickListener {
                checkboxes.forEach { it.first.isChecked = true }
            }
        dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnResetClearAll)
            .setOnClickListener {
                checkboxes.forEach { it.first.isChecked = false }
            }

        dialog.setOnShowListener {
            val ok = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            ok.setTextColor(resources.getColor(R.color.status_error, null))
            ok.setOnClickListener {
                val selected = checkboxes.filter { it.first.isChecked }.map { it.second }
                if (selected.isEmpty()) {
                    Toast.makeText(this, getString(R.string.toast_select_at_least_one_category), Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                dialog.dismiss()
                confirmAndPerformReset(selected)
            }
        }

        dialog.show()
    }

    private fun confirmAndPerformReset(categories: List<String>) {
        val labels = mapOf(
            "trips" to getString(R.string.reset_label_trips),
            "socHistory" to getString(R.string.reset_label_soc_history),
            "soh" to getString(R.string.reset_label_soh),
            "abrpToken" to getString(R.string.reset_label_abrp_token),
            "bydCloud" to getString(R.string.reset_label_byd_cloud),
            "mediaRecordings" to getString(R.string.reset_label_recordings),
            "mediaSurveillance" to getString(R.string.reset_label_sentry_events),
            "mediaProximity" to getString(R.string.reset_label_proximity),
            "mediaTrips" to getString(R.string.reset_label_trip_files)
        )
        val list = categories.joinToString("\n") { "• " + (labels[it] ?: it) }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this, R.style.Theme_Overdrive_M3_Dialog)
            .setIcon(R.drawable.ic_warning)
            .setTitle(getString(R.string.dialog_reset_following_title))
            .setMessage(getString(R.string.dialog_reset_following_message, list))
            .setPositiveButton(getString(R.string.dialog_reset)) { _, _ -> performReset(categories, labels) }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .show()
    }

    private fun performReset(
        categories: List<String>,
        labels: Map<String, String>
    ) {
        actionIoExecutor.execute {
            try {
                val payload = org.json.JSONObject().apply {
                    put("categories", org.json.JSONArray(categories))
                }
                val conn = com.overdrive.app.util.DaemonHttpClient.open(
                    "/api/performance/reset", "POST", 5000, 15000)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(payload.toString().toByteArray()) }

                val code = conn.responseCode
                val body = if (code in 200..299) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } else {
                    conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                }
                conn.disconnect()

                val data = try { org.json.JSONObject(body) } catch (e: Exception) { null }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (data != null && code in 200..299 && data.optBoolean("success", false)) {
                        val results = data.optJSONObject("results")
                        val lines = StringBuilder()
                        var anyFailed = false
                        for (cat in categories) {
                            val r = results?.optJSONObject(cat)
                            val label = labels[cat] ?: cat
                            if (r != null && r.optBoolean("success", false)) {
                                val detail = when {
                                    r.has("rowsDeleted") -> r.optLong("rowsDeleted").let {
                                        " " + resources.getQuantityString(R.plurals.reset_result_rows, it.toInt(), it)
                                    }
                                    r.has("filesDeleted") -> r.optLong("filesDeleted").let {
                                        " " + resources.getQuantityString(R.plurals.reset_result_files, it.toInt(), it)
                                    }
                                    else -> ""
                                }
                                lines.append("• ").append(label).append(detail).append("\n")
                            } else {
                                anyFailed = true
                                val err = r?.let { DaemonActionReply.errorText(it) }
                                    ?: getString(R.string.reset_category_failed)
                                lines.append("• ").append(label).append(" — ").append(err).append("\n")
                            }
                        }
                        // A failed category must not read as a completed reset.
                        com.google.android.material.dialog.MaterialAlertDialogBuilder(this, R.style.Theme_Overdrive_M3_Dialog)
                            .setIcon(if (anyFailed) R.drawable.ic_warning else R.drawable.ic_check_circle)
                            .setTitle(getString(if (anyFailed) R.string.dialog_reset_partial_title
                                else R.string.dialog_reset_complete_title))
                            .setMessage(lines.toString().trim())
                            .setPositiveButton(getString(R.string.dialog_ok), null)
                            .show()
                    } else {
                        val err = DaemonActionReply.failureReason(code, body) ?: "HTTP $code"
                        Toast.makeText(this, getString(R.string.toast_reset_failed_with_error, err), Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("MainActivity", "Data reset failed: ${e.message}")
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, getString(R.string.toast_reset_failed_with_error,
                        getString(R.string.error_unknown)), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ==================== Traffic Monitor Management ====================

    /** Track current traffic monitor state to show correct button */
    private var trafficMonitorEnabled: Boolean? = null
    private var trafficMonitorCheckingDialog: androidx.appcompat.app.AlertDialog? = null

    /**
     * Check if BYD Traffic Monitor app is currently enabled or disabled.
     * Updates the drawer menu item title accordingly.
     *
     * Uses ADB shell — if ADB isn't connected yet, shows a "checking" state
     * and retries automatically when the drawer is opened.
     */
    private fun checkTrafficMonitorStatus(onChecked: ((Boolean?) -> Unit)? = null) {
        // Show loading state while we check
        updateTrafficMonitorMenuItemText(getString(R.string.traffic_monitor_loading))
        
        // Reuse shared adbLauncher (avoids per-call leak). The pm verbs and the
        // probe parsing live in TrafficMonitorPolicy so this UI read and the
        // daemon's boot reconcile can never disagree about what "disabled" means.
        daemonStartupManager.adbLauncher.executeShellCommand(
            TrafficMonitorPolicy.stateProbeCommand(),
            object : AdbDaemonLauncher.LaunchCallback {
                override fun onLog(message: String) {
                    val enabled = when (TrafficMonitorPolicy.probeState(message)) {
                        TrafficMonitorPolicy.STATE_ENABLED -> true
                        TrafficMonitorPolicy.STATE_DISABLED -> false
                        else -> null
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        trafficMonitorEnabled = enabled
                        if (enabled != null) updateTrafficMonitorMenuItem(enabled)
                        else updateTrafficMonitorMenuItemText(getString(R.string.traffic_monitor_tap_to_check))
                        onChecked?.invoke(enabled)
                    }
                }
                // executeShellCommand always delivers onLog first; the probe output is the only state source.
                override fun onLaunched() {}
                override fun onError(error: String) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        trafficMonitorEnabled = null
                        updateTrafficMonitorMenuItemText(getString(R.string.traffic_monitor_tap_to_check))
                        onChecked?.invoke(null)
                    }
                }
            }
        )
    }
    
    /**
     * Drawer-era helpers — kept as no-ops because checkTrafficMonitorStatus()
     * still calls them, and we want behavior parity (the status check still
     * runs; it just doesn't have a drawer menu item to retitle anymore).
     * Settings → Diagnostics shows the traffic monitor in dialog form.
     */
    private fun updateTrafficMonitorMenuItem(enabled: Boolean) { /* no-op in rail shell */ }
    private fun updateTrafficMonitorMenuItemText(text: String) { /* no-op in rail shell */ }
    
    /**
     * Handle traffic monitor menu item click.
     * Shows an informational dialog explaining what the traffic monitor is,
     * why disabling it is recommended, and lets the user take action.
     */
    private fun onTrafficMonitorClicked(currentlyEnabled: Boolean?) {
        if (currentlyEnabled == null) {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this, R.style.Theme_Overdrive_M3_Dialog)
                .setIcon(R.drawable.ic_warning)
                .setTitle(getString(R.string.dialog_traffic_cannot_check_title))
                .setMessage(getString(R.string.dialog_traffic_cannot_check_message))
                .setPositiveButton(getString(R.string.dialog_ok), null)
                .show()
            return
        }

        if (currentlyEnabled) {
            // Currently enabled — offer to disable with full explanation
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this, R.style.Theme_Overdrive_M3_Dialog)
                .setIcon(R.drawable.ic_traffic_monitor)
                .setTitle(getString(R.string.dialog_traffic_disable_title))
                .setMessage(getString(R.string.dialog_traffic_disable_message))
                .setPositiveButton(getString(R.string.dialog_disable)) { _, _ ->
                    setTrafficMonitorEnabled(false)
                }
                .setNegativeButton(getString(R.string.dialog_keep_enabled), null)
                .show()
        } else {
            // Currently disabled — offer to re-enable
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this, R.style.Theme_Overdrive_M3_Dialog)
                .setIcon(R.drawable.ic_traffic_monitor)
                .setTitle(getString(R.string.dialog_traffic_enable_title))
                .setMessage(getString(R.string.dialog_traffic_enable_message))
                .setPositiveButton(getString(R.string.dialog_keep_disabled), null)
                .setNegativeButton(getString(R.string.dialog_enable)) { _, _ ->
                    setTrafficMonitorEnabled(true)
                }
                .show()
        }
    }
    
    /**
     * Enable or disable the BYD Traffic Monitor package via ADB shell, then persist
     * the choice so it survives a firmware OTA.
     *
     * The pm state alone is not durable: an OTA re-scans com.byd.trafficmonitor and
     * resurrects it, which is why users had to re-disable it after every update.
     * The persisted flag is what CameraDaemon re-applies on boot. It is written only
     * after the shell payload's own probe confirms the transition actually landed —
     * a marker for a state we never reached would make the daemon fight the user.
     */
    private fun setTrafficMonitorEnabled(enable: Boolean) {

        try {
            packageManager.getPackageInfo(TrafficMonitorPolicy.PACKAGE, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            android.util.Log.w("TrafficMonitor", "${TrafficMonitorPolicy.PACKAGE} not installed on this firmware — ignoring toggle.")
            return
        }

        val wantDisabled = !enable
        val action = if (enable) "Enabling" else "Disabling"
        Toast.makeText(this, getString(if (enable) R.string.toast_traffic_monitor_enabling else R.string.toast_traffic_monitor_disabling), Toast.LENGTH_SHORT).show()

        // Mutate + verify in one ADB roundtrip; the trailing probe is what we trust.
        var shellOutput = ""

        // Reuse shared adbLauncher (avoids per-call leak).
        daemonStartupManager.adbLauncher.executeShellCommand(
            TrafficMonitorPolicy.applyThenProbeCommand(wantDisabled),
            object : AdbDaemonLauncher.LaunchCallback {
            override fun onLog(message: String) {
                shellOutput = message
                android.util.Log.i("TrafficMonitor", "$action result: $message")
            }

            override fun onLaunched() {
                val verified = TrafficMonitorPolicy.stateAfterApply(shellOutput)
                if (TrafficMonitorPolicy.isChangeBlocked(shellOutput)) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        trafficMonitorEnabled = when (verified) {
                            TrafficMonitorPolicy.STATE_ENABLED -> true
                            TrafficMonitorPolicy.STATE_DISABLED -> false
                            else -> null
                        }
                        trafficMonitorEnabled?.let { updateTrafficMonitorMenuItem(it) }
                        com.google.android.material.dialog.MaterialAlertDialogBuilder(this@MainActivity, R.style.Theme_Overdrive_M3_Dialog)
                            .setIcon(R.drawable.ic_warning)
                            .setTitle(getString(R.string.dialog_traffic_blocked_title))
                            .setMessage(getString(R.string.dialog_traffic_blocked_message))
                            .setPositiveButton(getString(R.string.dialog_ok), null)
                            .show()
                    }
                    return
                }
                val expected = if (wantDisabled) TrafficMonitorPolicy.STATE_DISABLED
                               else TrafficMonitorPolicy.STATE_ENABLED
                if (verified != expected) {
                    // pm returned but the package did not move — report the real
                    // state instead of a green checkmark over an unchanged system.
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        // null == "unknown, tap to re-check" — don't render an
                        // unparseable probe as a confident "disabled".
                        trafficMonitorEnabled = when (verified) {
                            TrafficMonitorPolicy.STATE_ENABLED -> true
                            TrafficMonitorPolicy.STATE_DISABLED -> false
                            else -> null
                        }
                        trafficMonitorEnabled?.let { updateTrafficMonitorMenuItem(it) }
                        Toast.makeText(this@MainActivity,
                            getString(when (verified) {
                                TrafficMonitorPolicy.STATE_ENABLED -> R.string.toast_traffic_monitor_still_enabled
                                TrafficMonitorPolicy.STATE_DISABLED -> R.string.toast_traffic_monitor_still_disabled
                                else -> R.string.toast_traffic_monitor_state_unknown
                            }),
                            Toast.LENGTH_LONG).show()
                    }
                    return
                }

                // Off the UI thread: the config write blocks on daemon IPC plus a
                // full JSON rewrite.
                Thread {
                    val persisted = TrafficMonitorPolicy.setDisableRequested(wantDisabled)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        trafficMonitorEnabled = enable
                        updateTrafficMonitorMenuItem(enable)

                        if (!persisted) {
                            // Live now, but nothing will re-apply it after an OTA.
                            Toast.makeText(this@MainActivity,
                                getString(R.string.toast_traffic_monitor_persist_failed),
                                Toast.LENGTH_LONG).show()
                        }

                        // Show reboot reminder
                        com.google.android.material.dialog.MaterialAlertDialogBuilder(this@MainActivity, R.style.Theme_Overdrive_M3_Dialog)
                            .setIcon(R.drawable.ic_check_circle)
                            .setTitle(getString(if (enable) R.string.dialog_traffic_status_enabled else R.string.dialog_traffic_status_disabled))
                            .setMessage(getString(R.string.dialog_traffic_reboot_message))
                            .setPositiveButton(getString(R.string.dialog_ok), null)
                            .show()
                    }
                }.start()
            }

            override fun onError(error: String) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this@MainActivity, getString(R.string.toast_failed_with_message_x, error), Toast.LENGTH_LONG).show()
                }
            }
        })
    }
    
    // ==================== Recreate crossfade ====================

    /** Copies the outgoing window so the recreated instance can fade it out over the new theme. */
    private fun captureThemeSnapshot() {
        pendingThemeSnapshot?.bitmap?.recycle()
        pendingThemeSnapshot = null
        if (!ValueAnimator.areAnimatorsEnabled()) return
        if (com.overdrive.app.config.UnifiedConfigManager.isScreenshotPrivacyModeEnabled()) return
        // A new window size would misalign the snapshot.
        val geometry = ActivityInfo.CONFIG_ORIENTATION or ActivityInfo.CONFIG_SCREEN_SIZE or
            ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or ActivityInfo.CONFIG_SCREEN_LAYOUT
        if (changingConfigurations and geometry != 0) return
        val decor = window?.peekDecorView() ?: return
        if (!decor.isAttachedToWindow || decor.width <= 0 || decor.height <= 0) return
        val bitmap = try {
            Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            return
        }
        val done = java.util.concurrent.CountDownLatch(1)
        val copied = java.util.concurrent.atomic.AtomicBoolean(false)
        // The result is posted to this thread; the main thread blocks on the latch meanwhile.
        val thread = HandlerThread("ThemeSnapshot").apply { start() }
        try {
            PixelCopy.request(window, bitmap, { result ->
                copied.set(result == PixelCopy.SUCCESS)
                done.countDown()
            }, android.os.Handler(thread.looper))
            done.await(THEME_SNAPSHOT_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        } finally {
            thread.quitSafely()
        }
        if (copied.get()) {
            pendingThemeSnapshot = ThemeSnapshot(bitmap, SystemClock.uptimeMillis(), taskId)
        } else if (done.count == 0L) {
            // A copy that timed out may still write into the bitmap; leave that one to the GC.
            bitmap.recycle()
        }
    }

    /** Lays the previous instance's snapshot over the window and fades it out. */
    private fun showThemeSnapshot() {
        val snapshot = pendingThemeSnapshot ?: return
        pendingThemeSnapshot = null
        val decor = window.decorView as? ViewGroup
        val fresh = snapshot.taskId == taskId &&
            SystemClock.uptimeMillis() - snapshot.takenAtMs <= THEME_SNAPSHOT_MAX_AGE_MS
        if (!fresh || decor == null || !ValueAnimator.areAnimatorsEnabled()) {
            snapshot.bitmap.recycle()
            return
        }
        val cover = ImageView(this).apply {
            setImageBitmap(snapshot.bitmap)
            scaleType = ImageView.ScaleType.FIT_XY
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        themeSnapshotView = cover
        decor.addView(
            cover,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        cover.doOnPreDraw {
            if (cover.width != snapshot.bitmap.width || cover.height != snapshot.bitmap.height) {
                removeThemeSnapshot()
            } else {
                cover.animate()
                    .alpha(0f)
                    .setDuration(resources.getInteger(R.integer.od_motion_theme_fade).toLong())
                    .setInterpolator(PathInterpolator(0.4f, 0f, 0.2f, 1f))
                    .withEndAction { removeThemeSnapshot() }
                    .start()
            }
        }
    }

    private fun removeThemeSnapshot() {
        val cover = themeSnapshotView ?: return
        themeSnapshotView = null
        cover.animate().cancel()
        (cover.parent as? ViewGroup)?.removeView(cover)
        val bitmap = (cover.drawable as? BitmapDrawable)?.bitmap
        cover.setImageDrawable(null)
        bitmap?.recycle()
    }

    private class ThemeSnapshot(val bitmap: Bitmap, val takenAtMs: Long, val taskId: Int)

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Orientation and screen-size changes recreate this Activity so Android
        // reinflates the correct layout/layout-land hierarchy. Re-assert the
        // rail only for configuration changes the Activity explicitly handles.
        if (::navigationRailScroll.isInitialized) {
            settleRailNow()
        }
        // Keep the onboarding overlay aligned for handled configuration changes.
        onboardingHost?.onConfigChanged()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_RAIL_EXPANDED, railUserExpanded)
        outState.putBoolean(KEY_RAIL_AUTO_OVERRIDE, railAutoCollapseOverridden)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        trafficMonitorCheckingDialog?.dismiss()
        trafficMonitorCheckingDialog = null
        vehicleSetupAssistant?.detach()
        vehicleSetupAssistant = null
        screenshotPrivacyController?.stop()
        screenshotPrivacyController = null
        railSpring?.cancel()
        railSpring = null
        if (::navigationRailScroll.isInitialized) {
            navigationRailScroll.railDragListener = null
        }
        // Without the exit transition the popup window is removed before the activity's.
        remotePopover?.let { popup ->
            popup.exitTransition = null
            popup.dismiss()
        }
        remotePopover = null
        removeThemeSnapshot()
        actionIoExecutor.shutdownNow()
        // Tear down the onboarding overlay + its ACC receiver (mirrors the auth-callback
        // teardown below — any guard cleared only in a callback needs a destroy path).
        onboardingHost?.dismiss()
        onboardingHost = null
        // Cancel any in-flight nav-wait poll so it can't retain the Activity past destroy.
        navPollRunnable?.let { mainHandler.removeCallbacks(it) }
        navPollRunnable = null
        // Remove ADB auth callback
        if (!remoteDevSession) com.overdrive.app.launcher.AdbShellExecutor.setAuthCallback(null)
        // Cancel the periodic update check so the Runnable doesn't leak the
        // activity reference after recreate.
        updateCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        updateCheckRunnable = null
        // Stop the install-progress poll loop (Hide normally clears it, but a
        // destroy mid-install would otherwise leave the reposting Runnable
        // holding this activity until the next tick no-ops on isDestroyed).
        updatePollRunnable?.let { mainHandler.removeCallbacks(it) }
        updatePollRunnable = null
        // Invalidate daemon probes / release callbacks already in flight.
        manualUpdateCheckGeneration.incrementAndGet()
        updateProgressHandle?.dismiss()
        updateProgressHandle = null
        // Cancel any in-flight post-update watchdog. Without this the
        // Handler.postDelayed lambda holds a reference to this@MainActivity
        // for up to 30 seconds, leaking the activity if the user backs out
        // mid-update. The watchdog itself also short-circuits on
        // isFinishing/isDestroyed but we cancel here for cleanliness.
        synchronized (daemonStartupCoordinator) {
            daemonStartupCoordinator.pendingWatchdog?.let {
                daemonStartupCoordinator.watchdogHandler?.removeCallbacks(it)
            }
            daemonStartupCoordinator.pendingWatchdog = null
            daemonStartupCoordinator.watchdogHandler = null
        }
        // Stops the manager's timers and health-check thread; a real exit hands supervision to a
        // boot-scoped manager. Not cleanup(): this adbLauncher is shared with other components.
        if (::daemonStartupManager.isInitialized) {
            try { daemonStartupManager.onHostDestroyed(isChangingConfigurations) } catch (t: Throwable) {
                android.util.Log.w("MainActivity", "daemon supervision handoff failed: ${t.message}")
            }
        }
        // Note: We intentionally do NOT call cleanupAll() here
        // Daemons should persist after app closure
        super.onDestroy()
    }

    // ==========================================================
    //  Public shims invoked by SettingsFragment / DiagnosticsFragment
    //  Behaviour identical to the old drawer items — no logic change.
    // ==========================================================

    fun invokeCheckForUpdates() = checkForAppUpdateManual()
    fun invokeResetDataDialog() = showResetDataDialog()
    fun invokeBatteryHealthAction() = showBatteryHealthDialog()
    fun invokeReconfigureCameraAction() = onReconfigureCameraClicked()
    /** Daemon storage (scratch root) opt-in. Needs no daemon: see ScratchRootDialog. */
    fun invokeDaemonStorageAction() = com.overdrive.app.ui.dialog.ScratchRootDialog.show(this)
    fun invokeTrafficMonitorAction() {
        if (trafficMonitorCheckingDialog?.isShowing == true) return
        try {
            packageManager.getPackageInfo(TrafficMonitorPolicy.PACKAGE, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            android.util.Log.w("TrafficMonitor", "${TrafficMonitorPolicy.PACKAGE} not installed on this firmware — ignoring toggle.")
            return
        }
        // The dialog offers an action, so it waits for a fresh probe; a cancelled check never reopens it.
        val checking = com.google.android.material.dialog.MaterialAlertDialogBuilder(this, R.style.Theme_Overdrive_M3_Dialog)
            .setIcon(R.drawable.ic_traffic_monitor)
            .setMessage(getString(R.string.traffic_monitor_loading))
            .setNegativeButton(getString(R.string.action_cancel), null)
            .create()
        trafficMonitorCheckingDialog = checking
        checking.setOnDismissListener {
            if (trafficMonitorCheckingDialog === checking) trafficMonitorCheckingDialog = null
        }
        checking.show()
        checkTrafficMonitorStatus { enabled ->
            if (trafficMonitorCheckingDialog !== checking || !checking.isShowing) return@checkTrafficMonitorStatus
            checking.dismiss()
            onTrafficMonitorClicked(enabled)
        }
    }

    // ===================== Onboarding bridge =====================
    // Thin public entry points the onboarding coaches call. They reuse the EXISTING
    // dialogs/handlers — onboarding never reimplements vehicle/camera logic.

    /** Set by CameraWizardCoach before it opens the camera dialog; consumed on show(). */
    private var pendingCameraOnboardingCoach: com.overdrive.app.onboarding.CameraWizardCoach? = null

    /** Open the real camera-mapping dialog for the onboarding wizard to coach over. */
    fun openCameraMappingForOnboarding(coach: com.overdrive.app.onboarding.CameraWizardCoach) {
        pendingCameraOnboardingCoach = coach
        onReconfigureCameraClicked()
    }

    /** Drop a pending coach (its open-failsafe fired) so a late fetch won't re-attach it. */
    fun clearPendingCameraOnboardingCoach() {
        pendingCameraOnboardingCoach = null
    }

    /**
     * Run the real ~10s daemon restart so a pano-id save actually goes live during the
     * camera wizard (btnSaveManualCameraId alone does not restart). Public wrapper around
     * the private restartCameraDaemonForCameraSettings.
     */
    fun restartCameraDaemonForOnboarding() = restartCameraDaemonForCameraSettings()

    /** Vehicle setup assistant; false when it could not open (already open, finishing). */
    fun startVehicleSetup(
        fromOnboarding: Boolean = false,
        onFinished: ((Boolean) -> Unit)? = null,
    ): Boolean {
        if (isFinishing || isDestroyed) return false
        val assistant = vehicleSetupAssistant
            ?: com.overdrive.app.setup.VehicleSetupAssistant(this).also { vehicleSetupAssistant = it }
        return assistant.start(fromOnboarding, onFinished)
    }

    /**
     * Open the real vehicle capacity/model dialog for the vehicle chapter.
     * Completion waits for the user's save/reset/cancel action so the camera
     * chapter cannot resolve against the old renderer fallback model.
     */
    fun openVehicleProfileForOnboarding(onFinished: () -> Unit): Boolean {
        val nav = supportFragmentManager.findFragmentById(R.id.navHostFragment)
                as? androidx.navigation.fragment.NavHostFragment
        val dash = nav?.childFragmentManager?.primaryNavigationFragment
                as? com.overdrive.app.ui.fragment.DashboardFragment
                ?: return false
        return dash.showVehicleCapacityDialog(onFinished)
    }

    /** Live DashboardFragment root for the orientation tour anchors (null if not current). */
    fun currentDashboardRoot(): android.view.View? {
        val nav = supportFragmentManager.findFragmentById(R.id.navHostFragment)
                as? androidx.navigation.fragment.NavHostFragment
        val dash = nav?.childFragmentManager?.primaryNavigationFragment
                as? com.overdrive.app.ui.fragment.DashboardFragment
        return dash?.view
    }

    /** Setup-guide camera tip: land the user on Diagnostics, where the camera probe lives. */
    fun invokeDiagnosticsScreen() = navigateToRailDestination(R.id.diagnosticsFragment)

    /**
     * A nav-rail ROW view by id (e.g. R.id.railDestMap), for the Expert tour to spotlight
     * entries that aren't nav destinations — notably the Hazard Map row, which launches a
     * separate Activity (destinationId 0) so navigateForOnboarding can't reach it. Rail
     * rows are always laid out regardless of the current fragment, so they're reliable
     * anchors. Returns null in portrait where the rail row may be absent → caller centers.
     */
    fun railRowView(rowId: Int): android.view.View? =
        try { navigationRail.findViewById(rowId) } catch (_: Throwable) { null }

    /**
     * Navigate to any nav destination for the Expert tour (navController is private, so
     * coaches route through this). Returns false if the id isn't in the current graph.
     */
    fun navigateForOnboarding(destId: Int): Boolean {
        return try { navController.navigate(destId); true } catch (_: Throwable) { false }
    }

    /** True if the given nav destination is currently shown (tour waits on this). */
    fun isCurrentDestination(destId: Int): Boolean =
        try { navController.currentDestination?.id == destId } catch (_: Throwable) { false }

    /** The currently-shown nav destination fragment INSTANCE (not its view). */
    private fun currentNavFragment(): androidx.fragment.app.Fragment? {
        val nav = supportFragmentManager.findFragmentById(R.id.navHostFragment)
                as? androidx.navigation.fragment.NavHostFragment
        return nav?.childFragmentManager?.primaryNavigationFragment
    }

    /**
     * Navigate to [destId] (if not already there) and invoke [onReady] with the TARGET
     * fragment's laid-out root once navigation has actually committed.
     *
     * Why fragment-IDENTITY, not just currentDestination: navController.navigate() updates
     * currentDestination.id SYNCHRONOUSLY, but FragmentNavigator commits the fragment
     * transaction ASYNCHRONOUSLY (commit(), not commitNow) — so for one frame after
     * navigate(), currentDestination.id already == destId while primaryNavigationFragment
     * still points at the PREVIOUS fragment (whose view is laid out, width>0). A
     * "committed && width>0" gate is therefore satisfied by the STALE fragment on the
     * first tick and spotlights the wrong screen. We capture the pre-navigate fragment
     * instance and wait until primaryNavigationFragment is a DIFFERENT, laid-out instance
     * (or, for a same-destination no-op nav, accept the current one immediately).
     */
    fun navigateForOnboardingThen(destId: Int, onReady: (android.view.View?) -> Unit) {
        // Cancel any in-flight poll from a prior call so its stale onReady can't fire
        // against this (or a later) chapter. Chapters run sequentially today, but this
        // makes re-entry safe regardless.
        navPollRunnable?.let { mainHandler.removeCallbacks(it) }
        navPollRunnable = null
        val alreadyThere = isCurrentDestination(destId)
        val previousFragment = currentNavFragment()
        if (!alreadyThere) {
            if (!navigateForOnboarding(destId)) { onReady(null); return }
        }
        fun attempt(remaining: Int) {
            if (isFinishing || isDestroyed) { onReady(null); return }
            val committed = isCurrentDestination(destId)
            val frag = currentNavFragment()
            val root = frag?.view
            // Ready when: destination committed AND (we didn't navigate / it's a NEW
            // fragment instance, not the stale previous one) AND the root is measured.
            val isFreshOrSameDest = alreadyThere || (frag != null && frag !== previousFragment)
            if (committed && isFreshOrSameDest && root != null && root.width > 0) {
                onReady(root); return
            }
            if (remaining <= 0) { onReady(if (committed && isFreshOrSameDest) root else null); return }
            val r = Runnable { attempt(remaining - 1) }
            navPollRunnable = r
            mainHandler.postDelayed(r, NAV_POLL_INTERVAL_MS)
        }
        attempt(NAV_POLL_MAX_ATTEMPTS)
    }

    private var navPollRunnable: Runnable? = null

    // A rail tap that arrived while FragmentManager state was saved (config transition
    // settling / backgrounding) is stashed here and re-driven from onResume, so the tap is
    // deferred rather than silently dropped. Cleared once consumed or when a later navigation
    // supersedes it.
    private var pendingRailDestination: Int? = null
    private var pendingRailArgs: android.os.Bundle? = null
    private var pendingRailReselect = false

    /**
     * Orientation-agnostic Settings anchor for the Expert tour (portrait card vs landscape
     * sub-rail row). The live SettingsFragment resolves it and, in landscape, selects the
     * section so its pane is shown. Null if Settings isn't current → caller centers.
     */
    fun settingsTourAnchor(
        target: com.overdrive.app.ui.fragment.SettingsFragment.TourTarget,
    ): android.view.View? {
        val nav = supportFragmentManager.findFragmentById(R.id.navHostFragment)
                as? androidx.navigation.fragment.NavHostFragment
        val settings = nav?.childFragmentManager?.primaryNavigationFragment
                as? com.overdrive.app.ui.fragment.SettingsFragment
        return settings?.tourAnchorFor(target)
    }

    private fun ensureOnboardingHost(): com.overdrive.app.onboarding.OnboardingHost =
        onboardingHost ?: com.overdrive.app.onboarding.OnboardingHost(
            this, daemonStartupManager.adbLauncher,
        ).also {
            onboardingHost = it
            it.onFinished = { launcherOptIn?.recheck() } // lv2-optin: the invitation waits for the guide
        }

    /**
     * Rail "Guided tour" row. Simple mode replays the basics on the dashboard (its spotlights
     * need it on screen); classic and Advanced open the Expert chapter menu.
     */
    fun startOnboardingReplay() {
        if (railSimple) navigateForOnboardingThen(R.id.dashboardFragment) { if (it != null) ensureOnboardingHost().startReplay() }
        else ensureOnboardingHost().startExpertTour()
    }

    /** Hidden Diagnostics long-press — wipe onboarding state and re-run the full novice track. */
    fun resetAndReplayOnboarding() {
        com.overdrive.app.onboarding.OnboardingState.get(this).reset()
        // Also clear the daemon-side operatingModeSetByUser marker so the replayed
        // session doesn't inherit the prior session's "user chose a mode" flag —
        // otherwise flushPendingOperatingMode would GET a stale true and wrongly drop a
        // legitimate new replay pick. reset() already wiped the app-private prefs
        // (modeChosen, pendingOperatingMode); this keeps the daemon flag on the same
        // reset boundary. Best-effort + retrying; the replay pick's own POST is ungated.
        com.overdrive.app.onboarding.OnboardingHost.clearOperatingModeUserFlag()
        ensureOnboardingHost().startReplay()
    }

    companion object {
        /** Deep-link extra consumed by [handleNavigateExtra] (launcher glance widgets). */
        const val EXTRA_NAVIGATE_TO = "navigate_to"
        const val EXTRA_REMOTE_DEV_SESSION = "remote_dev_session"
        private const val EXTRA_MINIMIZE_ON_START = "minimize_on_start"
        /** Boolean argument for dashboardFragment: open with the Remote access card expanded. */
        const val ARG_EXPAND_REMOTE = "od_expand_remote"
        private const val THEME_SNAPSHOT_MAX_AGE_MS = 2_000L
        private const val THEME_SNAPSHOT_WAIT_MS = 150L
        // Handed from the instance being recreated to its replacement, main thread only.
        private var pendingThemeSnapshot: ThemeSnapshot? = null
    }
}
