package com.overdrive.app.byd.can

import android.content.Context
import com.overdrive.app.byd.OtaReportListeners
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.function.BooleanSupplier
import java.util.function.IntSupplier
import java.util.function.LongSupplier
import java.util.concurrent.locks.LockSupport

/**
 * The SDK's delivery, modelled: a producer stands in for the native observer thread (BYDAutoManagerT) and posts each
 * event to one single-thread queue, as BYDAutoDeviceManager posts to its Handler. The queue's thread runs the real
 * frame path: OtaFrameBus.deliver, then AdasCanMonitor's client (receive table, decoder, state, lag counter). The
 * events go at 250 a second, the outbound drive's rate, for 7 s, while a second queue standing in for the daemon's main
 * thread is blocked for 5 s, as it was by the drive's load. Events on their own thread keep up; the same 5 s on the
 * thread they share would have held every event 5 s.
 */
class BydEventDeliveryStressTest {
    class Value(@JvmField val bufferDataValue: ByteArray?)

    private val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    private var sink: ((String, Array<out Any?>?) -> Unit)? = null
    private val bus = OtaFrameBus { _, s ->
        sink = s
        OtaFrameBus.Registration {}
    }
    private val clock = LongSupplier { System.nanoTime() / 1_000_000L }
    private val monitor = AdasCanMonitor(
        reports = { context: Context?, keys, client -> bus.attach(context, keys, client) },
        tableFor = { _ -> CanReceiveTable({ true }, MemoryMarkers(), logs::add) },
        enabled = BooleanSupplier { true },
        accLamp = IntSupplier { 0 },
        clock = clock,
        worker = object : AdasCanMonitor.Worker {
            override fun post(task: Runnable) = task.run()
            override fun startTicks(periodMs: Long, task: Runnable) {}
            override fun stopTicks() {}
        },
        log = logs::add,
    )

    @Test
    fun theEventThreadKeepsUpAt250PerSecondWhileTheMainThreadIsBlockedForFiveSeconds() {
        monitor.open(null)
        monitor.setAccOn(true)
        monitor.demand("stress", setOf(AdasCanGroup.TARGETS, AdasCanGroup.SIGN, AdasCanGroup.ACC, AdasCanGroup.LANES))
        val deliver = sink!!
        val events = Executors.newSingleThreadExecutor { Thread(it, "BydEvents") }
        val main = Executors.newSingleThreadExecutor { Thread(it, "main") }
        val total = 250 * 7
        val handled = CountDownLatch(total)
        val worstMs = AtomicLong()
        val latencies = LongArray(total)
        val busyNs = AtomicLong()
        val mainWorstMs = AtomicLong()
        try {
            val start = System.nanoTime()
            var counter = 0
            for (i in 0 until total) {
                // The main thread's stall: from 1 s in, 5 s long.
                if (i == 250) main.execute {
                    val until = System.nanoTime() + 5_000_000_000L
                    while (System.nanoTime() < until) LockSupport.parkNanos(until - System.nanoTime())
                }
                // Paced at 4 ms per event, from the start, so a late producer catches up rather than drifts.
                val due = start + i * 4_000_000L
                while (System.nanoTime() < due) LockSupport.parkNanos(due - System.nanoTime())
                val frame = frameFor(i) { counter++ }
                val postedNs = System.nanoTime()
                events.execute {
                    val began = System.nanoTime()
                    deliver("onDataEventChanged", arrayOf(OtaReportListeners.DYNAMIC_REPORT, Value(frame)))
                    val ended = System.nanoTime()
                    busyNs.addAndGet(ended - began)
                    val ms = (ended - postedNs) / 1_000_000L
                    latencies[i] = ms
                    worstMs.accumulateAndGet(ms) { a, b -> maxOf(a, b) }
                    handled.countDown()
                }
                // What the main thread's queue shows meanwhile: a probe every 100 ms.
                if (i % 25 == 0) {
                    main.execute { mainWorstMs.accumulateAndGet((System.nanoTime() - postedNs) / 1_000_000L) { a, b -> maxOf(a, b) } }
                }
            }
            assertTrue("all events handled", handled.await(10, TimeUnit.SECONDS))
            main.submit {}.get(10, TimeUnit.SECONDS)
        } finally {
            events.shutdownNow()
            main.shutdownNow()
        }
        val sorted = latencies.sorted()
        val p99 = sorted[(sorted.size * 99) / 100]
        val perEventUs = busyNs.get() / total / 1_000L
        println("BydEvents: $total events, p50 ${sorted[sorted.size / 2]} ms, p99 $p99 ms, worst ${worstMs.get()} ms, " +
            "$perEventUs us per event; main thread worst ${mainWorstMs.get()} ms")
        assertTrue("p99 $p99 ms", p99 < 50)
        assertTrue("worst ${worstMs.get()} ms", worstMs.get() < 500)
        assertTrue("$perEventUs us per event", perEventUs < 500)
        // The control: the main thread was 5 s behind, which is how late every event would have run there.
        assertTrue("main ${mainWorstMs.get()} ms", mainWorstMs.get() >= 4_500)
        // On time all along: the blind-spot counter never read the reports as late.
        assertFalse(monitor.state.lagging())
        assertTrue(monitor.state.lagMs() < 500)
        assertEquals(0, logs.count { it.startsWith("CAN reports arrive") })
        assertTrue(monitor.snapshot().bsd != null)
    }

    /** Today's mix: 0x418 at 20 Hz with its counter, the radar slots, lanes and the lane state, cruise, the limit. */
    private fun frameFor(i: Int, nextCounter: () -> Int): ByteArray = when (i % 12) {
        0 -> frame(0x418, 0).also { it[CanKey.HEADER_BYTES + 6] = ((nextCounter() and 0xF) shl 4).toByte() }
        1, 2, 3, 4 -> frame(0x295, i % 12).also {
            it[CanKey.HEADER_BYTES] = (i % 12).toByte()
            it[CanKey.HEADER_BYTES + 1] = 125
        }
        5, 6, 7 -> frame(0x291, i % 12 - 4).also { it[CanKey.HEADER_BYTES] = (i % 12 - 4).toByte() }
        8, 9 -> frame(0x297, i % 12 - 7).also { it[CanKey.HEADER_BYTES] = (i % 12 - 7).toByte() }
        10 -> frame(0x316, 0)
        else -> if (i % 24 == 11) frame(0x32d, 0) else frame(0x237, 0)
    }

    private fun frame(id: Int, mux: Int): ByteArray {
        val out = ByteArray(CanKey.HEADER_BYTES + 8)
        out[2] = (id ushr 8).toByte()
        out[3] = id.toByte()
        out[4] = mux.toByte()
        return out
    }

    private class MemoryMarkers : CanReceiveTable.Markers {
        private val keys = HashSet<CanKey>()
        override fun list() = synchronized(keys) { keys.toSet() }
        override fun exists(key: CanKey) = synchronized(keys) { key in keys }
        override fun create(key: CanKey) = synchronized(keys) { keys.add(key) }
        override fun delete(key: CanKey): Boolean = synchronized(keys) {
            keys.remove(key)
            true
        }
    }
}
