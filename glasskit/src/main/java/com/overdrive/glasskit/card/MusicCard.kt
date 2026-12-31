package com.overdrive.glasskit.card

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.LruCache
import com.overdrive.glasskit.GlassDataSource
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.R
import kotlin.math.max
import kotlin.math.min

/** The cards' own artwork for a track without art: a warm gradient with a sun, baked once per size. */
object CardArtwork {
    private val cache = LruCache<Int, Bitmap>(4)

    fun get(size: Int): Bitmap {
        val s = size.coerceAtLeast(1)
        cache.get(s)?.let { if (!it.isRecycled) return it }
        val b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val f = s.toFloat()
        c.clipPath(Path().apply { addRoundRect(RectF(0f, 0f, f, f), f * .17f, f * .17f, Path.Direction.CW) })
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val base = RadialGradient(0f, 0f, 1f, intArrayOf(0xFFFFB26B.toInt(), 0xFFFF5F7E.toInt(), 0xFF6B2FD6.toInt(), 0xFF140B33.toInt()),
            floatArrayOf(0f, .35f, .7f, 1f), Shader.TileMode.CLAMP)
        base.setLocalMatrix(Matrix().apply { setScale(f * 1.2f * 1.12f, f * .9f * 1.12f); postTranslate(f * .2f, f * .15f) })
        p.shader = base
        c.drawRect(0f, 0f, f, f, p)
        p.shader = RadialGradient(f * .5f, f, f * .7f, intArrayOf(CardColor.alpha(0xFF0A061E.toInt(), .9f), 0x000A061E), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, f, f, p)
        val sun = RadialGradient(0f, 0f, 1f, intArrayOf(0xFFFFF6E0.toInt(), 0xFFFFD08A.toInt(), 0x00FF8C50), floatArrayOf(0f, .4f, .72f), Shader.TileMode.CLAMP)
        sun.setLocalMatrix(Matrix().apply { setScale(f * .46f * .7f, f * .46f * .7f); postTranslate(f * (.18f + .46f * .35f), f * (.22f + .46f * .35f)) })
        p.shader = sun
        c.drawRect(0f, 0f, f, f, p)
        cache.put(s, b)
        return b
    }

    private val sleeves = LruCache<Long, Bitmap>(4)

    /**
     * audiosrc: the sleeve of a source with no artwork of its own (the radio, DAB): a deep blue-green gradient with a
     * soft light and the source's glyph, baked once per size and glyph.
     */
    fun source(size: Int, glyph: CardIcon): Bitmap {
        val s = size.coerceAtLeast(1)
        val key = s.toLong() * 31L + System.identityHashCode(glyph)
        sleeves.get(key)?.let { if (!it.isRecycled) return it }
        val b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val f = s.toFloat()
        c.clipPath(Path().apply { addRoundRect(RectF(0f, 0f, f, f), f * .17f, f * .17f, Path.Direction.CW) })
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, f, f, intArrayOf(0xFF2A8C86.toInt(), 0xFF1B4F7A.toInt(), 0xFF0D1A36.toInt()),
            floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, f, f, p)
        p.shader = RadialGradient(f * .3f, f * .25f, f * .75f, intArrayOf(0x66B8FFF0, 0x00B8FFF0), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, f, f, p)
        p.shader = null
        val ink = iconPaint(0xE6FFFFFF.toInt())
        glyph.drawCentered(c, f / 2f, f / 2f, f * .46f, ink, 1.5f)
        sleeves.put(key, b)
        return b
    }
}

/**
 * Now playing (`musicW`): artwork, title, artist and album, the source chip, progress with times, and previous,
 * play/pause and next. Progress moves on its own between updates: a redraw once a second while playing, none while
 * paused or out of sight. audiosrc: the chip shows the source's glyph, and where the host has a source picker
 * ([CardMedia.sources]) a chevron, and a tap on it opens the picker ([CardAction.MEDIA_SOURCE]); a source with no
 * track title (the radio) shows what it tunes instead. A host can add a second chip left of it ([CardMedia.sound]).
 */
class MusicFace(ctx: Context) : CardFace(ctx) {
    override val parts = GlassDataSource.MEDIA
    override val labelRes = R.string.glass_card_music
    override val ownData get() = true

