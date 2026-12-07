package com.overdrive.app.navmap.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The map's size-class decisions for the windows it really gets (dp at the head unit's 240 dpi): the full DiLink
 * screen with BYD's status bar and OverDrive's bar, and the OverDrive Launcher's panes as its presets lay them out
 * on 1920×1080 (Glass Drive frame 40/118/40/116, 20 px gutters; Clear 16/16/16/120, 24 px gutters).
 */
class MapSizingTest {

    private fun cls(w: Float, h: Float) = MapSizeClass.of(w, h)

    @Test
    fun fullHeadUnitScreensAreExpanded() {
        assertEquals(MapSizeClass.EXPANDED, cls(1280f, 720f))
        // BYD's status bar (24 dp) and OverDrive's bar (~99 dp) up
        assertEquals(MapSizeClass.EXPANDED, cls(1280f, 595f))
        // a DiLink 5 head unit at 320 dpi: 1920×1080 px is 960×540 dp, a medium window
        assertEquals(MapSizeClass.MEDIUM, cls(960f, 540f))
    }

    @Test
    fun launcherPanesAreMediumOrCompact() {
        assertEquals("Studio 1038×846 px", MapSizeClass.MEDIUM, cls(692f, 564f))
        assertEquals("Minimal 1375×846 px", MapSizeClass.MEDIUM, cls(917f, 564f))
        assertEquals("Media 1065×846 px", MapSizeClass.MEDIUM, cls(710f, 564f))
        assertEquals("Dashboard 910×846 px", MapSizeClass.MEDIUM, cls(607f, 564f))
        assertEquals("Clear 1048×784 px", MapSizeClass.MEDIUM, cls(699f, 523f))
        assertEquals("Clear map 995×944 px", MapSizeClass.MEDIUM, cls(663f, 629f))
        assertEquals("Clear cards 1410×840 px", MapSizeClass.MEDIUM, cls(940f, 560f))
        assertEquals("a full-width 12×6 pane", MapSizeClass.MEDIUM, cls(1227f, 564f))
        assertEquals("split screen half", MapSizeClass.MEDIUM, cls(610f, 564f))
        assertEquals("Focus 755×557 px", MapSizeClass.COMPACT, cls(503f, 371f))
        assertEquals("the smallest pane, 3×2", MapSizeClass.COMPACT, cls(297f, 179f))
        assertEquals("a wide 4-row pane", MapSizeClass.COMPACT, cls(1227f, 371f))
        assertEquals("a tall 3-column pane", MapSizeClass.COMPACT, cls(297f, 564f))
    }

    @Test
    fun thresholdsAreInclusiveAndAnUnmeasuredWindowIsExpanded() {
        assertEquals(MapSizeClass.EXPANDED, cls(MapSizeClass.EXPANDED_MIN_W, MapSizeClass.EXPANDED_MIN_H))
        assertEquals(MapSizeClass.MEDIUM, cls(MapSizeClass.EXPANDED_MIN_W - 1f, MapSizeClass.EXPANDED_MIN_H))
        assertEquals(MapSizeClass.MEDIUM, cls(MapSizeClass.MEDIUM_MIN_W, MapSizeClass.MEDIUM_MIN_H))
        assertEquals(MapSizeClass.COMPACT, cls(MapSizeClass.MEDIUM_MIN_W, MapSizeClass.MEDIUM_MIN_H - 1f))
        assertEquals(MapSizeClass.EXPANDED, cls(0f, 0f))
        assertEquals(MapSizeClass.EXPANDED, cls(Float.NaN, 500f))
    }

    @Test
    fun everyClassKeepsTheHierarchyAndALegibilityFloor() {
        for (c in MapSizeClass.entries) {
            val m = HudMetrics.of(c)
            assertSame(c, m.sizeClass)
            // manoeuvre arrow > distance > street ≥ arrival time
            assertTrue("$c arrow over distance", m.glyph > m.distSp)
            assertTrue("$c distance over street", m.distSp > m.streetSp)
            assertTrue("$c street at least the ETA", m.streetSp >= m.etaSp)
            assertTrue("$c ETA over the remaining line", m.etaSp > m.remainSp)
            // a pane is at the same distance as the full map: glanceable sizes never drop below these
            assertTrue("$c distance", m.distSp >= 30f)
            assertTrue("$c street", m.streetSp >= 20f)
            assertTrue("$c ETA", m.etaSp >= 20f)
            assertTrue("$c remaining", m.remainSp >= 15f)
            if (m.verbSp > 0f) assertTrue("$c verb", m.verbSp >= 15f)
            if (m.towardsSp > 0f) assertTrue("$c towards", m.towardsSp >= 14f)
            assertTrue("$c lane arrows", m.laneGlyph >= 24f)
        }
    }

