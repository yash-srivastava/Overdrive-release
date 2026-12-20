package com.overdrive.app.byd.can

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.locks.LockSupport
import java.util.function.LongSupplier
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** Ego readings for an ADAS CAN capture, read on the capture thread about ten times a second. */
interface CaptureEgo {
    /** km/h, or NaN when unknown. */
    fun speedKmh(): Double

    /** The raw SDK gear, or a negative value when unknown. */
    fun gear(): Int

    /** Steering-wheel angle in degrees, or NaN when unknown. */
    fun steeringDeg(): Double

    /** Yaw rate in degrees per second, or NaN when the unit has no source. */
    fun yawRateDps(): Double
}

/**
 * The capture file format, mirrored by tools/adas-can/adas_can_capture.py. Each segment is a 64-byte header and then
 * 32-byte little-endian records, so a torn tail is at most one partial record.
 *
 * Header: magic "ODCN", u16 version, u16 header bytes, u16 record bytes, u16 segment, u32 session, i64 start wall
 * clock (ms), i64 start elapsedRealtimeNanos (the origin of record time), u32 tick ns, u32 flags, u32 budget minutes,
 * u32 cap KiB, 16 reserved bytes.
 *
 * Record: u32 time in ticks; the report's 6-byte header and its first 8 CAN data bytes (after the clock prefix of a
 * 12-byte payload, flagged CLOCK_PREFIX, #2337); u8 payload length as received;
 * u8 flags; u16 speed (0.01 km/h); i16 steering (0.1 deg); i16 yaw rate (0.01 deg/s); u8 gear; u8 ego age (10 ms);
 * u8 decode (filled by the writer from the same bytes); u8 reserved; u16 frames dropped so far (low bits).
 */
internal object CaptureFormat {
    val MAGIC = byteArrayOf('O'.code.toByte(), 'D'.code.toByte(), 'C'.code.toByte(), 'N'.code.toByte())
    const val VERSION = 1
    const val HEADER_BYTES = 64
    const val RECORD_BYTES = 32
    const val TICK_NS = 100_000L
    const val EXTENSION = ".odcan"

    const val T = 0
    const val REPORT = 4
    const val PAYLOAD = 10
    const val LENGTH = 18
    const val FLAGS = 19
    const val SPEED = 20
    const val STEERING = 22
    const val YAW = 24
    const val GEAR = 26
    const val EGO_AGE = 27
    const val DECODE = 28
    const val DROPS = 30

    /**
     * Record flags: the monitor owns the entry (its decoder saw the frame); an extra research slot; the payload
     * carried the DiLink 5 clock prefix, which the record leaves out (CanKey.dataOffset).
     */
    const val OWNED = 1
    const val EXTRA = 2
    const val CLOCK_PREFIX = 4

    /** Header flags. */
    const val HEADER_EXTRA = 1
    const val HEADER_DEBUG = 2
    const val HEADER_ALL = 4

    /** Decode byte: bits 0-3 the type code, then slot known, object, primary, legacy layout. */
    const val DECODE_SLOT = 0x10
    const val DECODE_OBJECT = 0x20
    const val DECODE_PRIMARY = 0x40
    const val DECODE_LEGACY = 0x80

    const val UNKNOWN_U16 = 0xffff
    const val UNKNOWN_S16 = 0x7fff
    const val UNKNOWN_U8 = 0xff
    const val EGO_AGE_NS = 10_000_000L

    fun name(session: Int, segment: Int) = String.format(Locale.ROOT, "cap-%06d-%03d%s", session, segment, EXTENSION)

    private val NAME = Regex("cap-(\\d{6})-(\\d{3,5})\\.odcan")

    /** The session and segment of a capture file name, or null. */
    fun parse(name: String): Pair<Int, Int>? = NAME.matchEntire(name)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

    fun putShort(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte()
        b[at + 1] = (v ushr 8).toByte()
    }

    fun putInt(b: ByteArray, at: Int, v: Int) {
        putShort(b, at, v)
        putShort(b, at + 2, v ushr 16)
    }

    fun putLong(b: ByteArray, at: Int, v: Long) {
        putInt(b, at, v.toInt())
        putInt(b, at + 4, (v ushr 32).toInt())
    }

    fun short(b: ByteArray, at: Int) = (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)

