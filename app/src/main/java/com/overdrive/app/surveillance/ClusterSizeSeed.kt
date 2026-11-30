package com.overdrive.app.surveillance

import org.json.JSONObject
import java.util.Locale

/**
 * Default cluster size-profile opcode (29 = 8.8", 30 = 12.3", 31 = 10.25") for a car whose owner has not picked one.
 * A model the name mapping recognises keeps its size; `ro.clu.size` only fills in where the mapping has no match.
 */
object ClusterSizeSeed {
    const val SIZE_8_8 = 29
    const val SIZE_12_3 = 30
    const val SIZE_10_25 = 31
    private const val KEY = "clusterSizeProfile"

    /** [profile] is the opcode to use; [source] says where it came from; [disagreement] is set when the two differ. */
    data class Seed(val profile: Int, val source: String, val disagreement: String? = null)

    /** What `ro.clu.size` reports: a profile, no cluster at all, or nothing usable (null). */
    sealed class CluSize {
        data class Profile(val opcode: Int) : CluSize()
        object NoCluster : CluSize()
    }

    fun parseCluSize(value: String?): CluSize? = when (value?.trim()) {
        "88" -> CluSize.Profile(SIZE_8_8)
        "102", "103", "1025" -> CluSize.Profile(SIZE_10_25)
        "123" -> CluSize.Profile(SIZE_12_3)
        "0" -> CluSize.NoCluster
        else -> null
    }

    /** The name mapping's own match: Atto/Yuan-class 8.8", Han/Tang/Song/Seal-U/DM-i 12.3"; null when nothing matches. */
    fun modelMatch(model: String?): Int? {
        val lo = (model ?: "").lowercase(Locale.US)
        if (lo.contains("atto") || lo.contains("yuan")) return SIZE_8_8
        if (lo.contains("han") || lo.contains("tang") || lo.contains("song") || lo.contains("seal-u") ||
            lo.contains("seal u") || lo.contains("dm-i") || lo.contains("dmi")) return SIZE_12_3
        return null
    }

    /** The mapping used before `ro.clu.size` was read: a match, else the verified Seal's 10.25". */
    fun fromModel(model: String?): Int = modelMatch(model) ?: SIZE_10_25

    /**
     * The model's match wins, so a car whose cluster works today keeps its size; `ro.clu.size` names the size only
     * where the mapping fell through to its 10.25" default. A report of no cluster changes nothing.
     */
    fun resolve(cluSize: String?, model: String?): Seed {
        val clu = parseCluSize(cluSize)
        val v = cluSize?.trim()
        modelMatch(model)?.let { byModel ->
            val other = (clu as? CluSize.Profile)?.opcode?.takeIf { it != byModel }
            return Seed(byModel, "model", other?.let { "ro.clu.size=$v suggests $it" })
        }
        return when (clu) {
            is CluSize.Profile -> Seed(clu.opcode, "ro.clu.size=$v (model unmatched)",
                if (clu.opcode != SIZE_10_25) "model default $SIZE_10_25" else null)
            CluSize.NoCluster -> Seed(SIZE_10_25, "model default (ro.clu.size=0, no cluster reported)")
            null -> Seed(SIZE_10_25, if (cluSize.isNullOrBlank()) "model default" else "model default (ro.clu.size unrecognised)")
        }
    }

    /** The size the open sequence uses; [saved] only when a stored value parsed; [rejected] is an out-of-range one. */
    data class Resolved(val profile: Int, val saved: Boolean, val rejected: Int? = null)

    /**
     * A stored clusterSizeProfile that parses, blindspot before surveillance (as optInt reads them), else [seed]. A value
     * other than 0 (skip the size step) or 29/30/31 falls back to [seed].
     */
    fun resolveSaved(surveillance: JSONObject?, blindspot: JSONObject?, seed: Int): Resolved {
        val v = stored(blindspot) ?: stored(surveillance) ?: return Resolved(seed, saved = false)
        return if (v == 0 || v == SIZE_8_8 || v == SIZE_12_3 || v == SIZE_10_25) Resolved(v, saved = true)
        else Resolved(seed, saved = false, rejected = v)
    }

    // Two fallbacks agree only when optInt really read a number, with org.json's own parsing rules.
    private fun stored(o: JSONObject?): Int? {
        if (o == null) return null
        val a = o.optInt(KEY, Int.MIN_VALUE)
        return a.takeIf { it == o.optInt(KEY, Int.MAX_VALUE) }
    }
}
