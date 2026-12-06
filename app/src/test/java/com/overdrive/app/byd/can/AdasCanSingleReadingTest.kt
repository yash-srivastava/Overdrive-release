package com.overdrive.app.byd.can

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

/**
 * The per-frame path reads what decode() read when every report was a list: one reading (or none) for every report
 * but the legacy lanes, from the first 8 payload bytes, whatever the frame's length.
 */
class AdasCanSingleReadingTest {

    /** decode(id, mux, payload) as it was: a list per report. */
    private fun formerDecode(id: Int, mux: Int, payload: ByteArray): List<AdasCanReading> {
        if (payload.size < AdasCanDecoder.PAYLOAD_BYTES) return emptyList()
        return when (id) {
            AdasCanDecoder.FRONT_TARGETS, AdasCanDecoder.REAR_TARGETS, AdasCanDecoder.FRONT_TARGETS_LEGACY,
            AdasCanDecoder.REAR_TARGETS_LEGACY -> listOfNotNull(AdasCanDecoder.target(id, mux, payload))
            AdasCanDecoder.LANE_LINES -> listOfNotNull(AdasCanDecoder.laneLine(mux, payload))
            else -> if (mux != 0) emptyList() else when (id) {
                AdasCanDecoder.BLIND_SPOT -> listOfNotNull(AdasCanDecoder.blindSpot(payload))
                AdasCanDecoder.ACC -> listOfNotNull(AdasCanDecoder.acc(payload))
                AdasCanDecoder.LANE_STATE -> listOfNotNull(AdasCanDecoder.laneState(payload))
                AdasCanDecoder.LANE_LINES_LEGACY -> AdasCanDecoder.laneLinesLegacy(payload)
                AdasCanDecoder.SPEED_LIMIT -> listOfNotNull(AdasCanDecoder.speedLimit(payload))
                AdasCanDecoder.TRAFFIC_SIGN -> listOfNotNull(AdasCanDecoder.trafficSign(payload))
                else -> emptyList()
            }
        }
    }

    private val ids = intArrayOf(AdasCanDecoder.FRONT_TARGETS, AdasCanDecoder.REAR_TARGETS, AdasCanDecoder.FRONT_TARGETS_LEGACY,
        AdasCanDecoder.REAR_TARGETS_LEGACY, AdasCanDecoder.LANE_LINES, AdasCanDecoder.LANE_LINES_LEGACY,
        AdasCanDecoder.LANE_STATE, AdasCanDecoder.ACC, AdasCanDecoder.SPEED_LIMIT, AdasCanDecoder.TRAFFIC_SIGN,
        AdasCanDecoder.BLIND_SPOT, 0x123, 0x316 + 1)

    @Test fun everyReportReadsAsTheListDid() {
        val random = Random(1206)
        repeat(40_000) {
            val id = ids[random.nextInt(ids.size)]
            val mux = if (random.nextInt(3) == 0) 0 else random.nextInt(0, 8)
            val payload = random.nextBytes(AdasCanDecoder.PAYLOAD_BYTES + random.nextInt(0, 3) * 4)
            if (random.nextBoolean()) payload[0] = mux.toByte()
            val expected = formerDecode(id, mux, payload)
            assertEquals(expected, AdasCanDecoder.decode(id, mux, payload))
            if (id != AdasCanDecoder.LANE_LINES_LEGACY) {
                assertEquals(expected.singleOrNull(), AdasCanDecoder.single(id, mux, payload))
                assertEquals(expected.singleOrNull(), AdasCanDecoder.single(id, mux, payload.copyOf(AdasCanDecoder.PAYLOAD_BYTES)))
            }
        }
    }

    @Test fun theStateReadsOnlyWholeReportsAndTheirFirstEightBytes() {
        val random = Random(612)
        val longer = AdasCanState { }
        val exact = AdasCanState { }
        val refused = AdasCanState { }
        var now = 0L
        repeat(20_000) {
            val id = ids[random.nextInt(ids.size)]
            val mux = if (random.nextInt(3) == 0) 0 else random.nextInt(0, 8)
            val payload = random.nextBytes(AdasCanDecoder.PAYLOAD_BYTES)
            if (random.nextBoolean()) payload[0] = mux.toByte()
            val frame = ByteArray(CanKey.HEADER_BYTES + payload.size + 8)
            frame[0] = (id ushr 24).toByte(); frame[1] = (id ushr 16).toByte(); frame[2] = (id ushr 8).toByte(); frame[3] = id.toByte()
            frame[4] = mux.toByte()
            payload.copyInto(frame, CanKey.HEADER_BYTES)
            random.nextBytes(frame, CanKey.HEADER_BYTES + payload.size, frame.size)
            now += random.nextLong(0, 40)
            longer.accept(frame, now)
            exact.accept(frame.copyOf(CanKey.HEADER_BYTES + AdasCanDecoder.PAYLOAD_BYTES), now)
            // A foreign second selector and a short frame decode to nothing, as decode(frame) read them.
            refused.accept(frame.copyOf().also { it[5] = 1 }, now)
            refused.accept(frame.copyOf(CanKey.HEADER_BYTES + AdasCanDecoder.PAYLOAD_BYTES - 1), now)
            assertEquals(exact.snapshot(now), longer.snapshot(now))
            assertEquals(exact.snapshot(now, tsrOnChange = true, limitOnChange = true),
                longer.snapshot(now, tsrOnChange = true, limitOnChange = true))
            val none = refused.snapshot(now)
            assertEquals(AdasCanSnapshot(now, null, null, null, null, null, null, null, emptyList(), emptySet()), none)
        }
    }
}
