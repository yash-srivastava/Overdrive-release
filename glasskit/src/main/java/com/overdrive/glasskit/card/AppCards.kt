package com.overdrive.glasskit.card

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import com.overdrive.app.overlay.glass.GlassSeatsView
import com.overdrive.app.overlay.glass.GlassShortcutsView
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.R
import java.util.Calendar
import kotlin.math.max
import kotlin.math.min

/** Up to two initials of a name, for an avatar. Bind time only. */
private fun initials(name: String): String {
    val parts = name.trim().split(' ', '-', '.').filter { it.isNotEmpty() }
    return when {
        parts.isEmpty() -> "#"
        parts.size == 1 -> parts[0].take(1).uppercase()
        else -> (parts[0].take(1) + parts[parts.size - 1].take(1)).uppercase()
    }
}

/** A list row: an icon or an avatar, a title, a detail and a tap target. */
private class Row {
    val rect = RectF()
    var title: CharSequence = ""
    var detail: CharSequence = ""
    var mark = ""
    var icon: CardIcon? = null
    var tone = 0
}

// ── Phone ────────────────────────────────────────────────────────────────────────────────────

/** Phone: favourites to call with one tap, the latest calls, and the phone itself; calls go through the car's phone app. */
class PhoneFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.PHONE
    override val labelRes = R.string.glass_card_phone
    override val ownData get() = true

    private var s: CardPhone? = null
    private val chip = CardTxt(24)
    private val favRects = Array(MAX_FAV) { RectF() }
    private val favInitials = arrayOfNulls<String>(MAX_FAV)
    private val favNames = arrayOfNulls<CharSequence>(MAX_FAV)
    private var favShown = 0
    private val lines = Array(MAX_ROWS) { Row() }
    private var rowsShown = 0
    private var rowsTop = 0f
    private var empty = ""
    private val emptyFit = Fit()
    private val nameP = textPaint()
    private val initP = textPaint()
    private val detailP = textPaint()
    private val callBtn = RectF()
    private var callWord = ""

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.PHONE) != null

    override fun layout() {
        type(nameP, SEMIBOLD, if (compact) 14f else 15f); nameP.color = t.ink2
        type(initP, SEMIBOLD, if (compact) 16f else 20f)
        type(detailP, SEMIBOLD, 14f); detailP.color = t.ink3
        type(text, SEMIBOLD, 18f); text.color = t.ink
        type(faint, SEMIBOLD, 16f); faint.color = t.ink3
        callWord = str(R.string.glass_card_call)
        rebuild()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.PHONE)
        if (n == s && n != null) return false
        s = n
        rebuild()
        return true
    }

    private fun rebuild() {
        val p = s ?: CardPhone()
        clearRegions()
        chip.clear()
        if (p.connected == YES && !p.device.isNullOrBlank()) chip.set(p.device.uppercase())
        else if (p.connected == NO) chip.set(str(R.string.glass_card_not_connected).uppercase())
        empty = when {
            !p.permitted -> str(R.string.glass_card_allow_calls)
            p.favourites.isEmpty() && p.recents.isEmpty() -> str(R.string.glass_card_no_calls)
            else -> ""
        }
        // the call button: the whole pill, or a round key at the right of a strip
        if (shape == GlassShape.PILL) {
            callBtn.set(0f, 0f, w, h)
            region(ID_OPEN, callBtn)
            favShown = 0; rowsShown = 0
            return
        }
        val top = if (compact) padY else padY + headerH(true) + 14f * u
        if (shape == GlassShape.STRIP) {
            val b = h - padY * 2
            callBtn.set(w - pad - b, padY, w - pad, h - padY)
            region(ID_OPEN, callBtn)
        } else callBtn.setEmpty()
        // favourites: avatars in a row
        val avatar = min(if (compact) h - padY * 2 - 4f * u else 64f * u, (w - pad * 2) / 3.2f)
        val gap = 14f * u
        val right = if (shape == GlassShape.STRIP) callBtn.left - gap else w - pad
        val fits = max(0, ((right - pad + gap) / (avatar + gap)).toInt())
        favShown = min(min(fits, MAX_FAV), p.favourites.size)
        val nameH = if (compact) 0f else nameP.textSize * 1.4f
        for (i in 0 until favShown) {
            val l = pad + i * (avatar + gap)
            favRects[i].set(l, top, l + avatar, top + avatar)
            favInitials[i] = initials(p.favourites[i].name)
            favNames[i] = ellipsize(p.favourites[i].name.substringBefore(' '), nameP, avatar + gap - 4f * u)
            region(ID_FAV + i, l, top, l + avatar, top + avatar + nameH)
        }
        // recent calls under the favourites
        rowsTop = if (favShown > 0) top + avatar + nameH + 14f * u else top
        val rowH = 44f * u
        rowsShown = if (compact) 0 else min(MAX_ROWS, min(p.recents.size, ((h - padY - rowsTop) / rowH).toInt()))
        val now = System.currentTimeMillis()
        for (i in 0 until rowsShown) {
            val call = p.recents[i]
            val r = lines[i]
            r.rect.set(pad, rowsTop + i * rowH, w - pad, rowsTop + (i + 1) * rowH)
            r.icon = when (call.kind) { 1 -> CardIcons.callIn; 3 -> CardIcons.callMissed; else -> CardIcons.callOut }
            r.tone = if (call.kind == 3) 1 else 0
            r.mark = whenText(call.atMs, now)
            r.title = ellipsize(call.name?.takeIf { it.isNotBlank() } ?: call.number, text, w - pad * 2 - 40f * u - detailP.measureText(r.mark) - 12f * u)
            region(ID_ROW + i, r.rect)
        }
    }

    /** "18:42" today, "Mon" this week, else the date. Bind time only. */
    private fun whenText(atMs: Long, now: Long): String {
        if (atMs <= 0L) return ""
        val c = Calendar.getInstance()
        c.timeInMillis = now
        val today = c.get(Calendar.DAY_OF_YEAR) to c.get(Calendar.YEAR)
        c.timeInMillis = atMs
        if (c.get(Calendar.DAY_OF_YEAR) to c.get(Calendar.YEAR) == today) return CardTxt().two(c.get(Calendar.HOUR_OF_DAY)).add(':').two(c.get(Calendar.MINUTE)).toString()
        if (now - atMs < 6L * 24 * 3600 * 1000) return c.getDisplayName(Calendar.DAY_OF_WEEK, Calendar.SHORT, java.util.Locale.getDefault()) ?: ""
        return CardTxt().int(c.get(Calendar.DAY_OF_MONTH)).add('/').int(c.get(Calendar.MONTH) + 1).toString()
    }

    override fun describe(): CharSequence = labelText

    override fun onTap(id: Int) {
        val p = s ?: CardPhone()
        if (isBusy(id)) return
        when {
            id == ID_OPEN -> open(CardAction(if (p.permitted) CardAction.OPEN_PHONE else CardAction.GRANT, text = if (p.permitted) null else "calls"))
            id >= ID_ROW -> p.recents.getOrNull(id - ID_ROW)?.let { act(id, CardAction(CardAction.DIAL, text = it.number)) }
            id >= ID_FAV -> p.favourites.getOrNull(id - ID_FAV)?.let { act(id, CardAction(CardAction.DIAL, text = it.number)) }
        }
    }

    override fun onTapCard(): Boolean {
        val p = s ?: CardPhone()
        return open(CardAction(if (p.permitted) CardAction.OPEN_PHONE else CardAction.GRANT, text = if (p.permitted) null else "calls"))
    }

    override fun draw(c: Canvas) {
        val nowMs = SystemClock.uptimeMillis()
        if (shape == GlassShape.PILL) {
            drawFeedback(c, callBtn, t.radius * u, ID_OPEN, nowMs)
            val r = min(w, h) * .26f
            fill.color = t.good
            c.drawCircle(w / 2f, h * .44f, r, fill)
            icon.color = 0xFFFFFFFF.toInt()
            CardIcons.phone.drawCentered(c, w / 2f, h * .44f, r * 1.1f, icon)
            faint.color = t.ink2
            c.drawText(callWord, w / 2f - faint.measureText(callWord) / 2f, h - padY, faint)
            return
        }
        if (!compact) {
            drawLabel(c, true)
            drawHeaderChip(c, chip, CardIcons.bt, if (s?.connected == YES) Tone.ACCENT else Tone.MUTED)
        }
        if (!callBtn.isEmpty) {
            fill.color = t.good // the call key is green whatever the accent: the universal colour for a call
            c.drawRoundRect(callBtn, callBtn.height() / 2f, callBtn.height() / 2f, fill)
            drawFeedback(c, callBtn, callBtn.height() / 2f, ID_OPEN, nowMs)
            icon.color = 0xFFFFFFFF.toInt()
            CardIcons.phone.drawCentered(c, callBtn.centerX(), callBtn.centerY(), callBtn.height() * .45f, icon)
        }
        if (favShown == 0 && rowsShown == 0) {
            val y = if (compact) h / 2f else padY + headerH(true) + (h - padY * 2 - headerH(true)) / 2f
            val ev = emptyFit.of(empty, faint, (if (callBtn.isEmpty) w - pad else callBtn.left - 12f * u) - pad)
            c.drawText(ev, 0, ev.length, pad, faint.baselineFor(y), faint)
            return
        }
        for (i in 0 until favShown) {
            val r = favRects[i]
            val hue = AVATAR_TONES[i % AVATAR_TONES.size]
            fill.color = CardColor.alpha(when (hue) { 0 -> t.accent; 1 -> t.regen; 2 -> t.warn; else -> t.fuel }, if (t.light) .16f else .22f)
            c.drawOval(r, fill)
            drawFeedback(c, r, r.width() / 2f, ID_FAV + i, nowMs)
            initP.color = t.ink
            val ini = favInitials[i] ?: ""
            c.drawText(ini, r.centerX() - initP.measureText(ini) / 2f, initP.baselineFor(r.centerY()), initP)
            if (!compact) {
                val nm = favNames[i] ?: ""
                c.drawText(nm, 0, nm.length, r.centerX() - nameP.measureText(nm, 0, nm.length) / 2f, r.bottom + nameP.textSize * 1.2f, nameP)
            }
        }
        for (i in 0 until rowsShown) {
            val r = lines[i]
            drawFeedback(c, r.rect, 12f * u, ID_ROW + i, nowMs)
            icon.color = if (r.tone == 1) t.dangerGlow else t.ink3
            r.icon?.drawCentered(c, r.rect.left + 12f * u, r.rect.centerY(), 20f * u, icon)
            text.color = if (r.tone == 1) t.dangerGlow else t.ink
            c.drawText(r.title, 0, r.title.length, r.rect.left + 36f * u, text.baselineFor(r.rect.centerY()), text)
            c.drawText(r.mark, r.rect.right - detailP.measureText(r.mark), detailP.baselineFor(r.rect.centerY()), detailP)
        }
    }

    private companion object {
        const val MAX_FAV = 5
        const val MAX_ROWS = 4
        const val ID_OPEN = 0
        const val ID_FAV = 1
        const val ID_ROW = 6
        val AVATAR_TONES = intArrayOf(0, 1, 2, 3, 0)
    }
}

