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
        /** What this process knows now (the key path's read). */
        var hidden = false
        /** What a config read says; null: the same as [hidden]. */
        var inConfig: Boolean? = null
        /** The preset's combo; null: unreadable. */
        var keys: IntArray? = null
        var pin = false
        var padOpens = true
        var configReads = 0
        val actions = mutableListOf<String>()

        override fun nowMs() = now
        override fun hidden() = hidden
        override fun hiddenInConfig(): Boolean {
            configReads++
            return inConfig ?: hidden
        }
        override fun exitKeys() = keys
        override fun hasPin() = pin
        override fun showPinPad(): Boolean {
            actions += "pad"
            return padOpens
        }
        override fun end(): Boolean {
            actions += "end"
            return true
        }
        override fun submit(task: () -> Unit) = task()
        override fun log(message: String) {}
    }

    private val car = FakeCar()

    @Before
    fun setUp() {
        ServiceVisitExit.carForTest(car)
    }

    @After
    fun tearDown() {
        ServiceVisitExit.carForTest(null)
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
        // The pad ends the visit only once the owner PIN was right.
        ServiceVisitExit.endAfterPin()
        assertEquals(listOf("pad", "end"), car.actions)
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
        // The visit ended (from the phone, or its end date) since this process last heard.
        car.inConfig = false
        pressAll(DEFAULT)
        assertTrue(car.actions.isEmpty())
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
    fun withoutAVisitTheConfigIsReadRarely() {
        // A key every second for a minute: one read at the first key, then one per 30 s.
        repeat(61) {
            ServiceVisitExit.watch(87, true, 0)
            ServiceVisitExit.watch(87, false, 0)
            car.now += 1_000
        }
        assertEquals(3, car.configReads)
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
