package com.overdrive.app.services

import com.overdrive.app.config.SourceTextForTest
import com.overdrive.app.server.ServiceModeManager
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths

/**
 * The on-car exit of a hidden visit: every key passes on untouched; the combo ends the visit, after the owner PIN when
 * one is set; with no hidden visit nothing happens. A fake car stands in for the head unit and runs work at once.
 */
class ServiceVisitExitTest {

    private class FakeCar : ServiceVisitExit.Car {
        var now = 0L
        /** What this process knows now (the key path's read); a config read updates it, as ServiceVisit's does. */
        var hidden = false
        /** What the config says; null: what this process knows. */
        var inConfig: Boolean? = null
        /** The preset's combo; null: unreadable. */
        var keys: IntArray? = null
        var pin = false
        var padOpens = true
        var endWorks = true
        /** The key path's read throws, as a fault would. */
        var broken = false
        /** Telling the owner that End failed throws (no toast can be shown). */
        var sayFails = false
        /** A pad opened by the combo is still on screen. */
        var padOpen = false
        var configReads = 0
        val actions = mutableListOf<String>()
        val logs = mutableListOf<String>()
        /** What a task threw out of [submit]: on the head unit's pool thread it would end the app. */
        val escaped = mutableListOf<Throwable>()

        override fun nowMs() = now
        override fun hidden(): Boolean {
            if (broken) throw IllegalStateException("broken")
            return hidden
        }
        override fun hiddenInConfig(): Boolean {
            configReads++
            inConfig?.let { hidden = it }
            return hidden
        }
        override fun exitKeys() = keys
        override fun hasPin() = pin
        override fun padOpen() = padOpen
        override fun showPinPad(): Boolean {
            actions += "pad"
            padOpen = padOpens
            return padOpens
        }
        override fun end(): Boolean {
            actions += "end"
            return endWorks
        }
        override fun sayEndFailed() {
            actions += "end failed"
            if (sayFails) throw IllegalStateException("no toast")
        }
        override fun submit(task: () -> Unit) {
            try {
                task()
            } catch (t: Throwable) {
                escaped += t
            }
        }
        override fun log(message: String, error: Throwable?) {
            logs += message
        }
    }

    private val car = FakeCar()

    @Before
    fun setUp() {
        ServiceVisitExit.carForTest(car)
    }

    @After
    fun tearDown() {
        ServiceVisitExit.carForTest(null)
        assertTrue("nothing escapes the pool thread: ${car.escaped}", car.escaped.isEmpty())
    }

    @Test
    fun noVisitLeavesEveryKeyToKeyMapping() {
        // Every key goes on to key mapping as before, and the combo does nothing.
        assertEquals(listOf(false), pressAll(DEFAULT).distinct())
        assertEquals(listOf(false), events().distinct())
        assertTrue(car.actions.isEmpty())
    }

    @Test
    fun everyKeyPassesDuringAVisit() {
        car.hidden = true
        // The caller passes on every key the watcher saw: presses, repeats, releases, other keys and the match.
        assertEquals(listOf(true), events().distinct())
        assertEquals(listOf(true), pressAll(DEFAULT).distinct())
        assertEquals(listOf("end"), car.actions)
    }

    @Test
    fun comboWithPinOpensThePadAndDoesNotEnd() {
        car.hidden = true
        car.pin = true
        pressAll(DEFAULT)
        assertEquals(listOf("pad"), car.actions)
        // The pad ends the visit only once the owner PIN was right; success says nothing, OverDrive comes back.
        ServiceVisitExit.endAfterPin()
        assertEquals(listOf("pad", "end"), car.actions)
    }

    @Test
    fun anEndThatFailsAfterThePinSaysSo() {
        car.hidden = true
        car.pin = true
        car.endWorks = false
        pressAll(DEFAULT)
        ServiceVisitExit.endAfterPin()
        // The pad has closed: the owner is told to try again.
        assertEquals(listOf("pad", "end", "end failed"), car.actions)
    }

    @Test
    fun anEndThatFailsWithoutAPinSaysSo() {
        car.hidden = true
        car.endWorks = false
        pressAll(DEFAULT)
        assertEquals(listOf("end", "end failed"), car.actions)
    }

    @Test
    fun aFailingEndNoticeStaysOnThePoolThread() {
        car.hidden = true
        car.pin = true
        car.endWorks = false
        car.sayFails = true
        pressAll(DEFAULT)
        ServiceVisitExit.endAfterPin()
        // The notice itself fails: logged, and nothing escapes the pool thread (that would end the app).
        assertEquals(listOf("pad", "end", "end failed"), car.actions)
        assertTrue(car.escaped.toString(), car.escaped.isEmpty())
        assertTrue(car.logs.toString(), car.logs.any { it.contains("could not be told") })
    }

