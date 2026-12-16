package com.overdrive.app.rails.host

import com.overdrive.app.byd.BydDataCollector
import com.overdrive.app.byd.BydVehicleData
import com.overdrive.app.logging.DaemonLogger
import com.overdrive.rails.VehicleSnapshot
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.LongSupplier

/**
 * The OverDrive Launcher's power (the Power and Drive cards, a Widget Builder widget's "power") on a DiLink 3/4
 * battery-electric car. There is no pack reading there, so the rails take the engine device's net bus power, which the
 * collector polls every 5 s with the car on, whatever else (a web page, an automation) asks for it. The rails took it
 * only when the snapshot said "not a plug-in hybrid", and that came from the model manifest, which flags only its
 * plug-in hybrids: every battery-electric model read "unknown" and the launcher's power stayed "–". lv2-power: while a
 * card that shows the power is in sight, the reader also reads it live, twice a second.
 *
 * <p>A DiLink 3/4 plug-in hybrid's power stayed "–" for good: the live read skipped it and the poll's figure was kept
 * out, so its cards never moved. Its ENGINE_POWER is its signed drive power, the figure its cluster shows; the rails
 * now read it as the cluster does.
 */
class LauncherPowerReadingTest {
    private companion object {
        /** The feed's uptime now. */
        const val NOW = 1_000_000L
    }

    private var config: DaemonLogger.Config? = null
    private var previous: Any? = null
    private val instance = BydDataCollector::class.java.getDeclaredField("instance").apply { isAccessible = true }

    @Before
    fun quiet() {
        config = DaemonLogger.getConfig()
        DaemonLogger.configure(DaemonLogger.Config.defaults().withConsoleLog(false).withFileLog(false))
        previous = instance.get(null)
    }

    @After
    fun restore() {
        instance.set(null, previous)
        config?.let { DaemonLogger.configure(it) }
    }

    /**
     * The feed's snapshot over a collector holding [vd], as the reader left [phev] (the manifest's reading) and, while a
     * power card shows, its live power reading [liveKw] made [liveAgoMs] ago.
     */
    private fun sample(vd: BydVehicleData, phev: Int = VehicleSnapshot.UNKNOWN, liveKw: Float = Float.NaN,
                       liveAgoMs: Long = -1L): VehicleSnapshot {
        val ctor = BydDataCollector::class.java.getDeclaredConstructor().apply { isAccessible = true }
        val collector = ctor.newInstance()
        val snapshot = BydDataCollector::class.java.getDeclaredField("snapshot").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (snapshot.get(collector) as AtomicReference<BydVehicleData>).set(vd)
        instance.set(null, collector)
        val source = DaemonVehicleSource(DaemonLogger.getInstance("LauncherPowerReadingTest"))
        val shared = DaemonVehicleSource::class.java.getDeclaredField("shared").apply { isAccessible = true }.get(source)
        shared.javaClass.getDeclaredField("phev").apply { isAccessible = true }.setInt(shared, phev)
        if (liveAgoMs >= 0) {
            shared.javaClass.getDeclaredField("livePowerKw").apply { isAccessible = true }.setFloat(shared, liveKw)
            shared.javaClass.getDeclaredField("livePowerAtMs").apply { isAccessible = true }.setLong(shared, NOW - liveAgoMs)
        }
        return VehicleSnapshot().also { source.sample(it, NOW) }
    }

    private fun polled(kw: Double, agoMs: Long, packKw: Double = Double.NaN): BydVehicleData =
        BydVehicleData.Builder().enginePowerKw(kw).enginePowerAtMs(System.currentTimeMillis() - agoMs)
            .hvBatteryPowerKw(packKw).build()