    private var s: CardMedia? = null
    private val chip = CardTxt(14)
    private var chipIcon: CardIcon? = null // audiosrc
    private var chipOpens = false
    private val chip2 = CardTxt(14)
    /** The second chip's box; empty while it isn't shown. */
    private val chip2R = RectF()
    private var title: CharSequence = ""
    private var artist: CharSequence = ""
    private var albumLine: CharSequence = ""
    private var rawTitle = ""
    private var rawArtist = ""
    private var showAlbumLine = false
    private var albumRoom = false
    private var compactCard = false
    private var tSize = 0f
    private var aSize = 0f
    private var albumGap = 0f
    private var trackGap = 0f
    private var albumBase = 0f
    private val pos = CardTxt(8)
    private val dur = CardTxt(8)
    private var progress = 0f
    private var full = false
    private val st = VStack()
    private var iRow = 0
    private var iCtl = 0
    private val artRect = RectF()
    private val artShadowRect = RectF()
    private val artShadow = SoftGlow()
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val artMatrix = Matrix()
    private var artBitmap: Bitmap? = null
    private var artShaderFor: Bitmap? = null
    private val titleP = textPaint()
    private val artistP = textPaint()
    private val timeP = textPaint()
    private val playFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val playGlow = GlowDot()
    private var trackShader: Shader? = null
    private var textX = 0f
    private var titleBase = 0f
    private var artistBase = 0f
    private var trackL = 0f
    private var trackR = 0f
    private var trackT = 0f
    private var trackH = 0f
    private val ctl = Array(3) { RectF() }
    private var showPrev = true
    private var showNext = true
    private var showTrack = true
    private var hidden = false
    private var lastSec = -1
    private val second = Runnable { onSecond() }

    override fun hasData(data: GlassDataSource) = data.card(CardKeys.MEDIA) != null

    override fun layout() {
        st.reset()
        full = shape == GlassShape.CARD || shape == GlassShape.LARGE
        clearRegions()
        when (shape) {
            GlassShape.PILL -> layoutPill()
            GlassShape.STRIP -> layoutStrip()
            else -> layoutCard()
        }
        playFill.shader = LinearGradient(0f, ctl[1].top, 0f, ctl[1].bottom, t.playTop, t.accent, Shader.TileMode.CLAMP)
        playGlow.set(CardColor.clear(t.glow), t.glow, ctl[1].height() / 2f, if (t.flat) 0f else 30f * u, glowAlpha = .35f)
        for (i in 0..2) if (!ctl[i].isEmpty) region(i, ctl[i])
        trackShader = partnerGlowShader(trackL, max(trackL + 1f, trackR))
        rebuild()
    }

    private fun layoutPill() {
        // the artwork is the tile, inset by the glass's edge; the play key sits on it
        val inset = 6f * u
        artRect.set(inset, inset, w - inset, h - inset)
        val b = min(52f * u, h * .42f)
        ctl[1].set(w / 2f - b / 2f, h / 2f - b / 2f, w / 2f + b / 2f, h / 2f + b / 2f)
        ctl[0].setEmpty(); ctl[2].setEmpty()
        showAlbumLine = false
        albumRoom = false
        showTrack = false
        textX = pad
        type(titleP, SEMIBOLD, 13f)
        titleBase = h - padY
    }

    private fun layoutStrip() {
        val a = h - padY * 2
        artRect.set(pad, padY, pad + a, padY + a)
        textX = artRect.right + 14f * u
        val b = min(52f * u, a)
        val small = b * .82f
        val gap = 10f * u
        val cy = h / 2f
        var x = w - pad
        ctl[2].set(x - small, cy - small / 2f, x, cy + small / 2f); x -= small + gap
        ctl[1].set(x - b, cy - b / 2f, x, cy + b / 2f); x -= b + gap
        ctl[0].set(x - small, cy - small / 2f, x, cy + small / 2f); x -= small + gap
        // a narrow strip keeps play and next
        if (x - textX < 110f * u) { ctl[0].setEmpty(); x = ctl[1].left - gap }
        type(titleP, SEMIBOLD, 19f); type(artistP, SEMIBOLD, 15f); artistP.color = t.ink2
        trackR = x
        trackL = textX
        trackH = 4f * u
        titleBase = cy - 4f * u
        artistBase = cy + 16f * u
        trackT = h - padY - trackH
        showAlbumLine = false
        albumRoom = false
        showTrack = false
        artShadow.clear()
    }

