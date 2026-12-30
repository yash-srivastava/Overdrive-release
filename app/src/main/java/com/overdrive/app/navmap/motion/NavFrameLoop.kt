package com.overdrive.app.navmap.motion

import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import java.util.concurrent.atomic.AtomicInteger

/**
 * Display-synced frame driver: [frame] runs on vsync (every [divisor]-th one) with the vsync instant
 * in the elapsedRealtime clock, and returns false once there is nothing left to animate. Frames
 * never come from a timer, so updates land evenly on the display's refresh.
 *
 * Rate: 60 fps only where [allowFull] and the GPU keeps up; otherwise an even 30 fps. If rendered
 * frames fall short of what was asked for, it drops to 30 and retries full rate later.
 */
class NavFrameLoop(
    private val allowFull: Boolean,
    private val frame: (nowMs: Long) -> Boolean
) : Choreographer.FrameCallback {

    private var running = false
    private var tick = 0L
    private var divisorLimit = 0
    var divisor = if (allowFull) 1 else 2
        private set

    private val rendered = AtomicInteger(0)
    private var windowStartMs = 0L
    private var windowTicks = 0
    private var shortWindows = 0
    private var fullRetryAtMs = 0L

    val isRunning: Boolean get() = running

    fun start() {
        if (running) return
        running = true
        tick = 0L
        windowStartMs = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    fun stop() {
        if (!running) return
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    /** Caps the rate at 60/[d] fps (e.g. 12 → 5 fps); 0 removes the cap. */
    fun limitDivisor(d: Int) {
        divisorLimit = d
    }

    /** Called for every frame the map renderer finished, from any thread. */
    fun onFrameRendered() {
        rendered.incrementAndGet()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val effective = if (divisorLimit > 0) maxOf(divisor, divisorLimit) else divisor
        var keep = true
        if (tick++ % effective == 0L) {
            val nowMs = (frameTimeNanos + (SystemClock.elapsedRealtimeNanos() - System.nanoTime())) / 1_000_000L
            keep = try {
                frame(nowMs)
            } catch (t: Throwable) {
                Log.w(TAG, "frame failed: ${t.javaClass.simpleName}")
                true
            }
            if (divisorLimit == 0) adaptRate(nowMs, effective)
        }
        if (keep && running) {
            Choreographer.getInstance().postFrameCallback(this)
        } else {
            running = false
        }
    }

    private fun adaptRate(nowMs: Long, effective: Int) {
        if (windowStartMs == 0L) {
            windowStartMs = nowMs
            windowTicks = 0
            rendered.set(0)
            return
        }
        windowTicks++
        if (nowMs - windowStartMs < WINDOW_MS) return
        val asked = windowTicks
        val got = rendered.getAndSet(0)
        windowStartMs = nowMs
        windowTicks = 0
        if (effective == 1) {
            shortWindows = if (got < asked * SHORTFALL) shortWindows + 1 else 0
            if (shortWindows >= 2) {
                divisor = 2
                shortWindows = 0
                fullRetryAtMs = nowMs + FULL_RETRY_MS
                Log.i(TAG, "rate 30 fps (rendered $got of $asked)")
            }
        } else if (allowFull && nowMs >= fullRetryAtMs && got >= asked) {
            divisor = 1
            Log.i(TAG, "rate 60 fps retry")
        }
    }

    companion object {
        private const val TAG = "NavFrameLoop"
        private const val WINDOW_MS = 1500L
        private const val SHORTFALL = 0.85
        private const val FULL_RETRY_MS = 120_000L

        /** High-end Qualcomm automotive SoCs (8155 class and up) can hold 60 fps beside the camera pipeline. */
        fun fullRateCapable(): Boolean {
            if (Build.VERSION.SDK_INT < 31) return false
            val soc = try { Build.SOC_MODEL } catch (_: Throwable) { "" }.uppercase()
            return FULL_RATE_SOCS.any { soc.contains(it) }
        }

        private val FULL_RATE_SOCS = listOf("8155", "8195", "8255", "8295", "8775", "SM8150", "SM8250", "SM8350")

        /** Below this width (px) a head-unit map is a small pane: 15 fps instead of 20 below the 8155 class. */
        const val SMALL_PANE_PX = 600

        /**
         * The head-unit map's rate cap as a vsync divisor (60/d fps), parked or driving: none on 8155-class SoCs, else
         * 20 fps (d = 3), 15 (d = 4) in a pane narrower than [SMALL_PANE_PX]. 0 means no cap (a width of 0 is unknown).
         */
        @JvmStatic
        fun headUnitDivisor(fullRate: Boolean, widthPx: Int): Int = when {
            fullRate -> 0
            widthPx in 1 until SMALL_PANE_PX -> 4
            else -> 3
        }

        /** Metres one physical pixel spans at [zoom] (512-px tiles) and [latDeg], on a display of [density]. */
        @JvmStatic
        fun metersPerPixel(latDeg: Double, zoom: Double, density: Float): Double =
            40_075_016.686 * kotlin.math.cos(Math.toRadians(latDeg)) / (512.0 * Math.pow(2.0, zoom)) /
                density.coerceAtLeast(0.5f)

        /**
         * The smallest camera turn (degrees) that moves something on a [widthPx] × [heightPx] map by a pixel: the
         * camera turns about the puck at [pivotYPx] from the top, so the corner furthest from it moves the most
         * (about 0.05° on a 1920 × 720 head unit, where a flat 0.5° stepped its corners some 9 px a frame).
         */
        @JvmStatic
        fun minVisibleTurnDeg(widthPx: Int, heightPx: Int, pivotYPx: Double): Double {
            if (widthPx <= 0 || heightPx <= 0) return MAX_TURN_STEP_DEG
            val y = pivotYPx.coerceIn(0.0, heightPx.toDouble())
            val r = kotlin.math.hypot(widthPx / 2.0, kotlin.math.max(y, heightPx - y))
            return Math.toDegrees(1.0 / r).coerceIn(MIN_TURN_STEP_DEG, MAX_TURN_STEP_DEG)
        }

        private const val MIN_TURN_STEP_DEG = 0.02
        private const val MAX_TURN_STEP_DEG = 0.5

        /**
         * True when a camera change would show: [movedPx] of travel at least [minPx], a bearing turn of [minDeg], or a
         * zoom, tilt or top-padding change big enough for a frame. Smaller changes add up until they show.
         */
        @JvmStatic
        fun cameraMoveVisible(movedPx: Double, dBearingDeg: Double, dZoom: Double, dTiltDeg: Double, dPaddingPx: Double,
                              minPx: Double = 1.0, minDeg: Double = 0.5): Boolean =
            movedPx >= minPx || dBearingDeg >= minDeg || dZoom >= 0.005 || dTiltDeg >= 0.1 || dPaddingPx >= 0.5
    }
}
