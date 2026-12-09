package com.overdrive.app.navmap.ui

import kotlin.math.max
import kotlin.math.min

/**
 * The map's size class, from the area its HUD and floating controls get: the window inside the system bars (BYD's
 * status bar, OverDrive's bar), in dp. A full head-unit screen is EXPANDED; an OverDrive Launcher pane or a Custom
 * Layouts slot is MEDIUM or COMPACT. A pane sits on the same screen at the same distance as the full map, so text keeps
 * a legibility floor in every class: the classes change how much the HUD shows and how tight it packs, not how small
 * its text gets.
 */
enum class MapSizeClass {
    COMPACT, MEDIUM, EXPANDED;

    companion object {
        /** A full screen: 1280 dp wide, at least ~595 dp tall with BYD's status bar and OverDrive's bar up. */
        const val EXPANDED_MIN_W = 960f
        const val EXPANDED_MIN_H = 580f
        /** Pane sizes the launcher's presets make: Studio 692×564, Minimal 917×564, Clear 699×523, a split half 610×564. */
        const val MEDIUM_MIN_W = 600f
        const val MEDIUM_MIN_H = 400f

        @JvmStatic
        fun of(widthDp: Float, heightDp: Float): MapSizeClass = when {
            !(widthDp > 0f) || !(heightDp > 0f) -> EXPANDED
            widthDp >= EXPANDED_MIN_W && heightDp >= EXPANDED_MIN_H -> EXPANDED
            widthDp >= MEDIUM_MIN_W && heightDp >= MEDIUM_MIN_H -> MEDIUM
            else -> COMPACT
        }
    }
}

/**
 * The glass HUD's tokens for one size class: geometry in dp, type in sp (1 sp = 1 dp on the fixed-size glass).
 * Spacing is on an 8 dp grid with 4 dp half-steps inside panels; every number figure is tabular (see [HudType]).
 * Hierarchy: the manoeuvre arrow, then its distance, the street, and the arrival time last.
 */
