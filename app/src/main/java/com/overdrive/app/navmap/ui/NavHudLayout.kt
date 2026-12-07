package com.overdrive.app.navmap.ui

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The HUD overlay (res/layout/nav_hud.xml). Its padding carries the system-bar insets; the padded area's size picks a
 * [MapSizeClass], whose [HudMetrics] every panel draws with. The card sits top-left with the Then tab under it, the
 * compass top-right, and the bottom row holds the speed orb, the trip bar (as wide as its content, inside the band
 * the orb and the re-centre pill leave) and the pill. Nothing covers the map credit in the bottom-right corner.
 * In [cluster] mode only the card, the Then tab and the compact trip summary show, scaled together to fit
 * [clusterBounds]: the cluster projection keeps the mock's geometry, a Custom Layouts slot ([sizeToWindow]) its size
 * class's.
 */
class NavHudLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {

    private val dp = resources.displayMetrics.density

    internal var cluster = false
        set(v) { if (field != v) { field = v; requestLayout() } }
    /** Root-relative px; null means the padded area inset by 16 dp. */
    internal var clusterBounds: Rect? = null
        set(v) { if (field != v) { field = v; requestLayout() } }
    /** A Custom Layouts slot: the cluster stack takes the slot's size class instead of the mock's geometry. */
    internal var sizeToWindow = false
        set(v) { if (field != v) { field = v; requestLayout() } }

    /** The tokens in use (the cluster projection's are the mock's). */
    var metrics: HudMetrics = HudMetrics.EXPANDED
        private set

    // A credit drawn outside the HUD (Google's logo and copyright) in the bottom-right corner, dp; 0 = none.
    private var creditW = 0f
    private var creditH = 0f

    /** Px the route overview keeps clear on each side (left, top, right, bottom), from the last layout. */
    val overviewPadding = IntArray(4)

    init {
        clipChildren = false
        clipToPadding = false
    }

    /** Google's credit outside the HUD: its size in px, or 0 when it is not shown. */
    fun setCredit(widthPx: Int, heightPx: Int) {
        val w = widthPx / dp; val h = heightPx / dp
        if (w == creditW && h == creditH) return
        creditW = w; creditH = h
        requestLayout()
    }