    fun int(b: ByteArray, at: Int) = short(b, at) or (short(b, at + 2) shl 16)
}

/**
 * What to capture: [minutes] of recording, [capBytes] for the whole capture folder, the report [ids] (any mux) and
 * single [keys], or [all] reports the monitor hears, and the [extra] research slots, recorded only out of P unless
 * [startOnDrive] is off. [spentMs] is the recording time already used and is not part of the request's identity.
 */
internal class CaptureRequest(
    val minutes: Int = DEFAULT_MINUTES,
    val capBytes: Long = DEFAULT_MB * MB,
    val ids: Set<Int> = DEFAULT_IDS,
    val keys: Set<CanKey> = emptySet(),
    val all: Boolean = false,
    val extra: Boolean = false,
    val spentMs: Long = 0L,
    /** Records only while the gear is out of P (the default), so a parked test session never spends the budget. */
    val startOnDrive: Boolean = true,
) {
    val budgetMs: Long get() = minutes * 60_000L

    /** The report groups that bring the requested frames. */
    fun groups(): Set<AdasCanGroup> = AdasCanGroup.values().filterTo(LinkedHashSet()) { group ->
        all || group.keys.any { it.id in ids || it in keys } || (extra && group == AdasCanGroup.TARGETS)
    }

    /** The flag-file text: one setting per line. */
    fun format(): String = buildString {
        append("minutes=").append(minutes).append('\n')
        append("mb=").append(capBytes / MB).append('\n')
        append("ids=").append(idsText()).append('\n')
        if (extra) append("extra=1\n")
        if (!startOnDrive) append("start=now\n")
        if (spentMs > 0) append("spent=").append(spentMs).append('\n')
    }

    fun idsText(): String = if (all) "all" else (ids.sorted().map { Integer.toHexString(it) } +
        keys.sortedWith(compareBy({ it.id }, { it.sel })).map { it.toString() }).joinToString(",")

    fun withSpent(ms: Long) = CaptureRequest(minutes, capBytes, ids, keys, all, extra, ms, startOnDrive)

    override fun equals(other: Any?) = other is CaptureRequest && minutes == other.minutes && capBytes == other.capBytes &&
        ids == other.ids && keys == other.keys && all == other.all && extra == other.extra && startOnDrive == other.startOnDrive

    override fun hashCode() = listOf(minutes, capBytes, ids, keys, all, extra, startOnDrive).hashCode()

    override fun toString() = "ids ${idsText()}, $minutes min, cap ${capBytes / MB} MB" + (if (extra) ", extra slots" else "") +
        if (startOnDrive) "" else ", from ignition"

    companion object {
        const val MB = 1L shl 20
        const val DEFAULT_MINUTES = 20
        const val MAX_MINUTES = 120
        const val DEFAULT_MB = 20L
        const val MAX_MB = 100L
        /** The radar slots, current and legacy, and the blind-spot report as their ground truth. */
        val DEFAULT_IDS: Set<Int> = setOf(0x291, 0x295, 0x36F, 0x374, 0x418)
        /** Research slots no reader decodes, registered only for a capture that asks for them. */
        val EXTRA_KEYS: List<CanKey> = (5..8).map { CanKey(0x295, it) } + (4..6).map { CanKey(0x291, it) }

        /**
         * Parses `minutes=`, `mb=`, `ids=` (hex IDs, `id/mux` keys or `all`), `extra=1`, `start=` (`drive`, the default:
         * record only while the gear is out of P; `now`: from ignition, parked included) and `spent=`, separated by
         * whitespace, commas inside `ids`, `#` comments. An empty flag asks for the defaults; [problems] collects
         * what was ignored.
         */
        fun parse(text: String, problems: MutableList<String>? = null): CaptureRequest {
            val normalized = text.replace(LIST_SPACES, ",")
            var minutes = DEFAULT_MINUTES
            var mb = DEFAULT_MB
            var ids = DEFAULT_IDS
            var keys = emptySet<CanKey>()
            var all = false
            var extra = false
            var spent = 0L
            var startOnDrive = true
            for (raw in normalized.lineSequence().map { it.substringBefore('#') }.flatMap { it.split(' ', '\t', ';').asSequence() }) {
                val token = raw.trim()
                if (token.isEmpty()) continue
                val name = token.substringBefore('=').trim().lowercase(Locale.ROOT)
                val value = token.substringAfter('=', "").trim()
                when (name) {
                    "minutes" -> value.toIntOrNull()?.takeIf { it in 1..MAX_MINUTES }?.let { minutes = it }
                        ?: problems?.add("minutes must be 1..$MAX_MINUTES")
                    "mb" -> value.toLongOrNull()?.takeIf { it in 1..MAX_MB }?.let { mb = it }
                        ?: problems?.add("mb must be 1..$MAX_MB")
                    "ids" -> parseIds(value)?.let { (i, k, a) -> ids = i; keys = k; all = a } ?: problems?.add("ids unreadable: $value")
                    "extra" -> extra = value == "1" || value.equals("true", ignoreCase = true) || value.equals("yes", ignoreCase = true)
                    "spent" -> spent = value.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    "start" -> when (value.lowercase(Locale.ROOT)) {
                        "drive", "gear", "moving" -> startOnDrive = true
                        "now", "ignition", "any", "park" -> startOnDrive = false
                        else -> problems?.add("start must be drive or now: $value")
                    }
                    else -> problems?.add("unknown setting $name")
                }
            }
            return CaptureRequest(minutes, mb * MB, ids, keys, all, extra, spent, startOnDrive)
        }

        /** IDs, single keys and whether all were asked for; null when any entry is unreadable or none is given. */
        fun parseIds(text: String): Triple<Set<Int>, Set<CanKey>, Boolean>? {
            val entries = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (entries.isEmpty()) return null
            if (entries.any { it.equals("all", ignoreCase = true) }) return Triple(emptySet(), emptySet(), true)
            val ids = LinkedHashSet<Int>()
            val keys = LinkedHashSet<CanKey>()
            for (entry in entries) {
                val id = hex(entry.substringBefore('/')) ?: return null
                if (id !in 1..0x7ff) return null
                if ('/' in entry) keys += CanKey(id, entry.substringAfter('/').toIntOrNull()?.takeIf { it in 0..255 } ?: return null)
                else ids += id
            }
            return Triple(ids, keys, false)
        }

        private fun hex(s: String): Int? = s.trim().removePrefix("0x").removePrefix("0X").toIntOrNull(16)

        private val LIST_SPACES = Regex("\\s*,\\s*")
    }
}