class HudMetrics private constructor(
    val sizeClass: MapSizeClass?,
    /** Edge inset of the HUD inside the padded area, and the gap between neighbouring panels. */
    val margin: Float,
    val gap: Float,
    /** Shadow layers scale with the panels so small glass doesn't carry a large panel's drop shadow. */
    val shadowScale: Float,
    // Maneuver card
    val cardW: Float,
    val cardR: Float,
    val cardPadX: Float,
    val cardPadY: Float,
    val glyph: Float,
    val glyphGap: Float,
    val distSp: Float,
    val unitSp: Float,
    /** 0: no verb line (the arrow says it). */
    val verbSp: Float,
    val verbGap: Float,
    val streetSp: Float,
    val streetGap: Float,
    val streetLines: Int,
    /** The street sits beside the arrow, under the distance, instead of on a row of its own. */
    val streetInline: Boolean,
    /** 0: no Towards / exit line. */
    val towardsSp: Float,
    val towardsGap: Float,
    val trayH: Float,
    val trayGap: Float,
    val trayR: Float,
    val laneGlyph: Float,
    // Then tab: its full height (the top [thenTuck] hides under the card)
    val thenH: Float,
    val thenTuck: Float,
    val thenSp: Float,
    val thenValueSp: Float,
    val thenGlyph: Float,
    /** Gap between the label, the glyph and the distance, and the tab's narrowest glass. */
    val thenGap: Float,
    val thenMinW: Float,
    // Trip bar
    val barH: Float,
    val barR: Float,
    /** 0: no ARRIVE label over the time. */
    val etaLabelSp: Float,
    val etaSp: Float,
    val ampmSp: Float,
    val remainSp: Float,
    val delaySp: Float,
    val keySize: Float,
    val keyIcon: Float,
    val keyGap: Float,
    /** 0: the End key is its icon only. */
    val endLabelSp: Float,
    // Orbs and pill
    /** 0: no speed orb. */
    val speedSize: Float,
    val speedSp: Float,
    val speedUnitSp: Float,
    val orbSize: Float,
    val pillH: Float,
    /** 0: the re-centre key is a round icon key. */
    val pillLabelSp: Float,
    /** The re-centre pill sits beside the trip bar (wide screens) or above its right end. */
    val pillBesideBar: Boolean,
    val hazeH: Float,
    /** Line boxes as multiples of the type size; the cluster keeps the mock's. */
    val streetLhK: Float = 1.12f,
    val towardsLhK: Float = 1.25f,
    val towardsIcon: Float = towardsSp * 1.05f,
) {
    /** The tallest card (two street lines, the sign line and lanes), for fitting a stack into a band. */
    val cardMaxH: Float
        get() {
            var h = cardPadY + rowH
            if (!streetInline) h += streetGap + streetLines * streetLh
            if (towardsSp > 0f) h += towardsGap + towardsLh
            return h + trayGap + trayH + cardPadY
        }

    /** The arrow row: the arrow, or the distance and the verb (or the inline street) beside it. */
    val rowH: Float
        get() = max(glyph, distLh + (if (streetInline) verbGap + streetLh else if (verbSp > 0f) verbGap + verbLh else 0f))

    val distLh get() = distSp * 0.86f
    val verbLh get() = verbSp * 1.2f
    val streetLh get() = streetSp * streetLhK
    val towardsLh get() = towardsSp * towardsLhK

    companion object {
        /** Android's minimum touch target; small glass keys take touches this far round them. */
        const val MIN_TOUCH = 48f

        /** Full head-unit screen. */
        @JvmField
        val EXPANDED = HudMetrics(
            MapSizeClass.EXPANDED, margin = 24f, gap = 16f, shadowScale = 0.8f,
            cardW = 352f, cardR = 22f, cardPadX = 16f, cardPadY = 16f, glyph = 68f, glyphGap = 16f,
            distSp = 44f, unitSp = 20f, verbSp = 17f, verbGap = 4f,
            streetSp = 26f, streetGap = 8f, streetLines = 2, streetInline = false,
            towardsSp = 16f, towardsGap = 4f, trayH = 48f, trayGap = 12f, trayR = 14f, laneGlyph = 32f,
            thenH = 48f, thenTuck = 16f, thenSp = 15f, thenValueSp = 21f, thenGlyph = 26f, thenGap = 8f, thenMinW = 128f,
            barH = 64f, barR = 20f, etaLabelSp = 11f, etaSp = 26f, ampmSp = 13f, remainSp = 19f, delaySp = 13f,
            keySize = 48f, keyIcon = 22f, keyGap = 8f, endLabelSp = 17f,
            speedSize = 64f, speedSp = 26f, speedUnitSp = 11f, orbSize = 48f,
            pillH = 48f, pillLabelSp = 17f, pillBesideBar = true, hazeH = 220f,
        )

        /** A launcher pane or Custom Layouts slot of medium size. */
        @JvmField
        val MEDIUM = HudMetrics(
            MapSizeClass.MEDIUM, margin = 16f, gap = 12f, shadowScale = 0.7f,
            cardW = 312f, cardR = 20f, cardPadX = 16f, cardPadY = 12f, glyph = 56f, glyphGap = 12f,
            distSp = 36f, unitSp = 17f, verbSp = 15f, verbGap = 2f,
            streetSp = 22f, streetGap = 8f, streetLines = 2, streetInline = false,
            towardsSp = 14f, towardsGap = 2f, trayH = 40f, trayGap = 8f, trayR = 12f, laneGlyph = 28f,
            thenH = 44f, thenTuck = 16f, thenSp = 14f, thenValueSp = 18f, thenGlyph = 22f, thenGap = 8f, thenMinW = 112f,
            barH = 56f, barR = 18f, etaLabelSp = 10f, etaSp = 22f, ampmSp = 11f, remainSp = 17f, delaySp = 12f,
            keySize = 44f, keyIcon = 20f, keyGap = 8f, endLabelSp = 15f,
            speedSize = 56f, speedSp = 23f, speedUnitSp = 10f, orbSize = 44f,
            pillH = 44f, pillLabelSp = 15f, pillBesideBar = false, hazeH = 180f,
        )

        /** A small pane: the arrow, distance and street on one row; no speed orb or verb line. */
        @JvmField
        val COMPACT = HudMetrics(
            MapSizeClass.COMPACT, margin = 12f, gap = 8f, shadowScale = 0.6f,
            cardW = 280f, cardR = 16f, cardPadX = 12f, cardPadY = 12f, glyph = 48f, glyphGap = 12f,
            distSp = 30f, unitSp = 15f, verbSp = 0f, verbGap = 2f,
            streetSp = 20f, streetGap = 0f, streetLines = 1, streetInline = true,
            towardsSp = 0f, towardsGap = 0f, trayH = 36f, trayGap = 8f, trayR = 10f, laneGlyph = 24f,
            thenH = 36f, thenTuck = 12f, thenSp = 13f, thenValueSp = 16f, thenGlyph = 20f, thenGap = 6f, thenMinW = 96f,
            barH = 48f, barR = 16f, etaLabelSp = 0f, etaSp = 20f, ampmSp = 10f, remainSp = 15f, delaySp = 11f,
            keySize = 40f, keyIcon = 18f, keyGap = 4f, endLabelSp = 0f,
            speedSize = 0f, speedSp = 0f, speedUnitSp = 0f, orbSize = 40f,
            pillH = 40f, pillLabelSp = 0f, pillBesideBar = false, hazeH = 130f,
        )

        /** The cluster projection keeps the original mock geometry, scaled into its band (see NavHudLayout). */
        @JvmField
        val CLUSTER = HudMetrics(
            null, margin = 24f, gap = 12f, shadowScale = 1f,
            cardW = 452f, cardR = 28f, cardPadX = 20f, cardPadY = 18f, glyph = 108f, glyphGap = 16f,
            distSp = 78f, unitSp = 36f, verbSp = 21f, verbGap = 12f,
            streetSp = 40f, streetGap = 10f, streetLines = 1, streetInline = false,
            towardsSp = 21f, towardsGap = 6f, trayH = 70f, trayGap = 16f, trayR = 18f, laneGlyph = 44f,
            thenH = 78f, thenTuck = 20f, thenSp = 21f, thenValueSp = 34f, thenGlyph = 44f, thenGap = 10f, thenMinW = 232f,
            barH = 96f, barR = 30f, etaLabelSp = 15f, etaSp = 50f, ampmSp = 22f, remainSp = 28f, delaySp = 19f,
            keySize = 66f, keyIcon = 30f, keyGap = 12f, endLabelSp = 25f,
            speedSize = 96f, speedSp = 44f, speedUnitSp = 15f, orbSize = 64f,
            pillH = 66f, pillLabelSp = 23f, pillBesideBar = true, hazeH = 300f,
            streetLhK = 1.04f, towardsLhK = 1.2f, towardsIcon = 20f,
        )

        @JvmStatic
        fun of(c: MapSizeClass): HudMetrics = when (c) {
            MapSizeClass.EXPANDED -> EXPANDED
            MapSizeClass.MEDIUM -> MEDIUM
            MapSizeClass.COMPACT -> COMPACT
        }
    }
}

