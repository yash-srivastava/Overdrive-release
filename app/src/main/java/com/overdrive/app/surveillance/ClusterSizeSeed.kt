package com.overdrive.app.surveillance

import java.util.Locale

/**
 * Default cluster size-profile opcode (29 = 8.8", 30 = 12.3", 31 = 10.25") for a car whose owner has not picked one.
 * The cluster's own `ro.clu.size` comes first; when it is missing or unrecognised the model-name mapping decides, as
 * it did before. Only a seed: a saved `clusterSizeProfile` always wins.
 */
object ClusterSizeSeed {
    const val SIZE_8_8 = 29
    const val SIZE_12_3 = 30
    const val SIZE_10_25 = 31

    /** [profile] is the opcode to use; [source] says where it came from, for the log. */
    data class Seed(val profile: Int, val source: String)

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

    /**
     * The model-name mapping used before `ro.clu.size` was read: Atto/Yuan-class small cluster 8.8", larger
     * Han/Tang/Song/Seal-U/DM-i 12.3", anything else the verified Seal 10.25".
     */
    fun fromModel(model: String?): Int {
        val lo = (model ?: "").lowercase(Locale.US)
        if (lo.contains("atto") || lo.contains("yuan")) return SIZE_8_8
        if (lo.contains("han") || lo.contains("tang") || lo.contains("song") || lo.contains("seal-u") ||
            lo.contains("seal u") || lo.contains("dm-i") || lo.contains("dmi")) return SIZE_12_3
        return SIZE_10_25
    }

    /**
     * `ro.clu.size` when it names a size, else the model mapping. A car reporting no cluster keeps the model
     * mapping: no size opcode can help it, and a wrong report must not change a working cluster.
     */
    fun resolve(cluSize: String?, model: String?): Seed = when (val c = parseCluSize(cluSize)) {
        is CluSize.Profile -> Seed(c.opcode, "ro.clu.size=${cluSize?.trim()}")
        CluSize.NoCluster -> Seed(fromModel(model), "model (ro.clu.size=0, no cluster reported)")
        null -> Seed(fromModel(model), if (cluSize.isNullOrBlank()) "model" else "model (ro.clu.size unrecognised)")
    }
}
