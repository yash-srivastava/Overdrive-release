package com.overdrive.app.byd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #2598: OverDrive 73.3 restarted while the car was parked and showed 978 mi as 608 mi, 285 mi as 177 mi. */
class CarUnitMemoryTest {
    private var stored: Boolean? = null
    private var writes = 0
    private val logged = mutableListOf<String>()
    private fun start() = CarUnitMemory(read = { stored }, write = { stored = it; writes++ }, log = { logged += it })

    @Test
    fun aRestartWhileParkedKeepsTheUnitTheCarLastReported() {
        val driving = start()
        assertNull(driving.unit(null))
        assertEquals(true, driving.unit(true))
        assertEquals(true, driving.unit(true))
        assertEquals("stored once, not per message", 1, writes)
        assertEquals(true, start().unit(null))
    }

    @Test
    fun theCarsOwnReportAlwaysWins() {
        stored = true
        val memory = start()
        assertEquals(true, memory.unit(null))
        assertEquals(false, memory.unit(false)) // the owner switched the car to km
        assertEquals(false, memory.unit(null))
        assertEquals(false, start().unit(null))
        // Neither a range nor its reading is needed once the car has reported a unit.
        assertEquals(false, start().unit(null, 285) { throw AssertionError("not read") })
        assertEquals(false, start().unit(false, 285) { 459 })
    }

    @Test
    fun beforeTheCarReportedAUnitItsRangeTells() {
        val parked = start()
        assertNull("no range yet", parked.unit(null, BydVehicleData.UNAVAILABLE) { 459 })
        assertNull("no fresh car_service reading", parked.unit(null, 285) { -1 })
        assertEquals(true, parked.unit(null, 285) { 459 }) // the reporter's parked car
        assertEquals("kept while a reading is missing", true, parked.unit(null, 285) { -1 })
        assertEquals(true, parked.unit(null))
        assertEquals(listOf("miles, by its range (285 = 459 km)"), logged)
        assertEquals("only the car's own report is stored", 0, writes)
        assertEquals(false, parked.unit(false)) // and it wins when it comes
        assertEquals(false, parked.unit(null, 285) { 459 })
    }

    @Test
    fun aRangeCountsInMilesOrKmOrTellsNothing() {
        assertEquals(true, CarUnitMemory.unitByRange(298, 479)) // the reporter's other reading
        // Every whole-mile range is told apart from km.
        for (miles in 20..600) {
            val km = Math.round(miles * 1.60934).toInt()
            assertEquals(true, CarUnitMemory.unitByRange(miles, km))
            assertEquals(false, CarUnitMemory.unitByRange(km, km))
            assertEquals(false, CarUnitMemory.unitByRange(km, km - 1))
        }
        assertNull(CarUnitMemory.unitByRange(285, 430))
        assertNull(CarUnitMemory.unitByRange(-1, 459))
        assertNull(CarUnitMemory.unitByRange(285, -1))
        assertNull(CarUnitMemory.unitByRange(3, 5))
    }

    @Test
    fun aStoreThatFailsStillWorksInMemory() {
        val memory = CarUnitMemory(read = { throw IllegalStateException() }, write = { throw IllegalStateException() })
        assertNull(memory.unit(null))
        assertEquals(true, memory.unit(true))
        assertEquals(true, memory.unit(null))
    }

    @Test
    fun storingNeverHoldsUpAnotherReader() {
        var answered: Boolean? = null
        lateinit var memory: CarUnitMemory
        memory = CarUnitMemory(read = { null }, write = {
            // A config listener on another thread may ask for the unit while it is being stored.
            Thread { answered = memory.unit(null) }.apply { start(); join(5_000) }
        })
        assertEquals(true, memory.unit(true))
        assertEquals(true, answered)
    }
}
