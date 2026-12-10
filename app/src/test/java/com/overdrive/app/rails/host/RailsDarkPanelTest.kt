package com.overdrive.app.rails.host

import com.overdrive.app.logging.DaemonLogger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths

/**
 * The rails back off while ACC is off and the panel is dark (issue #2112): the feed samples every 2 s and the reader
 * and widgets read less often. An unknown ACC or panel state counts as "on", and they go live again at once.
 */
class RailsDarkPanelTest {
    private var config: DaemonLogger.Config? = null

    @Before
    fun quiet() {
        config = DaemonLogger.getConfig()
        DaemonLogger.configure(DaemonLogger.Config.defaults().withConsoleLog(false).withFileLog(false))
    }

    @After
    fun restore() {
        config?.let { DaemonLogger.configure(it) }
    }

    @Test
    fun darkOnlyWithAccKnownOffAndThePanelReadOff() {
        assertTrue(RailsHost.darkNext(false, true, true, true))
        // ACC on, or not known yet
        assertFalse(RailsHost.darkNext(true, false, false, false))
        assertFalse(RailsHost.darkNext(true, false, true, true))
        // the panel lit, or its state unknown (isPanelOff reads false)
        assertFalse(RailsHost.darkNext(true, true, true, false))
        // between probes the last answer holds
        assertTrue(RailsHost.darkNext(true, true, false, false))
        assertFalse(RailsHost.darkNext(false, true, false, true))
    }

    @Test
    fun theDarkTickWinsOverTheFastWindow() {
        assertEquals(RailsHost.DARK_TICK_MS, RailsHost.feedPeriod(true, true, 0L))
        assertEquals(RailsHost.DARK_TICK_MS, RailsHost.feedPeriod(true, false, 0L))
        // lit cadence unchanged
        assertEquals(RailsHost.feedPeriod(false, false, 0L), RailsHost.feedPeriod(false, true, 60_000L))
        assertTrue(RailsHost.feedPeriod(false, false, 0L) < RailsHost.feedPeriod(false, false, 60_000L))
        assertTrue(RailsHost.feedPeriod(false, false, 60_000L) < RailsHost.DARK_TICK_MS)
    }

    @Test
    fun theGateFailsOpenAndGoesLiveAtOnce() {
        val host = read("RailsHost.java")
        // the inputs: ACC known off, and the panel read off (unknown reads lit); ACC on also ends the dark tick
        assertTrue(host.contains("boolean accOff = com.overdrive.app.monitor.AccMonitor.isAccStateAuthoritative() " +
            "&& !com.overdrive.app.monitor.AccMonitor.isAccOn();"))
        assertTrue(host.contains("probe && com.overdrive.app.power.StealthPanel.isPanelOff(context.get())"))
        assertTrue(host.contains("feedPeriod(dark && !com.overdrive.app.monitor.AccMonitor.isAccOn(), trafficTicking,"))
        // back to live: the reader reads everything, then the feed ticks at once in the fast window
        assertTrue(host.contains("source.restart(); // this pass reads every field return true;"))
        assertTrue(host.contains("if (woke) feed.sendEmptyMessage(MSG_WAKE);"))
        assertTrue(host.contains("case MSG_WAKE: wake(); break;"))
        assertTrue(host.contains("nextTickAt = now; lastChangeAt = now; feed.removeMessages(MSG_TICK); " +
            "feed.sendMessage(feed.obtainMessage(MSG_TICK));"))

        val widgets = read("../widgets/WidgetsHost.java")
        assertTrue(widgets.contains("if (!dark || due(now, darkReadAt, DARK_MS))"))
        assertTrue(widgets.contains("readAll(wasDark && !dark);"))

        val source = read("DaemonVehicleSource.java")
        assertTrue(source.contains("boolean dark = !acc && RailsHost.dark();"))
        assertTrue(source.contains("acc ? TURN_MS : dark ? DARK_READ_MS : SPEED_PARKED_MS"))
        assertTrue(source.contains("boosted ? BODY_BOOST_MS : dark ? DARK_READ_MS : BODY_MS"))
    }

    /** A source file next to RailsHost, whitespace collapsed so line wraps do not matter. */
    private fun read(name: String): String {
        val rel = Paths.get("src/main/java/com/overdrive/app/rails/host").resolve(name).normalize()
        val here = Paths.get("").toAbsolutePath()
        val p = listOf(here.resolve(rel), here.resolve("app").resolve(rel)).first { Files.isRegularFile(it) }
        return String(Files.readAllBytes(p), Charsets.UTF_8).replace(Regex("\\s+"), " ")
    }
}