// ── Where to ─────────────────────────────────────────────────────────────────────────────────

/** Where to: home, work and recent destinations, a search, and the guidance while navigating. */
class PlacesFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.PLACES
    override val labelRes = R.string.glass_card_where_to
    // destinations, not readings: nothing to caption while core is away
    override val carReadings: Boolean get() = false

    private var s: CardPlaces? = null
    private var nav: CardNav? = null
    private val chip = CardTxt(20)
    private val lines = Array(MAX_ROWS) { Row() }
    private var rowsShown = 0
    private val search = RectF()
    private var searchText = ""
    private var navLine = ""
    private val navFit = Fit()
    private var navSub = ""
    private val titleP = textPaint()
    private val detailP = textPaint()
    private val navP = textPaint()
    private var goWord = ""

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.PLACES) != null

    override fun layout() {
        type(titleP, SEMIBOLD, if (compact) 16f else 18f); titleP.color = t.ink
        type(detailP, SEMIBOLD, 14f); detailP.color = t.ink3
        type(navP, SEMIBOLD, if (compact) 18f else 24f); navP.color = t.ink
        type(text, SEMIBOLD, if (compact) 15f else 17f)
        type(faint, SEMIBOLD, 14f)
        goWord = str(R.string.glass_card_go)
        rebuild()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.PLACES)
        val nv = data.card(CardKeys.NAV)
        if (n == s && nv == nav && n != null) return false
        s = n; nav = nv
        rebuild()
        return true
    }

    private fun rebuild() {
        val p = s ?: CardPlaces()
        val nv = nav
        clearRegions()
        chip.clear()
        p.navApp?.let { chip.set(it.uppercase()) }
        searchText = str(R.string.glass_card_search)
        navLine = ""; navSub = ""
        if (nv?.active == true) {
            navLine = nv.instruction ?: nv.destination ?: str(R.string.glass_card_navigating)
            val parts = ArrayList<String>(3)
            if (nv.remainMin != NONE) parts.add(str(R.string.glass_card_minutes_short, nv.remainMin))
            // lv2-units: in OverDrive's km or miles
            if (nv.remainKmDeci != NONE) parts.add(CardTxt().fixed(com.overdrive.app.overlay.glass.GlassUnits.dist(nv.remainKmDeci / 10f, env.miles), 1)
                .add(' ').add(com.overdrive.app.overlay.glass.GlassUnits.distUnit(env.miles)).toString())
            if (nv.etaMin != NONE) parts.add(str(R.string.glass_card_arrive, CardTxt().hhmm(nv.etaMin).toString()))
            navSub = parts.joinToString(" · ")
        }
        if (shape == GlassShape.PILL) {
            search.set(0f, 0f, w, h)
            region(ID_SEARCH, search)
            rowsShown = 0
            return
        }
        val top = if (compact) padY else padY + headerH(true) + 14f * u
        val bottom = h - padY
        if (shape == GlassShape.STRIP) {
            // chips across: search first, then the places that fit
            val ch = bottom - top
            var x = pad
            val sw = (14f + 22f + 8f + 14f) * u + text.measureText(searchText)
            search.set(x, top, x + sw, bottom)
            region(ID_SEARCH, search)
            x += sw + 10f * u
            rowsShown = 0
            for (pl in p.places) {
                if (rowsShown >= MAX_ROWS) break
                val r = lines[rowsShown]
                r.title = pl.name
                val cw = (14f + 22f + 8f + 14f) * u + text.measureText(pl.name)
                if (x + cw > w - pad) break
                r.rect.set(x, top, x + cw, top + ch)
                r.icon = iconFor(pl.kind)
                region(ID_ROW + rowsShown, r.rect)
                x += cw + 10f * u
                rowsShown++
            }
            return
        }
        // rows, then the search bar at the bottom
        val searchH = min(48f * u, (bottom - top) * .3f)
        search.set(pad, bottom - searchH, w - pad, bottom)
        region(ID_SEARCH, search)
        val navH = if (navLine.isNotEmpty()) navP.textSize * 1.3f + detailP.textSize * 1.6f + 10f * u else 0f
        val rowTop = top + navH
        val rowH = 48f * u
        rowsShown = min(MAX_ROWS, min(p.places.size, ((search.top - 8f * u - rowTop) / rowH).toInt().coerceAtLeast(0)))
        for (i in 0 until rowsShown) {
            val pl = p.places[i]
            val r = lines[i]
            r.rect.set(pad, rowTop + i * rowH, w - pad, rowTop + (i + 1) * rowH)
            r.icon = iconFor(pl.kind)
            r.title = ellipsize(pl.name, titleP, (w - pad * 2) * .55f)
            r.detail = ellipsize(pl.detail.orEmpty(), detailP, w - pad * 2 - 40f * u - titleP.measureText(r.title, 0, r.title.length) - 16f * u)
            region(ID_ROW + i, r.rect)
        }
    }

    private fun iconFor(kind: Int): CardIcon = when (kind) { 1 -> CardIcons.home; 2 -> CardIcons.work; 3 -> CardIcons.star; else -> CardIcons.clock }

    override fun describe(): CharSequence = labelText

    override fun onTap(id: Int) {
        val p = s ?: CardPlaces()
        if (isBusy(id)) return
        when {
            id == ID_SEARCH -> open(CardAction(CardAction.OPEN_NAV))
            id >= ID_ROW -> p.places.getOrNull(id - ID_ROW)?.let { act(id, CardAction(CardAction.NAVIGATE, text = it.query)) }
        }
    }

    override fun onTapCard(): Boolean = open(CardAction(CardAction.OPEN_NAV))

    override fun draw(c: Canvas) {
        val nowMs = SystemClock.uptimeMillis()
        if (shape == GlassShape.PILL) {
            drawFeedback(c, search, t.radius * u, ID_SEARCH, nowMs)
            icon.color = t.accent
            CardIcons.pin.drawCentered(c, w / 2f, h * .42f, min(w, h) * .32f, icon)
            faint.color = t.ink2
            c.drawText(goWord, w / 2f - faint.measureText(goWord) / 2f, h - padY, faint)
            return
        }
        if (!compact) {
            drawLabel(c, true)
            drawHeaderChip(c, chip, CardIcons.route, Tone.ACCENT)
        }
        // the search key
        val sr = search.height() / 2f
        fill.color = t.fillCtl
        c.drawRoundRect(search, sr, sr, fill)
        stroke.color = t.etch
        c.drawRoundRect(search.left + .5f, search.top + .5f, search.right - .5f, search.bottom - .5f, sr, sr, stroke)
        drawFeedback(c, search, sr, ID_SEARCH, nowMs)
        icon.color = t.ink2
        val iconS = min(22f * u, search.height() * .5f)
        CardIcons.search.drawCentered(c, search.left + 14f * u + iconS / 2f, search.centerY(), iconS, icon)
        text.color = t.ink2
        c.drawText(searchText, search.left + 14f * u + iconS + 8f * u, text.baselineFor(search.centerY()), text)
        if (shape == GlassShape.STRIP) {
            for (i in 0 until rowsShown) {
                val r = lines[i]
                val rr = r.rect.height() / 2f
                fill.color = t.chipFill
                c.drawRoundRect(r.rect, rr, rr, fill)
                drawFeedback(c, r.rect, rr, ID_ROW + i, nowMs)
                icon.color = t.accent
                r.icon?.drawCentered(c, r.rect.left + 14f * u + iconS / 2f, r.rect.centerY(), iconS, icon)
                text.color = t.ink
                c.drawText(r.title, 0, r.title.length, r.rect.left + 14f * u + iconS + 8f * u, text.baselineFor(r.rect.centerY()), text)
            }
            return
        }
        var y = padY + headerH(true) + 14f * u
        if (navLine.isNotEmpty()) {
            icon.color = t.accent
            CardIcons.route.draw(c, pad, y, 24f * u, icon)
            val nl = navFit.of(navLine, navP, w - pad * 2 - 34f * u)
            c.drawText(nl, 0, nl.length, pad + 34f * u, y + navP.textSize * .9f, navP)
            y += navP.textSize * 1.3f
            if (navSub.isNotEmpty()) c.drawText(navSub, pad + 34f * u, y + detailP.textSize, detailP)
        }
        for (i in 0 until rowsShown) {
            val r = lines[i]
            drawFeedback(c, r.rect, 12f * u, ID_ROW + i, nowMs)
            icon.color = t.accent
            r.icon?.drawCentered(c, r.rect.left + 14f * u, r.rect.centerY(), 22f * u, icon)
            c.drawText(r.title, 0, r.title.length, r.rect.left + 40f * u, titleP.baselineFor(r.rect.centerY()), titleP)
            if (r.detail.isNotEmpty()) c.drawText(r.detail, 0, r.detail.length, r.rect.right - detailP.measureText(r.detail, 0, r.detail.length), detailP.baselineFor(r.rect.centerY()), detailP)
        }
    }

    private companion object {
        const val MAX_ROWS = 4
        const val ID_SEARCH = 0
        const val ID_ROW = 1
    }
}

