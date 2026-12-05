package com.overdrive.app.byd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BydEventThread's binding decisions, with Looper names for Loopers and a fake SDK. */
class SdkBindingTest {
    private val logs = ArrayList<String>()
    private val calls = ArrayList<String>()
    private val posted = ArrayList<Pair<String, Runnable>>()
    private val sdk = FakeSdk()
    private val binding = SdkBinding(sdk, logs::add) { looper, task -> posted += looper to task; true }

    private inner class FakeSdk : SdkBinding.Sdk<String> {
        var manager: Any? = null
        var looper: String? = null
        var serviceUp = true
        var drains = true
        var readable = true
        // Another device made the manager on this Looper while ours was being made.
        var madeMeanwhileOn: String? = null

        override fun manager(): Any? = manager

        override fun create(on: String): Any? {
            calls += "create $on"
            madeMeanwhileOn?.let { other ->
                manager = Any()
                looper = other
                return null
            }
            if (!serviceUp) return null
            return Any().also {
                manager = it
                looper = on
            }
        }

        override fun looperOf(manager: Any): String? = if (readable) looper else null

        override fun moveTo(manager: Any, on: String): String? {
            calls += "move $on"
            return looper.also { looper = on }
        }

        override fun awaitQueued(previous: String, timeoutMs: Long): Boolean {
            calls += "drain $previous"
            return drains
        }

        override fun describe(looper: String) = looper
    }

    @Test
    fun beforeTheFirstDeviceTheManagerIsMadeOnTheEventsLooper() {
        assertEquals(SdkBinding.Outcome.CREATED, binding.bind("BydEvents"))
        assertEquals(listOf("create BydEvents"), calls)
        assertEquals("BydEvents", sdk.looper)
        assertEquals(listOf("BYD SDK events run on BydEvents: its device manager was made with that Looper"), logs)
        // Later binds (a re-init) only check, and say nothing.
        assertEquals(SdkBinding.Outcome.ALREADY, binding.bind("BydEvents"))
        assertEquals(1, calls.size)
        assertEquals(1, logs.size)
        assertTrue(posted.isEmpty())
    }

    @Test
    fun aManagerMadeBeforeIsMovedOnTheEventsThreadAfterTheOldQueueRan() {
        sdk.manager = Any()
        sdk.looper = "main"
        assertEquals(SdkBinding.Outcome.MOVING, binding.bind("BydEvents"))
        // Nothing moves on the caller's thread: the move is queued on the events Looper, which then holds its own
        // events back until the main Looper ran the ones queued there.
        assertTrue(calls.isEmpty())
        val (on, move) = posted.single()
        assertEquals("BydEvents", on)
        move.run()
        assertEquals(listOf("move BydEvents", "drain main"), calls)
        assertEquals("BYD SDK events moved from main to BydEvents, after the events queued there", logs.last())
        assertEquals(SdkBinding.Outcome.ALREADY, binding.bind("BydEvents"))
    }

    @Test
    fun aDrainThatTimesOutIsSaid() {
        sdk.manager = Any()
        sdk.looper = "main"
        sdk.drains = false
        binding.bind("BydEvents")
        posted.single().second.run()
        assertEquals("BYD SDK events moved from main to BydEvents; the events queued there did not run within 2000 ms, " +
            "so a few may run out of order", logs.last())
    }

    @Test
    fun withoutTheVehicleServiceTheManagerWaitsAndIsMadeOnALaterBind() {
        sdk.serviceUp = false
        assertEquals(SdkBinding.Outcome.WAITING, binding.bind("BydEvents"))
        assertEquals(SdkBinding.Outcome.WAITING, binding.bind("BydEvents"))
        assertEquals(1, logs.count { it.startsWith("BYD SDK device manager not made yet") })
        sdk.serviceUp = true
        assertEquals(SdkBinding.Outcome.CREATED, binding.bind("BydEvents"))
    }

    @Test
    fun aManagerAnotherDeviceMadeMeanwhileIsMovedInstead() {
        sdk.madeMeanwhileOn = "main"
        assertEquals(SdkBinding.Outcome.MOVING, binding.bind("BydEvents"))
        posted.single().second.run()
        assertEquals("BydEvents", sdk.looper)
    }

    @Test
    fun anUnreadableManagerLeavesTheSdkAloneAndSaysSo() {
        sdk.manager = Any()
        sdk.looper = "main"
        sdk.readable = false
        assertEquals(SdkBinding.Outcome.FAILED, binding.bind("BydEvents"))
        assertTrue(posted.isEmpty())
        assertEquals("BYD SDK events stay where the SDK put them: its device manager cannot be reached", logs.last())
    }

    @Test
    fun shutdownPointsTheSdkBackAtTheMainLooper() {
        binding.release("main")
        assertTrue(calls.isEmpty())
        binding.bind("BydEvents")
        binding.release("main")
        assertEquals(listOf("create BydEvents", "move main"), calls)
        assertEquals("main", sdk.looper)
    }
}
