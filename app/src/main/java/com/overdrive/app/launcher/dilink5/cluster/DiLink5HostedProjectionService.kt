package com.overdrive.app.launcher.dilink5.cluster

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import com.overdrive.app.logging.DaemonLogger
import com.overdrive.app.overlay.OverlayPermissionChecker
import com.overdrive.app.remoteaccess.KeyFobD50fExperiment
import com.overdrive.app.ui.view.AaosMapAreaCheck
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** App-UID overlay owner used only through the DUMP-protected explicit service. */
class DiLink5HostedProjectionService : Service() {
    private companion object {
        val logger by lazy { DaemonLogger.getInstance("HostedProjectionService") }
        // A release may arrive before an older CREATE, even across service instances.
        val sealionCreateFence = SealionCreateFence<IBinder>(DiLink5HostedProjectionBridge.WAIT_MS)
        const val SEALION_READD_MS = 10_000L
        const val SEALION_DISPLAY_SETTLE_MS = 1_000L
        /** Re-adds that did not put the window back (no overlay permission, a placement that never matches). */
        const val SEALION_READD_LIMIT = 3
        /** Hides per session: a window displaced again after every re-add ends its session. */
        const val SEALION_HIDE_LIMIT = 5
    }

    private data class Overlay(
        val generation: Long,
        val windowManager: WindowManager,
        val view: SurfaceView,
        val callback: SurfaceHolder.Callback,
        val bridge: IBinder,
        val sealion7Hdmi: Boolean,
        val sealion: SealionWindow? = null,
    )

    /** Sealion 7: once its Surface reached the daemon, a lost layout or Surface hides the window until a re-add. */
    private class SealionWindow(val physicalId: Int, val params: WindowManager.LayoutParams) {
        var published = false
        var hidden = false
        var misses = 0
        var hides = 0
    }

    private data class CreateRequest(
        val generation: Long,
        val physicalId: Int,
        val bridge: IBinder,
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val bufferWidth: Int,
        val bufferHeight: Int,
        val density: Int,
        val aaosMapArea: Boolean,
        val sealion7Hdmi: Boolean,
        val deadlineMs: Long,
    ) {
        val diagnostic: String?
            get() = if (sealion7Hdmi) "Sealion 7 hosted create generation=$generation display=$physicalId" else null
    }

    private class PendingCreate(val request: CreateRequest) {
        var task: Future<*>? = null
        var bridgeDeath: IBinder.DeathRecipient? = null
    }

