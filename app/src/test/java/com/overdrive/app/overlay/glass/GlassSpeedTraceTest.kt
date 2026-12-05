package com.overdrive.app.overlay.glass

import org.junit.Assert.assertEquals
import org.junit.Test

/** #1869: the drive chart bridges a short unknown stretch of speed with a dashed segment. */
class GlassSpeedTraceTest {

    private class Rec : GlassSpeedTrace.Sink {
        val out = ArrayList<String>()
        override fun point(t: Long, kmh: Float) { out.add("p$t:${kmh.toInt()}") }
        override fun endRun(bridged: Boolean) { out.add(if (bridged) "end*" else "end") }
        override fun bridge(t0: Long, kmh0: Float, t1: Long, kmh1: Float) { out.add("b$t0-$t1:${kmh0.toInt()}-${kmh1.toInt()}") }
    }

    private val N = Float.NaN

    private fun plan(t: LongArray, v: FloatArray, from: Long = 0L): List<String> {
        val r = Rec()
        GlassSpeedTrace.plan(t, v, 0, t.size, t.size, from, 6000L, r)
        return r.out
    }

    private fun seconds(n: Int) = LongArray(n) { (it + 1) * 1000L }

    @Test
    fun knownReadingsAreOneRun() {
        assertEquals(listOf("p1000:10", "p2000:20", "p3000:30", "end"),
            plan(seconds(3), floatArrayOf(10f, 20f, 30f)))
    }

    @Test
    fun aShortUnknownStretchIsBridgedToTheNextReadingNotHeldFlat() {
        // 55 then five unknown seconds, then 18: the bridge runs 55 -> 18
        val v = floatArrayOf(50f, 55f, N, N, N, N, N, 18f, 22f)
        assertEquals(listOf("p1000:50", "p2000:55", "end*", "b2000-8000:55-18", "p8000:18", "p9000:22", "end*"),
            plan(seconds(v.size), v))
    }

    @Test
    fun aLoneReadingBetweenUnknownsJoinsBothBridges() {
        val v = floatArrayOf(60f, N, 64f, N, 70f)
        assertEquals(listOf("p1000:60", "end*", "b1000-3000:60-64", "p3000:64", "end*", "b3000-5000:64-70", "p5000:70", "end*"),
            plan(seconds(v.size), v))
    }

    @Test
    fun anUnknownStretchOverFifteenSecondsStillBreaksTheLine() {
        // last known at 1 s, next known at 17 s: 16 s
        val v = FloatArray(17) { N }; v[0] = 40f; v[16] = 45f
        assertEquals(listOf("p1000:40", "end", "p17000:45", "end"), plan(seconds(v.size), v))
        // exactly 15 s is bridged
        val w = FloatArray(16) { N }; w[0] = 40f; w[15] = 45f
        assertEquals(listOf("p1000:40", "end*", "b1000-16000:40-45", "p16000:45", "end*"), plan(seconds(w.size), w))
    }

    @Test
    fun aRealGapInTheSamplesIsNotBridged() {
        // samples stopped for 7 s inside the unknown stretch
        assertEquals(listOf("p1000:30", "end", "p10000:35", "end"),
            plan(longArrayOf(1000L, 2000L, 9000L, 10000L), floatArrayOf(30f, N, N, 35f)))
        // and a plain gap between known readings breaks as before
        assertEquals(listOf("p1000:30", "end", "p8000:35", "end"),
            plan(longArrayOf(1000L, 8000L), floatArrayOf(30f, 35f)))
    }

    @Test
    fun trailingAndLeadingUnknownsEndTheLineAsBefore() {
        assertEquals(listOf("p3000:20", "p4000:25", "end"),
            plan(seconds(6), floatArrayOf(N, N, 20f, 25f, N, N)))
    }

    @Test
    fun readingsBeforeTheWindowAreSkippedAndNegativesClamp() {
        assertEquals(listOf("p3000:0", "end"), plan(seconds(3), floatArrayOf(10f, 20f, -2f), from = 2500L))
    }

    @Test
    fun theRingIsWalkedOldestFirst() {
        val r = Rec()
        // slots: [3 s, 1 s, 2 s], oldest at slot 1
        GlassSpeedTrace.plan(longArrayOf(3000L, 1000L, 2000L), floatArrayOf(30f, 10f, N), 1, 3, 3, 0L, 6000L, r)
        assertEquals(listOf("p1000:10", "end*", "b1000-3000:10-30", "p3000:30", "end*"), r.out)
    }
}