// ── App tile ─────────────────────────────────────────────────────────────────────────────────

/** An app on the grid: its icon and name, a dot while it runs; a tap opens it. */
class AppTileFace(ctx: Context, private val pkg: String) : CardFace(ctx) {
    override val parts = GlassDataSource.APPS
    override val labelRes = R.string.glass_card_app
    override val ownData get() = true

    private var app: CardApp? = null
    private var name: CharSequence = ""
    private val iconRect = RectF()
    private val src = Rect()
    private val whole = RectF()
    private val bmp = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val nameP = textPaint()
    private val runDot = GlowDot()

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.APPS)?.apps?.containsKey(pkg) == true

    override fun layout() {
        clearRegions()
        whole.set(0f, 0f, w, h)
        region(0, whole)
        val s = when (shape) {
            GlassShape.PILL -> min(w, h) * .5f
            GlassShape.STRIP -> h - padY * 2
            else -> min(min(w, h) * .45f, 120f * u)
        }
        if (shape == GlassShape.STRIP) iconRect.set(pad, padY, pad + s, padY + s)
        else iconRect.set(w / 2f - s / 2f, h * .42f - s / 2f, w / 2f + s / 2f, h * .42f + s / 2f)
        type(nameP, SEMIBOLD, if (shape == GlassShape.PILL) 13f else 17f); nameP.color = t.ink
        runDot.set(t.accent, t.glow, 3f * u, if (t.flat) 0f else 8f * u)
        rebuild()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.APPS)?.apps?.get(pkg)
        if (n == app && n != null) return false
        app = n
        rebuild()
        return true
    }

    private fun rebuild() {
        val a = app
        val label = a?.label ?: pkg.substringAfterLast('.')
        name = ellipsize(label, nameP, if (shape == GlassShape.STRIP) w - pad - iconRect.right - 14f * u else w - pad)
        a?.icon?.let { src.set(0, 0, it.width, it.height) }
    }

    override fun describe(): CharSequence = name

    override fun onTap(id: Int) {
        if (isBusy(0)) return
        act(0, CardAction(CardAction.LAUNCH, text = pkg))
    }

    override fun draw(c: Canvas) {
        drawFeedback(c, whole, t.radius * u, 0, SystemClock.uptimeMillis())
        val ic: Bitmap? = app?.icon?.takeIf { !it.isRecycled }
        if (ic != null) {
            c.drawBitmap(ic, src, iconRect, bmp)
        } else {
            val r = iconRect.width() * .28f
            fill.color = t.fillCtl
            c.drawRoundRect(iconRect, r, r, fill)
            icon.color = t.ink3
            CardIcons.apps.drawCentered(c, iconRect.centerX(), iconRect.centerY(), iconRect.width() * .45f, icon)
        }
        if (shape == GlassShape.STRIP) {
            c.drawText(name, 0, name.length, iconRect.right + 14f * u, nameP.baselineFor(h / 2f), nameP)
        } else {
            c.drawText(name, 0, name.length, w / 2f - nameP.measureText(name, 0, name.length) / 2f, h - padY, nameP)
        }
        if (app?.running == true) runDot.draw(c, iconRect.centerX(), iconRect.bottom + 7f * u)
        if (app?.installed == false) {
            stroke.color = t.dangerGlow
            c.drawLine(iconRect.left, iconRect.bottom, iconRect.right, iconRect.top, stroke)
        }
    }
}

