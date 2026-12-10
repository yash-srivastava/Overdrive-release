package com.overdrive.app.navmap.glass

import org.junit.Assert.assertTrue
import org.junit.Test

/** The route options' pills on the glass: their small labels read on a plain row and on the chosen route's wash. */
class RouteSheetGlassTest {

    @Test
    fun pillLabelsReadOnEveryRow() {
        for (c in listOf(MapGlassColors.NIGHT, MapGlassColors.DAY)) {
            val rows = listOf("row" to c.surface, "chosen row" to MapGlassColors.over(c.fillSelected, c.surface))
            for ((row, bg) in rows) {
                for ((name, p) in listOf("hint" to RouteSheetGlass.Pill.hint(c), "neutral" to RouteSheetGlass.Pill.neutral(c))) {
                    val fill = MapGlassColors.over(p.fill, bg)
                    // 11 sp labels need the normal-text ratio
                    assertTrue("${c.night} $name on $row", MapGlassColors.contrast(p.text, fill) >= 4.5)
                }
            }
        }
    }
}