    @Test
    fun classesStepDownAndTheMockIsMuchLarger() {
        val e = HudMetrics.EXPANDED; val m = HudMetrics.MEDIUM; val c = HudMetrics.COMPACT
        assertTrue(e.cardW > m.cardW && m.cardW > c.cardW)
        assertTrue(e.distSp > m.distSp && m.distSp > c.distSp)
        assertTrue(e.barH > m.barH && m.barH > c.barH)
        // the full screen's card is about a quarter of its width, not the mock's 35 %
        assertTrue(e.cardW / 1280f <= 0.28f)
        assertTrue(HudMetrics.CLUSTER.cardW / 1280f > 0.35f)
    }

    @Test
    fun spacingIsOnTheFourDpGrid() {
        for (c in MapSizeClass.entries) {
            val m = HudMetrics.of(c)
            for ((name, v) in listOf(
                "margin" to m.margin, "gap" to m.gap, "card pad x" to m.cardPadX, "card pad y" to m.cardPadY,
                "glyph gap" to m.glyphGap, "tray gap" to m.trayGap, "key gap" to m.keyGap,
                "card" to m.cardW, "glyph" to m.glyph, "tray" to m.trayH, "bar" to m.barH, "key" to m.keySize,
                "orb" to m.orbSize, "pill" to m.pillH, "Then tab" to m.thenH - m.thenTuck,
            )) assertEquals("$c $name", 0f, v % 4f, 0.001f)
        }
        // the full screen and medium panes keep 8 dp steps at their edges
        assertEquals(0f, HudMetrics.EXPANDED.margin % 8f, 0f)
        assertEquals(0f, HudMetrics.MEDIUM.margin % 8f, 0f)
    }

    @Test
    fun smallGlassStillTakesFortyEightDpTouches() {
        for (c in MapSizeClass.entries) {
            val m = HudMetrics.of(c)
            for ((name, v) in listOf("key" to m.keySize, "orb" to m.orbSize, "pill" to m.pillH)) {
                assertTrue("$c $name glass", v >= 40f)
                assertEquals("$c $name touch", HudMetrics.MIN_TOUCH, v + 2f * MapGeometry.touchSlop(v), 0.001f)
            }
            assertTrue("$c floating buttons", MapChromeMetrics.of(c).buttonSize >= HudMetrics.MIN_TOUCH)
        }
        assertEquals(0f, MapGeometry.touchSlop(66f), 0f)
    }

    @Test
    fun theCardFitsItsWindow() {
        assertEquals(352f, MapGeometry.cardWidth(HudMetrics.EXPANDED, 1280f), 0f)
        assertEquals(312f, MapGeometry.cardWidth(HudMetrics.MEDIUM, 692f), 0f)
        assertEquals(280f, MapGeometry.cardWidth(HudMetrics.COMPACT, 503f), 0f)
        assertEquals(273f, MapGeometry.cardWidth(HudMetrics.COMPACT, 297f), 0f)
        assertEquals(MapGeometry.CARD_MIN_W, MapGeometry.cardWidth(HudMetrics.COMPACT, 120f), 0f)
    }

    @Test
    fun shortWindowsDropTheLanesBeforeTheMapDisappears() {
        assertTrue(MapGeometry.lanesFit(HudMetrics.EXPANDED, 595f))
        assertTrue(MapGeometry.lanesFit(HudMetrics.MEDIUM, 547f))
        assertTrue(MapGeometry.lanesFit(HudMetrics.COMPACT, 360f))
        assertFalse(MapGeometry.lanesFit(HudMetrics.COMPACT, 179f))
        assertTrue(MapGeometry.thenFits(HudMetrics.COMPACT, 360f, true))
        assertFalse(MapGeometry.thenFits(HudMetrics.COMPACT, 150f, false))
    }

