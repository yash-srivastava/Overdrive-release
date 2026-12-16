package com.overdrive.app.services

import com.overdrive.app.config.SourceTextForTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths

/**
 * The hidden visit's on-car exit combo: by default Next three times, then Previous three times, within 8 s. A press is
 * a key's DOWN; releases, auto-repeats and a press's firmware burst count for nothing.
 */
class ExitComboTest {

    @Test
    fun matchesDefaultWithinWindow() {
        val combo = ExitCombo()
        val at = longArrayOf(0, 1_600, 3_200, 4_800, 6_400, 8_000)
        // The sixth press is exactly 8 s after the first: still inside the window.
        for (i in 0 until 5) assertFalse(press(combo, DEFAULT[i], at[i]))
        assertTrue(press(combo, DEFAULT[5], at[5]))
    }

    @Test
    fun timeoutResets() {
        val combo = ExitCombo()
        val at = longArrayOf(0, 1_600, 3_200, 4_800, 6_400, 8_001)
        // 8001 ms from the first press to the last: too slow.
        for (i in DEFAULT.indices) assertFalse(press(combo, DEFAULT[i], at[i]))
        // Matching starts over: a whole combo after the slow one ends the visit.
        assertEquals(5, pressAll(combo, DEFAULT, from = 10_000))
    }

    @Test
    fun wrongKeyRestarts() {
        val combo = ExitCombo()
        // A wrong key anywhere breaks the run, even with the rest of the combo after it.
        assertEquals(-1, pressAll(combo, intArrayOf(87, 87, 87, 24, 88, 88, 88), from = 0))
        // The next run counts from its own first press.
        assertEquals(5, pressAll(combo, DEFAULT, from = 5_000))
        // An extra Next first still ends it: the last six presses are the combo.
        assertEquals(6, pressAll(combo, intArrayOf(87, 87, 87, 87, 88, 88, 88), from = 10_000))
    }

    @Test
    fun keyUpsIgnored() {
        val combo = ExitCombo()
        // Releases alone are never presses.
        for ((i, key) in DEFAULT.withIndex()) assertFalse(combo.feed(key, false, i * 300L))
        // Releases between the presses, of the same keys or others, neither count nor break the run.
        var t = 3_000L
        for ((i, key) in DEFAULT.withIndex()) {
            val matched = combo.feed(key, true, t)
            assertEquals(i == DEFAULT.size - 1, matched)
            assertFalse(combo.feed(key, false, t + 40))
            assertFalse(combo.feed(24, false, t + 80))
            t += 300
        }
    }

    @Test
    fun repeatCountIgnored() {
        val combo = ExitCombo()
        // Holding Next sends auto-repeats: one press, not three, so Previous three times is no match.
        assertFalse(combo.feed(87, true, 0, repeatCount = 0))
        assertFalse(combo.feed(87, true, 500, repeatCount = 1))
        assertFalse(combo.feed(87, true, 550, repeatCount = 2))
        assertFalse(combo.feed(87, false, 600))
        assertEquals(-1, pressAll(combo, intArrayOf(88, 88, 88), from = 900))
        // Counted once, a held Next still begins a combo: two more Nexts and three Previous end it.
        val again = ExitCombo()
        assertFalse(again.feed(87, true, 0, repeatCount = 0))
        assertFalse(again.feed(87, true, 500, repeatCount = 1))
        assertFalse(again.feed(87, false, 600))
        assertEquals(4, pressAll(again, intArrayOf(87, 87, 88, 88, 88), from = 900))
    }

    @Test
    fun customCombo() {
        val combo = ExitCombo(intArrayOf(24, 25, 24))
        assertEquals(-1, pressAll(combo, DEFAULT, from = 0))
        assertEquals(2, pressAll(combo, intArrayOf(24, 25, 24), from = 3_000))
    }

    @Test
    fun aBurstOfDownsIsOnePress() {
        val combo = ExitCombo()
        // A wheel key's burst: DOWNs back to back before the UP, here spread wider than the 90 ms window.
        assertFalse(combo.feed(87, true, 0))
        assertFalse(combo.feed(87, true, 120))
        assertFalse(combo.feed(87, true, 240))
        assertFalse(combo.feed(87, false, 300))
        assertEquals(-1, pressAll(combo, intArrayOf(88, 88, 88), from = 600))
    }

    @Test
    fun aKeyStillDownPastTheWindowLostItsUp() {
        // Within the window a DOWN of a key with no UP yet is the same press: Next twice is no match.
        val twice = ExitCombo(intArrayOf(87, 87))
        assertFalse(twice.feed(87, true, 0))
        assertFalse(twice.feed(87, true, 8_000))
        // More than the window after it, that UP was lost: the DOWN is a press of its own.
        val nextThenPrevious = ExitCombo(intArrayOf(87, 88))
        assertFalse(nextThenPrevious.feed(87, true, 0))
        assertFalse(nextThenPrevious.feed(87, true, 8_001))
        assertTrue(nextThenPrevious.feed(88, true, 8_300))
    }

