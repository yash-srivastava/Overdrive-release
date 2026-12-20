package com.overdrive.app.byd.can

/**
 * Pure decoders for the ADAS reports. Payload bits are numbered LSB first: bit n is bit n % 8 of byte n / 8,
 * and a field's first bit is its least significant. Multiplexed payloads repeat the mux in byte 0.
 * Bit positions come from field research; scales and enums are unverified on the car.
 */
object AdasCanDecoder {
    const val FRONT_TARGETS = 0x295
    const val REAR_TARGETS = 0x291
    const val FRONT_TARGETS_LEGACY = 0x374
    const val REAR_TARGETS_LEGACY = 0x36F
    const val LANE_LINES = 0x297
    const val LANE_LINES_LEGACY = 0x34B
    const val LANE_STATE = 0x316
    const val ACC = 0x32D
    const val SPEED_LIMIT = 0x237
    const val TRAFFIC_SIGN = 0x2B4
    const val BLIND_SPOT = 0x418
    const val PAYLOAD_BYTES = 8

    /** A whole report: header and payload. Empty for other IDs, foreign selectors and short frames. */
    @JvmStatic
    fun decode(frame: ByteArray): List<AdasCanReading> {
        val data = CanKey.dataOffset(frame)
        if (frame.size < data + PAYLOAD_BYTES || frame[5].toInt() != 0) return emptyList()
        return decode(CanKey.idOf(frame), frame[4].toInt() and 0xff, frame.copyOfRange(data, frame.size))
    }

    @JvmStatic
    fun decode(id: Int, mux: Int, payload: ByteArray): List<AdasCanReading> {
        if (payload.size < PAYLOAD_BYTES) return emptyList()
        if (id == LANE_LINES_LEGACY) return if (mux != 0) emptyList() else laneLinesLegacy(payload)
        return listOfNotNull(single(id, mux, payload))
    }

    /**
     * decode()'s reading for a report of one reading (every report but [LANE_LINES_LEGACY]), or null for none.
     * The decoders read the first [PAYLOAD_BYTES] bytes of [payload] only.
     */
    internal fun single(id: Int, mux: Int, payload: ByteArray): AdasCanReading? {
        if (payload.size < PAYLOAD_BYTES) return null
        return when (id) {
            FRONT_TARGETS, REAR_TARGETS, FRONT_TARGETS_LEGACY, REAR_TARGETS_LEGACY -> target(id, mux, payload)
            LANE_LINES -> laneLine(mux, payload)
            else -> if (mux != 0) null else when (id) {
                BLIND_SPOT -> blindSpot(payload)
                ACC -> acc(payload)
                LANE_STATE -> laneState(payload)
                SPEED_LIMIT -> speedLimit(payload)
                TRAFFIC_SIGN -> trafficSign(payload)
                else -> null
            }
        }
    }

    /** The unsigned field of [length] bits starting at bit [start]. */
    @JvmStatic
    fun bits(payload: ByteArray, start: Int, length: Int): Int {
        require(length in 1..31 && start >= 0 && start + length <= payload.size * 8) { "bits $start+$length" }
        var value = 0
        for (i in 0 until length) {
            val bit = start + i
            if ((payload[bit ushr 3].toInt() ushr (bit and 7)) and 1 == 1) value = value or (1 shl i)
        }
        return value
    }

    /** Byte 1: bits 0-1 left, bits 2-3 right; 0 clear, 1 and 2 occupied, 3 invalid. */
    @JvmStatic
    fun blindSpot(payload: ByteArray): AdasCanReading.BlindSpot? {
        if (payload.size < PAYLOAD_BYTES) return null
        return AdasCanReading.BlindSpot(BlindSpotLevels(sideLevel(bits(payload, 8, 2)), sideLevel(bits(payload, 10, 2))))
    }

    /** State bits 44-47 (3..7 active), set speed bits 0-8 x 0.5 km/h, gap bits 13-15. */
    @JvmStatic
    fun acc(payload: ByteArray): AdasCanReading.Acc? {
        if (payload.size < PAYLOAD_BYTES) return null
        val stateRaw = bits(payload, 44, 4)
        val active = stateRaw in 3..7
        val setKmh = bits(payload, 0, 9) * 0.5f
        val gapRaw = bits(payload, 13, 3)
        return AdasCanReading.Acc(AccState(
            active = active,
            stateRaw = stateRaw,
            setKmh = if (active && setKmh in 1f..240f) setKmh else null,
            gap = if (gapRaw in 1..4) gapRaw else null,
            gapRaw = gapRaw,
        ))
    }

    /** Departure left bits 4-5 and right bits 34-35, an unidentified field at 6-7, ICC bits 36-38. */
    @JvmStatic
    fun laneState(payload: ByteArray): AdasCanReading.LaneState? {
        if (payload.size < PAYLOAD_BYTES) return null
        return AdasCanReading.LaneState(bits(payload, 4, 2), bits(payload, 34, 2), bits(payload, 6, 2), bits(payload, 36, 3))
    }

    /** Mux 1 left, 2 right: type bits 8-9, offset bits 12-23, left curvature bits 36-47. */
    @JvmStatic
    fun laneLine(mux: Int, payload: ByteArray): AdasCanReading.Lane? {
        if (payload.size < PAYLOAD_BYTES || (mux != 1 && mux != 2) || (payload[0].toInt() and 0xff) != mux) return null
        val left = mux == 1
        val line = LaneLine(lineType(bits(payload, 8, 2)), offsetM(bits(payload, 12, 12)),
            if (left) curvature(bits(payload, 36, 12)) else null)
        return AdasCanReading.Lane(left, line, legacy = false)
    }