    private fun layoutCard() {
        val compactCard = shape == GlassShape.SQUARE
        val big = shape == GlassShape.LARGE
        val artNat = if (compactCard) 84f else if (big) 150f else 118f
        st.add((if (compactCard) 16f else 18f) * u, 8f * u, 1f)
        iRow = st.add(artNat * u, (if (compactCard) 56f else 76f) * u)
        st.add((if (compactCard) 20f else 22f) * u, 8f * u, 1f)
        iCtl = st.add(68f * u, 48f * u)
        st.solve(padY + headerH(true), h - padY * 2 - headerH(true))
        var artS = st.height(iRow)
        // a wide card's art may not crowd out the words beside it
        artS = min(artS, (w - pad * 2) * .42f)
        artRect.set(pad, st.top(iRow), pad + artS, st.top(iRow) + artS)
        artShadowRect.set(artRect.left, artRect.top + 7f * u, artRect.right, artRect.bottom + 7f * u)
        artShadow.layout(artShadowRect, 20f * u, 30f * u, CardColor.alpha(0xFF000000.toInt(), if (t.light) .25f else .55f))
        textX = artRect.right + (if (compactCard) 16f else 22f) * u
        type(artistP, SEMIBOLD, if (compactCard) 17f else if (big) 22f else 19f); artistP.color = t.ink2
        type(titleP, SEMIBOLD, if (compactCard) 23f else if (big) 36f else 30f)
        type(timeP, BOLD, 15f); timeP.color = t.ink3
        showTrack = true
        val tSize = titleP.textSize
        val aSize = artistP.textSize
        val trackGap = (if (compactCard) 12f else 16f) * u
        val albumGap = aSize * 1.2f + 4f * u
        trackH = (if (compactCard) 5f else 6f) * u
        this.compactCard = compactCard
        this.tSize = tSize
        this.aSize = aSize
        this.albumGap = albumGap
        this.trackGap = trackGap
        // Room is the actual art square, not the row's natural height (art may be capped by width).
        albumRoom = albumOwnLine(artRect.height(), tSize, aSize, albumGap, trackGap, trackH, compactCard, u)
        showAlbumLine = albumRoom
        placeTextBlock(showAlbumLine)
        if (compactCard) {
            trackL = textX
            trackR = min(textX + 150f * u, w - pad)
        } else {
            trackL = textX + timeP.measureText("00:00") + 12f * u
            trackR = min(trackL + (if (big) 300f else 220f) * u, w - pad - timeP.measureText("00:00") - 12f * u)
        }
        // transport, centred under the row
        val cy = st.top(iCtl) + st.height(iCtl) / 2f
        val k = min(1f, st.height(iCtl) / (68f * u))
        val small = 56f * u * k
        val bigC = 68f * u * k
        val gap = 14f * u
        val cx = w / 2f
        ctl[1].set(cx - bigC / 2f, cy - bigC / 2f, cx + bigC / 2f, cy + bigC / 2f)
        ctl[0].set(ctl[1].left - gap - small, cy - small / 2f, ctl[1].left - gap, cy + small / 2f)
        ctl[2].set(ctl[1].right + gap, cy - small / 2f, ctl[1].right + gap + small, cy + small / 2f)
    }

    /** Centres the title/artist/(album)/track block on the art square; album slot only when shown. */
    private fun placeTextBlock(show: Boolean) {
        val blockH = tSize * 1.2f + 4f * u + aSize * 1.2f + (if (show) albumGap else 0f) + trackGap + (if (compactCard) trackH else 18f * u)
        val top = artRect.centerY() - blockH / 2f
        titleBase = top + tSize
        artistBase = top + tSize * 1.2f + 4f * u + aSize
        albumBase = artistBase + albumGap
        trackT = top + tSize * 1.2f + 4f * u + aSize * 1.2f + (if (show) albumGap else 0f) + trackGap
        if (!compactCard) trackT += (18f * u - trackH) / 2f
    }

    override fun bind(data: GlassDataSource, parts: Int): Boolean {
        val n = data.card(CardKeys.MEDIA)
        if (n == s && n != null) return false
        s = n
        rebuild()
        return true
    }

