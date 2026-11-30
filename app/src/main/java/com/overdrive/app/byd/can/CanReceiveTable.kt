package com.overdrive.app.byd.can

import android.content.Context
import com.overdrive.app.byd.BydDeviceHelper
import com.overdrive.app.util.ScratchRoot
import java.io.File
import java.io.IOException
import java.lang.reflect.Method
import java.util.Locale

/**
 * The receive-table entries this process owns, each with its own ScratchRoot marker. The table is global
 * and outlives the process, so only marked entries are removed; other clients' entries are never touched.
 * Table writes run on the owner's worker; [onFrame] runs on the SDK callback thread.
 */
class CanReceiveTable internal constructor(
    private val writer: Writer,
    private val markers: Markers,
    private val log: (String) -> Unit,
) {
    /** Sends one 8-byte record; true when the SDK accepted it. */
    internal fun interface Writer {
        @Throws(Exception::class)
        fun send(record: ByteArray): Boolean
    }

    internal interface Markers {
        /** Every ownership marker on disk, including those a previous run left. */
        fun list(): Set<CanKey>
        fun exists(key: CanKey): Boolean
        /** False when the marker already exists or cannot be written. */
        fun create(key: CanKey): Boolean
        /** True once the marker is gone. */
        fun delete(key: CanKey): Boolean
    }

    private class Entry(val key: CanKey) {
        var accepted = false
        var addedMs = 0L
        var watchFromMs = 0L
        var attempts = 0
        var nextAttemptMs = 0L
        var refusedLogged = false
        var stalled = false
    }

    private class Flow {
        var lastMs = -1L
        var periodMs = 0L
        var window = 0
    }

    private val owned = LinkedHashMap<CanKey, Entry>()
    // Read on the callback thread for every frame, so it is an immutable copy.
    @Volatile private var ownedView: Set<CanKey> = emptySet()
    private val stale = LinkedHashSet<CanKey>()
    private val failing = HashSet<CanKey>()
    private var scanned = false
    private val flows = HashMap<CanKey, Flow>()
    private var windowStartMs = -1L

    /** Watchdog activity since this table was created. */
    @Volatile var stalls = 0
        private set
    @Volatile var reAdds = 0
        private set

    @Synchronized
    fun ownedKeys(): Set<CanKey> = owned.keys.toSet()

    /** Whether this process owns [key]'s entry; cheap enough for every frame. */
    fun isOwned(key: CanKey): Boolean = key in ownedView

    /** Whether owned or stale entries still need a removal. */
    @Synchronized
    fun needsCleanup(): Boolean {
        scan()
        return owned.isNotEmpty() || stale.isNotEmpty()
    }

    /** Removes the entries a previous run left behind; true when none remain. */
    @Synchronized
    fun reclaim(): Boolean {
        scan()
        val pending = stale.iterator()
        while (pending.hasNext()) {
            val key = pending.next()
            if (remove(key)) {
                pending.remove()
                log("Removed stale table entry $key")
            }
        }
        return stale.isEmpty()
    }

    /** Makes the owned entries exactly [keys], after stale ones are gone. Retries refused adds with backoff. */
    @Synchronized
    fun own(keys: Set<CanKey>, nowMs: Long) {
        for (key in keys) require(key.id !in RESERVED) { "$key belongs to another monitor" }
        reclaim()
        for (key in owned.keys - keys) {
            owned.remove(key)
            publishOwned()
            if (!remove(key)) stale += key
        }
        for (key in keys) {
            if (key in owned || key in stale) continue
            if (!markers.create(key)) {
                if (markers.exists(key)) stale += key else warnOnce(key, "Cannot write the ownership marker for $key")
                continue
            }
            failing -= key
            val entry = Entry(key)
            owned[key] = entry
            // Published before the add, so the first frames it brings are decoded.
            publishOwned()
            add(entry, nowMs)
        }
        for (entry in owned.values) if (!entry.accepted && nowMs >= entry.nextAttemptMs) add(entry, nowMs)
    }

    /** Removes every owned entry; true when the table holds none of ours. */
    @Synchronized
    fun releaseAll(): Boolean {
        for (key in owned.keys.toList()) {
            owned.remove(key)
            publishOwned()
            if (!remove(key)) stale += key
        }
        return reclaim()
    }

    /** Counts a frame for the rate; an owned key's frame also feeds the watchdog. Returns whether it is owned. */
    fun onFrame(key: CanKey, nowMs: Long): Boolean = synchronized(flows) {
        val flow = flows.getOrPut(key) { Flow() }
        if (windowStartMs < 0) windowStartMs = nowMs
        flow.window++
        if (key !in ownedView) return@synchronized false
        val gap = nowMs - flow.lastMs
        if (flow.lastMs >= 0 && gap in 1..MAX_PERIOD_MS) {
            flow.periodMs = if (flow.periodMs == 0L) gap else (flow.periodMs * 7 + gap) / 8
        }
        flow.lastMs = nowMs
        true
    }

    /**
     * Re-adds an accepted entry whose frames stopped for over 3x their period (at least 2 s), which happens
     * when another client removes it from the shared table. Attempts back off 2 s, 5 s, 15 s, then 60 s.
     */
    @Synchronized
    fun watchdog(nowMs: Long) {
        for (entry in owned.values) {
            if (!entry.accepted) {
                if (nowMs >= entry.nextAttemptMs) add(entry, nowMs)
                continue
            }
            val (lastMs, periodMs) = synchronized(flows) { flows[entry.key]?.let { it.lastMs to it.periodMs } } ?: continue
            // An entry that never delivered gives no evidence that the car sends this ID.
            if (lastMs < entry.addedMs) continue
            val silentMs = nowMs - maxOf(lastMs, entry.watchFromMs)
            if (silentMs > maxOf(3 * periodMs, MIN_STALL_MS)) {
                if (!entry.stalled) {
                    entry.stalled = true
                    entry.attempts = 0
                    entry.nextAttemptMs = nowMs
                    stalls++
                    log("No frames for $silentMs ms on ${entry.key} (period $periodMs ms); re-adding")
                }
                if (nowMs >= entry.nextAttemptMs) {
                    entry.attempts++
                    reAdds++
                    send(entry.key, ADD)
                    entry.nextAttemptMs = nowMs + BACKOFF_MS[minOf(entry.attempts - 1, BACKOFF_MS.lastIndex)]
                }
            } else if (entry.stalled) {
                entry.stalled = false
                log("Frames resumed on ${entry.key} after ${entry.attempts} re-adds")
            }
        }
    }

    /** Measures silence from [nowMs] again, after a listener gap in which no frame could arrive. */
    @Synchronized
    fun restartWatch(nowMs: Long) {
        for (entry in owned.values) {
            entry.watchFromMs = nowMs
            entry.stalled = false
        }
    }

    /** Frames per second for each key heard since the previous call. */
    fun drainRates(nowMs: Long): Map<CanKey, Float> = synchronized(flows) {
        val spanMs = if (windowStartMs < 0) 0L else nowMs - windowStartMs
        val rates = flows.mapValues { (_, flow) -> if (spanMs > 0) flow.window * 1000f / spanMs else 0f }.toSortedMap(KEY_ORDER)
        for (flow in flows.values) flow.window = 0
        windowStartMs = nowMs
        rates
    }

    /** Forgets frame timing, for example when the ignition goes off. */
    fun clearFlows() = synchronized(flows) {
        flows.clear()
        windowStartMs = -1L
    }

    private fun publishOwned() {
        ownedView = owned.keys.toHashSet()
    }

    private fun scan() {
        if (scanned) return
        scanned = true
        stale += markers.list().filter { it.id !in RESERVED && it !in owned }
    }

    private fun add(entry: Entry, nowMs: Long) {
        entry.accepted = send(entry.key, ADD)
        if (entry.accepted) {
            if (entry.refusedLogged) log("Table accepted ${entry.key} after ${entry.attempts} retries")
            entry.refusedLogged = false
            entry.attempts = 0
            entry.addedMs = nowMs
            entry.stalled = false
        } else {
            entry.attempts++
            entry.nextAttemptMs = nowMs + BACKOFF_MS[minOf(entry.attempts - 1, BACKOFF_MS.lastIndex)]
            if (!entry.refusedLogged) log("Table refused ${entry.key}; retrying")
            entry.refusedLogged = true
        }
    }

    private fun remove(key: CanKey): Boolean {
        val removed = send(key, REMOVE) && markers.delete(key)
        if (removed) failing -= key else warnOnce(key, "Table entry $key not removed yet; retrying")
        return removed
    }

    private fun warnOnce(key: CanKey, message: String) {
        if (failing.add(key)) log(message)
    }

    private fun send(key: CanKey, action: Int): Boolean = try {
        writer.send(record(key, action))
    } catch (unavailable: Exception) {
        false
    } catch (unavailable: LinkageError) {
        false
    }

    internal companion object {
        const val ADD = 1
        const val REMOVE = 2
        /** Owned by the drive-mode monitor and the key-fob monitor; never written here. */
        val RESERVED = setOf(0x180, 0x342)
        private const val MIN_STALL_MS = 2_000L
        private const val MAX_PERIOD_MS = 10_000L
        private val BACKOFF_MS = longArrayOf(2_000L, 5_000L, 15_000L, 60_000L)
        private val KEY_ORDER = compareBy<CanKey>({ it.id }, { it.sel })

        /** Big-endian ID, two selectors, change notification, then add (1) or remove (2). */
        fun record(key: CanKey, action: Int) = byteArrayOf(
            (key.id ushr 24).toByte(), (key.id ushr 16).toByte(), (key.id ushr 8).toByte(), key.id.toByte(),
            key.sel.toByte(), 0, 1, action.toByte(),
        )
    }
}