    @Test
    fun aBatteryElectricCarsSnapshotCarriesThePolledBusPower() {
        // a Seal driving, nothing but the launcher attached: the collector's poll read 15 kW two seconds ago
        assertEquals(15f, sample(polled(15.0, 2_000)).packPowerKw, 0f)
        // regeneration reads negative, as the Power card's regen side takes it
        assertEquals(-12f, sample(polled(-12.0, 4_000)).packPowerKw, 0f)
        // the model manifest's reading of a battery-electric model, once it says so
        assertEquals(15f, sample(polled(15.0, 2_000), VehicleSnapshot.NO).packPowerKw, 0f)
    }

    @Test
    fun aStaleOrMissingReadingIsNoPower() {
        // the poll stopped (ACC off, or the reads failing): after 15 s the reading is no longer power now
        assertTrue(sample(polled(15.0, 16_000)).packPowerKw.isNaN())
        assertTrue(sample(BydVehicleData.Builder().build()).packPowerKw.isNaN())
    }

    @Test
    fun aDiLink3PlugInHybridsSnapshotCarriesItsPolledDrivePower() {
        // no pack reading: its ENGINE_POWER, the signed drive power its cluster shows, as the 5 s poll read it
        assertEquals(15f, sample(polled(15.0, 2_000), VehicleSnapshot.YES).packPowerKw, 0f)
        // regeneration reads negative, as on a battery-electric car
        assertEquals(-6f, sample(polled(-6.0, 1_000), VehicleSnapshot.YES).packPowerKw, 0f)
        // and goes stale as a battery-electric car's does
        assertTrue(sample(polled(15.0, 16_000), VehicleSnapshot.YES).packPowerKw.isNaN())
    }

    @Test
    fun aDiLink5PlugInHybridKeepsToItsPackReading() {
        val now = 10_000_000L
        // DiLink 5 has a pack reading and its own display fallback: the engine device's reading stays out there
        assertTrue(DaemonVehicleSource.packOrBusKw(Double.NaN, 15.0, now - 2_000, now, VehicleSnapshot.YES, true).isNaN())
        assertEquals(15.0, DaemonVehicleSource.packOrBusKw(Double.NaN, 15.0, now - 2_000, now, VehicleSnapshot.NO, true), 0.0)
        assertEquals(-30.0, DaemonVehicleSource.packOrBusKw(-30.0, 15.0, now - 2_000, now, VehicleSnapshot.YES, true), 0.0)
        // a DiLink 3/4 one has no pack reading: its drive power
        assertEquals(15.0, DaemonVehicleSource.packOrBusKw(Double.NaN, 15.0, now - 2_000, now, VehicleSnapshot.YES, false), 0.0)
    }

    @Test
    fun thePackReadingComesFirst() {
        // DiLink 5's pack reading (voltage × current) wins over the bus power
        assertEquals(-30f, sample(polled(15.0, 2_000, packKw = -30.04)).packPowerKw, 0f)
        assertEquals(42.5f, sample(polled(15.0, 2_000, packKw = 42.51), VehicleSnapshot.YES).packPowerKw, 0f)
    }

    @Test
    fun theManifestsBatteryElectricModelsReadAsSuch() {
        // the bundled manifest flags only its plug-in hybrids: the others are battery-electric, not "unknown"
        val models = JSONObject(String(Files.readAllBytes(manifest()), Charsets.UTF_8)).getJSONArray("models")
        var bev = 0
        for (i in 0 until models.length()) {
            val m = models.getJSONObject(i)
            val flagged = m.optBoolean("phev", false)
            if (!flagged) bev++
            // the collector's verdict never overrides a model the owner picked
            assertEquals(m.getString("id"), if (flagged) VehicleSnapshot.YES else VehicleSnapshot.NO, DaemonVehicleSource.phevOf(m, !flagged))
        }
        assertTrue("the Seal and most others are battery-electric", bev >= 10)
        // no model picked (or one the manifest doesn't list): the collector's last verdict, else unknown
        assertEquals(VehicleSnapshot.YES, DaemonVehicleSource.phevOf(null, true))
        assertEquals(VehicleSnapshot.NO, DaemonVehicleSource.phevOf(null, false))
        assertEquals(VehicleSnapshot.UNKNOWN, DaemonVehicleSource.phevOf(null, null))
    }