    @Test
    fun theComboOpensOnePadAtATime() {
        car.hidden = true
        car.pin = true
        pressAll(DEFAULT)
        // Pressed again while its pad is up: no second pad over it.
        pressAll(DEFAULT)
        assertEquals(listOf("pad"), car.actions)
        // Once that pad is gone (closed, or the right PIN was entered), the combo opens one again.
        car.padOpen = false
        pressAll(DEFAULT)
        assertEquals(listOf("pad", "pad"), car.actions)
    }

    @Test
    fun aPadThatCannotOpenNeverEnds() {
        car.hidden = true
        car.pin = true
        car.padOpens = false
        pressAll(DEFAULT)
        assertEquals(listOf("pad"), car.actions)
    }

    @Test
    fun comboWithoutPinEndsAtOnce() {
        car.hidden = true
        pressAll(DEFAULT)
        assertEquals(listOf("end"), car.actions)
    }

    @Test
    fun comboAfterTheVisitEndedDoesNothing() {
        car.hidden = true
        pressAll(DEFAULT.copyOf(5))
        // The visit ends (from the phone, or its end date) before this process next reads the config; the last
        // press still completes the combo, and the read at the match finds nothing to end.
        car.inConfig = false
        pressAll(intArrayOf(88))
        assertTrue(car.actions.isEmpty())
        assertFalse(car.hidden)
    }

    @Test
    fun liveComboFollowsThePreset() {
        car.hidden = true
        car.keys = intArrayOf(24, 25, 24)
        pressAll(DEFAULT)
        assertTrue(car.actions.isEmpty())
        pressAll(intArrayOf(24, 25, 24))
        assertEquals(listOf("end"), car.actions)
    }

    @Test
    fun aComboEditedDuringTheVisitTakesEffect() {
        car.hidden = true
        pressAll(intArrayOf(24))
        // The owner saves another combo on the phone; the next read, at most 2 s on, picks it up.
        car.keys = intArrayOf(24, 25, 24)
        car.now += 2_000
        pressAll(intArrayOf(24, 25, 24))
        assertEquals(listOf("end"), car.actions)
    }

    @Test
    fun anUnreadablePresetKeepsTheComboInUse() {
        car.hidden = true
        car.keys = intArrayOf(24, 25, 24)
        pressAll(intArrayOf(5))
        car.keys = null
        car.now += 5_000
        pressAll(DEFAULT)
        assertTrue(car.actions.isEmpty())
        pressAll(intArrayOf(24, 25, 24))
        assertEquals(listOf("end"), car.actions)
    }

    @Test
    fun eachVisitStartsWithAFreshCombo() {
        car.hidden = true
        pressAll(intArrayOf(87, 87, 87))
        car.hidden = false
        pressAll(intArrayOf(5))
        // The next visit: Previous three times alone is no match, the presses of the last visit don't count.
        car.hidden = true
        pressAll(intArrayOf(88, 88, 88))
        assertTrue(car.actions.isEmpty())
        pressAll(DEFAULT)
        assertEquals(listOf("end"), car.actions)
    }

    @Test
    fun withoutAVisitNothingIsReadOrKept() {
        // A key every second for a minute: no config read (the daemon's push or warmUp's read brings a visit's start),
        // and no press is kept.
        repeat(61) {
            assertFalse(ServiceVisitExit.watch(87, true, 0))
            assertFalse(ServiceVisitExit.watch(87, false, 0))
            car.now += 1_000
        }
        assertEquals(0, car.configReads)
        assertEquals(0, ServiceVisitExit.pressesForTest())
        // The key path's first step then: the visit and what is watched, before any lock or allocation.
        val watch = SourceTextForTest.body(read("src/main/java/com/overdrive/app/services/ServiceVisitExit.kt"),
            "fun watch(keyCode: Int, isDown: Boolean, repeatCount: Int): Boolean {")
        val idle = watch.indexOf("if (!hidden && !watching && !pressWatched) {")
        assertTrue(watch, idle > 0 && idle < watch.indexOf("synchronized(lock)") && idle < watch.indexOf("recheck("))
        val idleBranch = watch.substring(idle, watch.indexOf("return false", idle))
        assertFalse(idleBranch, idleBranch.contains("Press("))
        assertFalse(idleBranch, idleBranch.contains("synchronized"))
    }

