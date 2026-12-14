package com.overdrive.app.byd.can

import java.util.Collections
import java.util.EnumMap
import java.util.EnumSet

/**
 * The latest ADAS readings with their frame times. Frames arrive on the SDK callback thread and readers take
 * snapshots on any thread. A distrusted group reads as absent until [endIgnitionCycle]. While the reports arrive over
 * [LAG_WITHHOLD_MS] later than the car sent them ([CanDeliveryLag], from the blind-spot report's counter), every reading
 * is withheld: a frame is stamped when it arrives, so a late one would pass every freshness window as current.
 */
class AdasCanState internal constructor(
    private val lampProof: CruiseLampProof = CruiseLampProof.inMemory(),
    private val log: (String) -> Unit,
) {
    // Stamps stay under lock. Snapshots take the immutable reading and its timestamp.
    private class Stamped<T>(var value: T, var atMs: Long)

    private val lock = Any()
    private var blindSpot: Stamped<BlindSpotLevels>? = null
    private var acc: Stamped<AccState>? = null
    private var laneState: Stamped<AdasCanReading.LaneState>? = null
    private var laneLeft: Stamped<AdasCanReading.Lane>? = null
    private var laneRight: Stamped<AdasCanReading.Lane>? = null
    private var limit: Stamped<Int?>? = null
    private var sign: Stamped<AdasCanReading.TrafficSign>? = null
    private val slots = EnumMap<TargetSlot, Stamped<AdasCanReading.Slot>>(TargetSlot::class.java)
    private val demoted = EnumMap<AdasCanGroup, String>(AdasCanGroup::class.java)
    private var unknownClasses = 0
    // A non-2 SDK state read that started after the latest 0x418 frame ends the episode its warnings belong to.
    private var bsdEpisodeEnded = false
    private var bsdUnknownReads = 0
    // The cruise check runs on the 1 s tick; blind-spot readers sample several times a second.
    private val accLamp = Disagreement(HOLD_MS, 2_500L)
    private val bsdAggregate = Disagreement(HOLD_MS, 1_000L)
    // Cruise checks in a row that read a lamp lit with CAN cruise (noteAccLamp), and whether this cycle logged a report
    // of cruise against lamps that are not proven.
    private var litChecks = 0
    private var unlitLampLogged = false
    // The CAN report's current cruise episode, trusted or not: when it began (-1 while none), and whether a lamp read
    // lit or off in it (noteAccLamp).
    private var episodeFromMs = -1L
    private var episodeLit = false
    private var episodeOff = false
    // How late the reports arrive, from 0x418's counter, and whether the readings are withheld for it; guarded by lock.
    private val lag = CanDeliveryLag()
    private var lagging = false
    private var laggingFromMs = -1L
    private var lagPeakMs = 0L

    /**
     * Decodes and stores one whole report: AdasCanDecoder.decode(frame), without its payload copy and one-reading list
     * (about 250 owned frames a second while driving). Only the legacy lane report carries two readings.
     */
    fun accept(frame: ByteArray, nowMs: Long) {
        val id = CanKey.idOf(frame)
        val counter = if (id == AdasCanDecoder.BLIND_SPOT && frame[4].toInt() == 0) {
            CanDeliveryLag.counterOf(frame)
        } else -1
        var reading: AdasCanReading? = null
        var readings: List<AdasCanReading> = emptyList()
        if (frame.size >= CanKey.HEADER_BYTES + AdasCanDecoder.PAYLOAD_BYTES && frame[5].toInt() == 0) {
            val payload = PAYLOAD.get()!!
            System.arraycopy(frame, CanKey.HEADER_BYTES, payload, 0, AdasCanDecoder.PAYLOAD_BYTES)
            val mux = frame[4].toInt() and 0xff
            if (id == AdasCanDecoder.LANE_LINES_LEGACY) readings = AdasCanDecoder.decode(id, mux, payload)
            else reading = AdasCanDecoder.single(id, mux, payload)
        }
        if (reading == null && readings.isEmpty() && counter < 0) return
        var change: String? = null
        synchronized(lock) {
            if (counter >= 0) change = noteLag(counter, nowMs)
            if (reading != null) store(reading, nowMs)
            for (i in readings.indices) store(readings[i], nowMs)  // per frame: no list iterator
        }
        change?.let(log)
    }

    // Withheld from over LAG_WITHHOLD_MS until under LAG_RELEASE_MS; returns the line to log on a change.
    private fun noteLag(counter: Int, nowMs: Long): String? {
        lag.note(counter, nowMs)
        val ms = lag.lagMs
        if (lagging && ms > lagPeakMs) lagPeakMs = ms
        return when {
            !lagging && ms > LAG_WITHHOLD_MS -> {
                lagging = true
                laggingFromMs = nowMs
                lagPeakMs = ms
                // A contradiction measured against late frames says nothing about the car.
                bsdAggregate.reset()
                accLamp.reset()
                String.format(java.util.Locale.ROOT, "CAN reports arrive %.1f s after the car sent them: every reading " +
                    "is withheld until they catch up", ms / 1000.0)
            }
            lagging && ms < LAG_RELEASE_MS -> {
                lagging = false
                String.format(java.util.Locale.ROOT, "CAN reports on time again after %.0f s withheld (up to %.1f s late)",
                    (nowMs - laggingFromMs) / 1000.0, lagPeakMs / 1000.0)
            }
            else -> null
        }
    }

    /** The reports' current lag estimate in ms ([CanDeliveryLag]). */
    fun lagMs(): Long = synchronized(lock) { lag.lagMs }

    /** Whether the readings are withheld because the reports arrive late. */
    fun lagging(): Boolean = synchronized(lock) { lagging }

    /**
     * Starts the lag estimate over at the next frame: after a resubscribe, or after the SDK's queued events were dropped,
     * frames resume an unknown number of counter steps on.
     */
    fun restartLag() = synchronized(lock) { lag.reset() }

    private fun <T> stamp(previous: Stamped<T>?, value: T, nowMs: Long): Stamped<T> {
        if (previous == null) return Stamped(value, nowMs)
        previous.value = value
        previous.atMs = nowMs
        return previous
    }

    private fun store(reading: AdasCanReading, nowMs: Long) {
        when (reading) {
            is AdasCanReading.BlindSpot -> {
                blindSpot = stamp(blindSpot, reading.levels, nowMs)
                bsdEpisodeEnded = false
                bsdUnknownReads = 0
            }
            is AdasCanReading.Acc -> acc = stamp(acc, reading.state, nowMs)
            is AdasCanReading.LaneState -> laneState = stamp(laneState, reading, nowMs)
            is AdasCanReading.SpeedLimit -> limit = stamp(limit, reading.kmh, nowMs)
            is AdasCanReading.TrafficSign -> sign = stamp(sign, reading, nowMs)
            is AdasCanReading.Lane -> {
                val current = if (reading.left) laneLeft else laneRight
                // Legacy frames never replace a fresh current-format reading.
                if (reading.legacy && current != null && !current.value.legacy && fresh(current, nowMs, LANE_MS)) return
                if (reading.left) laneLeft = stamp(laneLeft, reading, nowMs) else laneRight = stamp(laneRight, reading, nowMs)
            }
            is AdasCanReading.Slot -> {
                val current = slots[reading.slot]
                if (reading.legacy && current != null && !current.value.legacy && fresh(current, nowMs, TARGET_MS)) return
                slots[reading.slot] = stamp(current, reading, nowMs)
                if (reading.classRaw != 0 && TargetClass.of(reading.classRaw) == null) {
                    unknownClasses = unknownClasses or (1 shl reading.classRaw)
                }
            }
        }
    }

    /**
     * The fields at [nowMs]. [tsrOnChange] and [limitOnChange] say that the camera's sign report (0x2B4) or the limit
     * report (0x237) arrives only on change, from an entry the caller owns. Such a report sends a value when it changes
     * and then stays silent, so its last frame stays the reading until the next frame, for at most [SIGN_HOLD_MS]. The
     * cap bounds a sign whose frames stopped: that silence looks like a road that kept its limit, for example after
     * another client removed the shared table entry, which the table's watchdog notices only for periodic reports.
     */
    fun snapshot(nowMs: Long, tsrOnChange: Boolean = false, limitOnChange: Boolean = false): AdasCanSnapshot = synchronized(lock) {
        if (lagging) return@synchronized withheld(nowMs)
        val states = AdasCanGroup.LANES !in demoted
        val tsrMs = if (tsrOnChange) SIGN_HOLD_MS else STATE_MS
        AdasCanSnapshot(
            atMs = nowMs,
            sign = speedSign(nowMs, tsrMs, if (limitOnChange) SIGN_HOLD_MS else STATE_MS),
            acc = if (AdasCanGroup.ACC in demoted) null else acc?.fresh(nowMs, STATE_MS, AdasCanSource.ACC) { it },
            ldw = if (!states) null else laneState?.fresh(nowMs, STATE_MS, AdasCanSource.LANE_STATE) { it.departure },
            iccEngaged = if (!states) null else laneState?.fresh(nowMs, STATE_MS, AdasCanSource.LANE_STATE) { it.iccEngaged },
            laneLeft = if (!states) null else laneLeft?.let { lane(it, nowMs) },
            laneRight = if (!states) null else laneRight?.let { lane(it, nowMs) },
            bsd = if (AdasCanGroup.BSD in demoted) null else blindSpot?.fresh(nowMs, BSD_MS, AdasCanSource.BLIND_SPOT) { it },
            targets = if (AdasCanGroup.TARGETS in demoted) emptyList() else freshTargets(nowMs),
            demoted = demotedSet(),
            signState = if (AdasCanGroup.SIGN in demoted) null else sign?.fresh(nowMs, tsrMs, AdasCanSource.TSR) { it.state },
        )
    }

    // Nothing but the demotions while the reports arrive late.
    private fun withheld(nowMs: Long) = AdasCanSnapshot(
        atMs = nowMs, sign = null, acc = null, ldw = null, iccEngaged = null, laneLeft = null, laneRight = null, bsd = null,
        targets = emptyList(),
        demoted = demotedSet(),
        signState = null,
    )

    // Readers take a snapshot about 50 times a second while driving: the targets list is sized to the fresh ones and read
    // without an iterator, and the snapshots without a demotion share one empty set.

    /** The fresh occupied slots, in slot order (the EnumMap's), as an unmodifiable list. */
    private fun freshTargets(nowMs: Long): List<Fresh<AdasTarget>> {
        var n = 0
        for (slot in SLOTS) {
            val stamped = slots[slot] ?: continue
            if (stamped.value.target != null && fresh(stamped, nowMs, TARGET_MS)) n++
        }
        if (n == 0) return NO_TARGETS
        val out = ArrayList<Fresh<AdasTarget>>(n)
        for (slot in SLOTS) {
            val stamped = slots[slot] ?: continue
            val target = stamped.value.target ?: continue
            val f = stamped.fresh(nowMs, TARGET_MS, targetSource(stamped.value)) { target }
            if (f != null) out.add(f)
        }
        return Collections.unmodifiableList(out)
    }

    /** The demoted groups, as an unmodifiable EnumSet. */
    private fun demotedSet(): Set<AdasCanGroup> = if (demoted.isEmpty()) NO_DEMOTIONS
        else Collections.unmodifiableSet(EnumSet.noneOf(AdasCanGroup::class.java).apply { addAll(demoted.keys) })

    /** Fresh and trusted blind-spot levels, or null. */
    fun blindSpotLevels(nowMs: Long): BlindSpotLevels? = synchronized(lock) {
        if (AdasCanGroup.BSD in demoted || lagging) null else blindSpot?.takeIf { fresh(it, nowMs, BSD_MS) }?.value
    }

    /**
     * Trusted blind-spot levels from a frame within 1 s, or, when the report arrives [onChange], held from its
     * last frame for up to 10 s. A held warning bridges only its own occupancy episode: once a blind-spot state
     * read after that frame is not 2, the warning side reads -1. Readings are cleared when the ignition goes off.
     */
    fun blindSpotReading(nowMs: Long, onChange: Boolean): BlindSpotReading? = synchronized(lock) {
        val stamped = blindSpot
        when {
            AdasCanGroup.BSD in demoted || lagging || stamped == null -> null
            fresh(stamped, nowMs, BSD_MS) -> BlindSpotReading(stamped.value, held = false)
            onChange && fresh(stamped, nowMs, BSD_HOLD_MS) -> {
                val levels = if (bsdEpisodeEnded) withoutWarnings(stamped.value) else stamped.value
                if (levels.left < 0 && levels.right < 0) null else BlindSpotReading(levels, held = true)
            }
            else -> null
        }
    }

    /**
     * One SDK blind-spot state read (0 off, 1 idle, 2 occupied, anything else unknown), stamped when it started.
     * Only a read that started at least 50 ms after the latest 0x418 frame counts: a 0 or 1 ends that frame's
     * episode, and so do two unknown reads in a row, but never a single one.
     */
    fun noteBlindSpotState(aggregate: Int, startedAtMs: Long) = synchronized(lock) {
        val stamped = blindSpot ?: return@synchronized
        if (startedAtMs < stamped.atMs + EPISODE_MARGIN_MS) return@synchronized
        when (aggregate) {
            2 -> bsdUnknownReads = 0
            0, 1 -> bsdEpisodeEnded = true
            else -> if (++bsdUnknownReads >= 2) bsdEpisodeEnded = true
        }
    }

    /** Fresh and trusted cruise state, or null. */
    fun accState(nowMs: Long): AccState? = synchronized(lock) {
        if (AdasCanGroup.ACC in demoted || lagging) null else acc?.takeIf { fresh(it, nowMs, STATE_MS) }?.value
    }

    /**
     * Fresh cruise state, trusted or not: the lamp check goes on after a demotion (noteAccLamp). None while the reports
     * arrive late, so late cruise frames are never checked against the lamps' current state.
     */
    internal fun reportedAccState(nowMs: Long): AccState? = synchronized(lock) {
        if (lagging) null else acc?.takeIf { fresh(it, nowMs, STATE_MS) }?.value
    }

    /**
     * One reading of the cluster's cruise lamps (1 the ACC or cruise-control lamp lit, 0 neither, other unknown) while
     * the CAN report, trusted or not, says cruise is [canActive]. Lamps that stay off contradict the report only while
     * they are proven on this car ([CruiseLampProof]: lit on two checks in a row with CAN cruise, kept across
     * ignitions). On a DiLink 3 every cruise register stayed at 0 through a drive on cruise (field log 2026-12-02), and
     * a lamp that never lights says nothing about cruise. Plain cruise control lights only its own lamp.
     *
     * The proof is withdrawn after [DISARM_MS] of CAN cruise in which the lamps read off and never lit. Lamps that
     * stopped working on the same build (a car-side update) would otherwise distrust the report 3 s into every drive,
     * for good. A report stuck on after real cruise began with a lamp lit, so its episode never withdraws the proof.
     * This cycle's demotion stays; the next ignition starts unproven, and CAN decides.
     */
    fun noteAccLamp(canActive: Boolean, lamp: Int, nowMs: Long) {
        // The proof's file is read and written outside the lock, which the frame path takes for every report.
        var proven = lampProof.proven()
        var lit = false
        var dead = false
        synchronized(lock) {
            litChecks = if (canActive && lamp == 1) litChecks + 1 else 0
            lit = litChecks >= PROOF_CHECKS
            if (!canActive) {
                episodeFromMs = -1L
            } else {
                if (episodeFromMs < 0) {
                    episodeFromMs = nowMs
                    episodeLit = false
                    episodeOff = false
                }
                if (lamp == 1) episodeLit = true
                if (lamp == 0) episodeOff = true
                dead = episodeOff && !episodeLit && nowMs - episodeFromMs >= DISARM_MS
            }
        }
        if (lit && !proven) {
            proven = true
            if (lampProof.confirm()) log("Cruise lamps proven: lit with CAN cruise, so the cruise report is checked against them from now on")
        }
        if (dead && proven) {
            proven = false
            if (lampProof.disarm()) log("Cruise lamps no longer proven: CAN reported cruise for 30 s with the lamps off and never lit")
        }
        var unproven = false
        val contradicted = synchronized(lock) {
            val held = accLamp.note(canActive && lamp == 0, nowMs)
            if (held && !proven && !unlitLampLogged) {
                unlitLampLogged = true
                unproven = true
            }
            held && proven
        }
        if (unproven) log("CAN cruise active for over 3 s with cruise lamps not proven on this car: the lamps are not checked")
        if (contradicted) demote(AdasCanGroup.ACC, "cruise reported active while the proven cruise lamps stayed off for over 3 s")
    }

    /** Whether this car's cruise lamps have proven themselves ([CruiseLampProof]), so that a 0 from them says off. */
    fun cruiseLampsProven(): Boolean = lampProof.proven()

    /** One SDK blind-spot state reading (0 off, 1 idle, 2 occupied) taken while CAN filled a side. */
    fun noteBlindSpotAggregate(canWarns: Boolean, aggregate: Int, nowMs: Long) {
        val contradicted = synchronized(lock) {
            !lagging && bsdAggregate.note(canWarns && (aggregate == 0 || aggregate == 1), nowMs)
        }
        if (contradicted) demote(AdasCanGroup.BSD, "a side reported occupied while the blind-spot state stayed idle for over 3 s")
    }

    /** Distrusts [group] for the rest of this ignition cycle. */
    fun demote(group: AdasCanGroup, reason: String) {
        val first = synchronized(lock) { demoted.putIfAbsent(group, reason) == null }
        if (first) log("Distrusting CAN $group for this ignition cycle: $reason")
    }

    fun demotions(): Map<AdasCanGroup, String> = synchronized(lock) { EnumMap(demoted) }

    /** Raw class codes seen in empty slots since the previous call, one bit per code. */
    fun drainUnknownClasses(): Int = synchronized(lock) { unknownClasses.also { unknownClasses = 0 } }

    /**
     * Drops the sign readings. A sign report about to be subscribed again, or a listener that failed, may have missed
     * a change frame, and an on-change reading from before would then be served as current.
     */
    fun clearSigns() = synchronized(lock) {
        limit = null
        sign = null
    }

    /**
     * Drops the sign readings from frames before [ms]; true when one went. A frame stored while the caller decided
     * stays, since it is newer than anything the caller saw missing.
     */
    internal fun clearSignsBefore(ms: Long): Boolean = synchronized(lock) {
        val oldLimit = limit?.takeIf { it.atMs < ms }
        val oldSign = sign?.takeIf { it.atMs < ms }
        if (oldLimit != null) limit = null
        if (oldSign != null) sign = null
        oldLimit != null || oldSign != null
    }

    /** Drops every reading. Demotions stay for the ignition cycle, and the lamps' proof for good. */
    fun clearReadings() = synchronized(lock) {
        blindSpot = null
        acc = null
        laneState = null
        laneLeft = null
        laneRight = null
        limit = null
        sign = null
        slots.clear()
        bsdEpisodeEnded = false
        bsdUnknownReads = 0
        accLamp.reset()
        bsdAggregate.reset()
        litChecks = 0
        episodeFromMs = -1L
        lag.reset()
        lagging = false
        laggingFromMs = -1L
        lagPeakMs = 0L
    }

    /** Starts a new ignition cycle: readings, contradictions and demotions are cleared. The lamps' proof stays. */
    fun endIgnitionCycle() {
        clearReadings()
        val restored = synchronized(lock) {
            unlitLampLogged = false
            demoted.keys.toList().also { demoted.clear() }
        }
        if (restored.isNotEmpty()) log("Trust restored for CAN ${restored.joinToString()} on a new ignition cycle")
    }

    private fun withoutWarnings(levels: BlindSpotLevels) =
        BlindSpotLevels(if (levels.left > 0) -1 else levels.left, if (levels.right > 0) -1 else levels.right)

    private fun speedSign(nowMs: Long, tsrMs: Long, limitMs: Long): Fresh<Int>? {
        if (AdasCanGroup.SIGN in demoted) return null
        sign?.let { s ->
            val kmh = s.value.kmh
            if (s.value.shown && kmh != null && fresh(s, nowMs, tsrMs)) return Fresh(kmh, s.atMs, nowMs - s.atMs, AdasCanSource.TSR)
        }
        limit?.let { l ->
            val kmh = l.value
            if (kmh != null && kmh > 0 && fresh(l, nowMs, limitMs)) return Fresh(kmh, l.atMs, nowMs - l.atMs, AdasCanSource.LIMIT)
        }
        return null
    }

    private fun lane(stamped: Stamped<AdasCanReading.Lane>, nowMs: Long): Fresh<LaneLine>? =
        stamped.fresh(nowMs, LANE_MS, if (stamped.value.legacy) AdasCanSource.LANES_LEGACY else AdasCanSource.LANES) { it.line }

    private fun targetSource(slot: AdasCanReading.Slot) = when {
        slot.slot.rear && slot.legacy -> AdasCanSource.REAR_TARGETS_LEGACY
        slot.slot.rear -> AdasCanSource.REAR_TARGETS
        slot.legacy -> AdasCanSource.FRONT_TARGETS_LEGACY
        else -> AdasCanSource.FRONT_TARGETS
    }

    private inline fun <T, R> Stamped<T>.fresh(nowMs: Long, windowMs: Long, source: AdasCanSource, value: (T) -> R): Fresh<R>? =
        if (fresh(this, nowMs, windowMs)) Fresh(value(this.value), atMs, nowMs - atMs, source) else null

    companion object {
        const val TARGET_MS = 1_000L
        const val LANE_MS = 1_500L
        const val STATE_MS = 3_000L
        const val BSD_MS = 1_000L
        const val BSD_HOLD_MS = 10_000L
        /** The longest an on-change sign report's last frame stays its reading ([snapshot]). */
        const val SIGN_HOLD_MS = 10 * 60_000L
        /** Reports this late withhold every reading ([CanDeliveryLag]); the 12-03 drives never passed 0.6 s ... */
        const val LAG_WITHHOLD_MS = 1_500L
        /** ... and the readings come back once the lag is under this. */
        const val LAG_RELEASE_MS = 500L
        private const val EPISODE_MARGIN_MS = 50L
        private const val HOLD_MS = 3_000L
        // Lit cruise checks in a row that prove the lamps (CruiseLampProof).
        private const val PROOF_CHECKS = 2
        /** CAN cruise with the lamps off and never lit, after which their proof is withdrawn (noteAccLamp). */
        const val DISARM_MS = 30_000L

        private fun fresh(stamped: Stamped<*>, nowMs: Long, windowMs: Long) = nowMs - stamped.atMs in 0..windowMs

        private val SLOTS = TargetSlot.values()
        private val NO_TARGETS: List<Fresh<AdasTarget>> = Collections.unmodifiableList(ArrayList<Fresh<AdasTarget>>(0))
        private val NO_DEMOTIONS: Set<AdasCanGroup> = Collections.unmodifiableSet(EnumSet.noneOf(AdasCanGroup::class.java))
        // The payload accept() decodes, per frame thread (8 bytes, the most any decoder reads).
        private val PAYLOAD = ThreadLocal.withInitial { ByteArray(AdasCanDecoder.PAYLOAD_BYTES) }
    }
}

/** One plausibility contradiction: true once it has held for over [holdMs] with no gap above [maxGapMs]. */
internal class Disagreement(private val holdMs: Long, private val maxGapMs: Long) {
    private var sinceMs = -1L
    private var lastMs = -1L

    fun note(disagrees: Boolean, nowMs: Long): Boolean {
        if (!disagrees) {
            reset()
            return false
        }
        if (sinceMs < 0 || nowMs < lastMs || nowMs - lastMs > maxGapMs) sinceMs = nowMs
        lastMs = nowMs
        return nowMs - sinceMs > holdMs
    }

    fun reset() {
        sinceMs = -1L
        lastMs = -1L
    }
}
