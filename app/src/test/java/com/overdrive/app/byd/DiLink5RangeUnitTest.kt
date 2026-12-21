package com.overdrive.app.byd

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * #2288, UK Sealion 7 on DiLink 5: the statistic range is in the car's display unit (298 for a cluster showing
 * 297 mi), car_service names the unit (MILEAGE_UNIT 2 = miles, 1 = km), and the daemon converts it once.
 */
class DiLink5RangeUnitTest {
    @Before fun clear() = CarSvcTelemetry.clearForTest()
    @After fun clearAfter() = CarSvcTelemetry.clearForTest()

    private fun dump(unit: Int?, oneTwo: Int?) = buildString {
        appendLine("event count:269, lastEvent:Property:0x21404401,status: 0,timestamp:117147288985202,zone:0x0,floatValues: [],int32Values: [479],int64Values: [],bytes: [],string:")
        appendLine("lastEvent:Property:0x21403908,status: 0,int32Values: [1]")
        if (unit != null) appendLine("lastEvent:Property:0x21406401,status: 0,int32Values: [$unit]")
        if (oneTwo != null) appendLine("lastEvent:Property:0x2140640b,status: 0,int32Values: [$oneTwo]")
    }

    @Test
    fun theReportersReadingsNameMilesAndKm() {
        assertEquals(true, CarSvcTelemetry.distanceUnitMiles(dump(2, 2)))
        assertEquals(false, CarSvcTelemetry.distanceUnitMiles(dump(1, 1)))
    }

    @Test
    fun eitherPropertyAloneIsEnoughAndDisagreementIsUnknown() {
        assertEquals(true, CarSvcTelemetry.distanceUnitMiles(dump(2, null)))
        CarSvcTelemetry.clearForTest()
        assertEquals(false, CarSvcTelemetry.distanceUnitMiles(dump(null, 1)))
        CarSvcTelemetry.clearForTest()
        assertNull(CarSvcTelemetry.distanceUnitMiles(dump(2, 1)))
        CarSvcTelemetry.clearForTest()
        assertNull(CarSvcTelemetry.distanceUnitMiles(dump(null, null)))
        CarSvcTelemetry.clearForTest()
        assertNull(CarSvcTelemetry.distanceUnitMiles(dump(0, 3)))
    }

    @Test
    fun theLastUnitIsHeldAcrossAFailedDump() {
        assertEquals(true, CarSvcTelemetry.distanceUnitMiles(dump(2, 2)))
        assertEquals(true, CarSvcTelemetry.distanceUnitMiles(null))
        // The owner switches the car to km: the next dump says so.
        assertEquals(false, CarSvcTelemetry.distanceUnitMiles(dump(1, 1)))
    }

    private fun producerRange(elec: Int, fuel: Int = BydVehicleData.UNAVAILABLE, carUnit: Boolean = true) =
        BydVehicleData.Builder().elecRangeKm(elec).fuelRangeKm(fuel).rangeInCarUnit(carUnit).build()

    @Test
    fun theDaemonConvertsMarkedMilesOnceAndClearsTheMark() {
        val converted = BydDataCollector.withDiLink5CarDistanceUnit(producerRange(298, 250), true)
        assertEquals(480, converted.elecRangeKm) // 298 mi; the cluster's 297 mi was 479 km
        assertEquals(402, converted.fuelRangeKm)
        assertFalse(converted.rangeInCarUnit)
        // Already converted: a second pass changes nothing.
        assertSame(converted, BydDataCollector.withDiLink5CarDistanceUnit(converted, true))
    }

    @Test
    fun kmUnknownAndUnmarkedRangesStayAsTheyWere() {
        val km = BydDataCollector.withDiLink5CarDistanceUnit(producerRange(479), false)
        assertEquals(479, km.elecRangeKm)
        assertFalse(km.rangeInCarUnit)
        val unknown = BydDataCollector.withDiLink5CarDistanceUnit(producerRange(479), null)
        assertEquals(479, unknown.elecRangeKm)
        // The cloud's range carries no mark: never converted.
        val cloud = producerRange(479, carUnit = false)
        assertSame(cloud, BydDataCollector.withDiLink5CarDistanceUnit(cloud, true))
        // An unavailable range stays unavailable.
        val none = BydDataCollector.withDiLink5CarDistanceUnit(producerRange(BydVehicleData.UNAVAILABLE), true)
        assertEquals(BydVehicleData.UNAVAILABLE, none.elecRangeKm)
    }

    @Test
    fun theMarkCrossesTheBridgeJson() {
        val sent = producerRange(298)
        val json = sent.toBridgeJson()
        assertTrue(json.getJSONObject("range").getBoolean("carUnit"))
        val received = BydVehicleData.fromJson(json)
        assertTrue(received.rangeInCarUnit)
        assertEquals(298, received.elecRangeKm)
        // Unmarked data writes no mark.
        assertFalse(producerRange(479, carUnit = false).toBridgeJson().getJSONObject("range").has("carUnit"))
    }

    private fun bev(elec: Int, soc: Double) =
        BydVehicleData.Builder().elecRangeKm(elec).socPercent(soc).build()

    @Test
    fun aBatteryElectricCarWellAboveEmptyHasNotReadAZeroRange() {
        // #2467: 0 mi at 90% on a Sealion 7 put "Car estimate 0 mi" and RANGE 0 on the cluster.
        val dropped = BydDataCollector.withoutDiLink5ImpossibleZeroRange(bev(0, 90.0), false)
        assertEquals(BydVehicleData.UNAVAILABLE, dropped.elecRangeKm)
        assertEquals(90.0, dropped.socPercent, 0.0)
    }

    @Test
    fun aZeroRangeStaysWhereItCanBeReal() {
        // Near empty, on a hybrid at its battery floor, or with the drivetrain or charge unknown.
        val nearEmpty = bev(0, 3.0)
        assertSame(nearEmpty, BydDataCollector.withoutDiLink5ImpossibleZeroRange(nearEmpty, false))
        val hybrid = bev(0, 30.0)
        assertSame(hybrid, BydDataCollector.withoutDiLink5ImpossibleZeroRange(hybrid, true))
        val unknownDrivetrain = bev(0, 90.0)
        assertSame(unknownDrivetrain, BydDataCollector.withoutDiLink5ImpossibleZeroRange(unknownDrivetrain, null))
        val unknownCharge = bev(0, Double.NaN)
        assertSame(unknownCharge, BydDataCollector.withoutDiLink5ImpossibleZeroRange(unknownCharge, false))
        // A real range, or none at all, is untouched.
        val real = bev(431, 90.0)
        assertSame(real, BydDataCollector.withoutDiLink5ImpossibleZeroRange(real, false))
        val none = bev(BydVehicleData.UNAVAILABLE, 90.0)
        assertSame(none, BydDataCollector.withoutDiLink5ImpossibleZeroRange(none, false))
    }
}
