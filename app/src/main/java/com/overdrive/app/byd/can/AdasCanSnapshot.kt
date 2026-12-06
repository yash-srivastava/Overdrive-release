package com.overdrive.app.byd.can

import java.util.Collections

/** The CAN report a snapshot field came from. */
enum class AdasCanSource(val canId: Int) {
    TSR(0x2B4),
    LIMIT(0x237),
    ACC(0x32D),
    LANE_STATE(0x316),
    LANES(0x297),
    LANES_LEGACY(0x34B),
    FRONT_TARGETS(0x295),
    REAR_TARGETS(0x291),
    FRONT_TARGETS_LEGACY(0x374),
    REAR_TARGETS_LEGACY(0x36F),
    BLIND_SPOT(0x418),
}

/** Report groups a reader can demand. BSD is subscribed whenever the ignition is on. */
enum class AdasCanGroup(keys: List<CanKey>) {
    SIGN(listOf(CanKey(0x237, 0), CanKey(0x2B4, 0))),
    ACC(listOf(CanKey(0x32D, 0))),
    LANES(listOf(CanKey(0x297, 1), CanKey(0x297, 2), CanKey(0x34B, 0), CanKey(0x316, 0))),
    TARGETS((1..4).map { CanKey(0x295, it) } + (1..4).map { CanKey(0x374, it) } +
        (1..3).map { CanKey(0x291, it) } + listOf(CanKey(0x36F, 1), CanKey(0x36F, 3))),
    BSD(listOf(CanKey(0x418, 0)));

    /** The receive-table entries this group needs. */
    val keys: Set<CanKey> = Collections.unmodifiableSet(LinkedHashSet(keys))
}

/** A field that was fresh when its snapshot was taken: the value, its frame time and age, and its report. */
data class Fresh<out T>(val value: T, val atMs: Long, val ageMs: Long, val source: AdasCanSource)

/**
 * An immutable view of the fresh ADAS CAN fields at [atMs] (SystemClock.elapsedRealtime). A field is null when its
 * report is absent, stale or distrusted: targets and blind spot expire after 1 s, lanes 1.5 s, states 3 s. A sign
 * report that arrives only on change keeps its last frame until the next one, for at most 10 min
 * ([AdasCanState.SIGN_HOLD_MS]); [Fresh.ageMs] then grows past 3 s.
 */
data class AdasCanSnapshot(
    val atMs: Long,
    /** Speed limit in km/h: the camera's sign while it shows one ([AdasCanSource.TSR]), else the 0x237 limit. */
    val sign: Fresh<Int>?,
    val acc: Fresh<AccState>?,
    val ldw: Fresh<LaneDeparture>?,
    val iccEngaged: Fresh<Boolean>?,
    val laneLeft: Fresh<LaneLine>?,
    val laneRight: Fresh<LaneLine>?,
    /** Blind-spot levels per side; a side the radar marks invalid reads -1. */
    val bsd: Fresh<BlindSpotLevels>?,
    /** Occupied slots only, in slot order. */
    val targets: List<Fresh<AdasTarget>>,
    /** Groups distrusted for the rest of this ignition cycle. Their fields read null. */
    val demoted: Set<AdasCanGroup>,
    /** The camera sign report's display state while fresh ([AdasCanSource.TSR]): 0 shows no sign, 1..3 show one (unverified). */
    val signState: Fresh<Int>? = null,
) {
    /** The left blind-spot level, or -1 when unknown. */
    val bsdLeft: Int get() = bsd?.value?.left ?: -1

    /** The right blind-spot level, or -1 when unknown. */
    val bsdRight: Int get() = bsd?.value?.right ?: -1

    companion object {
        @JvmField
        val EMPTY = AdasCanSnapshot(0L, null, null, null, null, null, null, null, emptyList(), emptySet())
    }
}