    private fun rebuild() {
        val m = s ?: CardMedia()
        chip.clear()
        val src = m.source
        val header = shape != GlassShape.PILL && shape != GlassShape.STRIP
        if (!src.isNullOrEmpty()) {
            chip.set(if (m.bluetooth) str(if (shape == GlassShape.SQUARE) R.string.glass_card_bt else R.string.glass_card_bluetooth) else src).also {
                val up = it.toString().uppercase(); it.set(up)
            }
        } else if (m.sources) {
            // audiosrc: no source known yet: the chip still opens the picker
            chip.set(str(R.string.glass_card_source).uppercase())
        }
        chipIcon = if (m.bluetooth) CardIcons.bt else kindIcon(m.sourceKind)
        chipOpens = m.sources && header && !chip.isEmpty
        if (chipOpens) {
            val cw = chipWidth(chip, chipIcon, trail = CardIcons.down)
            moveRegion(CHIP, w - pad - cw, padY, w - pad, padY + 30f * u)
        } else {
            moveRegion(CHIP, 0f, 0f, 0f, 0f)
        }
        placeChip2(m.sound.takeIf { header })
        // audiosrc: a source with no track title (the radio) shows what it tunes, over its name where no chip names it
        val detail = m.detail?.takeIf { it.isNotBlank() }
        // Album line only when the layout has room and this track has title, artist and album;
        // recompute bases so a missing album does not reserve an empty slot.
        if (shape != GlassShape.PILL && shape != GlassShape.STRIP) {
            showAlbumLine = albumRoom && !m.title.isNullOrBlank() && !m.artist.isNullOrBlank() && !m.album.isNullOrBlank()
            placeTextBlock(showAlbumLine)
        }
        rawTitle = m.title?.takeIf { it.isNotBlank() } ?: detail ?: str(R.string.glass_card_nothing_playing)
        rawArtist = when {
            m.title.isNullOrBlank() && detail != null -> if (header) "" else src.orEmpty()
            // nothing plays: the music app a tap opens, by name, when the source names one
            m.title.isNullOrBlank() -> if (!src.isNullOrEmpty() && !m.bluetooth) str(R.string.glass_card_open_app, src) else str(R.string.glass_card_open_music)
            m.artist.isNullOrBlank() && detail != null -> detail
            // album on its own line when the layout has room for it; else the combined line below
            showAlbumLine && !m.title.isNullOrBlank() && !m.artist.isNullOrBlank() && !m.album.isNullOrBlank() -> m.artist.orEmpty()
            m.album.isNullOrBlank() -> m.artist.orEmpty()
            m.artist.isNullOrBlank() -> m.album.orEmpty()
            else -> m.artist + " · " + m.album
        }
        showPrev = m.canPrev
        showNext = m.canNext
        val textW = (if (shape == GlassShape.STRIP) trackR - 12f * u else w - pad) - textX
        title = if (shape == GlassShape.PILL) ellipsize(rawTitle, titleP, w - pad * 2 - ctl[1].width() - 8f * u)
        else if (shape == GlassShape.STRIP) ellipsize(rawTitle, titleP, textW)
        else fit(rawTitle, titleP, SEMIBOLD, textW, *(if (shape == GlassShape.SQUARE) floatArrayOf(23f, 21f, 19f) else if (shape == GlassShape.LARGE) floatArrayOf(36f, 32f, 28f) else floatArrayOf(30f, 27f)))
        titleP.color = t.ink
        artist = ellipsize(rawArtist, artistP, textW)
        albumLine = if (showAlbumLine && !m.title.isNullOrBlank() && !m.artist.isNullOrBlank() && !m.album.isNullOrBlank())
            ellipsize(m.album.orEmpty(), artistP, textW) else ""
        artBitmap = m.art?.takeIf { !it.isRecycled }
        layoutArt()
        lastSec = -1
        updateTime(SystemClock.uptimeMillis())
        scheduleSecond()
    }

    /** The second chip goes in what the card's name and the source chip leave: with its words, its glyph alone, or not at all. */
    private fun placeChip2(words: String?) {
        chip2R.setEmpty()
        if (!words.isNullOrBlank()) {
            var right = w - pad
            if (!chip.isEmpty) right -= chipWidth(chip, chipIcon, trail = if (chipOpens) CardIcons.down else null) + 6f * u
            val room = right - nameEnd
            chip2.set(words.uppercase())
            if (chipWidth(chip2, CardIcons.sliders) > room - 12f * u) chip2.clear()
            val cw = chipWidth(chip2, CardIcons.sliders)
            if (cw <= room - 4f * u) chip2R.set(right - cw, padY, right, padY + 30f * u)
        }
        moveRegion(CHIP2, chip2R.left, chip2R.top, chip2R.right, chip2R.bottom)
    }

