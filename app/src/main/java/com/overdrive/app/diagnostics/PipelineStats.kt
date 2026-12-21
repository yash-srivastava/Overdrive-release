package com.overdrive.app.diagnostics

import org.json.JSONArray
import org.json.JSONObject

/** Fixed storage per active sampler. Camera threads update only primitive counters. */
class PipelineStats internal constructor() {
    private val names = listOf("callback", "acquired", "empty", "cadenceSkip", "bindFailed", "clockFallback",
        "bind", "queueReplaced", "codecInputLag", "noBuffer", "busy", "inputFailed", "direct", "remap",
        "overlay", "nativeFailed", "codecOutput", "packetAge", "write", "writeTime", "writeFailed",
        "segmentFirstWrite", "ringFull", "fenceFailed", "fencePending", "finish", "lockWait", "lockHeld")

    private var counts = LongArray(names.size * WIDTH)
    private var generation = -1L
    private var transitions = 0
    private var edge = -1L
    private var firstMask = 0
    private var samples = 0
    private var changed = false

    @Synchronized internal fun edge(now: Long) {
        edge = now
        firstMask = 0
    }

    @Synchronized internal fun generation(id: Long) {
        if (id != generation) {
            if (generation >= 0 && changed) transitions++
            generation = id
        }
    }

    @Synchronized internal fun add(stage: Int, ns: Long, now: Long = -1) {
        val i = stage * WIDTH
        changed = true
        counts[i]++
        if (ns >= 0) {
            counts[i+1] += ns
            counts[i+2] = maxOf(counts[i+2], ns)
            val bin = when {
                ns < 5_000_000 -> 3
                ns < 16_000_000 -> 4
                ns < 33_000_000 -> 5
                ns < 67_000_000 -> 6
                else -> 7
            }
            counts[i+bin]++
        }
        if (edge >= 0 && now >= edge && firstMask and (1 shl stage) == 0) {
            counts[i+8] = now - edge + 1
            firstMask = firstMask or (1 shl stage)
        }
    }

    @Synchronized internal fun sample() = samples++ and 15 == 0

    internal fun drain(ms: Long): JSONObject? {
        // Producers can hold camera locks. Only swap the arrays under their monitor.
        val next = LongArray(names.size * WIDTH)
        val data: LongArray
        val id: Long
        val mixed: Int
        synchronized(this) {
            if (!changed) return null
            data = counts
            counts = next
            id = generation
            mixed = transitions
            transitions = 0
            changed = false
        }
        val row = JSONObject().put("windowMs", ms).put("generation", id).put("generationChanges", mixed)
        val stages = JSONObject()
        names.forEachIndexed { index, name ->
            val i = index * WIDTH
            if (data[i] == 0L) return@forEachIndexed
            val stat = JSONObject().put("count", data[i])
            if ((3..7).any { data[i+it] != 0L }) {
                stat.put("totalNs", data[i+1]).put("maxNs", data[i+2])
                    .put("bins5_16_33_67ms", JSONArray((3..7).map { data[i+it] }))
            }
            if (data[i+8] != 0L) stat.put("firstAfterAccMs", data[i+8] - 1)
            stages.put(name, stat)
        }
        if (data[WRITE_FAILED * WIDTH] > 0) row.flag("mux_write_failed")
        if (data[QUEUE_REPLACED * WIDTH] > 0) row.flag("record_queue_replaced")
        return row.put("stages", stages)
    }

    companion object {
        const val CALLBACK = 0
        const val ACQUIRED = 1
        const val EMPTY = 2
        const val SKIPPED = 3
        const val BIND_FAILED = 4
        const val CLOCK_FALLBACK = 5
        const val BIND = 6
        const val QUEUE_REPLACED = 7
        const val CODEC_INPUT = 8
        const val NO_BUFFER = 9
        const val BUSY = 10
        const val INPUT_FAILED = 11
        const val DIRECT = 12
        const val REMAP = 13
        const val OVERLAY = 14
        const val NATIVE_FAILED = 15
        const val CODEC_OUTPUT = 16
        const val PACKET_AGE = 17
        const val WRITE = 18
        const val WRITE_TIME = 19
        const val WRITE_FAILED = 20
        const val FIRST_WRITE = 21
        const val RING_FULL = 22
        const val FENCE_FAILED = 23
        const val FENCE_PENDING = 24
        const val FINISH = 25
        const val LOCK_WAIT = 26
        const val LOCK_HELD = 27
        private const val WIDTH = 9
        @JvmStatic fun count(stage: Int) {
            val stats = DebugTrace.sampler?.pipeline ?: return
            val ms = if (stage == ACQUIRED || stage == CODEC_OUTPUT || stage == WRITE)
                android.os.SystemClock.elapsedRealtime() else -1L
            stats.add(stage, -1, ms)
        }

        @JvmStatic fun timing(stage: Int, ns: Long) {
            DebugTrace.sampler?.pipeline?.add(stage, ns)
        }

        @JvmStatic fun startWrite() = if (DebugTrace.sampler?.pipeline?.sample() == true) System.nanoTime() else 0L

        @JvmStatic fun generationChanged(id: Long) {
            DebugTrace.sampler?.pipeline?.generation(id)
        }
    }
}
