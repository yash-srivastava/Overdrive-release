package com.overdrive.app.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The density a Custom Layouts map app gets on the cluster display, and how the display gets its own back. */
class LayoutDensityTest {
    private val native320 = DensityReading(320, null)

    @Test fun automaticWithNothingHeldNeverTouchesTheDisplay() {
        assertEquals(LayoutDensityStep.Keep(null), layoutDensityStep(0, native320, null))
        assertEquals(LayoutDensityStep.Keep(null), layoutDensityStep(0, DensityReading(320, 240), null))
    }

    @Test fun aChosenDensityRemembersWhatTheDisplayHad() {
        assertEquals(LayoutDensityStep.Write(200, 200, HeldDensity(null, 200), during = HeldDensity(null, 200)),
            layoutDensityStep(200, native320, null))
        // An override that was there before (Projection's, or the owner's) is what comes back.
        assertEquals(LayoutDensityStep.Write(200, 200, HeldDensity(240, 200), during = HeldDensity(240, 200)),
            layoutDensityStep(200, DensityReading(320, 240), null))
    }

    @Test fun aDensityTheDisplayAlreadyHasIsNotOurs() {
        assertEquals(LayoutDensityStep.Keep(null), layoutDensityStep(320, native320, null))
        assertEquals(LayoutDensityStep.Keep(null), layoutDensityStep(240, DensityReading(320, 240), null))
    }

    @Test fun anotherChoiceKeepsTheFirstMemory() {
        val at200 = DensityReading(320, 200)
        assertEquals(LayoutDensityStep.Write(280, 280, HeldDensity(null, 280), during = HeldDensity(null, 200, 280)),
            layoutDensityStep(280, at200, HeldDensity(null, 200)))
        assertEquals(LayoutDensityStep.Write(280, 280, HeldDensity(240, 280), during = HeldDensity(240, 200, 280)),
            layoutDensityStep(280, at200, HeldDensity(240, 200)))
        assertEquals("the same choice again writes nothing", LayoutDensityStep.Keep(HeldDensity(null, 200)),
            layoutDensityStep(200, at200, HeldDensity(null, 200)))
    }

    @Test fun automaticGivesTheDisplayBackWhatItHad() {
        val at200 = DensityReading(320, 200)
        val reset = LayoutDensityStep.Write(0, 320, null, during = HeldDensity(null, 200, 320))
        val to240 = LayoutDensityStep.Write(240, 240, null, during = HeldDensity(240, 200, 240))
        assertEquals("no override before: a reset", reset, layoutDensityStep(0, at200, HeldDensity(null, 200)))
        assertEquals(to240, layoutDensityStep(0, at200, HeldDensity(240, 200)))
        // Choosing exactly what the display had is the same as automatic: nothing of ours stays on it.
        assertEquals(reset, layoutDensityStep(320, at200, HeldDensity(null, 200)))
        assertEquals(to240, layoutDensityStep(240, at200, HeldDensity(240, 200)))
    }

    @Test fun aValueSomeoneElseSetAfterUsStays() {
        val theirs = DensityReading(320, 260)
        assertEquals("automatic drops our record and leaves theirs", LayoutDensityStep.Keep(null),
            layoutDensityStep(0, theirs, HeldDensity(null, 200)))
        assertEquals("a new choice remembers theirs",
            LayoutDensityStep.Write(200, 200, HeldDensity(260, 200), during = HeldDensity(260, 200)),
            layoutDensityStep(200, theirs, HeldDensity(null, 180)))
    }

    @Test fun aChangeCutShortIsFinishedFromEitherSide() {
        // The record names both values while the display changes from 200 to 280: whichever it shows is ours.
        val cut = HeldDensity(null, 200, changingTo = 280)
        assertEquals(LayoutDensityStep.Write(280, 280, HeldDensity(null, 280), during = HeldDensity(null, 200, 280)),
            layoutDensityStep(280, DensityReading(320, 200), cut))
        assertEquals(LayoutDensityStep.Keep(HeldDensity(null, 280)), layoutDensityStep(280, DensityReading(320, 280), cut))
        assertEquals("what it shows now is what the next change starts from",
            LayoutDensityStep.Write(0, 320, null, during = HeldDensity(null, 280, 320)), layoutDensityStep(0, DensityReading(320, 280), cut))
        // Cut short on the way back: the display already shows its own density, so only the record goes.
        assertEquals(LayoutDensityStep.Keep(null), layoutDensityStep(0, native320, HeldDensity(null, 200, changingTo = 320)))
    }

    @Test fun theRecordFollowsItsDisplayToAnotherId() {
        val unique = "virtual:com.example.container,1000,fission_bg_1,0"
        assertTrue(sameClusterDisplay("fission_bg_1", unique, "boot-a", 3, "fission_bg_1", unique, "boot-b", 5))
        assertFalse("another display", sameClusterDisplay("fission_bg_1", unique, "boot-a", 3, "fission_bg_2", unique, "boot-a", 3))
        assertFalse(sameClusterDisplay("fission_bg_1", unique, "boot-a", 3, "fission_bg_1", "$unique,1", "boot-a", 3))
        // Without a stable identity only the same id in the same boot is the same display.
        assertTrue(sameClusterDisplay("fission_bg_1", "", "boot-a", 3, "fission_bg_1", "", "boot-a", 3))
        assertFalse(sameClusterDisplay("fission_bg_1", "", "boot-a", 3, "fission_bg_1", "", "boot-a", 5))
        assertFalse(sameClusterDisplay("fission_bg_1", "", "boot-a", 3, "fission_bg_1", "", "boot-b", 3))
        assertFalse(sameClusterDisplay("fission_bg_1", "", "", 3, "fission_bg_1", "", "", 3))
    }

    /** The recovery runs on a thread of its own, just when a layout starts: a hold and a restore must not cross. */
    @Test fun theRecoveryThreadTakesTheLockEveryOtherCallHas() {
        val calls = ClusterAppDensity::class.java.declaredMethods.filter { it.name in setOf("holdForLayout", "restoreForSession", "restoreForDisplay", "restoreForLayout", "recoverLayouts") && it.parameterCount > 0 || it.name == "recoverLayouts" }
        assertTrue(calls.any { java.lang.reflect.Modifier.isSynchronized(it.modifiers) })
        // @JvmStatic makes them static, so @Synchronized locks the class; a block on the object would let them through.
        for (m in calls.filter { java.lang.reflect.Modifier.isSynchronized(it.modifiers) }) assertTrue(m.name, java.lang.reflect.Modifier.isStatic(m.modifiers))
        val source = File("src/main/java/com/overdrive/app/launcher/ClusterAppDensity.kt").readText()
        assertFalse(source.contains("synchronized(this)"))
        assertTrue(source.contains("synchronized(ClusterAppDensity::class.java)"))
    }

    @Test fun onlyALayoutsOwnRecordsArePassedOver() {
        assertTrue(isLayoutDensityOwner(ClusterAppDensity.layoutOwner(42L)))
        for (other in listOf("", "layout:", "layout:x", "layout:-1", "layout:0", "legacy:42", "di5:42", "di5:42:resize:7")) {
            assertFalse(other, isLayoutDensityOwner(other))
        }
    }
}
