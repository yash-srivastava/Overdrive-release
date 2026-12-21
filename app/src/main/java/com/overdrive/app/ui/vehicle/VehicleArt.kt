package com.overdrive.app.ui.vehicle

import androidx.annotation.DrawableRes
import com.overdrive.app.R
import java.util.Locale

/**
 * Maps a selected vehicle model id to its dashboard render.
 *
 * Ids arrive from /api/models/selected, but the id space is wider than
 * models/manifest.json: a manually selected or HAL-reported model can be
 * anything DashboardFragment.modelDisplayName knows about.
 */
object VehicleArt {

    /** @return the render for [modelId], or the generic fallback. */
    @DrawableRes
    fun drawableFor(modelId: String?): Int = when (normalize(modelId)) {
        // seal6ev (#2095): no render or mesh of its own yet, so it shows the Seal, the same
        // stand-in its 3D views draw (its manifest entry points at the bundled seal.glb).
        // Qin L DM-i (#2428) also uses the Seal stand-in, the same bundled mesh as seal6ev.
        "seal", "seal6ev", "qinldmi" -> R.drawable.vehicle_seal
        "sealion7" -> R.drawable.vehicle_sealion7
        // Same body as the Seal U; only the drivetrain differs. The Song Plus EV is the Seal U's
        // home-market name (#2336).
        "sealu", "sealudmi", "songplusev" -> R.drawable.vehicle_seal_u
        "dolphin" -> R.drawable.vehicle_dolphin
        "atto3" -> R.drawable.vehicle_atto3
        "atto3evo" -> R.drawable.vehicle_atto3_evo
        "atto2" -> R.drawable.vehicle_atto2
        "han" -> R.drawable.vehicle_han
        "tang" -> R.drawable.vehicle_tang
        "m6" -> R.drawable.vehicle_m6
        "seagull" -> R.drawable.vehicle_seagull
        // King GS is the export name of the Destroyer 05 / Seal 5 DM-i.
        "destroyer", "destroyer05", "king", "kinggs" -> R.drawable.vehicle_destroyer05
        // Own still; the 3D views keep seal.glb until a shark model ships.
        "shark" -> R.drawable.vehicle_shark
        else -> R.drawable.vehicle_fallback
    }

    /** Folds separator styles, so "seal-u", "seal_u" and "Seal U" all match. */
    private fun normalize(modelId: String?): String =
        modelId?.lowercase(Locale.US)?.filter(Char::isLetterOrDigit) ?: ""
}