    @Test
    fun whileAPowerCardShowsTheLiveReadingComesFirst() {
        // the reader's live read half a second ago: the card follows the car, not the poll's 5 s steps
        assertEquals(31.5f, sample(polled(15.0, 2_000), liveKw = 31.5f, liveAgoMs = 400).packPowerKw, 0f)
        assertEquals(-8f, sample(polled(15.0, 2_000), liveKw = -8f, liveAgoMs = 0).packPowerKw, 0f)
        // the live read stopped (the card left sight, or reads stall): the poll's reading again
        assertEquals(15f, sample(polled(15.0, 2_000), liveKw = 31.5f, liveAgoMs = 1_600).packPowerKw, 0f)
        // the live read had no answer: the poll's
        assertEquals(15f, sample(polled(15.0, 2_000), liveKw = Float.NaN, liveAgoMs = 100).packPowerKw, 0f)
    }

    @Test
    fun whileAPowerCardShowsAPlugInHybridsLiveReadingComesFirst() {
        // the reader's live read of its drive power: the card follows the car, both ways round zero
        assertEquals(31.5f, sample(polled(15.0, 2_000), VehicleSnapshot.YES, liveKw = 31.5f, liveAgoMs = 400).packPowerKw, 0f)
        assertEquals(-8f, sample(polled(15.0, 2_000), VehicleSnapshot.YES, liveKw = -8f, liveAgoMs = 0).packPowerKw, 0f)
        // the live read stopped (the card left sight, or reads stall): the poll's drive power, never a "–"
        assertEquals(15f, sample(polled(15.0, 2_000), VehicleSnapshot.YES, liveKw = 31.5f, liveAgoMs = 1_600).packPowerKw, 0f)
        assertEquals(15f, sample(polled(15.0, 2_000), VehicleSnapshot.YES, liveKw = Float.NaN, liveAgoMs = 100).packPowerKw, 0f)
        // both stale: no power now
        assertTrue(sample(polled(15.0, 16_000), VehicleSnapshot.YES, liveKw = 31.5f, liveAgoMs = 1_600).packPowerKw.isNaN())
    }

    @Test
    fun theLiveReadRunsOnlyWhileAPowerCardShowsAndTheCarIsOn() {
        // whatever the drivetrain: a plug-in hybrid reads its drive power live too, as its cluster does
        assertTrue(DaemonVehicleSource.livePowerWanted(true, true, false))
        // no card in sight, or the car off: nothing beyond the collector's own poll
        assertFalse(DaemonVehicleSource.livePowerWanted(false, true, false))
        assertFalse(DaemonVehicleSource.livePowerWanted(true, false, false))
        // DiLink 5's pack reading is in memory already
        assertFalse(DaemonVehicleSource.livePowerWanted(true, true, true))
        // twice a second, and a reading of another reader's at most that old is reused
        assertEquals(500L, DaemonVehicleSource.POWER_LIVE_MS)
        assertTrue(DaemonVehicleSource.POWER_LIVE_MAX_AGE_MS >= 2 * DaemonVehicleSource.POWER_LIVE_MS)
    }

    /** The SDK's engine device as the collector reads it on a DiLink 3/4 car, counting its getter calls. */
    class EngineDevice {
        val calls = AtomicInteger()
        @Volatile var kw = 0.0

        fun getEnginePower(): Double {
            calls.incrementAndGet()
            return kw
        }
    }