/** Tokens for the map's floating controls outside guidance: search, the control capsules and the route options. */
class MapChromeMetrics private constructor(
    val sizeClass: MapSizeClass,
    /** Edge inset of the floating controls (the HUD's margin). */
    val margin: Float,
    /** Round buttons and the search pill: at least the 48 dp touch target. */
    val buttonSize: Float,
    val gap: Float,
    val searchMaxW: Float,
    val searchSp: Float,
    /** Route options: a side panel this wide on wide windows, else a sheet across the bottom. */
    val sheetW: Float,
    val sheetSide: Boolean,
    val sheetTitleSp: Float,
    /** Zoom buttons: small panes rely on pinch zoom. */
    val showZoom: Boolean,
) {
    companion object {
        @JvmField
        val EXPANDED = MapChromeMetrics(MapSizeClass.EXPANDED, 24f, 52f, 8f, 400f, 16f, 400f, true, 20f, true)
        @JvmField
        val MEDIUM = MapChromeMetrics(MapSizeClass.MEDIUM, 16f, 48f, 8f, 360f, 15f, 344f, true, 18f, true)
        @JvmField
        val COMPACT = MapChromeMetrics(MapSizeClass.COMPACT, 12f, 48f, 8f, 360f, 15f, 0f, false, 17f, false)

        @JvmStatic
        fun of(c: MapSizeClass): MapChromeMetrics = when (c) {
            MapSizeClass.EXPANDED -> EXPANDED
            MapSizeClass.MEDIUM -> MEDIUM
            MapSizeClass.COMPACT -> COMPACT
        }
    }
}

