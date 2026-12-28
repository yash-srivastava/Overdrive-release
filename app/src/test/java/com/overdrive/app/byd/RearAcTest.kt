package com.overdrive.app.byd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rear A/C (#2174, #2750) against a stand-in for the car that behaves as BYD's climate service does: writing 1 starts
 * the rear fan and 0 stops it, and the service keeps the power as the state of its OFF key, so 1 says off and 0 says on;
 * the fan reads 0 while off, and everything -1 while the car is off.
 */
class RearAcTest {
    private val none = BydVehicleData.UNAVAILABLE

    private class M6(var online: Int = 1, var fanType: Int = 1) : RearAc.Car {
        var running = false
        var level = 2
        var locked = false
        var awake = true
        /** The SDK's getters answer (an install BYD's permission was given to). */
        var sdkOpen = false
        var takes = true
        var clock = 1_000L
        val writes = ArrayList<Pair<Int, Int>>()
        var asked = 0

        override fun setting(key: String): Int {
            asked++
            return if (key == RearAc.KEY_ONLINE) online else fanType
        }

        override fun sdk(getter: String): Int = if (!sdkOpen || !awake) BydVehicleData.UNAVAILABLE else when (getter) {
            "getRearAcStartState" -> if (running) 1 else 0
            "getRearAcWindLevel" -> level
            "getRearAcLockState" -> if (locked) 1 else 0
            else -> error(getter)
        }

        override fun service(getter: String): Int = if (!awake) -1 else when (getter) {
            "getRearAcPowerButtonState" -> if (running) 0 else 1
            "getRearAcWindLevelButtonValue" -> if (running) level else 0
            "getRearAcLockButtonState" -> if (locked) 1 else 0
            else -> error(getter)
        }

        override fun write(featureId: Int, value: Int): Boolean {
            writes += featureId to value
            if (!takes) return false
            when (featureId) {
                BydFeatureIds.AC_REAR_POWER_STATE_SET -> running = value == 1
                BydFeatureIds.AC_REAR_WIND_LEVEL_SET -> level = value
                BydFeatureIds.AC_REAR_LOCK_STATE_SET -> locked = value == 1
                else -> error("$featureId")
            }
            return true
        }

        override fun now(): Long = clock
    }

    @Test
    fun onStartsTheFanAndReadsAsOn() {
        for (sdk in listOf(false, true)) {
            val car = M6().apply { sdkOpen = sdk }
            val rear = RearAc(car)
            assertEquals(0, rear.power())
            assertTrue(rear.setPower(true))
            assertTrue("the rear fan runs", car.running)
            assertEquals(1, rear.power())
            assertTrue(rear.setPower(false))
            assertFalse(car.running)
            assertEquals(0, rear.power())
        }
    }

    @Test
    fun theFanReadsZeroWhileOff() {
        for (sdk in listOf(false, true)) {
            val car = M6().apply { sdkOpen = sdk; level = 3 }
            val rear = RearAc(car)
            assertEquals(0, rear.fan())
            car.running = true
            assertEquals(3, rear.fan())
            assertTrue(rear.setFan(4))
            assertEquals(4, rear.fan())
        }
    }

    @Test
    fun theLockIsItsOwn() {
        val car = M6()
        val rear = RearAc(car)
        assertEquals(0, rear.lock())
        assertTrue(rear.setLock(true))
        assertTrue(car.locked)
        assertEquals(1, rear.lock())
        assertFalse("the fan is left alone", car.running)
        assertTrue(rear.setLock(false))
        assertEquals(0, rear.lock())
    }

    @Test
    fun nothingIsWrittenWhereTheCarAlreadyIs() {
        val car = M6().apply { running = true; level = 2; locked = true }
        val rear = RearAc(car)
        assertTrue(rear.setPower(true))
        assertTrue(rear.setFan(2))
        assertTrue(rear.setLock(true))
        assertEquals(emptyList<Pair<Int, Int>>(), car.writes)
        // the level it last ran at, while it is off: that is a change
        car.running = false
        assertTrue(rear.setFan(2))
        assertEquals(1, car.writes.size)
    }

    @Test
    fun aRefusedWriteIsNoSuccess() {
        val car = M6().apply { takes = false }
        val rear = RearAc(car)
        assertFalse(rear.setPower(true))
        assertFalse(rear.setFan(3))
        assertFalse(rear.setLock(true))
    }

    @Test
    fun onlyLevelsTheFanHasAreWritten() {
        val four = M6(fanType = 1)
        assertEquals(4, RearAc(four).fanTop())
        assertFalse(RearAc(four).setFan(5))
        assertFalse(RearAc(four).setFan(0))
        assertEquals(emptyList<Pair<Int, Int>>(), four.writes)
        val seven = M6(fanType = 2)
        assertEquals(7, RearAc(seven).fanTop())
        assertTrue(RearAc(seven).setFan(7))
        assertFalse(RearAc(seven).setFan(8))
        // not said yet: the levels every rear fan has, and asked again
        val quiet = M6(fanType = none)
        val rear = RearAc(quiet)
        assertEquals(4, rear.fanTop())
        quiet.fanType = 2
        assertEquals(7, rear.fanTop())
    }

    @Test
    fun aCarThatIsOffSaysNothing() {
        val rear = RearAc(M6().apply { awake = false; sdkOpen = true })
        assertEquals(none, rear.power())
        assertEquals(none, rear.fan())
        assertEquals(none, rear.lock())
        assertEquals("what it has doesn't depend on that", true, rear.fitted())
    }

    @Test
    fun theCarsOwnFlagSaysWhetherItHasOne() {
        assertEquals(true, RearAc(M6(online = 1)).fitted())
        // every other DiLink 3 car: its service answers all the same (off, level 0)
        val without = M6(online = 0)
        assertEquals(false, RearAc(without).fitted())
        assertEquals(0, RearAc(without).power())
    }

    @Test
    fun withoutAnAnswerItIsAskedAgainLaterAndAnAnswerIsKept() {
        val car = M6(online = none)
        val rear = RearAc(car)
        assertNull(rear.fitted())
        assertNull(rear.fitted())
        assertEquals("not on every poll", 1, car.asked)
        car.online = 1
        car.clock += RearAc.ASK_AGAIN_MS
        assertEquals(true, rear.fitted())
        car.online = 0
        car.clock += RearAc.ASK_AGAIN_MS
        assertEquals("a car doesn't lose it", true, rear.fitted())
        assertEquals(2, car.asked)
    }
}
