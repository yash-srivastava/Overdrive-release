package com.overdrive.app.ui.util

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * M3 BottomSheetDialog (ThemeOverlay.Material3.BottomSheetDialog) enables
 * edge-to-edge by default, laying the sheet content out BEHIND the system
 * navigation bar — on the head unit this hides the bottom of the sheet
 * (e.g. the recordings filter sheet's Apply button) under the native bar.
 *
 * [padForNavigationBar] pads the sheet root so its last control ends exactly
 * where the bars at the bottom of the window begin. Once the sheet is laid
 * out it measures that from where the sheet sits instead of adding the
 * navigation-bar inset: with OverDrive's system bar up, Android 10 shrinks
 * the display with overscan, an edge-to-edge window's decor already insets
 * its content by that overscan, and the reported inset still counts it, so
 * adding the inset would leave a gap the size of the overscan above the bar.
 * Idempotent: sets absolute padding, and a layout that leaves the sheet where
 * it is changes nothing. If the window never dispatches insets
 * (non-edge-to-edge devices/themes) the sheet renders exactly as before.
 */
object SheetInsets {

    @JvmStatic
    fun padForNavigationBar(root: View) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            apply(v, insets)
            insets
        }
        // Where the sheet ends is only known after a layout: settle the padding then.
        root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            ViewCompat.getRootWindowInsets(v)?.let { apply(v, it) }
        }
    }

    private fun apply(v: View, insets: WindowInsetsCompat) {
        val bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
        val rootBars = ViewCompat.getRootWindowInsets(v)
            ?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: bars
        val pad = if (v.isLaidOut && v.height > 0) {
            // The window's bars begin rootBars above its bottom; the sheet ends at its laid-out bottom
            // (offsets included, animations' translations not).
            (bottomInWindow(v) - (v.rootView.height - rootBars)).coerceIn(0, maxOf(bars, rootBars))
        } else {
            bars
        }
        if (v.paddingBottom != pad) v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, pad)
    }

    private fun bottomInWindow(v: View): Int {
        var y = v.bottom
        var p = v.parent
        while (p is View) {
            y += p.top - p.scrollY
            p = p.parent
        }
        return y
    }
}