/**
 * A preallocated multi-producer ring of [CaptureFormat.RECORD_BYTES] records. Producers never block or allocate: they
 * claim a slot with one CAS, write it and publish it; a full ring drops the record and counts it. One consumer drains
 * the published records in order.
 */
internal class CaptureRing(val capacity: Int) {
    init {
        require(capacity > 0 && capacity and (capacity - 1) == 0) { "capacity $capacity" }
    }

    private val mask = capacity - 1
    val bytes = ByteArray(capacity * CaptureFormat.RECORD_BYTES)
    // The sequence + 1 of the record each slot holds once published.
    private val published = AtomicLongArray(capacity)
    private val head = AtomicLong()
    @Volatile private var tail = 0L
    private val drops = AtomicLong()

    /** The claimed sequence, or -1 when the ring is full. Write at [offset], then [publish]. */
    fun claim(): Long {
        while (true) {
            val next = head.get()
            if (next - tail >= capacity) {
                drops.incrementAndGet()
                return -1L
            }
            if (head.compareAndSet(next, next + 1)) return next
        }
    }

    fun offset(seq: Long) = (seq.toInt() and mask) * CaptureFormat.RECORD_BYTES

    fun publish(seq: Long) = published.lazySet(seq.toInt() and mask, seq + 1)

    /** Copies up to [max] records, oldest first, into [out]; consumer thread only. */
    fun drain(out: ByteArray, max: Int): Int {
        var at = tail
        var n = 0
        while (n < max && published.get(at.toInt() and mask) == at + 1) {
            System.arraycopy(bytes, offset(at), out, n * CaptureFormat.RECORD_BYTES, CaptureFormat.RECORD_BYTES)
            at++
            n++
        }
        // Frees the slots only after they are copied.
        tail = at
        return n
    }

    fun dropped(): Long = drops.get()
}

