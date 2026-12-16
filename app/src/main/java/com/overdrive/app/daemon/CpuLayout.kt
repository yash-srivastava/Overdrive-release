package com.overdrive.app.daemon

import java.io.File
import java.util.Locale

/**
 * The head unit's cores in tiers, slowest first, by `cpu_capacity` (else `cpufreq/cpuinfo_max_freq`): cores within 5%
 * of a tier's first share it. [fast] is where TIME_CRITICAL threads go: the top tier, joined by the tier below while it
 * is a single core (a lone prime core is too few for every time-critical thread), never the lowest. One tier, or no
 * readings, is no placement ([fast] 0).
 */
class CpuLayout internal constructor(
    /** Every possible core. */
    @JvmField val allMask: Long,
    /** Slowest first. */
    @JvmField val tiers: List<Tier>,
    private val missing: String = "",
) {
    /** A tier's cores; [capacity] and [maxKHz] are 0 where unknown. */
    class Tier(@JvmField val mask: Long, @JvmField val capacity: Int, @JvmField val maxKHz: Int)

    @JvmField val fast: Long = if (tiers.size < 2) 0L else {
        var m = tiers.last().mask
        var below = tiers.size - 2
        while (java.lang.Long.bitCount(m) < 2 && below >= 1) m = m or tiers[below--].mask
        m
    }

    val cores: Int get() = java.lang.Long.bitCount(allMask)

    /** `8 cores, efficient 0-3 (1.80 GHz, cap 572), fast 4-7 (2.02 GHz, cap 1024)`. */
    fun describe(): String {
        if (tiers.isEmpty()) return "$cores cores, $missing: no placement"
        if (tiers.size == 1) return "$cores cores, one cluster ${list(allMask)}${spec(tiers[0])}: no placement"
        val b = StringBuilder().append(cores).append(" cores")
        for ((i, t) in tiers.withIndex()) b.append(", ").append(tierName(i)).append(' ').append(list(t.mask)).append(spec(t))
        if (fast != tiers.last().mask) b.append("; time-critical threads on ").append(list(fast))
        return b.toString()
    }

    /** "efficient", "mid" (or "mid 1", "mid 2"...), "fast". */
    fun tierName(i: Int): String = when {
        i == 0 -> "efficient"
        i == tiers.size - 1 -> "fast"
        tiers.size == 3 -> "mid"
        else -> "mid $i"
    }

    private fun spec(t: Tier): String {
        val parts = ArrayList<String>(2)
        if (t.maxKHz > 0) parts += String.format(Locale.ROOT, "%.2f GHz", t.maxKHz / 1e6)
        if (t.capacity > 0) parts += "cap ${t.capacity}"
        return if (parts.isEmpty()) "" else parts.joinToString(", ", " (", ")")
    }

    companion object {
        /** Reads [cpuDir] (`/sys/devices/system/cpu`). Never throws. */
        @JvmStatic
        @JvmOverloads
        fun read(cpuDir: File = File("/sys/devices/system/cpu")): CpuLayout {
            var possible = text(File(cpuDir, "possible"))?.let { parseList(it) } ?: 0L
            if (possible == 0L) {
                for (name in cpuDir.list() ?: emptyArray()) {
                    val n = if (name.startsWith("cpu")) name.substring(3).toIntOrNull() else null
                    if (n != null && n in 0..62) possible = possible or (1L shl n)
                }
            }
            val n = 64 - java.lang.Long.numberOfLeadingZeros(possible)
            val capacity = IntArray(n)
            val maxKHz = IntArray(n)
            for (cpu in 0 until n) {
                if (possible and (1L shl cpu) == 0L) continue
                capacity[cpu] = text(File(cpuDir, "cpu$cpu/cpu_capacity"))?.toIntOrNull() ?: 0
                maxKHz[cpu] = text(File(cpuDir, "cpu$cpu/cpufreq/cpuinfo_max_freq"))?.toIntOrNull() ?: 0
            }
            return of(possible, capacity, maxKHz)
        }

        /** The tiers of [possible] from per-core readings (index = core; 0 = unknown). */
        @JvmStatic
        fun of(possible: Long, capacity: IntArray, maxKHz: IntArray): CpuLayout {
            val cpus = (0..62).filter { possible and (1L shl it) != 0L }
            if (cpus.isEmpty()) return CpuLayout(possible, emptyList(), "no cores listed")
            val key = when {
                cpus.all { it < capacity.size && capacity[it] > 0 } -> capacity
                cpus.all { it < maxKHz.size && maxKHz[it] > 0 } -> maxKHz
                else -> return CpuLayout(possible, emptyList(), "no capacity or frequency readings")
            }
            val tiers = ArrayList<Tier>()
            var mask = 0L
            var first = 0
            var cap = 0
            var khz = 0
            for (cpu in cpus.sortedWith(compareBy<Int>({ key[it] }, { it }))) {
                if (mask != 0L && key[cpu].toLong() * 100 > first.toLong() * 105) {
                    tiers += Tier(mask, cap, khz)
                    mask = 0L; cap = 0; khz = 0
                }
                if (mask == 0L) first = key[cpu]
                mask = mask or (1L shl cpu)
                cap = maxOf(cap, capacity.getOrElse(cpu) { 0 })
                khz = maxOf(khz, maxKHz.getOrElse(cpu) { 0 })
            }
            tiers += Tier(mask, cap, khz)
            return CpuLayout(possible, tiers)
        }

        /** A kernel cpu list ("0-3,6") as a mask; 0 when it cannot be read. */
        @JvmStatic
        fun parseList(text: String): Long {
            var mask = 0L
            for (part in text.trim().split(',')) {
                if (part.isEmpty()) continue
                val dash = part.indexOf('-')
                val lo = (if (dash < 0) part else part.substring(0, dash)).trim().toIntOrNull() ?: return 0L
                val hi = (if (dash < 0) part else part.substring(dash + 1)).trim().toIntOrNull() ?: return 0L
                if (lo < 0 || hi > 62 || lo > hi) return 0L
                for (c in lo..hi) mask = mask or (1L shl c)
            }
            return mask
        }

        /** A mask as a kernel cpu list: 0xf0 is "4-7", 0x2d is "0,2-3,5". */
        @JvmStatic
        fun list(mask: Long): String {
            val b = StringBuilder()
            var c = 0
            while (c < 63) {
                if (mask and (1L shl c) == 0L) { c++; continue }
                var end = c
                while (end + 1 < 63 && mask and (1L shl (end + 1)) != 0L) end++
                if (b.isNotEmpty()) b.append(',')
                b.append(c)
                if (end > c) b.append('-').append(end)
                c = end + 1
            }
            return if (b.isEmpty()) "none" else b.toString()
        }

        private fun text(f: File): String? = try {
            f.readText().trim()
        } catch (unreadable: Exception) {
            null
        }
    }
}
