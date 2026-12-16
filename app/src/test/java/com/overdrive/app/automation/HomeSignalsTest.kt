package com.overdrive.app.automation

import com.overdrive.app.automation.condition.BydEvent
import com.overdrive.app.automation.condition.EventData
import com.overdrive.app.automation.value.StringValue
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

/**
 * The Home's Car value tiles read automation signals as the automations would, and only while they show: a shown key
 * counts as referenced (its self-gated publisher runs), it stores with no rule enabled (store, never fire), and a tile
 * shows only what was published while it showed. Nothing changes for a key the Home doesn't show.
 */
class HomeSignalsTest {
    companion object {
        @BeforeClass
        @JvmStatic
        fun harness() {
            System.setProperty("overdrive.automation.home",
                java.nio.file.Files.createTempDirectory("overdrive-home-signals").toString())
            val cfg = com.overdrive.app.logging.DaemonLogger.Config()
            cfg.enableConsoleLog = false
            cfg.enableFileLog = false
            cfg.enableStdoutLog = true
            com.overdrive.app.logging.DaemonLogger.configure(cfg)
        }
    }

    // probe keys no test or poller in this JVM publishes otherwise
    private val shown = EventData("doorState", mapOf("area" to "fuelCap"))
    private val other = EventData("sunshadeState")

    @Before
    fun clean() = HomeSignals.resetForTest()

    @After
    fun after() = HomeSignals.resetForTest()

    @Test
    fun aShownKeyIsReferencedAndOnlyItsPublishersCount() {
        assertFalse(Automations.isEventReferenced(shown))
        HomeSignals.set(setOf(shown))
        assertTrue(Automations.isEventReferenced(shown))
        assertFalse(Automations.isEventReferenced(other))
        // what the rules alone want (a poller's pace) leaves the Home out
        assertFalse(Automations.rulesOnly { Automations.isEventReferenced(shown) })
        assertTrue(Automations.publishWanted())
        HomeSignals.set(emptySet())
        assertFalse(Automations.isEventReferenced(shown))
    }

    @Test
    fun aShownKeyStoresWithNoRuleAndIsShownOnceItSpeaks() {
        HomeSignals.set(setOf(shown))
        // known before it showed? not trusted: nothing until its publisher speaks while it shows
        assertNull(HomeSignals.read(shown))
        val v0 = HomeSignals.version()
        Automations.update(shown, "open")
        assertTrue(HomeSignals.version() > v0)
        assertEquals("open", (HomeSignals.read(shown) as StringValue).value)
        // an unshown key stays out of the map while nothing is enabled
        Automations.update(other, "open")
        assertNull(Automations.getStateValue(other))
        assertNull(HomeSignals.read(other))
    }

    @Test
    fun aKeyThatStopsShowingIsNoLongerTrusted() {
        HomeSignals.set(setOf(shown))
        Automations.update(shown, "closed")
        assertEquals("closed", (HomeSignals.read(shown) as StringValue).value)
        HomeSignals.set(emptySet())
        assertNull(HomeSignals.read(shown))
        // shown again: waits for its next word, whatever the map still holds
        HomeSignals.set(setOf(shown))
        assertNull(HomeSignals.read(shown))
        Automations.update(shown, "closed")
        assertEquals("closed", (HomeSignals.read(shown) as StringValue).value)
    }

    @Test
    fun relayedSignalsShowAtOnce() {
        // the call state is relayed and stored whatever reads it (forceStore): the map is always its latest word. (A
        // probe of its type: the seed test owns the plain call state's first value in this JVM.)
        val relayed = EventData(BydEvent.CALL_STATE.type, mapOf("probe" to "home"))
        Automations.update(relayed, "ringing", true)
        HomeSignals.set(setOf(relayed))
        assertEquals("ringing", (HomeSignals.read(relayed) as StringValue).value)
    }

    @Test
    fun theSetReportsWhatIsNewAndSeedsOnlyThat() {
        val seeded = ArrayList<Set<EventData>>()
        HomeSignals.setSeeder { seeded.add(it) }
        assertEquals(setOf(shown), HomeSignals.set(setOf(shown)))
        assertEquals(emptySet<EventData>(), HomeSignals.set(setOf(shown)))
        assertEquals(setOf(other), HomeSignals.set(setOf(shown, other)))
        assertEquals(listOf(setOf(shown), setOf(other)), seeded)
    }

    @Test
    fun aPollerTheHomeAloneWantsRunsAtItsHomePace() {
        HomeSignals.set(setOf(BydEvent.LIGHTS_DRL))
        assertTrue(com.overdrive.app.automation.condition.ClimateEventPace.scheduled())
        assertEquals(1_000L, com.overdrive.app.automation.condition.ClimateEventPace.period())
        HomeSignals.set(emptySet())
        assertFalse(com.overdrive.app.automation.condition.ClimateEventPace.scheduled())
    }
}