/** The capture folder: segment files in session and segment order, kept within [capBytes] by deleting the oldest. */
internal class CaptureFiles(val dir: File, val capBytes: Long, segmentBytes: Long = maxOf(MIN_SEGMENT, capBytes / SEGMENTS)) {
    /** A whole number of records after the header, at least one. */
    val segmentBytes: Long = CaptureFormat.HEADER_BYTES + CaptureFormat.RECORD_BYTES *
        maxOf(1L, (segmentBytes - CaptureFormat.HEADER_BYTES) / CaptureFormat.RECORD_BYTES)

    /** The capture files, oldest first. */
    fun list(): List<File> = (dir.listFiles() ?: emptyArray()).mapNotNull { f -> CaptureFormat.parse(f.name)?.let { it to f } }
        .sortedWith(compareBy({ it.first.first }, { it.first.second })).map { it.second }

    fun nextSession(): Int = (list().mapNotNull { CaptureFormat.parse(it.name)?.first }.maxOrNull() ?: 0) % 999_999 + 1

    /** Deletes the oldest files until [reserve] more bytes fit under the cap; returns how many went. */
    fun prune(reserve: Long): Int {
        val files = list()
        var total = files.sumOf { it.length() }
        var deleted = 0
        for (f in files) {
            if (total + reserve <= capBytes) break
            val length = f.length()
            if (f.delete()) {
                total -= length
                deleted++
            }
        }
        return deleted
    }

    /** The bytes the capture files take. */
    fun total(): Long = list().sumOf { it.length() }

    companion object {
        const val SEGMENTS = 4
        const val MIN_SEGMENT = 64L * 1024
    }
}

/** One ego reading in the record's encoding, published whole so a frame never sees a torn one. */
internal class EgoSample(
    @JvmField val speed: Int,
    @JvmField val steering: Int,
    @JvmField val yaw: Int,
    @JvmField val gear: Int,
    @JvmField val atNs: Long,
) {
    companion object {
        val NONE = EgoSample(CaptureFormat.UNKNOWN_U16, CaptureFormat.UNKNOWN_S16, CaptureFormat.UNKNOWN_S16,
            CaptureFormat.UNKNOWN_U8, Long.MIN_VALUE)
    }
}

/** Runs a session's [CaptureSession.pump] off the frame path until it is stopped, then [CaptureSession.finish]. */
internal interface CapturePump {
    fun start(session: CaptureSession)
    fun stop(session: CaptureSession)
    /** Whether a stopped session is still finishing. */
    fun busy(): Boolean
}

/** One background thread per session, pumping every 100 ms. */
internal class ThreadPump : CapturePump {
    @Volatile private var thread: Thread? = null

    override fun start(session: CaptureSession) {
        thread = com.overdrive.app.daemon.DaemonThreads.start("AdasCanCapture", com.overdrive.app.daemon.DaemonThreads.Work.TELEMETRY) {
            try {
                while (!session.stopping) {
                    session.pump()
                    LockSupport.parkNanos(PUMP_NS)
                }
            } finally {
                session.finish()
            }
        }
    }

    override fun stop(session: CaptureSession) {
        session.stopping = true
        thread?.let(LockSupport::unpark)
    }

    override fun busy() = thread?.isAlive == true

    private companion object {
        const val PUMP_NS = 100_000_000L
    }
}

/**
 * One recording: the frame path [offer]s into a preallocated ring; the capture thread samples the ego state, drains
 * the ring, adds the decode byte and the statistics, and appends to segment files of [files], rotating within the
 * folder's cap. [finish] logs the once-per-session summary.
 */