    /** Left: type bits 0-1, offset 4-15, curvature 28-39. Right: type bits 2-3, offset 16-27. */
    @JvmStatic
    fun laneLinesLegacy(payload: ByteArray): List<AdasCanReading.Lane> {
        if (payload.size < PAYLOAD_BYTES) return emptyList()
        return listOf(
            AdasCanReading.Lane(true, LaneLine(lineType(bits(payload, 0, 2)), offsetM(bits(payload, 4, 12)),
                curvature(bits(payload, 28, 12))), legacy = true),
            AdasCanReading.Lane(false, LaneLine(lineType(bits(payload, 2, 2)), offsetM(bits(payload, 16, 12)), null),
                legacy = true),
        )
    }

    /** Limit code bits 38-42. */
    @JvmStatic
    fun speedLimit(payload: ByteArray): AdasCanReading.SpeedLimit? {
        if (payload.size < PAYLOAD_BYTES) return null
        return AdasCanReading.SpeedLimit(limitKmh(bits(payload, 38, 5)))
    }

    /** Sign code bits 24-31, display state bits 5-7. */
    @JvmStatic
    fun trafficSign(payload: ByteArray): AdasCanReading.TrafficSign? {
        if (payload.size < PAYLOAD_BYTES) return null
        return AdasCanReading.TrafficSign(signKmh(bits(payload, 24, 8)), bits(payload, 5, 3))
    }

    /**
     * Front 0x295: x byte 1, y bits 40-50, class bits 20-23, primary bit 19. Rear 0x291: y bits 16-26, class
     * bits 48-51, primary bit 47. Legacy 0x374/0x36F: x byte 1, y byte 2, class bits 44-47, primary bit 43.
     */
    @JvmStatic
    fun target(id: Int, mux: Int, payload: ByteArray): AdasCanReading.Slot? {
        if (payload.size < PAYLOAD_BYTES || (payload[0].toInt() and 0xff) != mux) return null
        val rear = id == REAR_TARGETS || id == REAR_TARGETS_LEGACY
        val slot = TargetSlot.of(rear, mux) ?: return null
        return when (id) {
            FRONT_TARGETS -> scaledTarget(slot, payload, yStart = 40, classStart = 20, primaryBit = 19)
            REAR_TARGETS -> scaledTarget(slot, payload, yStart = 16, classStart = 48, primaryBit = 47)
            FRONT_TARGETS_LEGACY, REAR_TARGETS_LEGACY -> legacyTarget(slot, payload)
            else -> null
        }
    }

    /** 2..25 count in 5 km/h steps from 5; 26..29 in 10 km/h steps from 130. */
    @JvmStatic
    fun limitKmh(raw: Int): Int? = when (raw) {
        in 2..25 -> (raw - 1) * 5
        in 26..29 -> raw * 10 - 130
        else -> null
    }

    /** 2..27 count in 5 km/h steps from 5; 29..31 in 10 km/h steps from 140. */
    @JvmStatic
    fun signKmh(raw: Int): Int? = when (raw) {
        in 2..27 -> (raw - 1) * 5
        in 29..31 -> raw * 10 - 150
        else -> null
    }

    private fun sideLevel(raw: Int) = if (raw == 3) -1 else raw

    private fun lineType(raw: Int) = when (raw) {
        1 -> LaneLineType.SOLID
        2 -> LaneLineType.DASHED
        else -> LaneLineType.NONE
    }

    private fun offsetM(raw: Int) = raw / 256f - 8f

    private fun curvature(raw: Int): Float? = if (raw == 0xfff) null else raw * 1.5e-5f - 0.03071f

    // x = raw x 0.1 - 12 m (valid to 240), y = raw x 0.1 - 10 m (valid to 1600).
    private fun scaledTarget(slot: TargetSlot, payload: ByteArray, yStart: Int, classStart: Int, primaryBit: Int): AdasCanReading.Slot {
        val xRaw = payload[1].toInt() and 0xff
        val yRaw = bits(payload, yStart, 11)
        val classRaw = bits(payload, classStart, 4)
        val cls = TargetClass.of(classRaw)
        val target = if (cls == null || xRaw > 240 || yRaw > 1600) null
        else AdasTarget(slot, cls, xRaw * 0.1f - 12f, yRaw * 0.1f - 10f, bits(payload, primaryBit, 1) == 1)
        return AdasCanReading.Slot(slot, target, classRaw, legacy = false)
    }

    // x = (raw - 100) / 10 m and y = raw - 100 m, both valid to 200.
    private fun legacyTarget(slot: TargetSlot, payload: ByteArray): AdasCanReading.Slot {
        val xRaw = payload[1].toInt() and 0xff
        val yRaw = payload[2].toInt() and 0xff
        val classRaw = bits(payload, 44, 4)
        val cls = TargetClass.of(classRaw)
        val target = if (cls == null || xRaw > 200 || yRaw > 200) null
        else AdasTarget(slot, cls, (xRaw - 100) / 10f, (yRaw - 100).toFloat(), bits(payload, 43, 1) == 1)
        return AdasCanReading.Slot(slot, target, classRaw, legacy = true)
    }
}