    @Test
    fun theBottomRowNeverCoversTheMapCredit() {
        val m = HudMetrics.MEDIUM
        // a 692 dp pane with the ~285 dp credit plate in the bottom-right corner
        val clear = MapGeometry.bottomInset(m, 692f, 380f, 285f, 17f, 8f, 4f)
        assertEquals(m.margin, clear, 0f)
        val over = MapGeometry.bottomInset(m, 692f, 560f, 285f, 17f, 8f, 4f)
        assertEquals(4f + 17f + MapGeometry.PLATE_GAP, over, 0.001f)
        assertEquals(m.margin, MapGeometry.bottomInset(m, 692f, 560f, 0f, 0f, 8f, 4f), 0f)
        // a margin larger than the plate already clears it
        assertEquals(24f, MapGeometry.bottomInset(HudMetrics.EXPANDED, 1280f, 1260f, 285f, 10f, 8f, 4f), 0f)
    }

    @Test
    fun theTripBarIsAsWideAsItsContentWithinItsBand() {
        assertEquals(420f, MapGeometry.barWidth(420f, 600f), 0f)
        assertEquals(380f, MapGeometry.barWidth(420f, 380f), 0f)
        assertEquals(MapGeometry.BAR_MAX_W, MapGeometry.barWidth(900f, 1200f), 0f)
        assertEquals(0f, MapGeometry.barWidth(420f, -10f), 0f)
    }

    @Test
    fun barOverlapCountsOnlyWhatReachesOverTheView() {
        // Android 10 with OverDrive's bar: the decor already ends above the bar, the inset still says 148 px
        assertEquals(0, MapGeometry.barOverlap(928, 1080, 148))
        // edge to edge over a 104 px navigation bar
        assertEquals(104, MapGeometry.barOverlap(1080, 1080, 104))
        assertEquals(32, MapGeometry.barOverlap(1008, 1080, 104))
        // the status bar at the top: the view starts at 0, the bar is 36 px deep
        assertEquals(36, MapGeometry.barOverlap(0, 0, 36))
        assertEquals(0, MapGeometry.barOverlap(-40, 0, 36))
        // a pane's display has no bars
        assertEquals(0, MapGeometry.barOverlap(820, 820, 0))
    }

    @Test
    fun floatingControlsFollowTheClass() {
        val e = MapChromeMetrics.EXPANDED; val m = MapChromeMetrics.MEDIUM; val c = MapChromeMetrics.COMPACT
        assertTrue(e.sheetSide && m.sheetSide && !c.sheetSide)
        assertTrue(e.showZoom && m.showZoom && !c.showZoom)
        assertTrue(e.searchMaxW >= m.searchMaxW)
        // the route options leave most of a medium pane's map beside them
        assertTrue(m.sheetW / 692f < 0.55f)
        for (k in MapSizeClass.entries) {
            val chrome = MapChromeMetrics.of(k)
            assertSame(k, chrome.sizeClass)
            assertEquals(HudMetrics.of(k).margin, chrome.margin, 0f)
        }
    }

    @Test
    fun theClusterProjectionKeepsTheMockGeometry() {
        val m = HudMetrics.CLUSTER
        assertEquals(null, m.sizeClass)
        assertEquals(452f, m.cardW, 0f)
        assertEquals(108f, m.rowH, 0f)
        // the tallest card it fits into its band, as before: 18 + 108 + 10 + 41.6 + 6 + 25.2 + 16 + 70 + 18
        assertEquals(312.8f, m.cardMaxH, 0.01f)
        assertEquals(58f, m.thenH - m.thenTuck, 0f)
        assertNotNull(HudMetrics.of(MapSizeClass.COMPACT))
    }

    @Test
    fun compactPutsTheStreetBesideTheArrow() {
        val c = HudMetrics.COMPACT
        assertTrue(c.streetInline)
        assertEquals(0f, c.verbSp, 0f)
        assertEquals(0f, c.towardsSp, 0f)
        assertEquals(0f, c.speedSize, 0f)
        assertTrue(c.rowH >= c.distLh + c.streetLh)
        assertFalse(HudMetrics.MEDIUM.streetInline)
        assertEquals(2, HudMetrics.EXPANDED.streetLines)
    }
}