/** Ownership markers in the scratch root, named after the ID and selector. */
internal class ScratchMarkers(private val root: () -> String = ScratchRoot::dir) : CanReceiveTable.Markers {
    override fun list(): Set<CanKey> = File(root()).list()?.mapNotNullTo(HashSet(), ::parse) ?: emptySet()

    override fun exists(key: CanKey) = file(key).exists()

    override fun create(key: CanKey): Boolean = try {
        file(key).createNewFile()
    } catch (unwritable: IOException) {
        false
    } catch (unwritable: SecurityException) {
        false
    }

    override fun delete(key: CanKey): Boolean = file(key).let { it.delete() || !it.exists() }

    private fun file(key: CanKey) = File(root(), name(key))

    companion object {
        private val NAME = Regex("overdrive_can_table_([0-9a-f]{3,7})_([0-9a-f]{2})\\.pending")

        fun name(key: CanKey): String =
            String.format(Locale.ROOT, "overdrive_can_table_%03x_%02x.pending", key.id, key.sel)

        fun parse(name: String): CanKey? =
            NAME.matchEntire(name)?.let { CanKey(it.groupValues[1].toInt(16), it.groupValues[2].toInt(16)) }
    }
}

/** Writes table records through the vehicle-data device, as the drive-mode monitor does. */
internal class VehicleDataTableWriter(private val context: () -> Context?) : CanReceiveTable.Writer {
    private var boundContext: Context? = null
    private var device: Any? = null
    private var sendTable: Method? = null

    override fun send(record: ByteArray): Boolean {
        val current = context()
        if (current !== boundContext) {
            boundContext = current
            device = null
            sendTable = null
        }
        val target = device ?: BydDeviceHelper.getDevice(VEHICLE_DATA_DEVICE, current)
            ?: throw IOException("vehicle-data device unavailable")
        val method = sendTable ?: target.javaClass.getMethod("sendRegisterTable", Int::class.javaPrimitiveType, ByteArray::class.java)
        device = target
        sendTable = method
        return method.invoke(target, 1, record) == 0
    }

    private companion object {
        const val VEHICLE_DATA_DEVICE = "android.hardware.bydauto.vehicledata.BYDAutoVehicleDataDevice"
    }
}
