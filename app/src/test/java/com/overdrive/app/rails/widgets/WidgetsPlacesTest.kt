package com.overdrive.app.rails.widgets

import com.overdrive.rails.widgets.WidgetsState
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Places card's Home and Work come from the owner's zone names, in English or in French. */
class WidgetsPlacesTest {
    @Test
    fun homeAndWorkInEnglishOrFrench() {
        for (name in listOf("Home", "home 2", "Domicile", "Maison Lyon")) {
            assertEquals(name, WidgetsState.PLACE_HOME, WidgetsSources.kindOf(name))
        }
        for (name in listOf("Work", "Office", "Travail", "Bureau Paris")) {
            assertEquals(name, WidgetsState.PLACE_WORK, WidgetsSources.kindOf(name))
        }
        for (name in listOf("Gym", "Homestead", "Maisonnette", "Office 2")) {
            assertEquals(name, WidgetsState.PLACE_SAVED, WidgetsSources.kindOf(name))
        }
    }
}
