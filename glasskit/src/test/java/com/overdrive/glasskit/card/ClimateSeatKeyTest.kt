package com.overdrive.glasskit.card

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * seatcaps: the Climate card's seat key is the driver's heating unless the host says otherwise (a host that doesn't
 * know keeps today's card), its ventilation, or none, and then the keys after it close up.
 */
class ClimateSeatKeyTest {
    @Test
    fun theSeatKeyIsHeatingUnlessTheHostSays() {
        assertEquals(CardClimate.SEAT_KEY_HEAT, CardClimate().seatKey)
        assertArrayEquals(intArrayOf(0, 1, 2, 3, 4), ClimateFace.buttonOrder(CardClimate.SEAT_KEY_HEAT))
        assertArrayEquals(intArrayOf(0, 1, 2, 3, 4), ClimateFace.buttonOrder(CardClimate.SEAT_KEY_VENT))
        // no seat key: fan, steering heat and the defrosts, side by side
        assertArrayEquals(intArrayOf(0, 2, 3, 4), ClimateFace.buttonOrder(CardClimate.SEAT_KEY_NONE))
    }

    @Test
    fun ventilationIsACarCommandOfItsOwn() {
        assertEquals("seat-vent", CardAction.name(CardAction.SEAT_VENT))
        assertEquals(true, CardAction.toCar(CardAction.SEAT_VENT))
        val all = listOf(CardAction.SEAT_HEAT, CardAction.SEAT_VENT, CardAction.FAN_SET, CardAction.STEERING_HEAT)
        assertEquals(all.size, all.toSet().size)
    }
}
