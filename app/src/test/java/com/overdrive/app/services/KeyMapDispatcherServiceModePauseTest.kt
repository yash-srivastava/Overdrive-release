package com.overdrive.app.services

import com.overdrive.app.config.SourceTextForTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Service Mode's keymap pause never splits a press: a DOWN passed on to the OEM while paused has its UP passed on too,
 * even when the pause lifts between the two (the snapshot refreshes off the key path), so the OEM's handler never keeps
 * a stuck DOWN. The dispatcher runs here on its in-memory snapshot, set as its refresh would set it.
 */
class KeyMapDispatcherServiceModePauseTest {

    /** No hidden visit: every key goes on to key mapping. */
    private class NoVisit : ServiceVisitExit.Car {
        override fun nowMs() = 0L
        override fun hidden() = false
        override fun hiddenInConfig() = false
        override fun exitKeys(): IntArray? = null
        override fun hasPin() = false
        override fun padOpen() = false
        override fun showPinPad() = false
        override fun end() = false
        override fun sayEndFailed() {}
        override fun submit(task: () -> Unit) {}
        override fun log(message: String, error: Throwable?) {}
    }

    @Before
    fun setUp() {
        ServiceVisitExit.carForTest(NoVisit())
        // No config refresh from the key path during the test: the snapshot is the test's.
        setField("lastRefreshKickMs", Long.MAX_VALUE)
        setField("lastReenableKickMs", Long.MAX_VALUE)
    }

    @After
    fun tearDown() {
        KeyMapDispatcher.teardown()
        setField("cache", null)
        setField("lastRefreshKickMs", 0L)
        setField("lastReenableKickMs", 0L)
        ServiceVisitExit.carForTest(null)
    }

    @Test
    fun pauseLiftingBetweenDownAndUpPassesTheUpOn() {
        // A single-press mapping on the key: unpaused, its DOWN and UP are both key mapping's (consumed).
        snapshot(paused = true)
        assertFalse("paused: the DOWN goes on to the OEM", KeyMapDispatcher.onKey(KEY, true, 0))
        // Service Mode ends before the key is released.
        snapshot(paused = false)
        assertFalse("its UP follows it, or the OEM keeps a stuck DOWN", KeyMapDispatcher.onKey(KEY, false, 0))
    }

    @Test
    fun aPressWhollyInsideThePauseLeavesNothingBehind() {
        snapshot(paused = true)
        assertFalse(KeyMapDispatcher.onKey(KEY, true, 0))
        assertFalse(KeyMapDispatcher.onKey(KEY, false, 0))
        // Unpaused, the next press is key mapping's again: its UP is consumed with its DOWN, nothing passes on.
        snapshot(paused = false)
        assertFalse("the remembered DOWN went with its UP", rememberedPassOn().contains(KEY))
        assertTrue("an owned key's UP is consumed again", KeyMapDispatcher.onKey(KEY, false, 0))
    }

    @Test
    fun teardownForgetsThePausedPresses() {
        snapshot(paused = true)
        assertFalse(KeyMapDispatcher.onKey(KEY, true, 0))
        KeyMapDispatcher.teardown()
        assertTrue(rememberedPassOn().isEmpty())
    }

    @Test
    fun theUpIsRoutedBeforeAnyOtherStep() {
        // Right after the pause branch: neither the capture box nor key mapping's own rules can take that UP.
        val onKey = SourceTextForTest.body(source(), "fun onKey(keyCode: Int, isDown: Boolean, repeatCount: Int): Boolean {")
        val paused = onKey.indexOf("if (current?.serviceModePaused == true) {")
        val remembered = onKey.indexOf("pausedPassOn.add(keyCode)", paused)
        val up = onKey.indexOf("pausedPassOn.remove(keyCode)", remembered)
        val capture = onKey.indexOf("WebViewFragment.captureArmed")
        assertTrue(onKey, paused > 0 && remembered > paused && up > remembered && capture > up)
    }

    private fun snapshot(paused: Boolean) {
        val binding = JSONObject().put("keycode", KEY).put("pressType", "single").put("enabled", true)
            .put("action", JSONObject().put("kind", "catalog").put("key", "lock"))
        val type = Class.forName("com.overdrive.app.services.KeyMapDispatcher\$Snapshot")
        val make = type.declaredConstructors.single()
        make.isAccessible = true
        setField("cache", make.newInstance(true, listOf(binding), 450L, paused))
    }

    @Suppress("UNCHECKED_CAST")
    private fun rememberedPassOn(): Set<Int> {
        val field = KeyMapDispatcher::class.java.getDeclaredField("pausedPassOn")
        field.isAccessible = true
        return (field.get(KeyMapDispatcher) as Set<Int>).toSet()
    }

    private fun setField(name: String, value: Any?) {
        val field = KeyMapDispatcher::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(KeyMapDispatcher, value)
    }

    private fun source(): String {
        val path = listOf("src/main/java", "app/src/main/java").map { Paths.get(it, FILE) }.first { Files.isRegularFile(it) }
        return String(Files.readAllBytes(path), StandardCharsets.UTF_8)
    }

    private companion object {
        const val KEY = 24
        const val FILE = "com/overdrive/app/services/KeyMapDispatcher.kt"
    }
}
