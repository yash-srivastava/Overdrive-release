package com.overdrive.app.overlay.glass

import com.overdrive.glasskit.card.CardTxt
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Glass widgets show decimals and costs the app language's way; what a widget's expressions decide stays the same. */
class GlassShownNumbersTest {
    private val car = mapOf<String, Any?>("charge_power" to 7.4, "tyre_fl" to 2.46, "trip_km" to 12.5, CustomExpr.TYRE_UNIT to "bar")
    private val scope = CustomExpr.Scope { car[it] }

    private fun shown(src: String, mark: Char) = CustomExpr.evalShown(CustomExpr.parse(src), scope, mark)

    private fun plain(src: String) = CustomExpr.eval(CustomExpr.parse(src), scope)

    @Test
    fun englishShowsExactlyWhatTheExpressionEvaluates() {
        for (src in listOf("fmt(charge_power, 1)", "fmt(charge_power, 1) + ' kW'", "tyre(tyre_fl)", "charge_power * 2", "fmt(charge_power, 1) == '7.4'")) {
            assertEquals(src, plain(src), shown(src, '.'))
        }
        assertEquals("7.4", plain("fmt(charge_power, 1)"))
        assertEquals("7.40", CustomExpr.fixed(7.4, 2, '.'))
    }

    @Test
    fun frenchShowsACommaOnlyInTheText() {
        assertEquals("7,4 kW", shown("fmt(charge_power, 1) + ' kW'", ','))
        assertEquals("lowest 2,5 bar", shown("'lowest ' + tyre(tyre_fl) + ' bar'", ','))
        assertEquals("-0,50", CustomExpr.fixed(-0.5, 2, ','))
        // numbers stay numbers, and the plain evaluation keeps '.'
        assertEquals(14.8, shown("charge_power * 2", ',') as Double, 1e-9)
        assertEquals("7.4", plain("fmt(charge_power, 1)"))
    }

    @Test
    fun comparisonsAndConditionsStillReadThePoint() {
        assertEquals(true, shown("fmt(charge_power, 1) == '7.4'", ','))
        assertEquals(false, shown("fmt(charge_power, 1) != '7.4'", ','))
        assertEquals("12,5 km", shown("fmt(charge_power, 1) == '7.4' ? fmt(trip_km, 1) + ' km' : 'other'", ','))
    }

    @Test
    fun theCurrencyGoesWhereTheLocaleWritesIt() {
        assertFalse(GlassStrings.currencyAfter(Locale.ENGLISH))
        assertFalse(GlassStrings.currencyAfter(Locale.US))
        assertTrue(GlassStrings.currencyAfter(Locale.FRENCH))
        assertTrue(GlassStrings.currencyAfter(Locale.FRANCE))
        try {
            CardTxt.localeChanged(Locale.FRENCH)
            assertTrue(CardTxt.currencyAfter)
            CardTxt.localeChanged(Locale.ENGLISH)
            assertFalse(CardTxt.currencyAfter)
        } finally {
            CardTxt.localeChanged(Locale.getDefault())
        }
    }
}
