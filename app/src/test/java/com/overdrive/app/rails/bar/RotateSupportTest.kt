package com.overdrive.app.rails.bar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * "On a car without a rotating screen, every tap fails with a toast": core remembers, per head unit, that its screen
 * doesn't turn (a failed setter, or no route), so the bar draws the key off; the mark is forgotten after a day or with
 * another core version, and a turn that works clears it.
 */
class RotateSupportTest {
    @get:Rule
    val dir = TemporaryFolder()

    private var now = 1_700_000_000_000L
    private val day = RotateSupport.FORGET_MS

    private fun support(file: File = File(dir.root, "bar/rotate.json"), version: Int = 691) =
        RotateSupport(file, version) { now }

    @Test
    fun aFailedSetterOrNoRouteMarksItAndATurnClearsIt() {
        assertEquals(RotateSupport.MARK, RotateSupport.effect("failed"))
        assertEquals(RotateSupport.MARK, RotateSupport.effect("not_supported"))
        assertEquals(RotateSupport.CLEAR, RotateSupport.effect("success"))
        // A safety gate, a cloud refusal or anything unknown says nothing about the screen.
        for (o in listOf("blocked_driving", "rate_limited", "auth_required", "unknown", "", null)) {
            assertEquals(o.toString(), RotateSupport.KEEP, RotateSupport.effect(o))
        }
        val s = support()
        assertFalse(s.unsupported())
        s.record("failed", "settingDevice unavailable")
        assertTrue(s.unsupported())
        assertEquals("failed: settingDevice unavailable", s.why())
        s.record("blocked_driving", null)
        assertTrue(s.unsupported())
        s.record("success", null)
        assertFalse(s.unsupported())
        assertNull(s.why())
    }

    @Test
    fun theMarkOutlivesARestartOfCore() {
        val file = File(dir.root, "bar/rotate.json")
        support(file).record("not_supported", "no SDK path")
        assertTrue(file.isFile)
        val restarted = support(file)
        assertTrue(restarted.unsupported())
        assertEquals("not_supported: no SDK path", restarted.why())
        restarted.clear()
        assertFalse(file.exists())
        assertFalse(support(file).unsupported())
    }

    @Test
    fun itIsForgottenAfterADayOrWithAnotherCore() {
        assertTrue(RotateSupport.counts(now, 691, now, 691))
        assertTrue(RotateSupport.counts(now, 691, now + day - 1, 691))
        assertFalse(RotateSupport.counts(now, 691, now + day, 691))
        // A core update (or a downgrade) tries again at once.
        assertFalse(RotateSupport.counts(now, 691, now, 692))
        assertFalse(RotateSupport.counts(now, 692, now, 691))
        // A clock that went back (a head unit before its first fix) doesn't keep it for days.
        assertFalse(RotateSupport.counts(now, 691, now - 1, 691))
        assertFalse(RotateSupport.counts(0L, 691, now, 691))

        val file = File(dir.root, "bar/rotate.json")
        val s = support(file)
        s.record("failed", null)
        assertEquals(day, s.msUntilForgotten())
        now += day - 1
        assertTrue(s.unsupported())
        now += 1
        assertFalse(s.unsupported())
        assertFalse("forgotten for good: the file goes too", file.exists())
        assertEquals(0L, s.msUntilForgotten())

        support(file, version = 691).record("failed", null)
        assertFalse("a new core version starts over", support(file, version = 700).unsupported())
    }

    @Test
    fun everyChangeIsHeard() {
        val s = support()
        var heard = 0
        s.addListener { heard++ }
        s.record("failed", null)
        assertEquals(1, heard)
        s.record("blocked_driving", null)
        assertEquals("nothing changed", 1, heard)
        s.record("success", null)
        assertEquals(2, heard)
        s.clear()
        assertEquals("already clear", 2, heard)
        s.record("not_supported", null)
        now += day
        assertFalse(s.unsupported())
        assertEquals("forgetting is a change too", 4, heard)
    }

    @Test
    fun aMarkCoreCouldNotWriteStillCountsForItsLife() {
        val blocked = File(dir.root, "file-not-dir")
        blocked.writeText("x")
        val s = support(File(blocked, "rotate.json"))
        s.record("failed", null)
        assertTrue(s.unsupported())
    }
}
