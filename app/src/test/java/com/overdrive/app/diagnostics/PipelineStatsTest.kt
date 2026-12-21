package com.overdrive.app.diagnostics

import org.junit.Assert.*
import org.junit.Test
import kotlin.concurrent.thread

class PipelineStatsTest {
    @Test fun stageEvidenceIsWindowedAndClockedOncePerEdge() {
        val stats = PipelineStats()
        stats.generation(5)
        stats.edge(1000)
        stats.add(PipelineStats.ACQUIRED, -1, 1200)
        stats.add(PipelineStats.ACQUIRED, -1, 1300)
        for (ms in listOf(1, 5, 16, 33, 67, 610)) stats.add(PipelineStats.CODEC_INPUT, ms * 1_000_000L)
        stats.add(PipelineStats.QUEUE_REPLACED, -1)
        val row = stats.drain(5000)!!
        assertEquals(5, row.getInt("generation"))
        assertEquals("record_queue_replaced", row.getString("anomaly"))
        val stages = row.getJSONObject("stages")
        assertEquals(200, stages.getJSONObject("acquired").getInt("firstAfterAccMs"))
        val lag = stages.getJSONObject("codecInputLag")
        assertEquals(610000000, lag.getLong("maxNs"))
        assertEquals("[1,1,1,1,2]", lag.getJSONArray("bins5_16_33_67ms").toString())
        assertNull(stats.drain(10))
        stats.add(PipelineStats.ACQUIRED, -1, 1500)
        stats.generation(6)
        assertEquals(1, stats.drain(10)!!.getInt("generationChanges"))
        assertEquals(10, (1..160).count { stats.sample() })
    }

    @Test fun countersRemainExactUnderLoadAndDisabledCallsCannotStartACapture() {
        assertNull(DebugTrace.sampler)
        repeat(10000) { PipelineStats.count(PipelineStats.CODEC_OUTPUT) }
        assertEquals(0, PipelineStats.startWrite())
        val stats = PipelineStats()
        val workers = List(4) { thread { repeat(25000) { stats.add(PipelineStats.WRITE, -1) } } }
        workers.forEach { it.join() }
        val row = stats.drain(1000)!!
        assertEquals(100000, row.getJSONObject("stages").getJSONObject("write").getInt("count"))
    }
}