    private val overlays = HashMap<Long, Overlay>()
    private val pendingCreates = HashMap<Long, PendingCreate>()
    private val main = Handler(Looper.getMainLooper())
    /** D50F: without its daemon nothing feeds a window any more, and the cluster would go on showing the last map (#2716). */
    private val daemonDeath = IBinder.DeathRecipient {
        main.post { overlays.values.filter { !it.sealion7Hdmi && !it.bridge.isBinderAlive }.forEach { release(it.generation) } }
    }
    private val createChecks = Executors.newSingleThreadExecutor()
    private var latestStartId = 0
    private var destroyed = false
    private val owner = Binder()
    private val probes = Executors.newSingleThreadExecutor()
    private val readd = Runnable { readdSealion() }
    private var readdAt = 0L
    private var panelEvents: DisplayManager.DisplayListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            DiLink5HostedProjectionBridge.ACTION_PROBE_DISPLAY -> {
                if (intent.getBooleanExtra(DiLink5HostedProjectionBridge.EXTRA_SEALION7_HDMI, false)) {
                    val displayId = intent.getIntExtra(DiLink5HostedProjectionBridge.EXTRA_PHYSICAL_DISPLAY, -1)
                    logger.info("Sealion 7 hosted probe received display=$displayId")
                }
                probes.execute { probeDisplay(intent) }
            }
            DiLink5HostedProjectionBridge.ACTION_CREATE -> create(intent)
            DiLink5HostedProjectionBridge.ACTION_RELEASE ->
                release(
                    intent.getLongExtra(DiLink5HostedProjectionBridge.EXTRA_GENERATION, -1L),
                    intent.extras?.getBinder(DiLink5HostedProjectionBridge.EXTRA_BRIDGE),
                    intent.getBooleanExtra(DiLink5HostedProjectionBridge.EXTRA_SEALION7_HDMI, false),
                )
            DiLink5HostedProjectionBridge.ACTION_RAISE -> raiseSealion(
                intent.getLongExtra(DiLink5HostedProjectionBridge.EXTRA_GENERATION, -1L),
                intent.extras?.getBinder(DiLink5HostedProjectionBridge.EXTRA_BRIDGE),
            )
        }
        stopIfIdle()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacks(readd)
        panelEvents?.let { try { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(it) } catch (_: Throwable) {} }
        pendingCreates.values.toList().forEach(::retirePendingCreate)
        createChecks.shutdownNow()
        // Finish already-submitted display probes, including a one-shot start with no overlays.
        probes.shutdown()
        overlays.keys.toList().forEach { generation ->
            release(generation, overlays[generation]?.bridge)
        }
        super.onDestroy()
    }

    private fun stopIfIdle() {
        if (!destroyed && overlays.isEmpty() && pendingCreates.isEmpty()) stopSelfResult(latestStartId)
    }

    @Suppress("DEPRECATION")
    private fun probeDisplay(intent: Intent) {
        val displayId = intent.getIntExtra(
            DiLink5HostedProjectionBridge.EXTRA_PHYSICAL_DISPLAY,
            -1,
        )
        val sealion7Hdmi = intent.getBooleanExtra(DiLink5HostedProjectionBridge.EXTRA_SEALION7_HDMI, false)
        val receiver = intent.getParcelableExtra<ResultReceiver>(
            DiLink5HostedProjectionBridge.EXTRA_RESULT_RECEIVER,
        ) ?: run {
            if (sealion7Hdmi) logger.warn("Sealion 7 hosted probe display=$displayId missing result receiver")
            return
        }
        val display = (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
            ?.getDisplay(displayId)
        val metrics = android.util.DisplayMetrics()
        if (display != null && display.isValid) {
            try {
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
            } catch (error: Throwable) {
                if (sealion7Hdmi) logger.warn("Sealion 7 hosted probe display=$displayId metrics failed ${hostedProjectionFailure(error)}")
            }
        }
        val observedId = display?.displayId ?: -1
        val displayValid = display?.isValid == true
        val visible = HostedProjectionBoundary.appDisplayVisible(
            display != null,
            displayValid,
            observedId,
            displayId,
        ) && HostedProjectionBoundary.appDisplayInfoValid(
            observedId,
            displayId,
            metrics.widthPixels,
            metrics.heightPixels,
            metrics.densityDpi,
        )
        val aaosMapArea = intent.getBooleanExtra(DiLink5HostedProjectionBridge.EXTRA_AAOS_MAP_AREA, false)
        val area = if (aaosMapArea && visible && display != null) AaosMapAreaCheck.confirmedBounds(this, display) else null
        val admitted = visible && (!aaosMapArea || area != null) && (!sealion7Hdmi ||
            (!aaosMapArea && canHostSealion7Hdmi(displayId, "Sealion 7 hosted probe display=$displayId")))
        if (sealion7Hdmi) {
            val message = "Sealion 7 hosted probe display=$displayId observed=$observedId valid=$displayValid " +
                "metrics=${metrics.widthPixels}x${metrics.heightPixels}@${metrics.densityDpi} " +
                "visible=$visible mapArea=$aaosMapArea admitted=$admitted"
            if (admitted) logger.info(message) else logger.warn(message)
        }
        receiver.send(if (admitted) 1 else 0, if (admitted) android.os.Bundle().apply {
            putInt(DiLink5HostedProjectionBridge.RESULT_DISPLAY_ID, displayId)
            putInt(DiLink5HostedProjectionBridge.RESULT_DISPLAY_WIDTH, metrics.widthPixels)
            putInt(DiLink5HostedProjectionBridge.RESULT_DISPLAY_HEIGHT, metrics.heightPixels)
            putInt(DiLink5HostedProjectionBridge.RESULT_DISPLAY_DENSITY, metrics.densityDpi)
            if (area != null) putIntArray(DiLink5HostedProjectionBridge.RESULT_CONFIRMED_MAP_BOUNDS,
                intArrayOf(area.left, area.top, area.right, area.bottom))
        } else null)
    }

    private fun create(intent: Intent) {
        val generation = intent.getLongExtra(DiLink5HostedProjectionBridge.EXTRA_GENERATION, -1L)
        val physicalId = intent.getIntExtra(
            DiLink5HostedProjectionBridge.EXTRA_PHYSICAL_DISPLAY, -1)
        val bridge = intent.extras?.getBinder(DiLink5HostedProjectionBridge.EXTRA_BRIDGE)
        val width = intent.getIntExtra(DiLink5HostedProjectionBridge.EXTRA_WIDTH, 0)
        val height = intent.getIntExtra(DiLink5HostedProjectionBridge.EXTRA_HEIGHT, 0)
        val bufferWidth = intent.getIntExtra(
            DiLink5HostedProjectionBridge.EXTRA_BUFFER_WIDTH, 0)
        val bufferHeight = intent.getIntExtra(
            DiLink5HostedProjectionBridge.EXTRA_BUFFER_HEIGHT, 0)
        val density = intent.getIntExtra(DiLink5HostedProjectionBridge.EXTRA_DENSITY, 0)
        val sealion7Hdmi = intent.getBooleanExtra(DiLink5HostedProjectionBridge.EXTRA_SEALION7_HDMI, false)
        if (generation <= 0 || physicalId <= 0 || bridge == null || width <= 0 || height <= 0 ||
            bufferWidth <= 0 || bufferHeight <= 0 || density <= 0) {
            if (sealion7Hdmi) logger.warn("Sealion 7 hosted create rejected invalid request " +
                "generation=$generation display=$physicalId hasBridge=${bridge != null} " +
                "window=${width}x$height buffer=${bufferWidth}x$bufferHeight density=$density")
            return
        }
        val request = CreateRequest(
            generation, physicalId, bridge,
            intent.getIntExtra(DiLink5HostedProjectionBridge.EXTRA_LEFT, 0),
            intent.getIntExtra(DiLink5HostedProjectionBridge.EXTRA_TOP, 0),
            width, height, bufferWidth, bufferHeight, density,
            intent.getBooleanExtra(DiLink5HostedProjectionBridge.EXTRA_AAOS_MAP_AREA, false),
            sealion7Hdmi,
            if (sealion7Hdmi) intent.getLongExtra(DiLink5HostedProjectionBridge.EXTRA_SEALION7_DEADLINE_MS, 0) else 0,
        )
        if (overlays.containsKey(generation) || pendingCreates.containsKey(generation)) {
            request.diagnostic?.let { logger.warn("$it rejected duplicate generation") }
            return
        }
        if (sealion7Hdmi) startSealionCreate(request) else attachOverlay(request)
    }

    private fun startSealionCreate(request: CreateRequest) {
        val diagnostic = request.diagnostic
        val deadlineRejection = sealionCreateFence.rejection(
            request.bridge, request.generation, request.deadlineMs, SystemClock.elapsedRealtime(),
        )
        val rejection = when {
            deadlineRejection != null -> deadlineRejection
            request.aaosMapArea -> "conflicting map area request"
            !Sealion7HdmiProjection.matchesGeometry(
                request.left, request.top, request.width, request.height, request.bufferWidth, request.bufferHeight,
            ) -> "invalid geometry bounds=${request.left},${request.top} ${request.width}x${request.height} " +
                "buffer=${request.bufferWidth}x${request.bufferHeight}"
            else -> null
        }
        if (rejection != null) {
            logger.warn("$diagnostic rejected: $rejection")
            return
        }

        val pending = PendingCreate(request)
        pendingCreates[request.generation] = pending
        val bridgeDeath = IBinder.DeathRecipient {
            postPending(pending) { rejectPendingCreate(pending, "daemon Binder died") }
        }
        try {
            request.bridge.linkToDeath(bridgeDeath, 0)
            pending.bridgeDeath = bridgeDeath
        } catch (_: android.os.RemoteException) {
            rejectPendingCreate(pending, "daemon Binder unavailable")
            return
        }
        main.postAtTime(
            {
                val stage = if (overlays.containsKey(request.generation)) "Android surface" else "durable config"
                rejectPendingCreate(pending, "deadline expired waiting for $stage")
            },
            pending,
            SystemClock.uptimeMillis() + (request.deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(0),
        )
        pending.task = createChecks.submit {
            val configRejection = try {
                Sealion7HdmiProjection.createConfigRejection(request.deadlineMs)
            } catch (error: RuntimeException) {
                "config check failed: ${hostedProjectionFailure(error)}"
            }
            if (configRejection != null && !Thread.currentThread().isInterrupted) {
                logger.warn("$diagnostic config admission failed: $configRejection")
            }
            postPending(pending) { completeSealionAdmission(pending, configRejection == null) }
        }
    }

    private fun postPending(pending: PendingCreate, operation: () -> Unit) {
        main.postAtTime({ operation() }, pending, SystemClock.uptimeMillis())
    }

    private fun isCurrent(pending: PendingCreate): Boolean =
        !destroyed && pendingCreates[pending.request.generation] === pending

    private fun mayAttach(pending: PendingCreate): Boolean =
        isCurrent(pending) && pending.request.deadlineMs > SystemClock.elapsedRealtime() &&
            pending.request.bridge.isBinderAlive

    private fun completeSealionAdmission(pending: PendingCreate, configAccepted: Boolean) {
        if (!isCurrent(pending)) return
        if (!configAccepted) {
            retirePendingCreate(pending)
            stopIfIdle()
            return
        }
        if (!mayAttach(pending)) {
            rejectPendingCreate(pending, "deadline expired or daemon disconnected")
            return
        }
        val request = pending.request
        try {
            attachOverlay(request, pending)
        } catch (error: RuntimeException) {
            rejectPendingCreate(pending, "window setup failed: ${hostedProjectionFailure(error)}")
        }
        if (!overlays.containsKey(request.generation) && isCurrent(pending)) {
            retirePendingCreate(pending)
            stopIfIdle()
        }
    }

    private fun finishPendingCreate(pending: PendingCreate) {
        val request = pending.request
        if (!pendingCreates.remove(request.generation, pending)) return
        main.removeCallbacksAndMessages(pending)
        pending.task?.cancel(true)
        pending.bridgeDeath?.let {
            try { request.bridge.unlinkToDeath(it, 0) } catch (_: NoSuchElementException) {}
        }
    }

    private fun retirePendingCreate(pending: PendingCreate) {
        val request = pending.request
        sealionCreateFence.retire(request.bridge, request.generation, SystemClock.elapsedRealtime())
        finishPendingCreate(pending)
    }

    private fun rejectPendingCreate(pending: PendingCreate, reason: String) {
        if (!isCurrent(pending)) return
        val request = pending.request
        logger.warn("${request.diagnostic} rejected: $reason")
        retirePendingCreate(pending)
        if (overlays.containsKey(request.generation)) release(request.generation, request.bridge, true)
        stopIfIdle()
    }

    private fun attachOverlay(request: CreateRequest, pending: PendingCreate? = null) {
        val (generation, physicalId, bridge, left, top, width, height, bufferWidth, bufferHeight, density,
            aaosMapArea, sealion7Hdmi) = request
        val diagnostic = request.diagnostic
        val display = if (sealion7Hdmi) {
            if (!OverlayPermissionChecker.isGranted(this)) {
                logger.warn("$diagnostic rejected overlay permission denied")
                return
            }
            Sealion7HdmiProjection.findPhysicalDisplay(this)?.takeIf { it.displayId == physicalId }
        } else {
            (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(physicalId)?.takeIf { it.isValid }
        }
        if (display == null) {
            diagnostic?.let { logger.warn("$it rejected physical display unavailable or ineligible") }
            return
        }
        val area = if (aaosMapArea) {
            AaosMapAreaCheck.confirmedBounds(this, display)?.takeIf {
                it.left == left && it.top == top && it.width() == width && it.height() == height &&
                    it.width() == bufferWidth && it.height() == bufferHeight
            } ?: return
        } else null
        val displayContext = createDisplayContext(display)
        // The marker and the hosted surface must get their insets and window token from the same display.
        val windowContext = if (aaosMapArea) {
            displayContext.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else displayContext
        val windowManager = windowContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: run {
                diagnostic?.let { logger.warn("$it rejected window manager unavailable") }
                return
            }
        val view = SurfaceView(windowContext)
        view.holder.setFixedSize(bufferWidth, bufferHeight)
        var reportedWindowMatch: Boolean? = null
        fun sealion7WindowMatches(): Boolean {
            val position = IntArray(2)
            view.getLocationOnScreen(position)
            val currentDisplay = view.display
            val displayMatches = currentDisplay != null && currentDisplay.displayId == physicalId &&
                AaosMapAreaCheck.isTarget(this, currentDisplay)
            val matches = displayMatches &&
                Sealion7HdmiProjection.matchesGeometry(position[0], position[1], view.width, view.height,
                    bufferWidth, bufferHeight)
            // Report the first layout and the first later mismatch, even if relayout repeats.
            if (reportedWindowMatch == null || reportedWindowMatch == true && !matches) {
                reportedWindowMatch = matches
                val message = "$diagnostic layout matches=$matches actualDisplay=${currentDisplay?.displayId} " +
                    "displayMatches=$displayMatches bounds=${position[0]},${position[1]} ${view.width}x${view.height} " +
                    "expectedBounds=$left,$top ${width}x$height"
                if (matches) logger.info(message) else logger.warn(message)
            }
            return matches
        }
        val callback = object : SurfaceHolder.Callback {
            private var reportedSurface = false

            override fun surfaceCreated(holder: SurfaceHolder) {
                if (diagnostic != null) {
                    // A surface alone does not establish where WindowManager put the overlay.
                    view.post {
                        val overlay = overlays[generation]?.takeIf { it.view === view } ?: return@post
                        // A re-added window hands its new Surface to the same content display.
                        val state = overlay.sealion
                        if (state != null && state.published) {
                            if (!state.hidden) resumeSealion(overlay, holder, sealion7WindowMatches())
                            return@post
                        }
                        if (pending == null || !isCurrent(pending)) return@post
                        if (!mayAttach(pending)) {
                            rejectPendingCreate(pending, "surface arrived after deadline or daemon disconnect")
                            return@post
                        }
                        val windowMatches = sealion7WindowMatches()
                        val handoffDiagnostic = diagnostic.takeUnless { reportedSurface }
                        val surfaceValid = holder.surface.isValid
                        if (handoffDiagnostic != null) {
                            reportedSurface = true
                            val frame = holder.surfaceFrame
                            val message = "$handoffDiagnostic surface valid=$surfaceValid " +
                                "buffer=${frame.width()}x${frame.height()} expectedBuffer=${bufferWidth}x$bufferHeight"
                            if (surfaceValid) logger.info(message) else logger.warn(message)
                        }
                        if (windowMatches && surfaceValid) publishSurface(holder, handoffDiagnostic)
                        else release(generation, bridge)
                    }
                } else publishSurface(holder)
            }

            private fun publishSurface(holder: SurfaceHolder, handoffDiagnostic: String? = null) {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken(DiLink5HostedProjectionBridge.DESCRIPTOR)
                    data.writeInt(DiLink5HostedProjectionBridge.PROTOCOL_VERSION)
                    data.writeLong(generation)
                    data.writeInt(physicalId)
                    data.writeInt(bufferWidth)
                    data.writeInt(bufferHeight)
                    data.writeInt(density)
                    data.writeStrongBinder(owner)
                    data.writeInt(1)
                    holder.surface.writeToParcel(data, 0)
                    if (!bridge.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)) {
                        handoffDiagnostic?.let { logger.warn("$it surface Binder transaction unhandled") }
                        release(generation, bridge)
                        return
                    }
                    reply.readException()
                    val accepted = reply.readInt() == 1
                    val contentDisplayId = if (accepted) reply.readInt() else null
                    if (contentDisplayId == null || contentDisplayId <= 0) {
                        handoffDiagnostic?.let {
                            logger.warn("$it surface Binder rejected accepted=$accepted contentDisplay=$contentDisplayId")
                        }
                        release(generation, bridge)
                    } else {
                        if (pending != null) {
                            finishPendingCreate(pending)
                            overlays[generation]?.sealion?.published = true
                        }
                        handoffDiagnostic?.let { logger.info("$it surface Binder accepted contentDisplay=$contentDisplayId") }
                    }
                } catch (error: Throwable) {
                    handoffDiagnostic?.let { logger.warn("$it surface Binder handoff failed ${hostedProjectionFailure(error)}") }
                    release(generation, bridge)
                } finally {
                    data.recycle()
                    reply.recycle()
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                // Sealion 7 after its handoff: the session stays and the window comes back on the timer.
                val overlay = overlays[generation]?.takeIf { it.view === view }
                if (overlay?.sealion?.published == true) {
                    hideSealion(overlay, "surface")
                    return
                }
                release(generation, bridge)
            }
        }
        view.holder.addCallback(callback)
        val params = when {
            area != null -> AaosMapAreaCheck.windowParams(area)
            sealion7Hdmi -> WindowManager.LayoutParams(
                width, height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.OPAQUE,
            ).apply {
                @Suppress("RtlHardcoded") // Physical HDMI coordinates are independent of locale.
                gravity = Gravity.TOP or Gravity.LEFT
            }
            else -> WindowManager.LayoutParams(width, height, 2038, 264, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.START
                x = left
                y = top
            }
        }
        params.title = DiLink5HostedProjectionBridge.WINDOW_TITLE
        if (sealion7Hdmi) {
            view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (!sealion7WindowMatches()) {
                    view.visibility = View.INVISIBLE
                    view.post {
                        val overlay = overlays[generation]?.takeIf { it.view === view } ?: return@post
                        if (overlay.sealion?.published == true) hideSealion(overlay, "layout") else release(generation, bridge)
                    }
                }
            }
        } else if (area != null) {
            // Reject a platform relayout (insets, clipping, display replacement) that no
            // longer puts these pixels inside the exact physical frame checked while parked.
            view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val position = IntArray(2)
                view.getLocationOnScreen(position)
                if (position[0] != left || position[1] != top || view.width != width ||
                    view.height != height || AaosMapAreaCheck.confirmedBounds(this, display) != area) {
                    view.visibility = android.view.View.INVISIBLE
                    view.post { release(generation, bridge) }
                }
            }
        }
        if (pending != null && !mayAttach(pending)) {
            rejectPendingCreate(pending, "window setup exceeded deadline or daemon disconnected")
            return
        }
        overlays[generation] = Overlay(generation, windowManager, view, callback, bridge, sealion7Hdmi,
            if (sealion7Hdmi) SealionWindow(physicalId, params) else null)
        try {
            if (KeyFobD50fExperiment.isD50f()) bridge.linkToDeath(daemonDeath, 0)
            windowManager.addView(view, params)
        } catch (error: Throwable) {
            diagnostic?.let { logger.warn("$it addView failed ${hostedProjectionFailure(error)}") }
            release(generation, bridge)
        }
    }

    /** Sealion 7: the window steps off the panel (BYD's map shows) but the session stays; re-added on the timer. */
    private fun hideSealion(overlay: Overlay, trigger: String) {
        val state = overlay.sealion ?: return
        if (state.hidden || overlays[overlay.generation] !== overlay) return
        if (++state.hides > SEALION_HIDE_LIMIT) {
            logger.warn("Sealion 7 hosted window generation=${overlay.generation} hidden $SEALION_HIDE_LIMIT times; releasing")
            release(overlay.generation, overlay.bridge)
            return
        }
        state.hidden = true
        logger.warn("Sealion 7 hosted window generation=${overlay.generation} hidden ($trigger); re-added on a timer")
        // The content display keeps its old Surface (none would act like a screen off) until the re-add hands it one.
        try { overlay.windowManager.removeViewImmediate(overlay.view) } catch (_: Throwable) {}
        watchPanelEvents()
        scheduleReadd(SEALION_READD_MS)
    }

    /**
     * Sealion 7, Custom Layouts keeping the cluster: [generation]'s published window goes back on top of the panel, over
     * a window a phone map put above it. It is taken down and re-added at once the way a hidden one comes back (its new
     * Surface goes to the same content display); no hide of the session is counted. Only its own daemon bridge asks.
     */
    private fun raiseSealion(generation: Long, bridge: IBinder?) {
        val overlay = overlays[generation] ?: return
        val state = overlay.sealion ?: return
        if (destroyed || bridge == null || bridge != overlay.bridge || !state.published || state.hidden) return
        // Hidden while it is down, so the Surface it loses here hides nothing; the re-add brings it back on top.
        state.hidden = true
        try { overlay.windowManager.removeViewImmediate(overlay.view) } catch (_: Throwable) {}
        logger.info("Sealion 7 hosted window generation=$generation raised on the panel")
        watchPanelEvents()
        scheduleReadd(0L)
    }

    /** A re-added window: an exact placement hands its Surface over, anything else hides it again. */
    private fun resumeSealion(overlay: Overlay, holder: SurfaceHolder, placed: Boolean) {
        if (!placed || !holder.surface.isValid) {
            hideSealion(overlay, "layout")
        } else if (swapSurface(overlay, holder.surface)) {
            overlay.sealion?.misses = 0
            logger.info("Sealion 7 hosted window generation=${overlay.generation} re-added")
        } else {
            release(overlay.generation, overlay.bridge)
        }
    }

    private fun scheduleReadd(delayMs: Long, sooner: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (destroyed || sooner && readdAt in now..now + delayMs) return
        main.removeCallbacks(readd)
        readdAt = now + delayMs
        main.postAtTime(readd, readdAt)
    }

    /** Every hidden window whose panel is eligible again goes back on it; the rest wait for the next try. */
    private fun readdSealion() {
        readdAt = 0L
        var waiting = false
        for (overlay in overlays.values.toList()) {
            val state = overlay.sealion?.takeIf { it.hidden } ?: continue
            // A window that keeps failing to come back ends its session instead of waiting forever.
            if (state.misses++ >= SEALION_READD_LIMIT) {
                logger.warn("Sealion 7 hosted window generation=${overlay.generation} not back after $SEALION_READD_LIMIT re-adds")
                release(overlay.generation, overlay.bridge)
                continue
            }
            if (!OverlayPermissionChecker.isGranted(this) ||
                Sealion7HdmiProjection.findPhysicalDisplay(this)?.displayId != state.physicalId
            ) {
                waiting = true
                continue
            }
            if (overlay.view.isAttachedToWindow) try { overlay.windowManager.removeViewImmediate(overlay.view) } catch (_: Throwable) {}
            state.hidden = false
            overlay.view.visibility = View.VISIBLE
            try {
                overlay.windowManager.addView(overlay.view, state.params)
            } catch (error: Throwable) {
                state.hidden = true
                waiting = true
                logger.warn("Sealion 7 hosted window generation=${overlay.generation} re-add failed ${hostedProjectionFailure(error)}")
            }
        }
        if (waiting) scheduleReadd(SEALION_READD_MS)
    }

    /** A display event on a hidden window's panel brings its re-add forward. */
    private fun watchPanelEvents() {
        if (panelEvents != null) return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = onPanelEvent(displayId)
            override fun onDisplayChanged(displayId: Int) = onPanelEvent(displayId)
            override fun onDisplayRemoved(displayId: Int) = Unit
        }
        val manager = getSystemService(DisplayManager::class.java) ?: return
        try {
            manager.registerDisplayListener(listener, main)
            panelEvents = listener
        } catch (_: Throwable) {}
    }

    private fun onPanelEvent(displayId: Int) {
        if (overlays.values.any { overlay -> overlay.sealion?.let { it.hidden && it.physicalId == displayId } == true }) {
            scheduleReadd(SEALION_DISPLAY_SETTLE_MS, sooner = true)
        }
    }

    /** Sealion 7: hands the content display the re-added window's Surface; false when refused (the session ended). */
    private fun swapSurface(overlay: Overlay, surface: android.view.Surface): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DiLink5HostedProjectionBridge.DESCRIPTOR)
            data.writeInt(DiLink5HostedProjectionBridge.PROTOCOL_VERSION)
            data.writeLong(overlay.generation)
            data.writeStrongBinder(owner)
            data.writeInt(1)
            surface.writeToParcel(data, 0)
            overlay.bridge.transact(DiLink5HostedProjectionBridge.TX_SWAP_SURFACE, data, reply, 0) &&
                run {
                    reply.readException()
                    reply.readInt() == 1
                }
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun canHostSealion7Hdmi(displayId: Int, diagnostic: String): Boolean {
        val overlayGranted = OverlayPermissionChecker.isGranted(this)
        val eligibleId = if (overlayGranted) Sealion7HdmiProjection.findDisplay(this)?.displayId else null
        val admitted = overlayGranted && eligibleId == displayId
        val message = "$diagnostic overlayGranted=$overlayGranted " +
            "eligibleDisplay=${eligibleId ?: if (overlayGranted) "unavailable" else "unchecked"} admitted=$admitted"
        if (admitted) logger.info(message) else logger.warn(message)
        return admitted
    }

    private fun release(
        generation: Long,
        bridgeOverride: IBinder? = null,
        sealion7Hdmi: Boolean = false,
    ): Boolean {
        val overlay = overlays[generation]
        val pending = pendingCreates[generation]
        val isSealion = sealion7Hdmi || overlay?.sealion7Hdmi == true || pending != null
        if (isSealion && generation > 0) {
            val liveBridge = pending?.request?.bridge ?: overlay?.bridge
            val now = SystemClock.elapsedRealtime()
            bridgeOverride?.let { sealionCreateFence.retire(it, generation, now) }
            if (liveBridge != null) {
                // An old daemon's delayed RELEASE must not cancel a newer live CREATE.
                if (bridgeOverride != null && bridgeOverride != liveBridge && liveBridge.isBinderAlive) return false
                sealionCreateFence.retire(liveBridge, generation, now)
            }
            pending?.let(::finishPendingCreate)
        }
        // A restarted daemon can reclaim a Sealion overlay whose original bridge died.
        // Only an explicit release delivered through the protected service supplies a new bridge.
        val bridge = if (overlay == null ||
            (sealion7Hdmi && overlay.sealion7Hdmi && !overlay.bridge.isBinderAlive)
        ) {
            bridgeOverride
        } else {
            overlay.bridge
        }
        val overlayReleased = RetriableHostedResources.release(overlays, generation) { current ->
            try { current.view.holder.removeCallback(current.callback) } catch (_: Throwable) {}
            try { current.bridge.unlinkToDeath(daemonDeath, 0) } catch (_: NoSuchElementException) {}
            try {
                current.windowManager.removeViewImmediate(current.view)
                true
            } catch (_: Throwable) {
                !current.view.isAttachedToWindow && current.view.parent == null
            }
        }
        if (overlays.isEmpty()) D50fClusterDisplay.leaveBlack(this)

        var daemonReleased = false
        if (bridge != null) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DiLink5HostedProjectionBridge.DESCRIPTOR)
                data.writeInt(DiLink5HostedProjectionBridge.PROTOCOL_VERSION)
                data.writeLong(generation)
                data.writeInt(if (overlayReleased) 1 else 0)
                daemonReleased = bridge.transact(
                    DiLink5HostedProjectionBridge.TX_RELEASE_FROM_APP,
                    data,
                    reply,
                    0,
                )
                if (daemonReleased) {
                    reply.readException()
                    daemonReleased = reply.readInt() == 1
                }
            } catch (_: Throwable) {
                daemonReleased = false
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
        if (isSealion) stopIfIdle()
        else if (overlays.isEmpty() && pendingCreates.isEmpty()) stopSelf()
        return overlayReleased && daemonReleased
    }
}

/** Main-thread fence kept across service restarts for the lifetime of an in-flight CREATE. */
internal class SealionCreateFence<Owner : Any>(private val requestWindowMs: Long) {
    private val retired = HashMap<Pair<Owner, Long>, Long>()

    fun rejection(owner: Owner, generation: Long, deadlineMs: Long, nowMs: Long): String? {
        discardExpired(nowMs)
        return when {
            deadlineMs <= nowMs || deadlineMs - nowMs > requestWindowMs -> "invalid or expired deadline"
            (owner to generation) in retired -> "generation already released"
            else -> null
        }
    }

    fun retire(owner: Owner, generation: Long, nowMs: Long) {
        discardExpired(nowMs)
        retired[owner to generation] = nowMs + requestWindowMs
    }

    private fun discardExpired(nowMs: Long) {
        retired.entries.removeAll { it.value <= nowMs }
    }
}
