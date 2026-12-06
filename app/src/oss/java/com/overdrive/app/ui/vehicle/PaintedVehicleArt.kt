package com.overdrive.app.ui.vehicle

import android.content.Context
import android.graphics.Bitmap

/**
 * The open-source build has no car renderer: the dashboard keeps its stock picture. (The full build bakes the selected
 * model in the owner's paint and interior colour here.)
 */
object PaintedVehicleArt {
    fun interface Pending {
        fun cancel()
    }

    fun request(context: Context, modelId: String, paintHex: String?, interiorHex: String?, widthPx: Int, night: Boolean, done: (Bitmap?) -> Unit): Pending {
        done(null)
        return Pending {}
    }
}
