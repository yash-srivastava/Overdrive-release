package com.overdrive.app.launcher.dilink5.cluster

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.launcher.DI5_DEBUG_DISPLAY
import com.overdrive.app.logging.DaemonLogger
import com.overdrive.app.remoteaccess.KeyFobD50fExperiment
import org.json.JSONObject

/**
 * Opt-in, off by default (#2716): casts on the one cluster display a D50F head unit has. What is drawn there lies behind
 * the car's own cluster picture, which decides whether it is seen: never on the cars of #1750 and #1794, but it is
 * reported to show on firmware 49.1.2.2607286.1. The head unit can't tell, so the driver has to look.
 */
object D50fClusterDisplay {
    const val CONFIG_KEY = "d50fClusterDisplay"
    /** More than the buffers any display cycles through. */
    private const val BLACK_FRAMES = 30
    private const val BLACK_LAST_MS = 100L
    private const val BLACK_LIMIT_MS = 10_000L
    private val logger by lazy { DaemonLogger.getInstance("D50fClusterDisplay") }

    @JvmStatic
    fun isOn(projection: JSONObject?): Boolean = projection?.opt(CONFIG_KEY) == true

    /** Whether a cast may use it now. */
    fun isAllowed(): Boolean = KeyFobD50fExperiment.isD50f() && try {
        isOn(UnifiedConfigManager.loadConfig().optJSONObject("projection"))
    } catch (_: Throwable) {
        false
    }

    /**
     * A cast that ends leaves the display black, not showing a map that stands still: Android gives an emptied display one
     * of its older pictures once more and then nothing, so black is drawn until every buffer holds it. In the app process,
     * on the main thread; nothing on other head units.
     */
    fun leaveBlack(context: Context) {
        if (!KeyFobD50fExperiment.isD50f()) return
        try {
            val app = context.applicationContext
            val display = app.getSystemService(DisplayManager::class.java)?.displays
                ?.firstOrNull { it.name.equals(DI5_DEBUG_DISPLAY, ignoreCase = true) } ?: return
            val onCluster = app.createDisplayContext(display)
            val windows = onCluster.getSystemService(WindowManager::class.java) ?: return
            val main = Handler(Looper.getMainLooper())
            val black = object : View(onCluster) {
                private var drawn = 0
                val remove = Runnable { if (isAttachedToWindow) try { windows.removeViewImmediate(this) } catch (_: Throwable) {} }

                override fun onDraw(canvas: Canvas) {
                    canvas.drawColor(Color.BLACK)
                    if (++drawn < BLACK_FRAMES) postInvalidateOnAnimation() else main.postDelayed(remove, BLACK_LAST_MS)
                }
            }
            windows.addView(black, WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.OPAQUE))
            main.postDelayed(black.remove, BLACK_LIMIT_MS)
        } catch (error: Throwable) {
            logger.warn("D50F cluster display not cleared: ${hostedProjectionFailure(error)}")
        }
    }
}
