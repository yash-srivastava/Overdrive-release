package com.overdrive.app.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.concurrent.thread

class AndroidSamplerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun oneWindowRetainsWorstFrameAndResetsBetweenBursts() {
        val frames = TimingWindow("ui")
        repeat(299) { frames.add(10_000_000, gpu = 15) }
        frames.add(120_000_000, 2, 4, 5, 6)
        frames.add(-1)
        val row = frames.drain(5000)!!
        assertEquals(300, row.getInt("frames"))
        assertEquals(60, row.getInt("fps"))
        assertEquals(1, row.getInt("slow32ms"))
        assertEquals(120_000_000, row.getInt("maxFrameNs"))
        assertEquals(15, row.getInt("maxGpuNs"))
        assertEquals(2, row.getInt("missedCallbacks"))
        assertEquals("slow_frame", row.getString("anomaly"))
        assertNull(frames.drain(5000))
        frames.add(42)
        val next = frames.drain(250)!!
        assertEquals(42, next.getInt("meanNs"))
        assertFalse(next.has("anomaly"))
        assertFalse(next.has("maxGpuNs"))
    }

    @Test fun normalCpuInferenceDoesNotTriggerFrameWarnings() {
        val window = TimingWindow.inference()
        for (ms in listOf(200, 250, 300, 350)) window.add(ms * 1_000_000L)
        val ordinary = window.drain(2000)!!
        assertFalse(ordinary.has("slow32ms"))
        assertFalse(ordinary.has("anomaly"))
        assertEquals(0, ordinary.getInt("slowCount"))
        assertEquals(350, ordinary.getInt("slowThresholdMs"))
        window.add(600_000_000)
        val slow = window.drain(1000)!!
        assertEquals(1, slow.getInt("slowCount"))
        assertFalse(slow.has("anomaly"))
        window.add(600_000_001)
        assertEquals("slow_inference", window.drain(1000)!!.getString("anomaly"))
    }

    @Test fun concurrentWindowsAccountForEverySwap() {
        val swaps = TimingWindow("egl")
        val writers = List(4) { thread { repeat(10000) { swaps.add(100) } } }
        var count = 0
        repeat(500) { count += swaps.drain(10)?.getInt("frames") ?: 0 }
        writers.forEach { it.join() }
        count += swaps.drain(10)?.getInt("frames") ?: 0
        assertEquals(40000, count)
    }

    @Test fun procSamplesHandleMissingFilesAndDoNotLeakTaskNames() {
        val dir = folder.newFolder()
        val reader = ProcessStats(dir)
        reader.read(JSONObject(), true)
        val task = File(dir, "self/task/77/stat")
        task.parentFile!!.mkdirs()
        task.writeText("77 (sensitive ) name) R " + List(44) { "2" }.joinToString(" "))
        val cpu = File(dir, "stat")
        cpu.writeText("cpu0 50 0 0 50\n")
        reader.read(JSONObject(), true)
        cpu.writeText("cpu0 80 0 0 60\n")
        val row = JSONObject()
        reader.read(row, true)
        assertEquals(75, row.getJSONObject("cpuBusyPct").getInt("cpu0"))
        assertEquals(4, row.getJSONArray("tasks").getJSONObject(0).getInt("cpuTicks"))
        assertFalse(row.toString().contains("sensitive"))
    }

    @Test fun pressureUsesAwakeDurationAndRejectsSuspensionAndMissingData() {
        for (interval in listOf(1000L, 2000L, 5000L)) {
            val probe = SystemPressure(interval)
            var triggers = 0
            for (now in 0L..30000L step interval) {
                val row = JSONObject().put("cpuBusyPct", JSONObject().put("cpu", 98.5))
                probe.clocks(row, now, now, now)
                probe.observe(row)
                if (row.has("anomaly")) {
                    assertEquals(20000L, now)
                    assertEquals("system_pressure", row.getString("anomaly"))
                    triggers++
                }
            }
            assertEquals(1, triggers)
            val resumed = JSONObject()
            assertTrue(probe.clocks(resumed, 96000, 31000, 180000))
            probe.observe(resumed)
            probe.encoder(resumed, true, 1, 20000)
            assertEquals(65000, resumed.getLong("sleepMs"))
            assertEquals(0, resumed.getLong("pressureMs"))
            assertEquals("clock_jump", resumed.getString("anomaly"))
            assertEquals(1, resumed.getJSONArray("anomalies").length())
        }
    }

    @Test fun nativeSamplesRespectIdentityAndVisibility() {
        val root = folder.newFolder()
        fun write(name: String, data: String) {
            val f = File(root, name)
            f.parentFile!!.mkdirs()
            f.writeText(data)
        }
        fun counters(start: Int, run: Int) {
            val fields = MutableList(45) { "2" }
            fields[19] = start.toString()
            fields[11] = run.toString()
            write("self/task/7/stat", "7 (RenderThread) " + fields.joinToString(" "))
            write("self/task/7/schedstat", "$run $run 2")
            write("4/stat", "4 (sensitive) " + fields.joinToString(" "))
            write("4/comm", "surfaceflinger")
            write("8/comm", "sensitive")
        }
        write("stat", "cpu 10 0 0 1\nprocs_running 17\n")
        write("meminfo", "MemAvailable: 999 kB\n")
        val proc = ProcessStats(root)
        fun sample() = JSONObject().also { proc.read(it, true); proc.daemons(it) }
        counters(1, 10)
        sample()
        counters(1, 15)
        val next = sample()
        assertEquals(17, next.getInt("runnable"))
        assertEquals(999, next.getInt("MemAvailableKb"))
        assertEquals(5, next.getLong("waitNs"))
        assertEquals(5, next.getJSONArray("services").getJSONObject(0).getLong("deltaTicks"))
        assertFalse(next.toString().contains("sensitive"))
        counters(2, 20)
        val replaced = sample()
        assertFalse(replaced.has("waitNs"))
        assertFalse(replaced.getJSONArray("services").getJSONObject(0).has("deltaTicks"))
        assertEquals(7, replaced.getJSONArray("startedTids").getInt(0))
    }

    @Test fun fractionalSaturationSkipsStackWalkAndGapsCountEvenAsSecondaryAlarms() {
        val probe = SystemPressure(1000)
        fun busy(pct: Double) = probe.observe(JSONObject().put("cpuBusyPct", JSONObject().put("cpu", pct)))
        assertFalse(busy(95.0))
        assertTrue(busy(95.1))
        assertTrue(busy(99.9))
        val row = JSONObject().put("event", "process")
        probe.clocks(JSONObject(), 0, 0, 0)
        probe.clocks(row, 3000, 3000, 9000)
        assertEquals("clock_jump", row.getString("anomaly"))
        val summary = Summary()
        summary.accept(row)
        assertEquals(1, summary.json("stopped").getJSONObject("integrity").getInt("coverage_gap"))
    }

    @Test fun largeTaskSetKeepsLateCameraRolesAndTracksIdentityBeyondOutputLimit() {
        val root = folder.newFolder()
        val tasks = File(root, "self/task")
        val fields = List(45) { "2" }.joinToString(" ")
        fun task(dir: File, name: String) {
            dir.mkdirs()
            File(dir, "stat").writeText("${dir.name} ($name) $fields")
        }
        repeat(200) { task(File(tasks, "$it"), "private") }
        val ordered = tasks.listFiles()!!.toList()
        val late = ordered.takeLast(5)
        val roles = listOf("GLThread", "GL-RenderLoop", "GL-EncoderLane", "GpuEncoderDrainer", "GpuDiskWriter")
        for ((dir, role) in late.zip(roles)) {
            task(dir, if (role == "GLThread") "GLThread 483" else role.take(15))
            File(dir, "schedstat").writeText("100 20 1")
        }
        val proc = ProcessStats(root)
        proc.read(JSONObject(), true)
        val removed = ordered[193]
        assertTrue(removed.deleteRecursively())
        task(File(tasks, "400"), "private")
        late.forEach { File(it, "schedstat").writeText("110 23 2") }
        val row = JSONObject()
        proc.read(row, true)
        val details = row.getJSONArray("tasks")
        assertEquals(192, details.length())
        assertTrue(row.getBoolean("taskDetailsLimited"))
        assertFalse(row.getBoolean("taskScanLimited"))
        assertEquals(roles.toSet(), (0 until details.length()).mapNotNull {
            details.getJSONObject(it).opt("role") as? String
        }.toSet())
        assertEquals(15, row.getLong("waitNs"))
        assertEquals(removed.name.toInt(), row.getJSONArray("endedTids").getInt(0))
        assertEquals(400, row.getJSONArray("startedTids").getInt(0))
        assertFalse(row.toString().contains("private"))
    }

    @Test fun growthRequiresEvidenceAndGc() {
        val trend = Trends()
        repeat(7) { assertNull(trend.observe(it * 3000000L, 0, 20, 3)) }
        assertNull(trend.observe(22000000, 0, 20, 3))
        assertEquals("heap_growth_after_gc", trend.observe(23000000, 1, 20, 3))
        val files = Trends()
        repeat(7) { files.observe(0, 0, it + 1L, 3) }
        assertEquals("descriptor_growth", files.observe(0, 0, 30, 3))
    }
}