    private val artShaderRect = RectF()

    private fun layoutArt() {
        val side = max(artRect.width(), artRect.height()).toInt()
        // audiosrc: the radio and DAB have no artwork: their own sleeve, not the track's stand-in
        val sleeve = if (artBitmap == null) when (s?.sourceKind) { "radio" -> CardIcons.radio; "dab" -> CardIcons.dab; else -> null } else null
        val b = artBitmap ?: if (sleeve != null) CardArtwork.source(side, sleeve) else CardArtwork.get(side)
        if (artShaderFor === b && artPaint.shader != null && artShaderRect == artRect) return
        artShaderFor = b
        artShaderRect.set(artRect)
        val sh = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        // centre-crop into the art square
        val scale = max(artRect.width() / b.width, artRect.height() / b.height)
        artMatrix.setScale(scale, scale)
        artMatrix.postTranslate(artRect.left + (artRect.width() - b.width * scale) / 2f, artRect.top + (artRect.height() - b.height * scale) / 2f)
        sh.setLocalMatrix(artMatrix)
        artPaint.shader = sh
    }

    /** The position now, from the last report; false when nothing changed on screen. */
    private fun updateTime(now: Long): Boolean {
        val m = s ?: return false
        var p = m.positionMs
        if (p >= 0 && m.playing && m.positionAtMs > 0) p += ((now - m.positionAtMs) * m.speed).toLong()
        if (m.durationMs > 0) p = p.coerceIn(0, m.durationMs)
        val sec = if (p >= 0) (p / 1000).toInt() else -1
        if (sec == lastSec) return false
        lastSec = sec
        pos.clear(); dur.clear()
        if (sec >= 0) pos.mss(sec)
        if (m.durationMs > 0) dur.mss((m.durationMs / 1000).toInt())
        progress = if (m.durationMs > 0 && p >= 0) p / m.durationMs.toFloat() else 0f
        return true
    }

    private fun scheduleSecond() {
        val v = view ?: return
        v.removeCallbacks(second)
        val m = s ?: return
        if (hidden || !m.playing || m.positionMs < 0) return
        val now = SystemClock.uptimeMillis()
        var p = m.positionMs + ((now - m.positionAtMs) * m.speed).toLong()
        if (p < 0) p = 0
        // the next whole second of the track
        val wait = (1000 - p % 1000) / max(.1f, m.speed)
        v.postDelayed(second, wait.toLong().coerceIn(16L, 1000L) + 4L)
    }

    private fun onSecond() {
        if (updateTime(SystemClock.uptimeMillis())) invalidate()
        scheduleSecond()
    }

    override fun onHidden(hidden: Boolean) {
        this.hidden = hidden
        if (hidden) view?.removeCallbacks(second) else { lastSec = -1; if (updateTime(SystemClock.uptimeMillis())) invalidate(); scheduleSecond() }
    }

    override fun describe(): CharSequence =
        labelText + " " + rawTitle + " " + rawArtist + if (showAlbumLine && !s?.album.isNullOrBlank()) " " + s!!.album else ""

    override fun onTap(id: Int) {
        val m = s
        // audiosrc: the source chip opens the host's source picker
        if (id == CHIP) {
            open(CardAction(CardAction.MEDIA_SOURCE, text = m?.pkg))
            return
        }
        if (id == CHIP2) {
            open(CardAction(CardAction.MEDIA_SOUND, text = m?.pkg))
            return
        }
        if (m == null || m.title.isNullOrBlank() && m.detail.isNullOrBlank() && id == 1) {
            open(CardAction(CardAction.MEDIA_OPEN, text = m?.pkg))
            return
        }
        when (id) {
            0 -> act(id, CardAction(CardAction.MEDIA_PREV, text = m.pkg))
            1 -> act(id, CardAction(CardAction.MEDIA_PLAY_PAUSE, if (m.playing) 0 else 1, text = m.pkg))
            2 -> act(id, CardAction(CardAction.MEDIA_NEXT, text = m.pkg))
        }
    }

