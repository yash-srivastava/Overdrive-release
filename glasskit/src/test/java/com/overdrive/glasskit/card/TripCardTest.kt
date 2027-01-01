package com.overdrive.glasskit.card

import com.overdrive.glasskit.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The home's Trip card (#2749): the word for the trip's consumption, and which figures its bottom line keeps. */
class TripCardTest {
    @Test
    fun tripDetailsAreOptInAndOnlyOfferedOnTrip() {
        assertFalse(CardStyle.DEFAULT.tripDetails)
        val kinds = CardCatalog.KINDS.filter { CardStyle.Option.TRIP_DETAILS in it.styles }
        assertEquals(listOf("trip"), kinds.map { it.id })
        assertEquals(setOf(CardStyle.Option.TRIP_DETAILS), kinds.single().styles)
    }

    @Test
    fun aNarrowStripKeepsTheBatteryWhenTheAverageDoesNotFit() {
        val speed = "AVG 68 KM/H"
        val battery = "28→22%"
        val both = "$speed  ·  $battery"
        fun shown(room: Int) = TripFace.stripText(speed, battery) { it.length <= room }
        assertEquals(both, shown(both.length))
        assertEquals(speed, shown(speed.length))
        assertEquals(battery, shown(battery.length))
        assertEquals("", shown(battery.length - 1))
        assertEquals(battery, TripFace.stripText("", battery) { true })
        assertEquals(speed, TripFace.stripText(speed, "") { true })
        assertEquals("", TripFace.stripText("", "") { true })
    }

    private fun word(whPerKm: Int, usual: Int = 160, engine: Int = 0) =
        TripFace.wordOf(CardTrip(kwh100Deci = whPerKm, usualWhPerKm = usual, engine = engine))

    @Test
    fun theWordComparesTheTripWithTheCarsUsualConsumption() {
        assertEquals(R.string.glass_eff_efficient, word(136))
        assertEquals(R.string.glass_eff_normal, word(160))
        assertEquals(R.string.glass_eff_heavy, word(209))
        assertEquals(R.string.glass_eff_very_heavy, word(230))
        // the same trip in a thirstier car is its usual
        assertEquals(R.string.glass_eff_normal, word(209, usual = 200))
    }

    @Test
    fun withTooFewTripsForAUsualFigureTheFixedScaleDecides() {
        assertEquals(R.string.glass_eff_normal, word(160, usual = NONE))
        assertEquals(R.string.glass_eff_heavy, word(209, usual = NONE))
    }

    @Test
    fun aHybridsElectricFigureIsNotJudgedOnceItsEngineRan() {
        assertEquals(R.string.glass_eff_engine, word(90, engine = 1))
    }

    @Test
    fun nothingIsSaidWithoutAFigureOrWithoutKnowingTheEngine() {
        assertEquals(0, word(NONE))
        assertEquals(0, word(0))
        // an older core, or a hybrid whose engine use was not captured
        assertEquals(0, word(160, engine = NONE))
    }

    /** Time 50, energy 60, cost 45, top speed 105 wide, 32 apart; the indices that show in [room]. */
    private fun shown(room: Float, cost: Float = 45f): List<Int> {
        val mask = TripFace.footShown(floatArrayOf(50f, 60f, cost, 105f), 32f, room)
        return (0..3).filter { mask and (1 shl it) != 0 }
    }

    @Test
    fun theBottomLineKeepsTheTimeAndTheCostWhenItGetsTight() {
        assertEquals(listOf(0, 1, 2, 3), shown(356f))
        assertEquals("the energy goes first", listOf(0, 2, 3), shown(355f))
        assertEquals("then the top speed", listOf(0, 2), shown(263f))
    }

    /** Time 50, energy 60, cost 45, top 105, average 110, battery 90 wide, 32 apart, Trip details on. */
    private fun shownDetails(room: Float): List<Int> {
        val mask = TripFace.footShown(floatArrayOf(50f, 60f, 45f, 105f, 110f, 90f), 32f, room,
            intArrayOf(5, 4), intArrayOf(0, 4, 5, 2))
        return listOf(0, 4, 5, 2).filter { mask and (1 shl it) != 0 }
    }

    @Test
    fun withTripDetailsTheLineIsTimeAverageBatteryCost() {
        assertEquals(listOf(0, 4, 5, 2), shownDetails(391f))
        assertEquals("the battery goes first", listOf(0, 4, 2), shownDetails(390f))
        assertEquals("then the average speed", listOf(0, 2), shownDetails(268f))
    }

    @Test
    fun theEfficiencyBarMarkerSitsAcrossTheBands() {
        val bounds = floatArrayOf(136f, 176f, 216f, 288f)
        assertEquals(0f, TripFace.effFraction(0f, bounds), 0.001f)
        assertEquals(0.5f, TripFace.effFraction(144f, bounds), 0.001f)
        assertEquals(1f, TripFace.effFraction(400f, bounds), 0.001f)
        assertTrue(TripFace.effFraction(136f, bounds) < TripFace.effFraction(216f, bounds))
    }

    @Test
    fun withoutACostTheLineIsAsItWas() {
        assertEquals(listOf(0, 1, 3), shown(279f, cost = 0f))
        assertEquals(listOf(0, 3), shown(278f, cost = 0f))
    }
}
