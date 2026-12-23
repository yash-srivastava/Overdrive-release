package com.overdrive.app.byd

import com.overdrive.app.trips.TripOdometers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #2598: OverDrive 73.3 restarted while the car was parked and showed 978 mi as 608 mi, 285 mi as 177 mi. */
class CarUnitMemoryTest {
    private var stored: Boolean? = null
    private var writes = 0
    private fun start() = CarUnitMemory(read = { stored }, write = { stored = it; writes++ })

    @Test
    fun aRestartWhileParkedKeepsTheUnitTheCarLastReported() {
        val driving = start()
        assertNull(driving.remember(null))
        assertEquals(true, driving.remember(true))
        assertEquals(true, driving.remember(true))
        assertEquals("stored once, not per message", 1, writes)
        assertEquals(true, start().remember(null))
    }

    @Test
    fun theCarsOwnReadingAlwaysWins() {
        stored = true
        val memory = start()
        assertEquals(true, memory.remember(null))
        assertEquals(false, memory.remember(false)) // the owner switched the car to km
        assertEquals(false, memory.remember(null))
        assertEquals(false, start().remember(null))
    }

    @Test
    fun aStoreThatFailsStillWorksInMemory() {
        val memory = CarUnitMemory(read = { throw IllegalStateException() }, write = { throw IllegalStateException() })
        assertNull(memory.remember(null))
        assertEquals(true, memory.remember(true))
        assertEquals(true, memory.remember(null))
    }

    @Test
    fun storingNeverHoldsUpAnotherReader() {
        var answered: Boolean? = null
        lateinit var memory: CarUnitMemory
        memory = CarUnitMemory(read = { null }, write = {
            // A config listener on another thread may ask for the unit while it is being stored.
            Thread { answered = memory.remember(null) }.apply { start(); join(5_000) }
        })
        assertEquals(true, memory.remember(true))
        assertEquals(true, answered)
    }

    private val trips = TripOdometers(listOf(doubleArrayOf(1_000.0, 1541.7), doubleArrayOf(2_000.0, 1573.9)))
    private fun raw(odometer: Int, range: Int = 285, carUnit: Boolean = true) = BydVehicleData.Builder()
        .totalMileageKm(odometer).mileageInCarUnit(carUnit).elecRangeKm(range).rangeInCarUnit(carUnit).build()

    @Test
    fun beforeAnyUnitIsKnownTheLastTripTellsMiles() {
        val incoming = raw(978)
        val miles = BydDataCollector.milesByTrips(null, incoming, trips, 9_000L)
        assertEquals(true, miles)
        val shown = BydDataCollector.withDiLink5CarDistanceUnit(incoming, miles)
        assertEquals(1574, shown.totalMileageKm)
        assertEquals(459, shown.elecRangeKm) // 285 mi
    }

    @Test
    fun theTripsNeverOverruleAKnownUnitOrGuess() {
        assertEquals(false, BydDataCollector.milesByTrips(false, raw(978), trips, 9_000L))
        assertNull(BydDataCollector.milesByTrips(null, raw(1574), trips, 9_000L))           // a km car
        assertNull(BydDataCollector.milesByTrips(null, raw(978), null, 9_000L))             // trips not settled yet
        assertNull(BydDataCollector.milesByTrips(null, raw(978), TripOdometers(null), 9_000L))
        assertNull(BydDataCollector.milesByTrips(null, raw(978, carUnit = false), trips, 9_000L))
        val km = raw(1574)
        assertEquals(1574, BydDataCollector.withDiLink5CarDistanceUnit(km, null).totalMileageKm)
    }
}
