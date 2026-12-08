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
import java.util.concurrent.atomic.AtomicReference

/**
 * The OverDrive Launcher's power (the Power and Drive cards, a Widget Builder widget's "power") on a DiLink 3/4
 * battery-electric car. There is no pack reading there, so the rails take the engine device's net bus power, which the
 * collector polls every 5 s with the car on, whatever else (a web page, an automation) asks for it. The rails took it
 * only when the snapshot said "not a plug-in hybrid", and that came from the model manifest, which flags only its
 * plug-in hybrids: every battery-electric model read "unknown" and the launcher's power stayed "–". lv2-power: while a
 * card that shows the power is in sight, the reader also reads it live, twice a second.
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
    fun aPlugInHybridsEnginePowerIsNotItsPackPower() {
        // a DiLink 3/4 plug-in hybrid's ENGINE_POWER is its drive power: the HTTP summary keeps it out of packKw too
        assertTrue(sample(polled(15.0, 2_000), VehicleSnapshot.YES).packPowerKw.isNaN())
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
    fun theLiveReadRunsOnlyWhileAPowerCardShowsAndTheCarIsOn() {
        val unknown = VehicleSnapshot.UNKNOWN
        assertTrue(DaemonVehicleSource.livePowerWanted(true, true, false, unknown))
        assertTrue(DaemonVehicleSource.livePowerWanted(true, true, false, VehicleSnapshot.NO))
        // no card in sight, or the car off: nothing beyond the collector's own poll
        assertFalse(DaemonVehicleSource.livePowerWanted(false, true, false, unknown))
        assertFalse(DaemonVehicleSource.livePowerWanted(true, false, false, unknown))
        // DiLink 5's pack reading is in memory already; a plug-in hybrid has no pack power to read
        assertFalse(DaemonVehicleSource.livePowerWanted(true, true, true, unknown))
        assertFalse(DaemonVehicleSource.livePowerWanted(true, true, false, VehicleSnapshot.YES))
        // twice a second, and a reading of another reader's at most that old is reused
        assertEquals(500L, DaemonVehicleSource.POWER_LIVE_MS)
        assertTrue(DaemonVehicleSource.POWER_LIVE_MAX_AGE_MS >= 2 * DaemonVehicleSource.POWER_LIVE_MS)
    }

    private fun manifest(): Path {
        val rel = "src/main/assets/web/shared/models/manifest.json"
        val here = Paths.get("").toAbsolutePath()
        return listOf(here.resolve(rel), here.resolve("app").resolve(rel)).first { Files.isRegularFile(it) }
    }
}
