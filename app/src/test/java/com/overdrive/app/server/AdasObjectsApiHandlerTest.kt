package com.overdrive.app.server

import com.overdrive.app.byd.can.AdasCanSnapshot
import com.overdrive.app.byd.can.AdasCanSource
import com.overdrive.app.byd.can.AdasTarget
import com.overdrive.app.byd.can.Fresh
import com.overdrive.app.byd.can.TargetClass
import com.overdrive.app.byd.can.TargetSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdasObjectsApiHandlerTest {
    private fun target(slot: TargetSlot, cls: TargetClass, x: Float, y: Float) =
        Fresh(AdasTarget(slot, cls, x, y, false), 1_000L, 40L, AdasCanSource.FRONT_TARGETS)

    @Test
    fun objectsReadRightAndForwardOfTheCar() {
        val json = AdasObjectsApiHandler.json(true, AdasCanSnapshot(1_040L, null, null, null, null, null, null, null, listOf(
            target(TargetSlot.FRONT_LEFT, TargetClass.CAR, 2.6f, 4.1f),
            target(TargetSlot.REAR_RIGHT, TargetClass.TWO_WHEELER, -2.5f, 3f)), emptySet()))
        assertTrue(json.getBoolean("active"))
        val left = json.getJSONArray("objects").getJSONObject(0)
        assertEquals("front_left", left.getString("slot"))
        assertEquals("car", left.getString("type"))
        assertEquals(-2.6, left.getDouble("rightM"), 0.0)
        assertEquals(4.1, left.getDouble("forwardM"), 0.0)
        assertEquals(40L, left.getLong("ageMs"))
        val behind = json.getJSONArray("objects").getJSONObject(1)
        assertEquals("two_wheeler", behind.getString("type"))
        assertEquals(2.5, behind.getDouble("rightM"), 0.0)
        assertEquals(-3.0, behind.getDouble("forwardM"), 0.0)
    }

    @Test
    fun aCarWithoutTheReportsSaysSo() {
        val json = AdasObjectsApiHandler.json(false, AdasCanSnapshot.EMPTY)
        assertFalse(json.getBoolean("supported"))
        assertFalse(json.getBoolean("active"))
        assertEquals(0, json.getJSONArray("objects").length())
    }
}
