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