    /** A collector over [engine], on a car the collector reads as a plug-in hybrid ([phev]) or not, with a hub on [clock]. */
    private fun liveCollector(engine: EngineDevice, phev: Boolean, clock: AtomicLong, acc: Boolean = true): BydDataCollector {
        val collector = BydDataCollector::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        fun set(name: String, value: Any?) =
            BydDataCollector::class.java.getDeclaredField(name).apply { isAccessible = true }.set(collector, value)
        val hub = Class.forName("com.overdrive.app.byd.VehicleSignalHub")
            .getDeclaredConstructor(LongSupplier::class.java).apply { isAccessible = true }
            .newInstance(LongSupplier { clock.get() })
        set("signalHub", hub)
        set("engineDevice", engine)
        set("accIsOn", acc)
        // the drivetrain verdict as the collector cached it (fresh, so nothing probes)
        set("cachedDrivetrain", if (phev) 2 else 1)
        set("lastDrivetrainProbeMs", System.currentTimeMillis())
        return collector
    }

    @Test
    fun thePlugInHybridsLiveReadIsItsDrivePowerAsTheClusterReadsIt() {
        val engine = EngineDevice()
        val clock = AtomicLong(5_000_000L)
        val hybrid = liveCollector(engine, phev = true, clock = clock)
        // the battery-electric read has no answer on a plug-in hybrid: the hybrid's ENGINE_POWER, sign kept
        engine.kw = 23.0
        assertEquals(23.0, DaemonVehicleSource.drivePowerNowKw(hybrid, DaemonVehicleSource.POWER_LIVE_MS), 0.0)
        clock.addAndGet(DaemonVehicleSource.POWER_LIVE_MS + 100L)
        engine.kw = -7.0
        assertEquals(-7.0, DaemonVehicleSource.drivePowerNowKw(hybrid, DaemonVehicleSource.POWER_LIVE_MS), 0.0)
        // a battery-electric car's bus power, as before
        assertEquals(12.0, DaemonVehicleSource.drivePowerNowKw(
            liveCollector(EngineDevice().apply { kw = 12.0 }, phev = false, clock = clock), DaemonVehicleSource.POWER_LIVE_MS), 0.0)
        // the car off: nothing
        assertTrue(DaemonVehicleSource.drivePowerNowKw(
            liveCollector(EngineDevice().apply { kw = 12.0 }, phev = true, clock = clock, acc = false), DaemonVehicleSource.POWER_LIVE_MS).isNaN())
    }

    @Test
    fun besideTheClusterThePlugInHybridsLiveReadAddsNoGetterCalls() {
        val engine = EngineDevice().apply { kw = 9.0 }
        val clock = AtomicLong(5_000_000L)
        val collector = liveCollector(engine, phev = true, clock = clock)
        // a minute of 50 ms ticks: the cluster's fast sampler reads the power every 100 ms, the rails every 500 ms
        fun minute(cluster: Boolean, rails: Boolean) {
            for (tick in 0 until 1_200) {
                if (cluster && tick % 2 == 1 && collector.readDrivePowerNowKw().isNaN()) collector.readHybridDrivePowerNowKw()
                if (rails && tick % 10 == 1) {
                    assertEquals(9.0, DaemonVehicleSource.drivePowerNowKw(collector, DaemonVehicleSource.POWER_LIVE_MS), 0.0)
                }
                clock.addAndGet(50L)
            }
        }
        minute(cluster = true, rails = false)
        assertEquals("the cluster alone", 600, engine.calls.getAndSet(0))
        minute(cluster = true, rails = true)
        assertEquals("the rails take the cluster's readings", 600, engine.calls.getAndSet(0))
        minute(cluster = false, rails = true)
        // alone, at most twice a second (a reading exactly one period old is its own, and may be taken again)
        val alone = engine.calls.getAndSet(0)
        assertTrue("the rails alone: $alone", alone in 60..120)
    }

    private fun manifest(): Path {
        val rel = "src/main/assets/web/shared/models/manifest.json"
        val here = Paths.get("").toAbsolutePath()
        return listOf(here.resolve(rel), here.resolve("app").resolve(rel)).first { Files.isRegularFile(it) }
    }
}
