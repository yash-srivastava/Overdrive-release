package com.overdrive.glasskit.card

import com.overdrive.glasskit.car.CarControls
import com.overdrive.glasskit.car.CarSignals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * seat-levels: the home Climate card's seat key and the seat car control tiles offer a seat's third level (Max) only
 * where the host says the car has it; every other seat and every other control keeps the choices it had.
 */
class SeatLevelsCardTest {
    private val seats = listOf("seat_heat_driver", "seat_heat_passenger", "seat_vent_driver", "seat_vent_passenger")

    @Test
    fun theSeatTilesOfferMaxOnlyWhereTheSeatHasIt() {
        for (id in seats) {
            val c = CarControls.of(id)!!
            assertEquals(id, listOf("off", "low", "high", "max"), c.options.map { it.value })
            assertEquals(id, 3, c.usual)
            assertEquals(id, 3, CardControls().choices(c))
            assertEquals(id, 3, CardControls(more = setOf("some_other")).choices(c))
            assertEquals(id, 4, CardControls(more = setOf(id)).choices(c))
            // the tile's reading can say max, as the launcher words a third level
            assertNotNull(id, CarSignals.of(id)!!.option("max"))
        }
    }

    @Test
    fun everyOtherControlKeepsAllItsChoices() {
        for (c in CarControls.ALL) {
            if (c.id in seats) continue
            assertEquals(c.id, c.options.size, c.usual)
            assertEquals(c.id, c.options.size, CardControls(more = setOf(c.id)).choices(c))
        }
    }

    @Test
    fun theClimateCardsSeatKeyHasTheSeatsLevels() {
        assertEquals(2, CardClimate().seatKeyTop)
        assertEquals(2, ClimateFace.seatTop(CardClimate()))
        assertEquals(3, ClimateFace.seatTop(CardClimate(seatKeyTop = 3)))
        assertEquals(2, ClimateFace.seatTop(CardClimate(seatKeyTop = 1)))
    }
}