    @Test
    fun aPressStartedBeforeTheVisitStaysWithKeyMapping() {
        // Its DOWN went to key mapping; the daemon's push of the visit lands before its repeats and UP.
        assertFalse(ServiceVisitExit.watch(24, true, 0))
        car.now += 100
        car.hidden = true
        assertEquals(listOf(false, false, false), listOf(
            ServiceVisitExit.watch(24, true, 1), ServiceVisitExit.watch(24, true, 2), ServiceVisitExit.watch(24, false, 0)))
        car.now += 300
        // The next press goes to the watcher.
        assertEquals(listOf(true, true, true, true), gesture(24))
    }

    @Test
    fun duringAVisitTheConfigIsReadEveryTwoSeconds() {
        car.hidden = true
        repeat(11) {
            ServiceVisitExit.watch(5, true, 0)
            ServiceVisitExit.watch(5, false, 0)
            car.now += 1_000
        }
        // At 0, 2, 4, 6, 8 and 10 s.
        assertEquals(6, car.configReads)
    }

    @Test
    fun warmUpReadsTheVisitBeforeTheFirstKey() {
        car.inConfig = true
        ServiceVisitExit.warmUp()
        assertEquals(1, car.configReads)
        // The read knew the visit, so the very first key goes to the watcher.
        assertTrue(ServiceVisitExit.watch(87, true, 0))
        assertTrue(ServiceVisitExit.watch(87, false, 0))
    }

    @Test
    fun gestureRoutedConsistentlyAcrossVisitEdge() {
        // The visit ends in the config while this process still knows it as on. The next DOWN reads the config off
        // the key path, and the read lands before its repeats and UP: the whole press goes where its DOWN went.
        car.hidden = true
        pressAll(intArrayOf(5))
        car.inConfig = false
        car.now += 2_000
        assertEquals(listOf(true, true, true, true), gesture(24))
        assertFalse(car.hidden)
        // The next press goes to key mapping.
        assertEquals(listOf(false, false, false, false), gesture(24))

        // A visit starts (the daemon's push) while this process knows none: the same, the other way round. Outside a
        // visit nothing reads the config: the push, or the read at the accessibility service's connect, brings it.
        car.inConfig = null
        car.now += 30_000
        assertEquals(listOf(false, false, false, false), gesture(24))
        car.hidden = true
        assertEquals(listOf(true, true, true, true), gesture(24))
    }

    @Test
    fun aPressWhoseUpWasLostIsDecidedAgain() {
        car.hidden = true
        assertTrue(ServiceVisitExit.watch(24, true, 0))
        // Its UP never comes, and the visit ends.
        car.inConfig = false
        car.now += 2_000
        gesture(5)
        assertFalse(car.hidden)
        // For 10 s from its DOWN the key still goes where that DOWN went…
        car.now = 10_000
        assertTrue(ServiceVisitExit.watch(24, true, 0))
        // …then it is decided again.
        car.now = 10_001
        assertFalse(ServiceVisitExit.watch(24, true, 0))
        assertFalse(ServiceVisitExit.watch(24, false, 0))
    }

    @Test
    fun teardownEndsThePressesUnderWay() {
        car.hidden = true
        assertTrue(ServiceVisitExit.watch(24, true, 0))
        // The accessibility service goes away mid-press, and the visit is over when it is back.
        ServiceVisitExit.teardown()
        car.hidden = false
        assertFalse(ServiceVisitExit.watch(24, false, 0))
        assertFalse(ServiceVisitExit.watch(24, true, 0))
    }

    @Test
    fun aFaultLeavesKeysToKeyMappingAndIsLoggedOnce() {
        car.hidden = true
        car.broken = true
        repeat(3) {
            assertFalse(ServiceVisitExit.watch(87, true, 0))
            assertFalse(ServiceVisitExit.watch(87, false, 0))
        }
        assertEquals(1, car.logs.size)
        assertTrue(car.logs[0].contains("broken"))
        // Once the fault is gone the watcher works again.
        car.broken = false
        assertEquals(listOf(true), pressAll(DEFAULT).distinct())
        assertEquals(listOf("end"), car.actions)
        assertEquals(1, car.logs.size)
    }

    @Test
    fun endBodyIsExactlyTheComboReason() {
        assertEquals("{\"reason\":\"combo\"}", ServiceVisitExit.END_BODY)
        val body = JSONObject(ServiceVisitExit.END_BODY)
        assertEquals(1, body.length())
        assertEquals(ServiceModeManager.END_COMBO, body.getString("reason"))
        assertEquals("/api/service-mode/end", ServiceVisitExit.END_PATH)
    }