// ── Shortcuts ────────────────────────────────────────────────────────────────────────────────

/** The three automation shortcut keys (the glass shortcuts widget's slots), in the grid's look. */
class ShortcutsFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.SHORTCUTS
    override val labelRes = R.string.glass_card_shortcuts
    // keys, not readings: nothing to caption while core is away (a key's run is refused in place then)
    override val carReadings: Boolean get() = false

    private var slots: List<GlassShortcutsView.Slot>? = null
    private val rects = Array(3) { RectF() }
    private val names = arrayOfNulls<CharSequence>(3)
    private var withText = true
    private val nameP = textPaint()

    override fun hasData(data: GlassDataSource) = data.shortcuts() != null

    override fun layout() {
        clearRegions()
        val top = if (compact) padY else padY + headerH(false) + 14f * u
        val gap = (if (compact) 8f else 12f) * u
        val n = if (shape == GlassShape.PILL) 1 else 3
        val kw = (w - pad * 2 - gap * (n - 1)) / n
        for (i in 0 until 3) {
            if (i >= n) { rects[i].setEmpty(); continue }
            val l = pad + i * (kw + gap)
            rects[i].set(l, top, l + kw, h - padY)
            region(i, rects[i])
        }
        withText = rects[0].height() >= 64f * u
        type(nameP, BOLD, 13f, 0.04f)
        rebuild()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.shortcuts()
        if (n == slots && n != null) return false
        slots = n
        rebuild()
        return true
    }

    private fun rebuild() {
        val sl = slots
        for (i in 0 until 3) {
            val s = sl?.getOrNull(i)
            val raw = when {
                s == null || s.id == null -> str(R.string.glass_card_add_shortcut)
                s.missing -> str(R.string.glass_card_shortcut_gone)
                else -> s.name
            }
            names[i] = if (rects[i].isEmpty) "" else ellipsize(raw, nameP, rects[i].width() - 12f * u)
        }
    }

    private fun glyph(name: String?): CardIcon = when (name) {
        "lock" -> CardIcons.lock; "fan" -> CardIcons.fan; "window" -> CardIcons.window; "boot" -> CardIcons.trunk
        "music" -> CardIcons.note; "shield" -> CardIcons.shield; "camera" -> CardIcons.cam; "power" -> CardIcons.power
        "bolt" -> CardIcons.bolt; "plus" -> CardIcons.plus; else -> CardIcons.spark
    }

    override fun onTap(id: Int) {
        val s = slots?.getOrNull(id)
        // lv2-fixmisc: an empty or vanished key picks its automation in place (it opened the main app's list)
        if (s?.id == null || s.missing) { open(CardAction(CardAction.EDIT_SHORTCUT, id)); return }
        if (isBusy(id)) return
        act(id, CardAction(CardAction.RUN_SHORTCUT, id, text = s.id))
    }

    override fun takesLongPress(id: Int): Boolean = id in 0 until 3

    // lv2-fixmisc: a long press on any key changes or removes its automation
    override fun onLongPress(id: Int): Boolean {
        if (id !in 0 until 3 || isBusy(id)) return false
        return open(CardAction(CardAction.EDIT_SHORTCUT, id))
    }

    override fun draw(c: Canvas) {
        if (!compact) drawLabel(c, false)
        val nowMs = SystemClock.uptimeMillis()
        for (i in 0 until 3) {
            val r = rects[i]
            if (r.isEmpty) continue
            val s = slots?.getOrNull(i)
            val empty = s?.id == null
            val radius = min(20f * u, r.height() / 3f)
            fill.color = if (empty) 0 else t.fillTog
            if (!empty) c.drawRoundRect(r, radius, radius, fill)
            stroke.color = if (empty) t.ink4 else t.etch
            c.drawRoundRect(r.left + .5f, r.top + .5f, r.right - .5f, r.bottom - .5f, radius, radius, stroke)
            drawFeedback(c, r, radius, i, nowMs)
            val color = if (empty || s?.missing == true || s?.off == true) t.ink3 else t.accent
            icon.color = color
            val iconS = min(30f * u, r.height() * .4f)
            val g = if (empty) CardIcons.plus else glyph(s?.glyph)
            if (!withText) { g.drawCentered(c, r.centerX(), r.centerY(), iconS, icon); continue }
            val blockH = iconS + 8f * u + nameP.textSize
            val top = r.centerY() - blockH / 2f
            g.drawCentered(c, r.centerX(), top + iconS / 2f, iconS, icon)
            nameP.color = if (empty) t.ink3 else t.ink2
            val nm = names[i] ?: ""
            c.drawText(nm, 0, nm.length, r.centerX() - nameP.measureText(nm, 0, nm.length) / 2f, top + blockH, nameP)
        }
    }
}

