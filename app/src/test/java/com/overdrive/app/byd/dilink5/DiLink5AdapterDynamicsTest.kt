package com.overdrive.app.byd.dilink5

import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DiLink5AdapterDynamicsTest {
    private val d = DiLink5AdapterDynamics

    @Before
    fun setUp() = d.clearForTest()

    @After
    fun tearDown() = d.clearForTest()

    @Test
    fun gearIsOneToSixOnly() {
        for (g in 1..6) assertEquals(g, d.gearOrUnavailable(g))
        for (g in intArrayOf(-10, -1, 0, 7, 65_535)) assertEquals(-1, d.gearOrUnavailable(g))
    }

    @Test
    fun pedalsAreZeroToHundredOnly() {
        assertEquals(0, d.pedalOrUnavailable(0))
        assertEquals(100, d.pedalOrUnavailable(100))
        assertEquals(-1, d.pedalOrUnavailable(-10))
        assertEquals(-1, d.pedalOrUnavailable(101))
    }

    @Test
    fun speedRejectsSentinelNonFiniteAndOutOfRange() {
        assertNull(d.speedOrNull(-10.0, 4, true))
        assertNull(d.speedOrNull(Double.NaN, 4, true))
        assertNull(d.speedOrNull(Double.POSITIVE_INFINITY, 4, true))
        assertNull(d.speedOrNull(300.1, 4, true))
        assertEquals(300.0, d.speedOrNull(300.0, 4, false)!!, 0.0)
        assertEquals(42.5, d.speedOrNull(42.5, 4, false)!!, 0.0)
    }

    @Test
    fun zeroSpeedNeedsParkOrAProvenConnection() {
        // An unhydrated adapter reads 0.0: not known in D until the connection reported motion.
        assertNull(d.speedOrNull(0.0, 4, false))
        assertNull(d.speedOrNull(0.0, -1, false))
        assertEquals(0.0, d.speedOrNull(0.0, 1, false)!!, 0.0)
        assertEquals(0.0, d.speedOrNull(0.0, 4, true)!!, 0.0)
    }

    @Test
    fun sampleNeedsSpeedGearAndReadTime() {
        assertNull(d.sampleFromRaw(50.0, -10, 10, 0, true, 1_000L))
        assertNull(d.sampleFromRaw(-10.0, 4, 10, 0, true, 1_000L))
        assertNull(d.sampleFromRaw(50.0, 4, 10, 0, true, 0L))
        assertNull(d.sampleFromRaw(0.0, 4, 0, 0, false, 1_000L))
        val sample = d.sampleFromRaw(50.0, 4, -10, 101, false, 1_000L)!!
        assertEquals(50.0, sample.speedKmh, 0.0)
        assertEquals(4, sample.gear)
        assertEquals(-1, sample.accelPercent)
        assertEquals(-1, sample.brakePercent)
        assertEquals(1_000L, sample.observedAtElapsedMs)
    }

    @Test
    fun payloadRoundTrips() {
        val sample = DiLink5AdapterDynamics.Sample(63.4, 4, 22, 0, 5_000L)
        val request = d.encodeInto(JSONObject().put("protocol", 1), sample)
        val decoded = d.decode(JSONObject(request.toString()), 5_200L)!!
        assertEquals(63.4, decoded.speedKmh, 0.0)
        assertEquals(4, decoded.gear)
        assertEquals(22, decoded.accelPercent)
        assertEquals(0, decoded.brakePercent)
        assertEquals(5_000L, decoded.observedAtElapsedMs)
        assertTrue(decoded.sameValues(sample))
    }

    @Test
    fun decodeRejectsMalformedPayloads() {
        fun payload(block: JSONObject.() -> Unit) = JSONObject()
            .put("protocol", 1).put("observedElapsedMs", 5_000L)
            .put("speedKmh", 10.0).put("gear", 4).put("accel", 5).put("brake", 0)
            .apply(block)
        assertNotNull(d.decode(payload {}, 5_000L))
        assertNull(d.decode(null, 5_000L))
        assertNull(d.decode(payload { put("protocol", 2) }, 5_000L))
        assertNull(d.decode(payload { remove("observedElapsedMs") }, 5_000L))
        // Read after receipt: not this boot's clock.
        assertNull(d.decode(payload {}, 4_999L))
        assertNull(d.decode(payload { put("gear", 0) }, 5_000L))
        assertNull(d.decode(payload { put("gear", -10) }, 5_000L))
        assertNull(d.decode(payload { remove("speedKmh") }, 5_000L))
        assertNull(d.decode(payload { put("speedKmh", 300.5) }, 5_000L))
        assertNull(d.decode(payload { put("speedKmh", -10.0) }, 5_000L))
        val badPedals = d.decode(payload { put("accel", -10); put("brake", 250) }, 5_000L)!!
        assertEquals(-1, badPedals.accelPercent)
        assertEquals(-1, badPedals.brakePercent)
    }

    @Test
    fun freshnessIsAtMostOneSecondFromTheAdapterRead() {
        val sample = DiLink5AdapterDynamics.Sample(10.0, 4, 0, 0, 10_000L)
        assertTrue(d.isFresh(sample, 10_000L))
        assertTrue(d.isFresh(sample, 11_000L))
        assertFalse(d.isFresh(sample, 11_001L))
        assertFalse(d.isFresh(sample, 9_999L))
        assertFalse(d.isFresh(null, 10_000L))
    }

    @Test
    fun daemonPrefersOnlyAFreshNewerSample() {
        val first = DiLink5AdapterDynamics.Sample(30.0, 4, 1, 0, 10_000L)
        assertFalse(d.accept(7L, 1L, null, 10_000L))
        assertFalse(d.accept(7L, 1L, first, 11_001L))
        assertTrue(d.accept(7L, 1L, first, 10_100L))
        assertSame(first, d.current(10_500L))

        // Replayed or older sequence from the same producer is ignored.
        val older = DiLink5AdapterDynamics.Sample(99.0, 2, 0, 0, 10_200L)
        assertFalse(d.accept(7L, 1L, older, 10_300L))
        assertSame(first, d.current(10_500L))

        // A restarted producer (newer epoch) starts its own numbering.
        val restarted = DiLink5AdapterDynamics.Sample(31.0, 4, 2, 0, 10_400L)
        assertTrue(d.accept(8L, 1L, restarted, 10_450L))
        assertSame(restarted, d.current(10_500L))

        // Aged out: callers fall back to car_service.
        assertNull(d.current(11_401L))
        assertFalse(d.isNewer(8L, 1L, 0L, 5L))
        assertFalse(d.isNewer(8L, 1L, 8L, 0L))
    }

    @Test
    fun observationKeepsTheAdapterReadAge() {
        val sample = DiLink5AdapterDynamics.Sample(63.5, 6, 40, 3, 2_000L)
        val observation = d.toObservation(sample, 2_350L)
        assertEquals(64, observation.speedKmh)
        assertEquals(6, observation.gear)
        assertEquals(40, observation.accelPercent)
        assertEquals(3, observation.brakePercent)
        assertEquals(350L, observation.ageMs)
    }

    @Test
    fun wiringPrefersAdapterOnlyAfterDirectOwnerAndBeforeTheDump() {
        val carSvc = read("app/src/main/java/com/overdrive/app/byd/CarSvcTelemetry.kt")
        for (fn in listOf("fun currentDynamics(): DynamicObservation?",
                "fun currentHealthyDynamics(): DynamicObservation?")) {
            val start = carSvc.indexOf(fn)
            val owner = carSvc.indexOf("DiLink5DirectTelemetry.ownsDynamics()", start)
            val adapter = carSvc.indexOf("DiLink5AdapterDynamics.currentObservation()", start)
            val dump = carSvc.indexOf("dumpSnapshot()", start)
            assertTrue(fn, start > 0 && owner > start && adapter > owner && dump > adapter)
        }
        val server = read("app/src/main/java/com/overdrive/app/server/SurveillanceIpcServer.java")
        assertTrue(server.contains("&& !\"DILINK5_DYNAMICS\".equals(signedCommand)"))
        val case = server.indexOf("case \"DILINK5_DYNAMICS\": {")
        val session = server.indexOf("hasCurrentDiLink5IngressSession(request)", case)
        val accept = server.indexOf("DiLink5AdapterDynamics.accept(", case)
        assertTrue(case > 0 && session > case && accept > session)
        assertEquals(DiLink5AdapterDynamics.COMMAND, "DILINK5_DYNAMICS")
    }

    private fun read(relative: String): String {
        var path: Path = Paths.get(System.getProperty("user.dir"), relative)
        if (!Files.exists(path)) path = Paths.get(System.getProperty("user.dir")).parent.resolve(relative)
        return String(Files.readAllBytes(path), Charsets.UTF_8)
    }
}
