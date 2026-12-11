package com.overdrive.app.overlay.glass

import android.app.Dialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt

/**
 * Android 12+: the screen behind one widget's glass blurred, as the host's glass is ([GlassEnv.blurPx]). A window's
 * own blur-behind blurs the whole screen behind it, so the blur sits in a window of its own exactly under the glass: a
 * media panel of the widget's window (drawn just behind it, moving with it), whose background blurs what is behind it
 * within its rounded bounds ([android.view.Window.setBackgroundBlurRadius]). Shown only while the widget is still (not
 * entering, leaving or changing shape); gone with it. Main thread.
 */
@RequiresApi(Build.VERSION_CODES.S)
internal class GlassBlurPlate(private val context: Context) {
    private var dialog: Dialog? = null
    private var token: IBinder? = null
    private var shownX = Int.MIN_VALUE
    private var shownY = Int.MIN_VALUE
    private var shownW = -1
    private var shownH = -1
    private var shownCorner = -1f
    private var shownRadius = -1
    private var visible = false
    private val background = GradientDrawable().apply { setColor(0) }

    /**
     * The plate for glass at ([x], [y]) in the window [parent] (px, [w]×[h], corners [corner] px), blurring [radius] px;
     * hidden unless [show].
     */
    fun update(parent: IBinder?, x: Int, y: Int, w: Int, h: Int, corner: Float, radius: Int, show: Boolean) {
        if (parent == null || radius <= 0 || w <= 0 || h <= 0) {
            if (parent == null || radius <= 0) release() else hide()
            return
        }
        if (dialog == null || parent !== token) {
            release()
            if (!show) return
            dialog = make(parent) ?: return
            token = parent
        }
        val d = dialog ?: return
        val win = d.window ?: return
        if (x != shownX || y != shownY || w != shownW || h != shownH) {
            val lp = win.attributes
            lp.x = x; lp.y = y; lp.width = w; lp.height = h
            win.attributes = lp
            shownX = x; shownY = y; shownW = w; shownH = h
        }
        if (corner != shownCorner) {
            background.cornerRadius = corner
            // the window takes the blur's rounding from its background's outline: set it again for the new corners
            win.setBackgroundDrawable(background)
            shownCorner = corner
        }
        if (radius != shownRadius) {
            try { win.setBackgroundBlurRadius(radius) } catch (e: RuntimeException) { Log.w(TAG, "blur: ${e.message}"); release(); return }
            shownRadius = radius
        }
        if (show != visible) {
            try { if (show) d.show() else d.hide() } catch (e: RuntimeException) { Log.w(TAG, "plate: ${e.message}"); release(); return }
            visible = show
        }
    }

    fun hide() {
        val d = dialog ?: return
        if (!visible) return
        try { d.hide() } catch (_: RuntimeException) { }
        visible = false
    }

    fun release() {
        val d = dialog
        dialog = null
        token = null
        visible = false
        shownX = Int.MIN_VALUE; shownY = Int.MIN_VALUE; shownW = -1; shownH = -1; shownCorner = -1f; shownRadius = -1
        if (d != null) try { d.dismiss() } catch (_: RuntimeException) { }
    }

    private fun make(parent: IBinder): Dialog? = try {
        Dialog(context, android.R.style.Theme_Translucent_NoTitleBar).apply {
            setCancelable(false)
            setCanceledOnTouchOutside(false)
            val win = window ?: return null
            win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val lp = win.attributes
            // a panel of the widget's window that draws just behind it, moving with it
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_MEDIA
            lp.token = parent
            lp.title = "GlassBlur"
            lp.gravity = Gravity.TOP or Gravity.START
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            lp.dimAmount = 0f
            lp.windowAnimations = 0
            win.attributes = lp
            win.setBackgroundDrawable(background)
            // the decor holds the blur: made now, so the radius can be set before the plate first shows
            win.decorView
            // a full-screen theme lays its window out in the screen: this one goes by its widget's window
            win.clearFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR)
        }
    } catch (e: RuntimeException) {
        Log.w(TAG, "no blur plate: ${e.message}")
        null
    }

    private companion object {
        const val TAG = "GlassBlur"
    }
}

/** A widget's glass in its window, for its [GlassBlurPlate]: rounded px, the shell's place as laid out (no animation). */
@RequiresApi(Build.VERSION_CODES.S)
internal fun GlassBlurPlate.place(view: GlassWidgetView, radius: Int, show: Boolean, loc: IntArray) {
    view.getLocationInWindow(loc)
    // the plate syncs only while the widget is still, so its place in the window is where it was laid out
    update(view.windowToken, loc[0] + view.glassLeftPx.roundToInt(), loc[1] + view.glassTopPx.roundToInt(),
        view.glassWPx.roundToInt(), view.glassHPx.roundToInt(), view.glassRadiusPx, radius, show)
}