// ── Seat positions ───────────────────────────────────────────────────────────────────────────

/** Saved seat positions: a key per position; the seat moves when it is pressed, unless movement is blocked. */
class SeatsFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.SEATS
    override val labelRes = R.string.glass_card_seats
    // saved positions, not readings: nothing to caption while core is away (moving to one is refused in place then)
    override val carReadings: Boolean get() = false
    // lv2-fixmisc: the card (outside its keys) opens the saved seat positions
    override fun onTapCard(): Boolean = open(CardAction(CardAction.OPEN_CORE, text = "seats"))

    private var s: GlassSeatsView.State? = null
    private val rects = Array(MAX) { RectF() }
    private val names = arrayOfNulls<CharSequence>(MAX)
    private var shown = 0
    private var note = ""
    private val noteFit = Fit()
    private val nameP = textPaint()

    override fun hasData(data: GlassDataSource) = data.seats() != null

    override fun layout() {
        type(nameP, SEMIBOLD, if (compact) 14f else 16f)
        type(faint, SEMIBOLD, 14f); faint.color = t.ink3
        rebuild()
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.seats()
        if (n == s && n != null) return false
        s = n
        rebuild()
        return true
    }

    private fun rebuild() {
        clearRegions()
        val st = s
        val entries = st?.entries.orEmpty()
        note = when {
            st == null -> ""
            st.blocked -> st.blockReason ?: str(R.string.glass_card_seat_blocked)
            st.failText != null -> st.failText
            entries.isEmpty() -> str(R.string.glass_card_no_seats)
            else -> ""
        }
        val top = if (compact) padY else padY + headerH(false) + 14f * u
        val bottom = h - padY - if (!compact && note.isNotEmpty()) faint.textSize * 1.6f else 0f
        val gap = 10f * u
        val n = min(entries.size, if (shape == GlassShape.PILL) 1 else MAX)
        if (n == 0) { shown = 0; return }
        // keys in a row while they keep 96 px each, else two rows
        val perRow = if ((w - pad * 2 + gap) / n >= 96f * u + gap || compact) n else (n + 1) / 2
        val rowsN = (n + perRow - 1) / perRow
        val kw = (w - pad * 2 - gap * (perRow - 1)) / perRow
        val kh = min(64f * u, (bottom - top - gap * (rowsN - 1)) / rowsN)
        shown = n
        for (i in 0 until n) {
            val r = i / perRow
            val col = i % perRow
            val l = pad + col * (kw + gap)
            val tp = top + r * (kh + gap)
            rects[i].set(l, tp, l + kw, tp + kh)
            names[i] = ellipsize(entries[i].name, nameP, kw - 16f * u)
            region(i, rects[i])
        }
    }

    override fun onTap(id: Int) {
        val st = s ?: return
        if (st.blocked) { refuse(id); return }
        if (isBusy(id)) return
        st.entries.getOrNull(id)?.let { act(id, CardAction(CardAction.APPLY_SEAT, text = it.id)) }
    }

    override fun draw(c: Canvas) {
        if (!compact) drawLabel(c, false)
        val nowMs = SystemClock.uptimeMillis()
        val st = s
        for (i in 0 until shown) {
            val r = rects[i]
            val id = st?.entries?.getOrNull(i)?.id
            val busy = id != null && id == st.busyId
            val done = id != null && id == st.doneId
            val radius = min(18f * u, r.height() / 2f)
            fill.color = if (busy || done) CardColor.alpha(t.accent, .12f) else t.fillTog
            c.drawRoundRect(r, radius, radius, fill)
            stroke.color = if (busy || done) CardColor.alpha(t.accent, .3f) else t.etch
            c.drawRoundRect(r.left + .5f, r.top + .5f, r.right - .5f, r.bottom - .5f, radius, radius, stroke)
            drawFeedback(c, r, radius, i, nowMs)
            nameP.color = if (st?.blocked == true) t.ink3 else if (busy || done) t.accent else t.ink
            val nm = names[i] ?: ""
            icon.color = nameP.color
            val iconS = min(22f * u, r.height() * .4f)
            val total = iconS + 8f * u + nameP.measureText(nm, 0, nm.length)
            val x = r.centerX() - total / 2f
            CardIcons.seat.draw(c, x, r.centerY() - iconS / 2f, iconS, icon)
            c.drawText(nm, 0, nm.length, x + iconS + 8f * u, nameP.baselineFor(r.centerY()), nameP)
        }
        if (note.isNotEmpty()) {
            val nv = noteFit.of(note, faint, w - pad * 2)
            val y = if (shown == 0) h / 2f else h - padY - faint.textSize * .3f
            c.drawText(nv, 0, nv.length, pad, if (shown == 0) faint.baselineFor(y) else y, faint)
        }
    }

    private companion object { const val MAX = 4 }
}