/** Layout decisions the HUD and the floating controls share, as plain numbers (dp) so they are unit-tested. */
object MapGeometry {
    /** The narrowest card that still holds an arrow, a distance and a short street. */
    const val CARD_MIN_W = 200f

    /** The card's glass width in an area [areaW] wide. */
    @JvmStatic
    fun cardWidth(m: HudMetrics, areaW: Float): Float = max(CARD_MIN_W, min(m.cardW, areaW - 2f * m.margin))

    /**
     * Whether the card keeps its lane tray in an area [areaH] tall: the tallest card, the Then tab and the bottom row
     * must leave some map between them.
     */
    @JvmStatic
    fun lanesFit(m: HudMetrics, areaH: Float): Boolean =
        m.margin + m.cardMaxH + (m.thenH - m.thenTuck) + m.gap + bottomRowH(m) + m.margin + MAP_GAP_MIN <= areaH

    /** Whether the Then tab fits under the tallest card above the bottom row. */
    @JvmStatic
    fun thenFits(m: HudMetrics, areaH: Float, lanes: Boolean): Boolean {
        val card = if (lanes) m.cardMaxH else m.cardMaxH - m.trayGap - m.trayH
        return m.margin + card + (m.thenH - m.thenTuck) + m.gap + bottomRowH(m) + m.margin <= areaH
    }

    /** Height of the bottom row: the trip bar, or the speed orb when it is taller. */
    @JvmStatic
    fun bottomRowH(m: HudMetrics): Float = max(m.barH, m.speedSize)

    /**
     * How far the bottom row's glass sits above the area's bottom edge: its margin, or above the credit plate
     * ([plateW]×[plateH], [plateRight] and [plateBottom] from the bottom-right corner) when the row's right end
     * ([rowRight], from the area's left) reaches over the plate. The map's credit is never covered.
     */
    @JvmStatic
    fun bottomInset(
        m: HudMetrics, areaW: Float, rowRight: Float,
        plateW: Float, plateH: Float, plateRight: Float, plateBottom: Float,
    ): Float {
        if (plateW <= 0f || plateH <= 0f) return m.margin
        val plateLeft = areaW - plateRight - plateW
        return if (rowRight > plateLeft) max(m.margin, plateBottom + plateH + PLATE_GAP) else m.margin
    }

    /**
     * The trip bar's glass width: its content, within the band left between the speed orb and the right edge (less
     * the re-centre pill when it sits beside the bar). Never wider than [BAR_MAX_W].
     */
    @JvmStatic
    fun barWidth(content: Float, band: Float): Float = min(BAR_MAX_W, min(content, band)).coerceAtLeast(0f)

    /** How far a key's touch area reaches past its glass on each side so it is at least [min] across (px or dp). */
    @JvmStatic
    fun touchSlop(glass: Float, min: Float = HudMetrics.MIN_TOUCH): Float = max(0f, (min - glass) / 2f)

    /**
     * How far a system bar along one edge reaches over a view: the view spans [viewStart]..[viewEnd] on screen, the
     * screen edge is at [screenEnd] and the bar is [inset] deep there (a bottom or right edge; pass negated values
     * for a top or left one). Never more than the inset, never negative.
     */
    @JvmStatic
    fun barOverlap(viewEnd: Int, screenEnd: Int, inset: Int): Int = (viewEnd - (screenEnd - inset)).coerceIn(0, max(0, inset))

    /** Map left clear between the card and the bottom row before the lanes give way. */
    const val MAP_GAP_MIN = 24f
    /** Space kept between the attribution plate and glass above it. */
    const val PLATE_GAP = 6f
    const val BAR_MAX_W = 680f
}
