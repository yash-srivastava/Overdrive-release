package com.overdrive.app.byd.can

/** Blind-spot level per side: 0 clear, 1 or 2 occupied (the raw level), -1 unknown. */
data class BlindSpotLevels(val left: Int, val right: Int) {
    companion object {
        @JvmField
        val UNKNOWN = BlindSpotLevels(-1, -1)
    }
}

/** Blind-spot levels and whether they are held from an on-change report rather than a frame within 1 s. */
data class BlindSpotReading(val levels: BlindSpotLevels, val held: Boolean)

/**
 * Adaptive cruise. [active] is raw state 3..7, [setKmh] the set speed while active, and [gap] the
 * following gap level 1..4 taken as the raw value. The enum meanings are unverified.
 */
data class AccState(val active: Boolean, val stateRaw: Int, val setKmh: Float?, val gap: Int?, val gapRaw: Int)

/** Lane-departure warning per side. */
data class LaneDeparture(val left: Boolean, val right: Boolean)

enum class LaneLineType { NONE, SOLID, DASHED }

/**
 * One painted line. [offsetM] is lateral, positive to the left of the car (unverified).
 * [curvaturePerM] is reported for the left line only, and null when invalid.
 */
data class LaneLine(val type: LaneLineType, val offsetM: Float, val curvaturePerM: Float?)

/** The radar's fixed object slots; the report's mux selects one. */
enum class TargetSlot(val rear: Boolean, val mux: Int) {
    FRONT_LEFT(false, 1),
    AHEAD(false, 2),
    FRONT_RIGHT(false, 3),
    AHEAD_2(false, 4),
    REAR_LEFT(true, 1),
    BEHIND(true, 2),
    REAR_RIGHT(true, 3);

    companion object {
        @JvmStatic
        fun of(rear: Boolean, mux: Int): TargetSlot? {
            for (i in entries.indices) {
                val slot = entries[i]
                if (slot.rear == rear && slot.mux == mux) return slot
            }
            return null
        }
    }
}

/** Object classes by raw code (unverified). Other codes leave the slot empty. */
enum class TargetClass(val raw: Int) {
    CAR(1),
    TRUCK(2),
    TWO_WHEELER(3),
    PEDESTRIAN(4);

    companion object {
        @JvmStatic
        fun of(raw: Int): TargetClass? {
            for (i in entries.indices) {
                val kind = entries[i]
                if (kind.raw == raw) return kind
            }
            return null
        }
    }
}

/**
 * One object in a radar slot. [x] is lateral metres, positive to the left; [y] longitudinal metres as
 * reported. Front y fits a rear-axle origin, so the bumper gap is y minus a per-model distance. Signs,
 * origin and the rear y direction are unverified.
 */
data class AdasTarget(val slot: TargetSlot, val cls: TargetClass, val x: Float, val y: Float, val primary: Boolean)

/** One decoded report field group. */
sealed class AdasCanReading {
    /** 0x418. */
    data class BlindSpot(val levels: BlindSpotLevels) : AdasCanReading()

    /** 0x32D. */
    data class Acc(val state: AccState) : AdasCanReading()

    /** 0x316: departure warnings warn at raw 3 and ICC is engaged at raw 3. [functionRaw] is unidentified. */
    data class LaneState(val leftRaw: Int, val rightRaw: Int, val functionRaw: Int, val iccRaw: Int) : AdasCanReading() {
        val departure: LaneDeparture get() = LaneDeparture(leftRaw == 3, rightRaw == 3)
        val iccEngaged: Boolean get() = iccRaw == 3
    }

    /** 0x297 (one line per mux) or the legacy 0x34B (both lines). */
    data class Lane(val left: Boolean, val line: LaneLine, val legacy: Boolean) : AdasCanReading()

    /** 0x237. [kmh] is null when no limit is reported. */
    data class SpeedLimit(val kmh: Int?) : AdasCanReading()

    /** 0x2B4. The camera shows the sign while [state] is 1..3. */
    data class TrafficSign(val kmh: Int?, val state: Int) : AdasCanReading() {
        val shown: Boolean get() = kmh != null && state in 1..3
    }

    /** One radar slot; [target] is null when the slot is empty or its class is unknown. */
    data class Slot(val slot: TargetSlot, val target: AdasTarget?, val classRaw: Int, val legacy: Boolean) : AdasCanReading()
}