// ── A Widget Builder widget that isn't here ──────────────────────────────────────────────────

/** Stands in for a Widget Builder widget whose doc core doesn't have (deleted, or not loaded yet). */
class MissingFace(ctx: Context) : CardFace(ctx) {
    override val parts = 0
    override val labelRes = R.string.glass_card_my_widget
    override val carReadings: Boolean get() = false

    private var line = ""
    private val lineFit = Fit()

    override fun hasData(data: GlassDataSource) = false

    override fun layout() {
        type(faint, SEMIBOLD, if (compact) 14f else 17f); faint.color = t.ink3
        line = str(R.string.glass_card_widget_missing)
    }

    override fun bind(data: GlassDataSource, parts: Int) = false

    override fun onTapCard(): Boolean = open(CardAction(CardAction.OPEN_CORE, text = "widgets"))

    override fun draw(c: Canvas) {
        if (!compact) drawLabel(c, false)
        icon.color = t.ink3
        val s = min(32f * u, h * .3f)
        CardIcons.spark.drawCentered(c, w / 2f, h / 2f - s * .4f, s, icon)
        val lv = lineFit.of(line, faint, w - pad * 2)
        c.drawText(lv, 0, lv.length, w / 2f - lineFit.width / 2f, h / 2f + s * .6f + faint.textSize, faint)
    }
}