    @Test
    fun endUsesTheAuthenticatedDaemonClientWithoutAnOrigin() {
        val source = read("src/main/java/com/overdrive/app/services/ServiceVisitExit.kt")
        val code = SourceTextForTest.withoutComments(source)
        val end = SourceTextForTest.body(source, "override fun end(): Boolean {")
        // DaemonHttpClient attaches the session JWT; a native caller sends no Origin, which HttpServer allows.
        assertTrue(end.contains("DaemonHttpClient.open(END_PATH, \"POST\""))
        assertTrue(end.contains("write(END_BODY.toByteArray(Charsets.UTF_8))"))
        assertFalse(code.contains("Origin"))
        // The key path reads memory only; the config is read off it.
        assertTrue(code.contains("override fun hidden(): Boolean = ServiceVisit.isHidden()"))
        assertTrue(code.contains("override fun hiddenInConfig(): Boolean = ServiceVisit.isHiddenInConfig()"))
        val watch = SourceTextForTest.body(source, "fun watch(keyCode: Int, isDown: Boolean, repeatCount: Int): Boolean {")
        assertFalse(watch.contains("hiddenInConfig"))
        assertFalse(watch.contains("hasPin"))
    }

    @Test
    fun pinPadEndsTheVisitOnlyAfterTheRightPin() {
        val source = read("src/main/java/com/overdrive/app/ui/PinLockActivity.kt")
        val code = SourceTextForTest.withoutComments(source)
        // The service exit asks for any owner PIN; the app lock for its own, as before.
        assertTrue(code.contains("if (serviceExit) PinManager.hasPin() else PinManager.isEnabled()"))
        // Only the right PIN ends the visit, and the service exit unlocks nothing.
        assertEquals(1, SourceTextForTest.count(code, "ServiceVisitExit.endAfterPin()"))
        assertTrue(SourceTextForTest.body(source, "private fun onPinAccepted() {")
                .contains("if (serviceExit) ServiceVisitExit.endAfterPin() else PinSession.markUnlocked()"))
        val unlock = SourceTextForTest.body(source, "private fun attemptUnlock() {")
        val ok = unlock.indexOf("PinManager.VerifyResult.OK ->")
        val wrong = unlock.indexOf("PinManager.VerifyResult.WRONG ->")
        val accepted = unlock.indexOf("onPinAccepted()")
        assertTrue(ok in 1 until accepted && accepted < wrong)
        assertEquals(1, SourceTextForTest.count(unlock, "onPinAccepted()"))
        // A right PIN on the service exit says the visit is ending, not "Unlocked".
        assertTrue(unlock.substring(ok, wrong).contains(
                "if (serviceExit) R.string.pin_lock_service_exit_ending else R.string.pin_lock_title_unlocked"))
        // With no PIN left to check, the pad closes without ending (the combo again ends a visit without a PIN).
        val notEnabled = unlock.substring(unlock.indexOf("PinManager.VerifyResult.NOT_ENABLED ->"))
        assertTrue(notEnabled.contains("if (!serviceExit) PinSession.markUnlocked()"))
    }

    /** Presses [keys] (DOWN then UP) 300 ms apart; what the watcher answered for each event. */
    private fun pressAll(keys: IntArray): List<Boolean> {
        val answers = mutableListOf<Boolean>()
        for (key in keys) {
            answers += ServiceVisitExit.watch(key, true, 0)
            car.now += 50
            answers += ServiceVisitExit.watch(key, false, 0)
            car.now += 250
        }
        return answers
    }

    /** One press of [key]: its DOWN, two repeats and its UP, 100 ms apart; what the watcher answered for each. */
    private fun gesture(key: Int): List<Boolean> {
        val answers = mutableListOf<Boolean>()
        for (repeat in 0..2) {
            answers += ServiceVisitExit.watch(key, true, repeat)
            car.now += 100
        }
        answers += ServiceVisitExit.watch(key, false, 0)
        car.now += 300
        return answers
    }

    /** A held key with repeats, its release, and an unrelated key. */
    private fun events(): List<Boolean> {
        val answers = mutableListOf<Boolean>()
        answers += ServiceVisitExit.watch(24, true, 0)
        answers += ServiceVisitExit.watch(24, true, 1)
        answers += ServiceVisitExit.watch(24, true, 2)
        answers += ServiceVisitExit.watch(24, false, 0)
        answers += ServiceVisitExit.watch(4, true, 0)
        answers += ServiceVisitExit.watch(4, false, 0)
        car.now += 9_000
        return answers
    }

    private fun read(path: String): String = String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8)

    private companion object {
        val DEFAULT = intArrayOf(87, 87, 87, 88, 88, 88)
    }
}
