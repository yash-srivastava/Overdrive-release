package com.overdrive.app.byd.can

import com.overdrive.app.byd.can.CaptureTestSupport.frame
import com.overdrive.app.byd.can.CaptureTestSupport.front
import com.overdrive.app.byd.can.CaptureTestSupport.payload
import com.overdrive.app.byd.can.CaptureTestSupport.rear
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AdasCanCaptureTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var nowNs = 5_000_000_000L
    private val logs = ArrayList<String>()
    private val ego = FakeEgo()
    private val dir: File by lazy { File(tmp.root, "capture") }

    private fun session(
        request: CaptureRequest = CaptureRequest(),
        files: CaptureFiles = CaptureFiles(dir, request.capBytes),
        extras: Boolean = false,
        ring: Int = 1024,
        source: CaptureEgo? = ego,
    ) = CaptureSession(files.nextSession(), request, extras, files, source, { nowNs }, { WALL_MS }, debugBuild = true,
        log = logs::add, ringRecords = ring)

    @Test
    fun theFlagTextParsesWithDefaultsAndNamesWhatItIgnored() {
        val defaults = CaptureRequest.parse("")
        assertEquals(20, defaults.minutes)
        assertEquals(20L shl 20, defaults.capBytes)
        assertEquals(setOf(0x291, 0x295, 0x36f, 0x374, 0x418), defaults.ids)
        assertFalse(defaults.extra)
        assertEquals(setOf(AdasCanGroup.TARGETS, AdasCanGroup.BSD), defaults.groups())

        val problems = ArrayList<String>()
        val r = CaptureRequest.parse("minutes=5 mb=2\nids=295, 291/5,0x418 # a comment\nextra=1 spent=1500 colour=red minutes=500", problems)
        assertEquals(5, r.minutes)
        assertEquals(2L shl 20, r.capBytes)
        assertEquals(setOf(0x295, 0x418), r.ids)
        assertEquals(setOf(CanKey(0x291, 5)), r.keys)
        assertTrue(r.extra)
        assertEquals(1500L, r.spentMs)
        assertEquals(listOf("unknown setting colour", "minutes must be 1..120"), problems)
        // The text round-trips, and the time spent is progress, not part of the request.
        assertEquals("minutes=5\nmb=2\nids=295,418,291/5\nextra=1\nspent=1500\n", r.format())
        assertEquals(r, CaptureRequest.parse(r.format()))
        assertEquals(1500L, CaptureRequest.parse(r.format()).spentMs)
        assertEquals(r, r.withSpent(0))

        val all = CaptureRequest.parse("ids=all")
        assertTrue(all.all)
        assertEquals(AdasCanGroup.values().toSet(), all.groups())
        assertEquals(setOf(AdasCanGroup.SIGN), CaptureRequest.parse("ids=2b4").groups())
        for (bad in listOf("295,zz", "800", "295/256", "", "/1")) assertNull(bad, CaptureRequest.parseIds(bad))

        // Only out of P by default; start=now records from ignition and is part of the request.
        assertTrue(defaults.startOnDrive)
        val fromIgnition = CaptureRequest.parse("minutes=5 start=now")
        assertFalse(fromIgnition.startOnDrive)
        assertEquals("minutes=5\nmb=20\nids=291,295,36f,374,418\nstart=now\n", fromIgnition.format())
        assertEquals(fromIgnition, CaptureRequest.parse(fromIgnition.format()))
        assertFalse(fromIgnition.withSpent(1_000).startOnDrive)
        assertFalse(fromIgnition == CaptureRequest.parse("minutes=5"))
        assertTrue(CaptureRequest.parse("start=drive").startOnDrive)
        val startProblems = ArrayList<String>()
        assertTrue(CaptureRequest.parse("start=soon", startProblems).startOnDrive)
        assertEquals(listOf("start must be drive or now: soon"), startProblems)
    }

    @Test
    fun theRingDropsWhenFullAndHandsBackRecordsInOrder() {
        val ring = CaptureRing(4)
        assertEquals(listOf(0L, 1L, 2L, 3L), List(4) { ring.claim() })
        assertEquals(-1L, ring.claim())
        assertEquals(1L, ring.dropped())
        val out = ByteArray(4 * CaptureFormat.RECORD_BYTES)
        // A slot claimed but not yet published holds back the ones after it.
        for (s in listOf(1L, 2L)) {
            ring.bytes[ring.offset(s)] = s.toByte()
            ring.publish(s)
        }
        assertEquals(0, ring.drain(out, 4))
        ring.publish(0L)
        assertEquals(3, ring.drain(out, 4))
        assertEquals(listOf(0, 1, 2), List(3) { out[it * CaptureFormat.RECORD_BYTES].toInt() })
        assertEquals(listOf(4L, 5L, 6L), List(3) { ring.claim() })
        assertEquals(-1L, ring.claim())
        assertEquals(2L, ring.dropped())
    }

    @Test
    fun concurrentProducersNeitherLoseNorReorderWhatTheRingHasRoomFor() {
        val ring = CaptureRing(1 shl 16)
        val threads = 4
        val each = 10_000
        val go = CountDownLatch(1)
        val producers = List(threads) { w ->
            Thread {
                go.await()
                for (i in 0 until each) {
                    val s = ring.claim()
                    check(s >= 0)
                    val o = ring.offset(s)
                    CaptureFormat.putInt(ring.bytes, o, w)
                    CaptureFormat.putInt(ring.bytes, o + 4, i)
                    ring.publish(s)
                }
            }.apply { start() }
        }
        go.countDown()
        val out = ByteArray(512 * CaptureFormat.RECORD_BYTES)
        val last = IntArray(threads) { -1 }
        var total = 0
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (total < threads * each && System.nanoTime() < deadline) {
            val n = ring.drain(out, 512)
            for (k in 0 until n) {
                val w = CaptureFormat.int(out, k * CaptureFormat.RECORD_BYTES)
                val i = CaptureFormat.int(out, k * CaptureFormat.RECORD_BYTES + 4)
                assertEquals("producer $w", last[w] + 1, i)
                last[w] = i
            }
            total += n
            if (n == 0) Thread.yield()
        }
        producers.forEach { it.join() }
        assertEquals(threads * each, total)
        assertEquals(0L, ring.dropped())
    }

    @Test
    fun aRecordHoldsTheRawFrameTheEgoStateAndTheAppsDecode() {
        val s = session()
        s.pump() // the first ego reading
        nowNs += 70_000_000L
        val ahead = front(2, xRaw = 120, yRaw = 300, type = 1, primary = 1)
        s.offer(frame(0x295, 2, ahead), 0x295, 2, owned = true)
        s.offer(frame(0x291, 1, rear(1, 0, 0, 0)), 0x291, 1, owned = true)
        s.offer(frame(0x316, 0, payload(Triple(4, 2, 3))), 0x316, 0, owned = true)
        s.offer(frame(0x418, 0, byteArrayOf(9, 8, 7, 6)), 0x418, 0, owned = false)
        s.offer(frame(0x295, 6, front(6, 120, 300, 1)), 0x295, 6, owned = true)
        s.offer(frame(0x295, 2, ahead, sel2 = 1), 0x295, 2, owned = true)
        s.offer(ByteArray(5), 0, 0, owned = true)
        nowNs += 30_000_000L
        s.finish()

        val file = File(dir, "cap-000001-000.odcan")
        val h = CaptureTestSupport.header(file)
        assertEquals(listOf("ODCN", 1, 64, 32, 0, 1), listOf(h.magic, h.version, h.headerBytes, h.recordBytes, h.segment, h.session))
        assertEquals(WALL_MS, h.wallMs)
        assertEquals(5_000_000_000L, h.startNs)
        assertEquals(listOf(100_000, CaptureFormat.HEADER_DEBUG, 20, 20 * 1024), listOf(h.tickNs, h.flags, h.minutes, h.capKib))

        val records = CaptureTestSupport.read(dir)
        assertEquals(listOf("295/2", "291/1", "418/0", "295/6", "295/2"), records.map { it.key })
        val a = records[0]
        assertEquals(700L, a.ticks)
        assertEquals(ahead.toList(), a.payload.toList())
        assertEquals(listOf(8, CaptureFormat.OWNED, 7250, -123, CaptureFormat.UNKNOWN_S16, 4, 7, 0x71),
            listOf(a.length, a.flags, a.speed, a.steering, a.yaw, a.gear, a.egoAge, a.decode))
        assertEquals(CaptureFormat.DECODE_SLOT, records[1].decode)
        val short = records[2]
        assertEquals(listOf(9, 8, 7, 6, 0, 0, 0, 0), short.payload.map { it.toInt() })
        assertEquals(listOf(4, 0, 0), listOf(short.length, short.flags, short.decode))
        // An extra mux keeps its type code but is no slot; a foreign second selector never reaches the decoder.
        assertEquals(listOf(CaptureFormat.OWNED or CaptureFormat.EXTRA, 1), listOf(records[3].flags, records[3].decode))
        assertEquals(listOf(1, 1), listOf(records[4].sel2, records[4].decode))
        assertEquals(1, ego.reads)
    }

    @Test
    fun aDiLink5ClockPrefixIsLeftOutOfTheRecordAndFlagged() {
        // #2337: the record keeps the 8 CAN data bytes after the 4-byte clock, with the length as received.
        val s = session()
        s.pump()
        val data = byteArrayOf(0xFD.toByte(), 0x81.toByte(), 0x55, 0xF0.toByte(), 1, 2, 3, 4)
        s.offer(frame(0x418, 0, byteArrayOf(0x1E, 0x7D, 0x00, 0x12) + data), 0x418, 0, owned = true)
        s.offer(frame(0x418, 0, data), 0x418, 0, owned = true)
        nowNs += 30_000_000L
        s.finish()

        val records = CaptureTestSupport.read(dir)
        assertEquals(2, records.size)
        assertEquals(data.toList(), records[0].payload.toList())
        assertEquals(listOf(12, CaptureFormat.OWNED or CaptureFormat.CLOCK_PREFIX), listOf(records[0].length, records[0].flags))
        assertEquals(data.toList(), records[1].payload.toList())
        assertEquals(listOf(8, CaptureFormat.OWNED), listOf(records[1].length, records[1].flags))
    }

    @Test
    fun offeringAFrameAllocatesNothing() {
        val counter = AllocationCounter.create()
        assumeTrue("this JVM does not count allocations", counter != null)
        val s = session(ring = 1 shl 18)
        val report = frame(0x295, 2, front(2, 120, 300, 1))
        repeat(50_000) { s.offer(report, 0x295, 2, true) }
        val before = counter!!.bytes()
        repeat(200_000) { s.offer(report, 0x295, 2, true) }
        val allocated = counter.bytes() - before
        assertTrue("200000 frames allocated $allocated bytes", allocated < 4_096)
        assertEquals(0L, s.ring.dropped())
    }

    @Test
    fun segmentsRotateAndTheFolderNeverOutgrowsItsCap() {
        val segment = CaptureFormat.HEADER_BYTES + 10L * CaptureFormat.RECORD_BYTES
        val files = CaptureFiles(dir, capBytes = 3 * segment, segmentBytes = segment)
        val s = session(files = files)
        for (i in 0 until 95) {
            nowNs += 50_000_000L
            s.offer(frame(0x418, 0, byteArrayOf(i.toByte(), 0, 0, 0, 0, 0, 0, 0)), 0x418, 0, true)
            if (i % 7 == 0) {
                s.pump()
                assertTrue(files.total() <= files.capBytes)
            }
        }
        s.finish()
        assertEquals(listOf("cap-000001-007.odcan", "cap-000001-008.odcan", "cap-000001-009.odcan"), files.list().map { it.name })
        assertTrue(files.total() <= files.capBytes)
        assertEquals((70 until 95).toList(), CaptureTestSupport.read(dir).map { it.payload[0].toInt() })
        assertEquals(listOf(7, 8, 9), files.list().map { CaptureTestSupport.header(it).segment })
        assertTrue(s.summary[0], s.summary[0].contains("; 95 frames, 0.0 MB in 10 files (cap-000001-*.odcan in ${dir.path}), " +
            "7 older files deleted for the cap; dropped 0;"))
    }

    @Test
    fun aTornTailAndARestartLeaveEverySessionReadable() {
        val files = CaptureFiles(dir, 20L shl 20)
        val died = session(files = files)
        repeat(5) { died.offer(frame(0x418, 0, ByteArray(8)), 0x418, 0, true) }
        died.pump()
        // The daemon died half way through a record.
        File(dir, "cap-000001-000.odcan").appendBytes(ByteArray(7) { 1 })
        val next = session(files = files)
        assertEquals(2, next.number)
        repeat(3) { next.offer(frame(0x418, 0, ByteArray(8)), 0x418, 0, true) }
        next.finish()
        assertEquals(listOf(1, 1, 1, 1, 1, 2, 2, 2), CaptureTestSupport.read(dir).map { it.session })
    }

    @Test
    fun theSummaryCountsFramesTypeCodesByteSpreadAndChangedBits() {
        val s = session()
        for (i in 0 until 3) {
            nowNs += 50_000_000L
            s.offer(frame(0x291, 1, rear(1, 0, 0, 0)), 0x291, 1, true)
        }
        for (y in listOf(300, 301)) {
            nowNs += 50_000_000L
            s.offer(frame(0x295, 2, front(2, 120, y, 1)), 0x295, 2, true)
        }
        s.pump()
        nowNs += 1_000_000_000L
        s.finish()
        assertEquals(listOf(
            "Capture 291/1: 3 frames, 20.0 Hz; type 0:3; objects 0; byte sd 0.0 0.0 0.0 0.0 0.0 0.0 0.0 0.0; changed bits 00 00 00 00 00 00 00 00",
            "Capture 295/2: 2 frames, 20.0 Hz; type 1:2; objects 2; byte sd 0.0 0.0 0.0 0.0 0.0 0.5 0.0 0.0; changed bits 00 00 00 00 00 01 00 00",
            "Capture no frames: 291/2,291/3,295/1,295/3,295/4,36f/1,36f/3,374/1,374/2,374/3,374/4,418/0",
        ), s.summary.drop(1))
        assertTrue(s.summary[0], s.summary[0].startsWith("Capture summary: session 1 ran 1s; 5 frames, 0.0 MB in 1 files"))
        assertTrue(s.summary[0], s.summary[0].endsWith("dropped 0; ego 0.8 Hz, speed known 100%, steering known 100%"))
        assertEquals(s.summary, logs.takeLast(s.summary.size))
    }

    @Test
    fun aFolderThatCannotBeWrittenStopsTheSessionAndSaysWhy() {
        val blocked = tmp.newFile("blocked")
        val s = session(files = CaptureFiles(blocked, 1L shl 20))
        s.offer(frame(0x418, 0, ByteArray(8)), 0x418, 0, true)
        s.pump()
        assertNotNull(s.failure)
        assertTrue(logs.toString(), logs.any { it.startsWith("Capture write failed: IOException") })
        s.finish()
        assertTrue(s.summary[0], s.summary[0].contains("; stopped by IOException"))
    }

    private companion object {
        const val WALL_MS = 1_764_590_000_000L
    }
}

/** This thread's allocated bytes from the host JVM's management bean; unit tests compile against android.jar, without it. */
private class AllocationCounter(private val bean: Any, private val read: Method) {
    private val thread = Thread.currentThread().id

    fun bytes(): Long = read.invoke(bean, thread) as Long

    companion object {
        fun create(): AllocationCounter? = try {
            val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
            val type = Class.forName("com.sun.management.ThreadMXBean")
            if (!type.isInstance(bean) || type.getMethod("isThreadAllocatedMemorySupported").invoke(bean) != true) null
            else {
                type.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType).invoke(bean, true)
                AllocationCounter(bean, type.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType))
            }
        } catch (_: ReflectiveOperationException) {
            null
        }
    }
}