    private fun <T : View> find(type: Class<T>): T? {
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (type.isInstance(c)) return type.cast(c)
        }
        return null
    }

    private val area = Rect()

    private fun clusterArea(w: Int, h: Int): Rect {
        clusterBounds?.let { area.set(it); return area }
        val m = (16f * dp).roundToInt()
        area.set(paddingLeft + m, paddingTop + m, w - paddingRight - m, h - paddingBottom - m)
        return area
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val areaW = (w - paddingLeft - paddingRight) / dp
        val areaH = (h - paddingTop - paddingBottom) / dp
        val m: HudMetrics
        var s = 1f
        if (cluster) {
            val a = clusterArea(w, h)
            m = if (sizeToWindow) HudMetrics.of(MapSizeClass.of(a.width() / dp, a.height() / dp)) else HudMetrics.CLUSTER
            val stackW = if (sizeToWindow) m.cardW else CLUSTER_W
            val stackH = m.cardMaxH + (m.thenH - m.thenTuck) + (if (sizeToWindow) m.gap + clusterTripH(m) else 0f)
            s = min(1f, min(a.height() / (stackH * dp), a.width() / (stackW * dp))).coerceAtLeast(0.3f)
        } else {
            m = HudMetrics.of(MapSizeClass.of(areaW, areaH))
        }
        metrics = m
        val card = find(ManeuverCardView::class.java)
        val lanes = cluster || MapGeometry.lanesFit(m, areaH)
        card?.let {
            it.applyMetrics(m)
            it.maxCardW = if (cluster) m.cardW else MapGeometry.cardWidth(m, areaW)
            it.lanesAllowed = lanes
        }
        find(ThenTabView::class.java)?.let { it.applyMetrics(m); it.room = cluster || MapGeometry.thenFits(m, areaH, lanes) }
        for (i in 0 until childCount) {
            when (val c = getChildAt(i)) {
                is HudPanelView -> {
                    c.applyMetrics(m)
                    c.applyScale(if (cluster && (c is ManeuverCardView || c is ThenTabView)) s else 1f)
                }
                is TripBarView -> {
                    c.applyMetrics(m)
                    c.applyScale(s)
                }
            }
        }
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            when (c) {
                is TopHazeView -> c.measure(
                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(paddingTop + (m.hazeH * dp).roundToInt(), MeasureSpec.EXACTLY))
                is TripBarView -> {
                    c.measure(unspecified, unspecified)
                    if (!cluster) {
                        val gw = MapGeometry.barWidth(c.contentWidthDp, barBand(m, areaW))
                        c.measure(MeasureSpec.makeMeasureSpec((gw * dp + c.padsWidthPx).roundToInt(), MeasureSpec.EXACTLY), unspecified)
                    }
                }
                else -> c.measure(unspecified, unspecified)
            }
        }
    }

    /** The cluster stack's trip summary height for [m]. */
    private fun clusterTripH(m: HudMetrics) = if (m === HudMetrics.CLUSTER) TripBarView.COMPACT_H else max(36f, m.barH * 0.8f)

    private fun speedShown() = find(SpeedOrbView::class.java)?.let { it.visibility != GONE && metrics.speedSize > 0f } == true

    private fun pillWidthDp(m: HudMetrics): Float = find(RecenterPillView::class.java)?.glassWidthDp() ?: m.pillH

    // the trip bar's band: the area less the margins, the speed orb and (wide windows) the re-centre pill
    private fun barBand(m: HudMetrics, areaW: Float): Float {
        var band = areaW - 2f * m.margin
        if (speedShown()) band -= m.speedSize + m.gap
        if (m.pillBesideBar) band -= pillWidthDp(m) + m.gap
        return band
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l; val h = b - t
        if (cluster) layoutCluster(w, h) else layoutHead(w, h)
    }

    private fun place(v: View, glassX: Float, glassY: Float, padL: Float, padT: Float) {
        if (v.visibility == GONE) return
        val x = (glassX - padL).roundToInt(); val y = (glassY - padT).roundToInt()
        v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight)
    }

    private fun layoutHead(w: Int, h: Int) {
        val m = metrics
        val left = paddingLeft.toFloat(); val top = paddingTop.toFloat()
        val right = (w - paddingRight).toFloat(); val bottom = (h - paddingBottom).toFloat()
        val margin = m.margin * dp
        val gap = m.gap * dp
        val areaW = (right - left) / dp
        find(TopHazeView::class.java)?.let { if (it.visibility != GONE) it.layout(0, 0, it.measuredWidth, it.measuredHeight) }

        val card = find(ManeuverCardView::class.java)
        var cardBottom = top + margin
        var cardRight = left
        card?.let {
            place(it, left + margin, top + margin, it.padLeftPx, it.padTopPx)
            if (it.visibility != GONE) { cardBottom = top + margin + it.glassHeightPx; cardRight = left + margin + it.glassWidthPx }
        }
        find(ThenTabView::class.java)?.let {
            place(it, left + margin, cardBottom - m.thenTuck * dp, it.padLeftPx, it.padTopPx)
            if (it.visibility != GONE && it.room) cardBottom += (m.thenH - m.thenTuck) * dp
        }

        val orb = m.orbSize * dp
        val compass = find(CompassView::class.java)
        val compassX = right - margin - orb
        compass?.let { place(it, compassX, top + margin, it.padLeftPx, it.padTopPx) }
        find(HudOrbKeyView::class.java)?.let {
            val x = if (compass != null && compass.visibility != GONE) compassX - gap - orb else compassX
            place(it, x, top + margin, it.padLeftPx, it.padTopPx)
        }

        // the credit in the bottom-right corner: the HUD's plate, or Google's beside it
        val plate = find(AttributionPlateView::class.java)
        val plateShown = plate != null && plate.visibility != GONE && plate.hasText
        val plateW = if (plateShown) plate!!.measuredWidth / dp else creditW
        val plateH = if (plateShown) plate!!.measuredHeight / dp else creditH
        val creditTop = bottom - (CREDIT_BOTTOM + plateH + MapGeometry.PLATE_GAP) * dp

        val speed = find(SpeedOrbView::class.java)
        val speedW = if (speedShown()) m.speedSize * dp else 0f
        val pillW = pillWidthDp(m) * dp
        val bandL = left + margin + (if (speedW > 0f) speedW + gap else 0f)
        val bandR = right - margin - (if (m.pillBesideBar) pillW + gap else 0f)
        val barH = m.barH * dp
        var barTop = bottom - margin - barH
        val trip = find(TripBarView::class.java)
        trip?.let {
            val gw = it.glassWidthPx
            val x = ((left + right - gw) / 2f).coerceIn(bandL, max(bandL, bandR - gw))
            val inset = MapGeometry.bottomInset(m, areaW, (x + gw - left) / dp, plateW, plateH, CREDIT_RIGHT, CREDIT_BOTTOM)
            barTop = bottom - inset * dp - barH
            place(it, x, barTop, it.glassLeftPx, it.glassTopPx)
        }
        val rowMid = barTop + barH / 2f
        speed?.let { place(it, left + margin, rowMid - m.speedSize * dp / 2f, it.padLeftPx, it.padTopPx) }
        find(RecenterPillView::class.java)?.let {
            val ph = m.pillH * dp
            val y = if (m.pillBesideBar) min(rowMid - ph / 2f, creditTop - ph) else barTop - gap - ph
            place(it, right - margin - pillW, y, it.padLeftPx, it.padTopPx)
        }
        plate?.let {
            if (it.visibility != GONE) {
                val x = (right - CREDIT_RIGHT * dp - it.measuredWidth).roundToInt()
                val y = (bottom - CREDIT_BOTTOM * dp - it.measuredHeight).roundToInt()
                it.layout(x, y, x + it.measuredWidth, y + it.measuredHeight)
            }
        }
        // the overview keeps clear of the card beside it or under it, whichever leaves the larger map
        val padR = w - right + margin + 2f * gap
        val padB = h - barTop + gap
        val besideL = max(cardRight, left + margin) + 2f * gap
        val besideT = top + margin + orb + gap
        val underT = max(besideT, cardBottom + gap)
        val beside = (w - besideL - padR) * (h - besideT - padB)
        val under = (w - left - margin - padR) * (h - underT - padB)
        val useUnder = under > beside
        overviewPadding[0] = (if (useUnder) left + margin else besideL).roundToInt()
        overviewPadding[1] = (if (useUnder) underT else besideT).roundToInt()
        overviewPadding[2] = padR.roundToInt()
        overviewPadding[3] = padB.roundToInt()
    }

    private fun layoutCluster(w: Int, h: Int) {
        val a = clusterArea(w, h)
        val m = metrics
        val card = find(ManeuverCardView::class.java) ?: return
        val s = card.uiScale
        place(card, a.left.toFloat(), a.top.toFloat(), card.padLeftPx, card.padTopPx)
        val cardBottom = a.top + (if (card.visibility != GONE) card.glassHeightPx else 0f)
        val then = find(ThenTabView::class.java)
        var rowX = a.left.toFloat()
        var thenBottom = cardBottom
        then?.let {
            place(it, a.left.toFloat(), cardBottom - m.thenTuck * dp * s, it.padLeftPx, it.padTopPx)
            if (it.visibility != GONE) {
                rowX = a.left + it.glassWidthPx + 12f * dp * s
                thenBottom = cardBottom + (m.thenH - m.thenTuck) * dp * s
            }
        }
        find(TripBarView::class.java)?.let {
            // a slot too narrow for the summary beside the Then tab gets it under the tab
            if (sizeToWindow && rowX + it.glassWidthPx > a.right) place(it, a.left.toFloat(), thenBottom + m.gap * dp * s, it.glassLeftPx, it.glassTopPx)
            else place(it, rowX, cardBottom + 8f * dp * s, it.glassLeftPx, it.glassTopPx)
        }
    }

    companion object {
        /** The credit's corner insets: the HUD's plate, and Google's credit view (RoadSenseMapActivity.applyAttributionChrome). */
        const val CREDIT_RIGHT = 8f
        const val CREDIT_BOTTOM = 4f
        /** The cluster projection's stack: the card plus a Then tab and trip summary side by side under it. */
        private const val CLUSTER_W = 664f
    }
}
