package com.overdrive.app.rails.host

import com.overdrive.app.byd.can.AdasCanSnapshot
import com.overdrive.app.byd.can.AdasCanSource
import com.overdrive.app.byd.can.AdasTarget
import com.overdrive.app.byd.can.Fresh
import com.overdrive.app.byd.can.TargetClass
import com.overdrive.app.byd.can.TargetSlot
import com.overdrive.rails.TrafficFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class RailsTrafficSourceTest {
    private val source = RailsTrafficSource()
    private val out = TrafficFrame()

    private fun ahead(atMs: Long, cls: TargetClass, y: Float) = AdasCanSnapshot(atMs, null, null, null, null, null, null, null,
        listOf(Fresh(AdasTarget(TargetSlot.AHEAD, cls, 0f, y, true), atMs, 0L, AdasCanSource.FRONT_TARGETS)), emptySet())

    @Test
    fun aClassFlipOfTheSameObjectKeepsItsIdWhileAJumpOrAGapStartsANewOne() {
        source.fill(out, ahead(1_000, TargetClass.CAR, 20f), 30f, 1_000)
        val car = out.id[0]
        // The radar calls the same object a two-wheeler for a report: same place, same id, the new class.
        source.fill(out, ahead(1_050, TargetClass.TWO_WHEELER, 20.2f), 30f, 1_050)
        assertEquals(car, out.id[0])
        assertEquals(TrafficFrame.CLASS_TWO_WHEELER, out.cls[0])
        source.fill(out, ahead(1_100, TargetClass.CAR, 20.4f), 30f, 1_100)
        assertEquals(car, out.id[0])
        // Ten metres on in 50 ms is another object.
        source.fill(out, ahead(1_150, TargetClass.CAR, 30.4f), 30f, 1_150)
        val next = out.id[0]
        assertNotEquals(car, next)
        // So is one after the slot was empty for over 600 ms.
        source.fill(out, ahead(1_900, TargetClass.CAR, 30.4f), 30f, 1_900)
        assertNotEquals(next, out.id[0])
    }
}
