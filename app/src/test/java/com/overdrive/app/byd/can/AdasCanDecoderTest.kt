package com.overdrive.app.byd.can

import com.overdrive.app.byd.can.AdasCanDecoder.decode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdasCanDecoderTest {
    @Test
    fun bitNIsBitNMod8OfByteNDiv8AndFieldsAreLsbFirst() {
        for (n in 0 until 64) {
            val single = Payload().put(n, 1, 1).bytes
            assertEquals(1 shl (n % 8), single[n / 8].toInt() and 0xff)
            for (m in 0 until 64) assertEquals(if (m == n) 1 else 0, AdasCanDecoder.bits(single, m, 1))
        }
        val bytes = byteArrayOf(0x34, 0x12, 0xab.toByte(), 0, 0, 0, 0, 0x80.toByte())
        assertEquals(0x1234, AdasCanDecoder.bits(bytes, 0, 16))
        assertEquals(0x23, AdasCanDecoder.bits(bytes, 4, 8))
        assertEquals(0xab1, AdasCanDecoder.bits(bytes, 12, 12))
        assertEquals(1, AdasCanDecoder.bits(bytes, 63, 1))
    }

    @Test
    fun blindSpotReadsBothSidesOfByteOne() {
        for (left in 0..3) for (right in 0..3) {
            val payload = Payload(noise = true).put(8, 2, left).put(10, 2, right)
            val reading = decode(frame(0x418, 0, payload)).single() as AdasCanReading.BlindSpot
            assertEquals(BlindSpotLevels(if (left == 3) -1 else left, if (right == 3) -1 else right), reading.levels)
        }
        assertTrue(decode(frame(0x418, 1, Payload())).isEmpty())
        assertTrue(decode(frame(0x418, 0, Payload(), sel2 = 1)).isEmpty())
    }

    @Test
    fun aDiLink5ClockPrefixIsSkippedAndClassicPayloadsAreUnchanged() {
        // #2337, Song Plus EV on DiLink 5: every report is 12 payload bytes, a big-endian millisecond clock and then
        // the CAN data. At 18:47:21 the clock's byte 1 was 0x89 (old reading: left 1, right 2) with both mirrors off.
        val clock = byteArrayOf(0x1E, 0x89.toByte(), 0x00, 0x12)
        fun prefixed(data1: Int) = frame(0x418, 0, Payload()).copyOf(CanKey.HEADER_BYTES) + clock +
            byteArrayOf(0xFD.toByte(), data1.toByte(), 0x55, 0xF0.toByte(), 0, 0, 0, 0)
        assertEquals(CanKey.HEADER_BYTES + CanKey.CLOCK_PREFIX_BYTES, CanKey.dataOffset(prefixed(0x80)))
        val levels = mapOf(0x80 to BlindSpotLevels(0, 0), 0x81 to BlindSpotLevels(1, 0), 0x84 to BlindSpotLevels(0, 1))
        for ((data1, expected) in levels) {
            assertEquals(expected, (decode(prefixed(data1)).single() as AdasCanReading.BlindSpot).levels)
        }
        // A classic 8-byte payload still reads byte 1, and no other length moves the data.
        val classic = frame(0x418, 0, Payload().put(8, 2, 1).put(10, 2, 2))
        assertEquals(CanKey.HEADER_BYTES, CanKey.dataOffset(classic))
        assertEquals(BlindSpotLevels(1, 2), (decode(classic).single() as AdasCanReading.BlindSpot).levels)
        for (extra in listOf(1, 3, 5, 8)) {
            assertEquals(CanKey.HEADER_BYTES, CanKey.dataOffset(classic + ByteArray(extra)))
        }
        // Every report shares the prefix: the ACC set speed decodes from the data, not the clock.
        val acc = Payload().put(44, 4, 5).put(0, 9, 200)
        val accPrefixed = frame(0x32d, 0, Payload()).copyOf(CanKey.HEADER_BYTES) + clock + acc.bytes
        assertEquals(100f, (decode(accPrefixed).single() as AdasCanReading.Acc).state.setKmh)
    }

    @Test
    fun accReportsActiveStatesSetSpeedOnlyWhileActiveAndTheGap() {
        for (state in 0..15) for (gapRaw in 0..7) {
            val payload = Payload(noise = true).put(44, 4, state).put(0, 9, 200).put(13, 3, gapRaw)
            val acc = (decode(frame(0x32d, 0, payload)).single() as AdasCanReading.Acc).state
            val active = state in 3..7
            assertEquals(AccState(active, state, if (active) 100f else null, if (gapRaw in 1..4) gapRaw else null, gapRaw), acc)
        }
        val speeds = mapOf(0 to null, 1 to null, 2 to 1f, 3 to 1.5f, 261 to 130.5f, 480 to 240f, 481 to null, 511 to null)
        for ((raw, kmh) in speeds) {
            val acc = AdasCanDecoder.acc(Payload().put(44, 4, 5).put(0, 9, raw).bytes)!!.state
            assertEquals("raw $raw", kmh, acc.setKmh)
        }
    }

    @Test
    fun laneStateWarnsAtThreeAndEngagesIccAtThree() {
        for (left in 0..3) for (right in 0..3) for (function in 0..3) for (icc in 0..7) {
            val payload = Payload(noise = true).put(4, 2, left).put(34, 2, right).put(6, 2, function).put(36, 3, icc)
            val state = decode(frame(0x316, 0, payload)).single() as AdasCanReading.LaneState
            assertEquals(AdasCanReading.LaneState(left, right, function, icc), state)
            assertEquals(LaneDeparture(left == 3, right == 3), state.departure)
            assertEquals(icc == 3, state.iccEngaged)
        }
    }

    @Test
    fun laneLinesCarryTypeOffsetAndLeftCurvature() {
        val types = listOf(LaneLineType.NONE, LaneLineType.SOLID, LaneLineType.DASHED, LaneLineType.NONE)
        for (mux in 1..2) for (type in 0..3) for (offset in intArrayOf(0, 1, 1792, 2048, 2560, 4095)) {
            for (curve in intArrayOf(0, 1, 2047, 4094, 4095)) {
                val payload = Payload(noise = true).put(0, 8, mux).put(8, 2, type).put(12, 12, offset).put(36, 12, curve)
                val lane = decode(frame(0x297, mux, payload)).single() as AdasCanReading.Lane
                assertEquals(mux == 1, lane.left)
                assertFalse(lane.legacy)
                assertEquals(types[type], lane.line.type)
                assertEquals(offset / 256.0 - 8.0, lane.line.offsetM.toDouble(), 1e-5)
                val expected = if (mux == 2 || curve == 4095) null else curve * 1.5e-5 - 0.03071
                if (expected == null) assertNull(lane.line.curvaturePerM)
                else assertEquals(expected, lane.line.curvaturePerM!!.toDouble(), 1e-6)
            }
        }
        assertEquals(1.0f, AdasCanDecoder.laneLine(1, Payload().put(0, 8, 1).put(12, 12, 2304).bytes)!!.line.offsetM, 0f)
        assertNull(AdasCanDecoder.laneLine(1, Payload().put(0, 8, 2).bytes))
        assertNull(AdasCanDecoder.laneLine(3, Payload().put(0, 8, 3).bytes))
        assertTrue(decode(frame(0x297, 0, Payload())).isEmpty())
    }

    @Test
    fun legacyLanesCarryBothLinesInOneReport() {
        val payload = Payload(noise = true).put(0, 2, 2).put(4, 12, 2816).put(28, 12, 2047).put(2, 2, 1).put(16, 12, 1280)
        val lanes = decode(frame(0x34b, 0, payload)).map { it as AdasCanReading.Lane }
        assertEquals(2, lanes.size)
        val (left, right) = lanes
        assertTrue(left.left && left.legacy && right.legacy && !right.left)
        assertEquals(LaneLineType.DASHED, left.line.type)
        assertEquals(3.0f, left.line.offsetM, 1e-5f)
        assertEquals(2047 * 1.5e-5 - 0.03071, left.line.curvaturePerM!!.toDouble(), 1e-6)
        assertEquals(LaneLineType.SOLID, right.line.type)
        assertEquals(-3.0f, right.line.offsetM, 1e-5f)
        assertNull(right.line.curvaturePerM)
        assertNull(AdasCanDecoder.laneLinesLegacy(Payload().put(28, 12, 4095).bytes)[0].line.curvaturePerM)
    }

    @Test
    fun speedLimitCodesCoverEveryValue() {
        for (raw in 0..31) {
            val expected = when (raw) {
                in 2..25 -> (raw - 1) * 5
                in 26..29 -> 130 + (raw - 26) * 10
                else -> null
            }
            val reading = decode(frame(0x237, 0, Payload(noise = true).put(38, 5, raw))).single()
            assertEquals("raw $raw", AdasCanReading.SpeedLimit(expected), reading)
        }
        assertEquals(5, AdasCanDecoder.limitKmh(2))
        assertEquals(120, AdasCanDecoder.limitKmh(25))
        assertEquals(160, AdasCanDecoder.limitKmh(29))
    }

    @Test
    fun trafficSignCodesAndDisplayState() {
        for (raw in 0..255) for (state in 0..7) {
            val expected = when (raw) {
                in 2..27 -> (raw - 1) * 5
                in 29..31 -> 140 + (raw - 29) * 10
                else -> null
            }
            val sign = decode(frame(0x2b4, 0, Payload(noise = true).put(24, 8, raw).put(5, 3, state))).single()
                as AdasCanReading.TrafficSign
            assertEquals(AdasCanReading.TrafficSign(expected, state), sign)
            assertEquals(expected != null && state in 1..3, sign.shown)
        }
        assertEquals(130, AdasCanDecoder.signKmh(27))
        assertNull(AdasCanDecoder.signKmh(28))
        assertEquals(160, AdasCanDecoder.signKmh(31))
    }

    @Test
    fun frontTargetsDecodeEveryFieldOfEverySlot() {
        val slots = listOf(TargetSlot.FRONT_LEFT, TargetSlot.AHEAD, TargetSlot.FRONT_RIGHT, TargetSlot.AHEAD_2)
        for (mux in 1..4) for (cls in 0..15) for (primary in 0..1) {
            for ((xRaw, yRaw) in listOf(0 to 0, 120 to 100, 240 to 1600, 241 to 100, 120 to 1601, 255 to 2047)) {
                val payload = Payload(noise = true).put(0, 8, mux).put(8, 8, xRaw).put(40, 11, yRaw)
                    .put(20, 4, cls).put(19, 1, primary)
                val slot = decode(frame(0x295, mux, payload)).single() as AdasCanReading.Slot
                checkSlot(slot, slots[mux - 1], cls, primary, xRaw <= 240 && yRaw <= 1600, xRaw * 0.1 - 12, yRaw * 0.1 - 10, false)
            }
        }
        assertTrue(decode(frame(0x295, 5, Payload().put(0, 8, 5))).isEmpty())
        assertTrue(decode(frame(0x295, 1, Payload().put(0, 8, 2))).isEmpty())
    }

    @Test
    fun rearTargetsDecodeEveryFieldOfEverySlot() {
        val slots = listOf(TargetSlot.REAR_LEFT, TargetSlot.BEHIND, TargetSlot.REAR_RIGHT)
        for (mux in 1..3) for (cls in 0..15) for (primary in 0..1) {
            for ((xRaw, yRaw) in listOf(0 to 0, 120 to 100, 240 to 1600, 241 to 100, 120 to 1601)) {
                val payload = Payload(noise = true).put(0, 8, mux).put(8, 8, xRaw).put(16, 11, yRaw)
                    .put(48, 4, cls).put(47, 1, primary)
                val slot = decode(frame(0x291, mux, payload)).single() as AdasCanReading.Slot
                checkSlot(slot, slots[mux - 1], cls, primary, xRaw <= 240 && yRaw <= 1600, xRaw * 0.1 - 12, yRaw * 0.1 - 10, false)
            }
        }
        assertTrue(decode(frame(0x291, 4, Payload().put(0, 8, 4))).isEmpty())
    }

    @Test
    fun legacyTargetsUseWholeBytesForPosition() {
        for ((id, slots) in listOf(
            0x374 to listOf(TargetSlot.FRONT_LEFT, TargetSlot.AHEAD, TargetSlot.FRONT_RIGHT, TargetSlot.AHEAD_2),
            0x36f to listOf(TargetSlot.REAR_LEFT, TargetSlot.BEHIND, TargetSlot.REAR_RIGHT),
        )) {
            for (mux in 1..slots.size) for (cls in 0..15) for (primary in 0..1) {
                for ((xRaw, yRaw) in listOf(0 to 0, 100 to 100, 200 to 200, 201 to 100, 100 to 201)) {
                    val payload = Payload(noise = true).put(0, 8, mux).put(8, 8, xRaw).put(16, 8, yRaw)
                        .put(44, 4, cls).put(43, 1, primary)
                    val slot = decode(frame(id, mux, payload)).single() as AdasCanReading.Slot
                    checkSlot(slot, slots[mux - 1], cls, primary, xRaw <= 200 && yRaw <= 200,
                        (xRaw - 100) / 10.0, yRaw - 100.0, true)
                }
            }
        }
    }

    @Test
    fun shortFramesForeignSelectorsAndOtherIdsAreRejected() {
        val muxed = mapOf(0x295 to 1, 0x291 to 1, 0x374 to 1, 0x36f to 1, 0x297 to 1)
        val plain = listOf(0x418, 0x32d, 0x316, 0x34b, 0x237, 0x2b4)
        for (id in muxed.keys + plain) {
            val mux = muxed[id] ?: 0
            val full = Payload().put(0, 8, mux).bytes
            assertTrue("$id decodes", decode(id, mux, full).isNotEmpty())
            assertTrue("$id short", decode(id, mux, full.copyOf(7)).isEmpty())
            val whole = frame(id, mux, Payload().put(0, 8, mux))
            assertTrue(decode(whole).isNotEmpty())
            assertTrue("$id short frame", decode(whole.copyOf(whole.size - 1)).isEmpty())
            assertTrue("$id header only", decode(whole.copyOf(CanKey.HEADER_BYTES)).isEmpty())
            assertTrue("$id sel2", decode(frame(id, mux, Payload().put(0, 8, mux), sel2 = 2)).isEmpty())
        }
        for (id in plain) assertTrue(decode(frame(id, 1, Payload())).isEmpty())
        for (id in listOf(0x342, 0x180, 0x12d, 0x000)) assertTrue(decode(frame(id, 0, Payload())).isEmpty())
        assertNull(AdasCanDecoder.blindSpot(ByteArray(7)))
        assertNull(AdasCanDecoder.acc(ByteArray(7)))
        assertNull(AdasCanDecoder.laneState(ByteArray(7)))
        assertNull(AdasCanDecoder.speedLimit(ByteArray(7)))
        assertNull(AdasCanDecoder.trafficSign(ByteArray(7)))
        assertNull(AdasCanDecoder.target(0x295, 1, byteArrayOf(1, 0, 0, 0, 0, 0, 0)))
        assertTrue(AdasCanDecoder.laneLinesLegacy(ByteArray(7)).isEmpty())
        assertEquals(1, decode(frame(0x418, 0, Payload()) + byteArrayOf(9, 9)).size)
    }

    private fun checkSlot(
        slot: AdasCanReading.Slot, expectedSlot: TargetSlot, cls: Int, primary: Int, inRange: Boolean,
        x: Double, y: Double, legacy: Boolean,
    ) {
        assertEquals(expectedSlot, slot.slot)
        assertEquals(cls, slot.classRaw)
        assertEquals(legacy, slot.legacy)
        val target = slot.target
        if (cls !in 1..4 || !inRange) {
            assertNull(target)
            return
        }
        target!!
        assertEquals(expectedSlot, target.slot)
        assertEquals(TargetClass.values()[cls - 1], target.cls)
        assertEquals(cls, target.cls.raw)
        assertEquals(primary == 1, target.primary)
        assertEquals(x, target.x.toDouble(), 1e-4)
        assertEquals(y, target.y.toDouble(), 1e-4)
    }

    /** Packs fields LSB first into eight bytes, optionally over all-ones noise. */
    private class Payload(noise: Boolean = false) {
        val bytes = ByteArray(8) { if (noise) -1 else 0 }

        fun put(start: Int, length: Int, value: Int): Payload {
            for (i in 0 until length) {
                val bit = start + i
                val mask = 1 shl (bit % 8)
                val current = bytes[bit / 8].toInt()
                bytes[bit / 8] = (if ((value shr i) and 1 == 1) current or mask else current and mask.inv()).toByte()
            }
            return this
        }
    }

    private fun frame(id: Int, sel1: Int, payload: Payload, sel2: Int = 0): ByteArray =
        byteArrayOf((id ushr 24).toByte(), (id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte(), sel1.toByte(), sel2.toByte()) +
            payload.bytes
}