    override fun onTapCard(): Boolean = open(CardAction(CardAction.MEDIA_OPEN, text = s?.pkg))

    override fun draw(c: Canvas) {
        val m = s
        val playing = m?.playing == true
        val nowMs = SystemClock.uptimeMillis()
        if (shape != GlassShape.PILL && shape != GlassShape.STRIP) {
            drawLabel(c, true)
            if (!chip.isEmpty) drawChip(c, w - pad, padY, chip, chipIcon, Tone.ACCENT, trail = if (chipOpens) CardIcons.down else null)
            if (!chip2R.isEmpty) {
                drawFeedback(c, chip2R, chip2R.height() / 2f, CHIP2, nowMs)
                drawChip(c, chip2R.right, chip2R.top, chip2, CardIcons.sliders, Tone.ACCENT)
            }
            if (!t.flat) artShadow.draw(c)
        }
        val ar = if (shape == GlassShape.PILL) max(0f, cardRadius - 6f * u) else artRect.width() * .17f
        c.drawRoundRect(artRect, ar, ar, artPaint)
        if (shape == GlassShape.PILL) {
            drawControl(c, 1, playing, nowMs)
            return
        }
        c.drawText(title, 0, title.length, textX, titleBase, titleP)
        if (artist.isNotEmpty()) c.drawText(artist, 0, artist.length, textX, artistBase, artistP)
        if (albumLine.isNotEmpty()) c.drawText(albumLine, 0, albumLine.length, textX, albumBase, artistP)
        if (showTrack && m?.durationMs ?: 0L > 0L) {
            if (full) {
                val cy = trackT + trackH / 2f
                pos.draw(c, textX, timeP.baselineFor(cy), timeP)
                dur.draw(c, trackR + 12f * u, timeP.baselineFor(cy), timeP)
            }
            drawTrack(c, trackL, trackT, trackR, trackT + trackH, progress, null, trackShader)
        }
        for (i in 0..2) if (!ctl[i].isEmpty) drawControl(c, i, playing, nowMs)
    }

    /** audiosrc: the glyph of a source kind (AudioSources' wire words); null where the chip shows none. */
    private fun kindIcon(kind: String?): CardIcon? = when (kind) {
        "radio" -> CardIcons.radio
        "dab" -> CardIcons.dab
        "bluetooth" -> CardIcons.bt
        "usb" -> CardIcons.usb
        "local" -> CardIcons.local
        "carplay", "androidauto" -> CardIcons.projection
        "app", "media" -> CardIcons.note
        else -> null
    }

    private fun drawControl(c: Canvas, i: Int, playing: Boolean, nowMs: Long) {
        val r = ctl[i]
        if (i == 1) {
            if (!t.flat) playGlow.draw(c, r.centerX(), r.centerY())
            c.drawRoundRect(r, r.height() / 2f, r.height() / 2f, playFill)
            drawFeedback(c, r, r.height() / 2f, i, nowMs)
            icon.color = t.playInk
            (if (playing) CardIcons.pause else CardIcons.play).drawCentered(c, r.centerX(), r.centerY(), r.height() * .38f, icon)
            return
        }
        val enabled = if (i == 0) showPrev else showNext
        val rad = min(18f * u, r.height() / 2f)
        fill.color = t.fillCtl
        c.drawRoundRect(r, rad, rad, fill)
        stroke.color = t.etch
        c.drawRoundRect(r.left + .5f, r.top + .5f, r.right - .5f, r.bottom - .5f, rad, rad, stroke)
        drawFeedback(c, r, rad, i, nowMs)
        icon.color = if (enabled) t.ink else t.ink3
        (if (i == 0) CardIcons.prev else CardIcons.next).drawCentered(c, r.centerX(), r.centerY(), r.height() * .43f, icon)
    }

    internal companion object {
        /** audiosrc: the source chip's tap target (the transport keys are 0..2). */
        const val CHIP = 3
        /** The second chip's. */
        const val CHIP2 = 4
        /** True when the art square fits title, artist, album line and track; decided once per layout. */
        fun albumOwnLine(artH: Float, titleSize: Float, artistSize: Float, albumGap: Float,
                trackGap: Float, trackH: Float, compact: Boolean, u: Float): Boolean =
            artH >= titleSize * 1.2f + 4f * u + artistSize * 1.2f + albumGap + trackGap + (if (compact) trackH else 18f * u)
    }
}