internal class CaptureSession(
    val number: Int,
    val request: CaptureRequest,
    val extras: Boolean,
    private val files: CaptureFiles,
    private val ego: CaptureEgo?,
    private val nanos: LongSupplier,
    wallMs: LongSupplier,
    private val debugBuild: Boolean,
    private val log: (String) -> Unit,
    ringRecords: Int = RING_RECORDS,
) {
    private val ids = request.ids.toIntArray()
    private val keys = (request.keys + if (extras) CaptureRequest.EXTRA_KEYS else emptyList()).map { it.packed }.toLongArray()
    private val all = request.all
    val ring = CaptureRing(ringRecords)
    private val startNs = nanos.asLong
    private val startWallMs = wallMs.asLong
    @Volatile private var egoNow = EgoSample.NONE
    @Volatile var stopping = false
    @Volatile var failure: String? = null
        private set
    @Volatile var summary: List<String> = emptyList()
        private set
    @Volatile var written = 0L
        private set
    @Volatile var bytes = 0L
        private set

    /** This session's segment names, oldest first, including any the cap has since deleted. */
    @Volatile var segments: List<String> = emptyList()
        private set

    // Capture thread only.
    private val batch = ByteArray(BATCH_RECORDS * CaptureFormat.RECORD_BYTES)
    private val payload = ByteArray(AdasCanDecoder.PAYLOAD_BYTES)
    private val stats = LinkedHashMap<Long, KeyStats>()
    private var segment = -1
    private var out: FileOutputStream? = null
    private var segmentLength = 0L
    private var pruned = 0
    private var nextEgoNs = Long.MIN_VALUE
    private var nextSyncNs = startNs + SYNC_NS
    private var egoReads = 0
    private var speedKnown = 0
    private var steeringKnown = 0
    private var finished = false

    /**
     * The frame path while recording: no lock, no allocation; a full ring drops the frame. Nothing between the claim
     * and the publish can throw, or the slot would hold back every later record.
     */
    fun offer(frame: ByteArray, id: Int, sel: Int, owned: Boolean) {
        if (frame.size < CanKey.HEADER_BYTES || !wants(id, sel)) return
        val seq = ring.claim()
        if (seq < 0L) return
        val now = nanos.asLong
        val b = ring.bytes
        val o = ring.offset(seq)
        CaptureFormat.putInt(b, o + CaptureFormat.T, ((now - startNs) / CaptureFormat.TICK_NS).toInt())
        System.arraycopy(frame, 0, b, o + CaptureFormat.REPORT, CanKey.HEADER_BYTES)
        val length = frame.size - CanKey.HEADER_BYTES
        val data = CanKey.dataOffset(frame)
        val available = frame.size - data
        val copied = if (available < AdasCanDecoder.PAYLOAD_BYTES) available else AdasCanDecoder.PAYLOAD_BYTES
        System.arraycopy(frame, data, b, o + CaptureFormat.PAYLOAD, copied)
        for (i in copied until AdasCanDecoder.PAYLOAD_BYTES) b[o + CaptureFormat.PAYLOAD + i] = 0
        b[o + CaptureFormat.LENGTH] = (if (length > 255) 255 else length).toByte()
        b[o + CaptureFormat.FLAGS] = ((if (owned) CaptureFormat.OWNED else 0) or (if (extraSlot(id, sel)) CaptureFormat.EXTRA else 0) or
            (if (data != CanKey.HEADER_BYTES) CaptureFormat.CLOCK_PREFIX else 0)).toByte()
        val e = egoNow
        CaptureFormat.putShort(b, o + CaptureFormat.SPEED, e.speed)
        CaptureFormat.putShort(b, o + CaptureFormat.STEERING, e.steering)
        CaptureFormat.putShort(b, o + CaptureFormat.YAW, e.yaw)
        b[o + CaptureFormat.GEAR] = e.gear.toByte()
        val age = if (e.atNs == Long.MIN_VALUE) CaptureFormat.UNKNOWN_U8 else ((now - e.atNs) / CaptureFormat.EGO_AGE_NS).coerceIn(0L, 254L).toInt()
        b[o + CaptureFormat.EGO_AGE] = age.toByte()
        ring.publish(seq)
    }

    private fun wants(id: Int, sel: Int): Boolean {
        if (all) return true
        for (x in ids) if (x == id) return true
        if (keys.isEmpty()) return false
        val packed = CanKey.pack(id, sel)
        for (k in keys) if (k == packed) return true
        return false
    }

    /** One step on the capture thread: the ego reading when due, then everything the ring holds. */
    fun pump() {
        if (failure != null) return
        val now = nanos.asLong
        if (ego != null && now >= nextEgoNs && !finished) {
            nextEgoNs = now + EGO_PERIOD_NS
            sampleEgo()
        }
        try {
            drain()
            if (now >= nextSyncNs) {
                nextSyncNs = now + SYNC_NS
                out?.fd?.sync()
            }
        } catch (e: IOException) {
            fail(e)
        } catch (e: RuntimeException) {
            fail(e)
        }
    }

    /** Writes what is left, closes the files and logs the summary. Capture thread, once. */
    fun finish() {
        if (finished) return
        finished = true
        pump()
        try {
            out?.let {
                it.fd.sync()
                it.close()
            }
        } catch (e: IOException) {
            if (failure == null) failure = e.javaClass.simpleName
        }
        out = null
        summary = summaryLines()
        summary.forEach(log)
    }

    private fun fail(e: Exception) {
        failure = "${e.javaClass.simpleName}: ${e.message}"
        log("Capture write failed: $failure")
        try {
            out?.close()
        } catch (_: IOException) {
        }
        out = null
    }

    private fun sampleEgo() {
        val source = ego ?: return
        val speed = read { source.speedKmh() }
        val steering = read { source.steeringDeg() }
        val yaw = read { source.yawRateDps() }
        val gear = try {
            source.gear()
        } catch (_: Throwable) {
            -1
        }
        egoReads++
        if (speed.isFinite() && speed >= 0) speedKnown++
        if (steering.isFinite()) steeringKnown++
        egoNow = EgoSample(
            speed = if (speed.isFinite() && speed >= 0) (speed * 100).roundToLong().coerceAtMost(0xfffeL).toInt() else CaptureFormat.UNKNOWN_U16,
            steering = signed(steering, 10.0),
            yaw = signed(yaw, 100.0),
            gear = if (gear in 0..254) gear else CaptureFormat.UNKNOWN_U8,
            atNs = nanos.asLong,
        )
    }

    private inline fun read(get: () -> Double): Double = try {
        get()
    } catch (_: Throwable) {
        Double.NaN
    }

    private fun signed(v: Double, scale: Double): Int =
        if (!v.isFinite()) CaptureFormat.UNKNOWN_S16 else (v * scale).roundToLong().coerceIn(-0x7fffL, 0x7ffeL).toInt()

    private fun drain() {
        while (true) {
            val n = ring.drain(batch, BATCH_RECORDS)
            if (n == 0) return
            val drops = ring.dropped().toInt()
            for (i in 0 until n) annotate(i * CaptureFormat.RECORD_BYTES, drops)
            write(n)
            if (n < BATCH_RECORDS) return
        }
    }

    // The decode byte and the statistics, from the same bytes the monitor decoded.
    private fun annotate(o: Int, drops: Int) {
        val b = batch
        CaptureFormat.putShort(b, o + CaptureFormat.DROPS, drops)
        val id = ((b[o + CaptureFormat.REPORT].toInt() and 0xff) shl 24) or ((b[o + CaptureFormat.REPORT + 1].toInt() and 0xff) shl 16) or
            ((b[o + CaptureFormat.REPORT + 2].toInt() and 0xff) shl 8) or (b[o + CaptureFormat.REPORT + 3].toInt() and 0xff)
        val sel = b[o + CaptureFormat.REPORT + 4].toInt() and 0xff
        val whole = b[o + CaptureFormat.REPORT + 5].toInt() == 0 &&
            (b[o + CaptureFormat.LENGTH].toInt() and 0xff) >= AdasCanDecoder.PAYLOAD_BYTES
        System.arraycopy(b, o + CaptureFormat.PAYLOAD, payload, 0, payload.size)
        val decode = decodeByte(id, sel, payload, whole)
        b[o + CaptureFormat.DECODE] = decode.toByte()
        stats.getOrPut(CanKey.pack(id, sel)) { KeyStats(id, sel) }.add(b, o, payload, decode)
    }

    private fun write(records: Int) {
        var from = 0
        while (from < records) {
            val stream = out ?: openSegment()
            val room = ((files.segmentBytes - segmentLength) / CaptureFormat.RECORD_BYTES).toInt()
            if (room <= 0) {
                closeSegment()
                continue
            }
            val n = minOf(room, records - from)
            stream.write(batch, from * CaptureFormat.RECORD_BYTES, n * CaptureFormat.RECORD_BYTES)
            segmentLength += n.toLong() * CaptureFormat.RECORD_BYTES
            bytes += n.toLong() * CaptureFormat.RECORD_BYTES
            written += n
            from += n
        }
    }

    private fun openSegment(): FileOutputStream {
        if (!files.dir.isDirectory && !files.dir.mkdirs() && !files.dir.isDirectory) throw IOException("cannot create ${files.dir}")
        segment++
        pruned += files.prune(files.segmentBytes)
        val name = CaptureFormat.name(number, segment)
        val stream = FileOutputStream(File(files.dir, name))
        try {
            stream.write(header())
        } catch (e: IOException) {
            stream.close()
            throw e
        }
        out = stream
        segmentLength = CaptureFormat.HEADER_BYTES.toLong()
        bytes += CaptureFormat.HEADER_BYTES
        segments = segments + name
        return stream
    }

    private fun closeSegment() {
        out?.let {
            it.fd.sync()
            it.close()
        }
        out = null
    }

    private fun header(): ByteArray {
        val h = ByteArray(CaptureFormat.HEADER_BYTES)
        System.arraycopy(CaptureFormat.MAGIC, 0, h, 0, 4)
        CaptureFormat.putShort(h, 4, CaptureFormat.VERSION)
        CaptureFormat.putShort(h, 6, CaptureFormat.HEADER_BYTES)
        CaptureFormat.putShort(h, 8, CaptureFormat.RECORD_BYTES)
        CaptureFormat.putShort(h, 10, segment)
        CaptureFormat.putInt(h, 12, number)
        CaptureFormat.putLong(h, 16, startWallMs)
        CaptureFormat.putLong(h, 24, startNs)
        CaptureFormat.putInt(h, 32, CaptureFormat.TICK_NS.toInt())
        CaptureFormat.putInt(h, 36, (if (extras) CaptureFormat.HEADER_EXTRA else 0) or
            (if (debugBuild) CaptureFormat.HEADER_DEBUG else 0) or (if (all) CaptureFormat.HEADER_ALL else 0))
        CaptureFormat.putInt(h, 40, request.minutes)
        CaptureFormat.putInt(h, 44, (files.capBytes / 1024).toInt())
        return h
    }

    /** Frames per ID/mux, type codes (0 included), payload byte spread and the bits that ever changed. */
    private fun summaryLines(): List<String> {
        val elapsed = elapsedNs()
        val egoHz = if (elapsed > 0) egoReads * 1e9 / elapsed else 0.0
        val lines = ArrayList<String>()
        lines += String.format(Locale.ROOT,
            "Capture summary: session %d ran %s; %d frames, %.1f MB in %d files (%s in %s)%s; dropped %d; " +
                "ego %.1f Hz, speed known %d%%, steering known %d%%%s",
            number, duration(elapsed), written, bytes / 1048576.0, segments.size,
            CaptureFormat.name(number, 0).replace("-000.", "-*."), files.dir.path,
            if (pruned > 0) ", $pruned older files deleted for the cap" else "", ring.dropped(), egoHz,
            percent(speedKnown, egoReads), percent(steeringKnown, egoReads),
            (if (extras) "; extra slots on" else "") + (failure?.let { "; stopped by $it" } ?: ""))
        for (s in stats.values.sortedWith(compareBy({ it.id }, { it.sel }))) lines += s.line()
        val silent = expectedKeys().filter { CanKey.pack(it.id, it.sel) !in stats }.sortedWith(compareBy({ it.id }, { it.sel }))
        if (silent.isNotEmpty()) lines += "Capture no frames: " + silent.joinToString(",")
        return lines
    }

    // The entries the monitor can subscribe for this request, so silent ones are named.
    private fun expectedKeys(): Set<CanKey> {
        val known = AdasCanGroup.values().flatMap { it.keys } + if (extras) CaptureRequest.EXTRA_KEYS else emptyList()
        return known.filterTo(LinkedHashSet()) { all || it.id in request.ids || (extras && it in CaptureRequest.EXTRA_KEYS) } + request.keys
    }

    private fun elapsedNs() = nanos.asLong - startNs

    private class KeyStats(val id: Int, val sel: Int) {
        private val target = id == AdasCanDecoder.FRONT_TARGETS || id == AdasCanDecoder.REAR_TARGETS ||
            id == AdasCanDecoder.FRONT_TARGETS_LEGACY || id == AdasCanDecoder.REAR_TARGETS_LEGACY
        private var count = 0L
        private var firstT = 0L
        private var lastT = 0L
        private val sum = LongArray(AdasCanDecoder.PAYLOAD_BYTES)
        private val squares = LongArray(AdasCanDecoder.PAYLOAD_BYTES)
        private var first = 0L
        private var changed = 0L
        private val types = LongArray(16)
        private var objects = 0L
        private var minLength = Int.MAX_VALUE
        private var maxLength = 0

        fun add(b: ByteArray, o: Int, payload: ByteArray, decode: Int) {
            val t = CaptureFormat.int(b, o + CaptureFormat.T).toLong() and 0xffffffffL
            var packed = 0L
            for (i in payload.indices) {
                val v = payload[i].toLong() and 0xff
                sum[i] += v
                squares[i] += v * v
                packed = packed or (v shl (8 * i))
            }
            if (count == 0L) {
                firstT = t
                first = packed
            }
            changed = changed or (packed xor first)
            lastT = t
            count++
            val length = b[o + CaptureFormat.LENGTH].toInt() and 0xff
            if (length < minLength) minLength = length
            if (length > maxLength) maxLength = length
            if (target) {
                types[decode and 0xf]++
                if (decode and CaptureFormat.DECODE_OBJECT != 0) objects++
            }
        }

        fun line(): String {
            val spanS = (lastT - firstT) * CaptureFormat.TICK_NS / 1e9
            val hz = if (count > 1 && spanS > 0) (count - 1) / spanS else 0.0
            val sd = sum.indices.joinToString(" ") { i ->
                val mean = sum[i].toDouble() / count
                String.format(Locale.ROOT, "%.1f", sqrt(maxOf(0.0, squares[i].toDouble() / count - mean * mean)))
            }
            val masks = (0 until AdasCanDecoder.PAYLOAD_BYTES).joinToString(" ") {
                String.format(Locale.ROOT, "%02x", (changed ushr (8 * it)) and 0xff)
            }
            val typeText = if (!target) "" else "; type " + types.indices.filter { types[it] > 0 }.joinToString(" ") { "$it:${types[it]}" } +
                "; objects $objects"
            val lengthText = if (minLength == AdasCanDecoder.PAYLOAD_BYTES && maxLength == AdasCanDecoder.PAYLOAD_BYTES) ""
            else if (minLength == maxLength) "; payload $minLength bytes" else "; payload $minLength..$maxLength bytes"
            return String.format(Locale.ROOT, "Capture %03x/%d: %d frames, %.1f Hz%s; byte sd %s; changed bits %s%s",
                id, sel, count, hz, typeText, sd, masks, lengthText)
        }
    }

    companion object {
        const val RING_RECORDS = 8192
        const val BATCH_RECORDS = 512
        const val EGO_PERIOD_NS = 100_000_000L
        const val SYNC_NS = 30_000_000_000L

        /**
         * The type code (the class field of the slot's layout) and what the monitor's decoder made of the frame; only
         * a [whole] report (second selector 0, eight payload bytes) reaches that decoder.
         */
        fun decodeByte(id: Int, sel: Int, payload: ByteArray, whole: Boolean): Int {
            val classStart = when (id) {
                AdasCanDecoder.FRONT_TARGETS -> 20
                AdasCanDecoder.REAR_TARGETS -> 48
                AdasCanDecoder.FRONT_TARGETS_LEGACY, AdasCanDecoder.REAR_TARGETS_LEGACY -> 44
                else -> return 0
            }
            var decode = AdasCanDecoder.bits(payload, classStart, 4)
            if (!whole) return decode
            val slot = AdasCanDecoder.target(id, sel, payload) ?: return decode
            decode = decode or CaptureFormat.DECODE_SLOT
            if (slot.legacy) decode = decode or CaptureFormat.DECODE_LEGACY
            val target = slot.target ?: return decode
            decode = decode or CaptureFormat.DECODE_OBJECT
            if (target.primary) decode = decode or CaptureFormat.DECODE_PRIMARY
            return decode
        }

        /** The research slots: 0x295 mux 5-8 and 0x291 mux 4-6. */
        fun extraSlot(id: Int, sel: Int) = (id == AdasCanDecoder.FRONT_TARGETS && sel in 5..8) || (id == AdasCanDecoder.REAR_TARGETS && sel in 4..6)

        fun duration(ns: Long): String {
            val s = maxOf(0L, ns / 1_000_000_000L)
            return if (s >= 60) String.format(Locale.ROOT, "%dm%02ds", s / 60, s % 60) else "${s}s"
        }

        private fun percent(part: Int, whole: Int) = if (whole == 0) 0 else part * 100 / whole
    }
}
