package com.overdrive.app.byd.can

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CanDeliveryLagTest {
    private val lag = CanDeliveryLag()
    // The car's frame number; the counter is its low four bits, sent every 50 ms.
    private var sent = 0L

    /** Sends [frames] frames every 50 ms and delivers each [deliver] ms after the one before, from [fromMs]. */
    private fun run(fromMs: Long, frames: Int, deliver: (Int) -> Long = { 50L }): Long {
        var at = fromMs
        for (i in 0 until frames) {
            at += deliver(i)
            lag.note((sent++ and 0xF).toInt(), at)
        }
        return at
    }

    @Test
    fun onTimeFramesWithJitterNeverReadLate() {
        var max = 0L
        // Ten minutes at 20 Hz, each frame up to 45 ms late and still in order (frames are delivered in order).
        for (i in 0 until 12_000) {
            val at = i * 50L + ((i * 7) % 45)
            lag.note((sent++ and 0xF).toInt(), 1_000L + at)
            if (lag.lagMs > max) max = lag.lagMs
        }
        assertTrue(lag.counterTrusted)
        assertTrue("max $max", max < 200)
    }

    @Test
    fun aHalfRateQueueReadsTheGrowingLag() {
        var at = run(0, 60)
        assertTrue(lag.counterTrusted)
        assertEquals(0L, lag.lagMs)
        // Nothing is lost: the frames come in order, one step apart, every 100 ms instead of every 50.
        at = run(at, 200) { 100L }
        assertEquals(10_000.0, lag.lagMs.toDouble(), 200.0)
        // Draining at 40 Hz brings it down again, and a frame earlier than predicted anchors at 0.
        run(at, 300) { 25L }
        assertTrue("${lag.lagMs}", lag.lagMs < 3_000)
    }

    @Test
    fun droppedFramesAreNotLag() {
        val at = run(0, 60)
        // Two of every three frames lost: the counter steps 3 each time, 150 ms apart.
        var t = at
        repeat(100) {
            sent += 2
            t += 150
            lag.note((sent++ and 0xF).toInt(), t)
        }
        assertEquals(0L, lag.lagMs)
    }

    @Test
    fun aCounterThatDoesNotStepOncePerPeriodIsNeverTrusted() {
        // A step every second frame.
        var at = 0L
        repeat(400) { i ->
            at += 50
            lag.note(((i / 2) and 0xF), at)
        }
        assertFalse(lag.counterTrusted)
        // One step per frame, but sent every 100 ms: arrival spans twice the counted periods.
        val slow = CanDeliveryLag()
        at = 0L
        repeat(400) { i ->
            at += 100
            slow.note(i and 0xF, at)
        }
        assertFalse(slow.counterTrusted)
        // Untrusted, a queue reads as nothing.
        repeat(400) { i ->
            at += 200
            slow.note(i and 0xF, at)
        }
        assertEquals(0L, slow.lagMs)
    }

    @Test
    fun aMissedWrapReadsAsLagUntilASteadyFullRateRunStartsOver() {
        val at = run(0, 60)
        // Twenty frames lost in one second: the counter only shows four of them.
        sent += 19
        lag.note((sent++ and 0xF).toInt(), at + 1_000)
        assertEquals(800.0, lag.lagMs.toDouble(), 60.0)
        // Five seconds at the full rate with the lag unchanged: a queue cannot hold its length, so it starts over.
        run(at + 1_000, 200)
        assertEquals(0L, lag.lagMs)
    }

    @Test
    fun aGapOrAResetStartsOverAndKeepsTheTrust() {
        var at = run(0, 60)
        at = run(at, 30) { 100L }
        assertTrue(lag.lagMs > 1_000)
        at += 2_000
        lag.note((sent++ and 0xF).toInt(), at)
        assertEquals(0L, lag.lagMs)
        at = run(at, 30) { 100L }
        assertTrue(lag.lagMs > 1_000)
        lag.reset()
        assertEquals(0L, lag.lagMs)
        lag.note((sent++ and 0xF).toInt(), at + 50)
        run(at + 50, 30) { 100L }
        assertTrue(lag.counterTrusted)
        assertTrue(lag.lagMs > 1_000)
    }

    @Test
    fun theCounterIsBits52To55OfTheBlindSpotPayload() {
        val frame = ByteArray(CanKey.HEADER_BYTES + 8)
        frame[CanKey.HEADER_BYTES + 6] = 0xA7.toByte()
        frame[CanKey.HEADER_BYTES + 7] = 0x03
        assertEquals(0xA, CanDeliveryLag.counterOf(frame))
        assertEquals(-1, CanDeliveryLag.counterOf(ByteArray(CanKey.HEADER_BYTES + 7)))
    }

    @Test
    fun theCounterIsReadAfterADiLink5ClockPrefix() {
        // #2337: a 12-byte payload is a 4-byte clock and then the 8 CAN data bytes.
        val frame = ByteArray(CanKey.HEADER_BYTES + CanKey.CLOCK_PREFIX_BYTES + 8)
        for (i in 0 until CanKey.CLOCK_PREFIX_BYTES) frame[CanKey.HEADER_BYTES + i] = 0xFF.toByte()
        frame[CanKey.HEADER_BYTES + 6] = 0x37 // inside the data now, not the counter byte
        frame[CanKey.HEADER_BYTES + CanKey.CLOCK_PREFIX_BYTES + 6] = 0xB7.toByte()
        assertEquals(0xB, CanDeliveryLag.counterOf(frame))
    }
}