    @Test
    fun aQuickRepressInsideTheBurstWindowIsOnePress() {
        val combo = ExitCombo()
        // A burst of DOWN/UP pairs inside 90 ms of the press's first DOWN.
        for (t in longArrayOf(0, 40, 80)) {
            assertFalse(combo.feed(87, true, t))
            assertFalse(combo.feed(87, false, t + 20))
        }
        assertEquals(-1, pressAll(combo, intArrayOf(88, 88, 88), from = 400))
    }

    @Test
    fun aMatchNeedsFreshPressesForTheNext() {
        val combo = ExitCombo()
        assertEquals(5, pressAll(combo, DEFAULT, from = 0))
        // One more Previous does not end it again…
        assertFalse(press(combo, 88, 2_000))
        // …a whole combo does.
        assertEquals(5, pressAll(combo, DEFAULT, from = 3_000))
    }

    @Test
    fun newKeysKeepTheRecentPresses() {
        val combo = ExitCombo()
        assertFalse(press(combo, 24, 0))
        assertFalse(press(combo, 25, 300))
        // The preset changed while the owner was pressing: the presses so far still count.
        combo.setKeys(intArrayOf(24, 25, 24))
        assertTrue(press(combo, 24, 600))
    }

    @Test
    fun keysFromPresetFollowTheServersRules() {
        assertArrayEquals(intArrayOf(24, 25, 24),
                ExitCombo.keysFrom(JSONObject().put("exitKeys", JSONArray(listOf(24, 25, 24)))))
        assertArrayEquals(IntArray(16) { 1000 },
                ExitCombo.keysFrom(JSONObject().put("exitKeys", JSONArray(List(16) { 1000 }))))
        // Never chosen, or not one the server would take: the default.
        assertArrayEquals(DEFAULT, ExitCombo.keysFrom(null))
        assertArrayEquals(DEFAULT, ExitCombo.keysFrom(JSONObject()))
        for (bad in listOf(JSONArray(listOf(24, 25)), JSONArray(List(17) { 24 }), JSONArray(listOf(24, 25, 0)),
                JSONArray(listOf(24, 25, 1001)), JSONArray(listOf(24, 25, "24")), JSONArray(listOf(24, 25, 24.5)))) {
            assertArrayEquals(bad.toString(), DEFAULT, ExitCombo.keysFrom(JSONObject().put("exitKeys", bad)))
        }
        assertArrayEquals(DEFAULT, ExitCombo.keysFrom(JSONObject().put("exitKeys", "87,88")))
        // The default is Next three times, then Previous three times.
        assertArrayEquals(intArrayOf(87, 87, 87, 88, 88, 88), ExitCombo.DEFAULT_KEYS)
        assertEquals(8_000L, ExitCombo.WINDOW_MS)
    }

    @Test
    fun keymapPassesKeysDuringVisit() {
        val source = read("src/main/java/com/overdrive/app/services/KeyMapDispatcher.kt")
        val onKey = SourceTextForTest.body(source, "fun onKey(keyCode: Int, isDown: Boolean, repeatCount: Int): Boolean {")
        // The visit's combo branch is the first step and returns false: the key is never consumed.
        val branch = "if (ServiceVisitExit.watch(keyCode, isDown, repeatCount)) return false"
        val at = onKey.indexOf(branch)
        assertTrue("missing: $branch", at > 0)
        assertEquals(1, SourceTextForTest.count(onKey, "ServiceVisitExit."))
        assertTrue(onKey.substring(onKey.indexOf('{') + 1, at).isBlank())
        // Before the keymap's pause check and before the capture box, which consumes keys.
        assertTrue(at < onKey.indexOf("serviceModePaused"))
        assertTrue(at < onKey.indexOf("captureArmed"))
        // The a11y connect also primes the watcher, so a visit already on is known before the first key.
        val warmUp = SourceTextForTest.body(source, "fun warmUp() {")
        assertTrue(warmUp.contains("ServiceVisitExit.warmUp()"))
        // Its teardown ends the presses under way, as it does key mapping's.
        assertTrue(SourceTextForTest.body(source, "fun teardown() {").contains("ServiceVisitExit.teardown()"))
        // A press's burst is the one key mapping coalesces.
        assertTrue(source.contains("internal const val BURST_COALESCE_MS = 90L"))
    }

    private fun press(combo: ExitCombo, key: Int, at: Long): Boolean {
        val matched = combo.feed(key, true, at)
        assertFalse(combo.feed(key, false, at + 50))
        return matched
    }

    /** Presses [keys] 300 ms apart from [from]; the index of the press that matched, -1 when none did. */
    private fun pressAll(combo: ExitCombo, keys: IntArray, from: Long): Int {
        var matchedAt = -1
        for ((i, key) in keys.withIndex()) {
            if (press(combo, key, from + i * 300L)) {
                assertEquals("matched twice", -1, matchedAt)
                matchedAt = i
            }
        }
        return matchedAt
    }

    private fun read(path: String): String = String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8)

    private companion object {
        val DEFAULT = intArrayOf(87, 87, 87, 88, 88, 88)
    }
}
