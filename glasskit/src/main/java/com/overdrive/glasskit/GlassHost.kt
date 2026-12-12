package com.overdrive.glasskit

import android.content.Context
import android.graphics.Point
import com.overdrive.app.overlay.glass.GlassBatteryView
import com.overdrive.app.overlay.glass.GlassChargingView
import com.overdrive.app.overlay.glass.GlassControlsView
import com.overdrive.app.overlay.glass.GlassCustomView
import com.overdrive.app.overlay.glass.GlassDriveView
import com.overdrive.app.overlay.glass.GlassDynamicsView
import com.overdrive.app.overlay.glass.GlassEnv
import com.overdrive.app.overlay.glass.GlassPowerView
import com.overdrive.app.overlay.glass.GlassRoadSenseView
import com.overdrive.app.overlay.glass.GlassSeatsView
import com.overdrive.app.overlay.glass.GlassShortcutsView
import com.overdrive.app.overlay.glass.GlassStrings
import com.overdrive.app.overlay.glass.GlassTheme
import com.overdrive.app.overlay.glass.GlassTicker
import com.overdrive.app.overlay.glass.GlassTripView
import com.overdrive.app.overlay.glass.GlassWidgetView
import com.overdrive.app.overlay.glass.GlassWidgets
import com.overdrive.glasskit.card.CardAge
import com.overdrive.glasskit.card.CardCatalog
import com.overdrive.glasskit.card.CardStyle
import com.overdrive.glasskit.card.GlassBackdrop
import com.overdrive.glasskit.card.GlassCardActions
import com.overdrive.glasskit.card.GlassCardTokens
import com.overdrive.glasskit.card.GlassCardView
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hosts glass widgets anywhere but the app's widgets overlay (the home launcher, a preview): it makes them
 * by id, feeds them from a [GlassDataSource], switches them between night and day, drives them all from
 * one [GlassTicker] that idles while nothing moves, stops every bit of work while [pause]d, and can cap
 * their frame rate. Main thread only.
 *
 * The widgets are plain Views that the host's own layout places: [GlassWidgetSpec] says which grid
 * shapes and spans each one takes, [fit] sizes one for its box and [place] centres its glass there. A
 * widget draws its soft shadow outside its glass (see [GlassWidgetView.PAD_L] and its siblings), so the
 * parent must not clip its children.
 *
 * ```
 * val host = GlassHost(activity, data = feed, docs = myWidgets)
 * val battery = host.create("battery")!!       // built-in ids: GlassWidgets.IDS
 * val mine = host.create("custom:k3v9…")        // a Widget Builder widget from [docs]
 * grid.addView(battery); GlassHost.fit(battery, cellW, cellH)
 * onStart → host.resume(); onStop → host.pause(); onDestroy → host.release()
 * recording → host.minFrameIntervalNanos = profile.frameIntervalNanos
 * ```
 *
 * @param context an Activity's context for the launcher's language; [localize] maps it otherwise (as
 *   the overlay passes AppLocaleContext).
 * @param ticker shared with another host on the same screen, so one frame callback drives them all; it
 *   pauses with whichever of them pauses, so share it only between hosts that are shown and hidden together.
 */
class GlassHost(
    private val context: Context,
    val data: GlassDataSource,
    val docs: GlassDocSource = GlassDocSource.NONE,
    night: GlassNightSource = GlassNightSource.system(context),
    val ticker: GlassTicker = GlassTicker(),
    private val localize: (Context) -> Context = { it },
) {
    /** The state every widget here reads. Change it through the host, which tells the widgets. */
    val env = GlassEnv()

    /** Handles the interactive widgets' presses (vehicle controls, shortcut keys, seat positions); none by default. */
    var actions: GlassActions? = null
        set(v) { field = v; for (i in hosted.indices) wire(hosted[i].view) }

    /**
     * A custom widget's doc changed or went away in [docs]: [old] (already released) should give its place to
     * [replacement], or to nothing when it is null. Without this callback the old widget simply stays.
     */
    var onReplace: ((id: String, old: GlassWidgetView, replacement: GlassWidgetView?) -> Unit)? = null

    var paused = false
        private set

    // ── home grid cards (com.overdrive.glasskit.card) ─────────────────────────

    /** The grid's look for its cards; a theme or accent change hands in new tokens. */
    var cardTokens: GlassCardTokens = GlassCardTokens.NIGHT
        set(v) { if (field !== v) { field = v; forCards { it.tokens = v } } }

    /** The frosted wallpaper the cards show through; null is plain glass. */
    var cardBackdrop: GlassBackdrop? = null
        set(v) { if (field !== v) { field = v; forCards { it.backdrop = v } } }

    /**
     * The frosted wallpaper a card with no glass behind it reads its ink's tone from (light or dark by what is under it):
     * a host that draws its own glass under the cards, and so gives them no [cardBackdrop], still gives them this. Null:
     * [cardBackdrop].
     */
    var cardTone: GlassBackdrop? = null
        set(v) { if (field !== v) { field = v; forCards { it.tone = v } } }

    /** Device px per design px for the cards (the launcher's mock-to-screen scale); the density by default. */
    var cardUnit: Float = context.resources.displayMetrics.density
        set(v) { if (field != v && v > 0f) { field = v; forCards { it.unit = v } } }

    /** Where the cards' controls go; none refuses every press. */
    var cardActions: GlassCardActions? = null
        set(v) { field = v; forCards { it.actions = v } }

    private inline fun forCards(block: (GlassCardView) -> Unit) {
        for (i in hosted.indices) (hosted[i].view as? GlassCardView)?.let(block)
    }

    private var nightSource = night
    private var released = false
    private val hosted = ArrayList<Hosted>(12)
    private var lastDriveSampleAt = 0L
    private var lastDynamicsSampleAt = 0L

    // [fromDocs]: made from [docs], so a change there replaces it
    private class Hosted(val view: GlassWidgetView, val id: String, val fromDocs: Boolean)

    private val dataListener = object : GlassDataListener {
        override fun onChanged(parts: Int) {
            if (paused || released) return
            if (parts and GlassDataSource.CAR != 0) syncCar()
            for (i in hosted.indices) bind(hosted[i].view, parts, animate = true)
        }

        override fun onSample(uptimeMs: Long, kmh: Float, kw: Float, accelPct: Float, brakePct: Float, motorRpm: Float) {
            if (paused || released) return
            // cards show the figures as they come (≤ 20 Hz); each redraws only when what it shows changed
            for (i in hosted.indices) (hosted[i].view as? GlassCardView)?.sample(uptimeMs, kmh, kw)
            // the drive trace keeps its once-a-second spacing and dynamics its four a second, however fast samples come
            val driveDue = uptimeMs - lastDriveSampleAt >= DRIVE_SAMPLE_MS || uptimeMs < lastDriveSampleAt
            val dynamicsDue = uptimeMs - lastDynamicsSampleAt >= DYNAMICS_SAMPLE_MS || uptimeMs < lastDynamicsSampleAt
            if (!driveDue && !dynamicsDue) return
            if (driveDue) lastDriveSampleAt = uptimeMs
            if (dynamicsDue) lastDynamicsSampleAt = uptimeMs
            for (i in hosted.indices) {
                when (val v = hosted[i].view) {
                    is GlassDriveView -> if (driveDue) v.addSample(uptimeMs, kw, kmh)
                    is GlassDynamicsView -> if (dynamicsDue) v.addSample(uptimeMs, kmh, kw, accelPct, brakePct, motorRpm)
                    is GlassCustomView -> if (driveDue) data.signals()?.let { v.addSample(uptimeMs, it) }
                    is GlassCardView -> {}
                }
            }
        }
    }

    private val docsListener = GlassDocSource.Listener { ids -> if (!released) docsChanged(ids) }

    // the readings' caption changes by itself (they turn old, a new day comes): [scheduleAge] posts this for then
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val ageTick = Runnable {
        if (paused || released) return@Runnable
        if (updateCaption()) forCards { it.invalidate() }
        scheduleAge()
    }

    init {
        GlassStrings.attach(context, localize)
        // The cards' decimal separator follows the host's language from the start, not only after a change (a host
        // made anew in another per-app language would keep the previous one's).
        val lang = try { localize(context) } catch (t: Throwable) { context }
        com.overdrive.glasskit.card.CardTxt.localeChanged(lang.resources.configuration.locales[0])
        env.theme = GlassTheme.of(nightSource.isNight())
        syncCar()
        data.addListener(dataListener)
        docs.addListener(docsListener)
    }

    // ── making widgets ───────────────────────────────────────────────────────

    /**
     * A new widget for [id]: a built-in one ([GlassWidgets.IDS]) or a custom or ready-made one whose doc [docs]
     * holds ("custom:…", "bundled:…"), bound to what [data] has now. Null for an unknown id or a missing doc.
     */
    fun create(id: String): GlassWidgetView? {
        if (released) return null
        if (GlassWidgets.isCustom(id)) { if (docs.doc(id) == null) return null } else if (id !in GlassWidgets.IDS) return null
        return adopt(GlassWidgets.create(id, context, env, ticker, docs), id, fromDocs = GlassWidgets.isCustom(id))
    }

    /**
     * A widget for a home grid's [span]: a card of kind [id] ([CardCatalog], the glass widgets' ids included) laid out
     * for that span in the grid's look, or, for a custom or ready-made id, the Widget Builder widget itself, which
     * keeps its own design and scales whole (size it with [fit] and [place]). Null for an unknown id or a missing doc.
     */
    fun create(id: String, span: GlassSpan): GlassWidgetView? {
        if (released) return null
        if (GlassWidgets.isCustom(id)) return create(id)
        val face = CardCatalog.face(id, context) ?: return null
        val card = GlassCardView(context, env, ticker, id, face, span)
        card.tokens = cardTokens
        card.backdrop = cardBackdrop
        card.tone = cardTone
        card.unit = cardUnit
        card.actions = cardActions
        return adopt(card, id, fromDocs = false)
    }

    /** Moves a card to [span] (an edit-mode resize, a mode switch); its layout follows. */
    fun setSpan(view: GlassWidgetView, span: GlassSpan) {
        (view as? GlassCardView)?.span = span
    }

    /** The owner's [style] for a card (its glass, the Clock's type); a Widget Builder widget keeps its own design. */
    fun setStyle(view: GlassWidgetView, style: CardStyle) {
        (view as? GlassCardView)?.style = style
    }

    /**
     * A Widget Builder widget straight from its doc JSON: an entry's `doc` from `GET /api/widgets/custom`, or a
     * bundled template file. [id] names it in logs (core's entries are "custom:" + their id). Null when the doc
     * doesn't validate. It isn't in [docs], so [onReplace] never fires for it.
     */
    fun createCustom(docJson: String, id: String = GlassWidgets.CUSTOM + "preview"): GlassWidgetView? {
        if (released) return null
        val doc = GlassDocRegistry.parse(docJson, id) ?: return null
        return adopt(GlassCustomView(context, env, ticker, doc), id, fromDocs = false)
    }

    private fun adopt(v: GlassWidgetView, id: String, fromDocs: Boolean): GlassWidgetView {
        // a home's widgets never fog: with core away they keep their look (env.carLive, env.readingsCaption)
        hosted.add(Hosted(v, id, fromDocs))
        wire(v)
        bind(v, GlassDataSource.ALL, animate = false)
        return v
    }

    /** The id [view] was made for, or null when it isn't this host's. */
    fun idOf(view: GlassWidgetView): String? {
        for (i in hosted.indices) if (hosted[i].view === view) return hosted[i].id
        return null
    }

    /**
     * Whether [data] has a value for what [view] shows. One without shows its empty face (no figures, an empty
     * cell), so a launcher shows its connecting state there instead. Drive dynamics lives on samples alone.
     */
    fun hasData(view: GlassWidgetView): Boolean = when (view) {
        is GlassBatteryView -> data.battery() != null
        is GlassChargingView -> data.charging() != null
        is GlassTripView -> data.trip() != null
        is GlassDriveView -> data.drive() != null
        is GlassPowerView -> data.power() != null
        is GlassControlsView -> data.controls() != null
        is GlassRoadSenseView -> data.road() != null
        is GlassShortcutsView -> data.shortcuts() != null
        is GlassSeatsView -> data.seats() != null
        is GlassCustomView -> data.signals() != null
        is GlassCardView -> view.hasData(data)
        else -> true
    }

    /** Every widget this host made and hasn't released, in the order made. */
    fun widgets(): List<GlassWidgetView> = hosted.map { it.view }

    /** Stops [view] ticking and frees its baked layers; take it out of its parent first. */
    fun release(view: GlassWidgetView) {
        for (i in hosted.indices) if (hosted[i].view === view) { hosted.removeAt(i); break }
        view.release()
    }

    /** Lets go of everything: the feed, the docs, every widget and the ticker's callback. */
    fun release() {
        if (released) return
        released = true
        main.removeCallbacks(ageTick)
        data.removeListener(dataListener)
        docs.removeListener(docsListener)
        for (i in hosted.indices) hosted[i].view.release()
        hosted.clear()
        ticker.stop()
    }

    // ── lifecycle ────────────────────────────────────────────────────────────

    /**
     * The host went out of sight: the feed is unsubscribed, the ticker stops and no loop runs, whatever asks
     * for frames. Baked layers stay, so [resume] draws at once.
     */
    fun pause() {
        if (paused || released) return
        paused = true
        main.removeCallbacks(ageTick)
        data.removeListener(dataListener)
        env.hidden = true
        ticker.pause()
        for (i in hosted.indices) hosted[i].view.envChanged()
    }

    /** Back in sight: catches up with the feed and the theme without animating, then frames may run again. */
    fun resume() {
        if (!paused || released) return
        paused = false
        env.hidden = false
        data.addListener(dataListener)
        refreshTheme()
        syncCar()
        for (i in hosted.indices) bind(hosted[i].view, GlassDataSource.ALL, animate = false)
        ticker.resume()
        for (i in hosted.indices) hosted[i].view.envChanged()
    }

    /**
     * At most one frame per this many nanoseconds for every widget here (FidelityGate's frame interval while
     * core records, or under thermal pressure); 0 runs at the display's rate. Widgets keep moving in real time.
     */
    var minFrameIntervalNanos: Long
        get() = ticker.minFrameIntervalNanos
        set(v) { ticker.minFrameIntervalNanos = v }

    // ── theme, language and settings ─────────────────────────────────────────

    /** Night or day from now on comes from [source]; switches at once if it says otherwise. */
    fun setNightSource(source: GlassNightSource) {
        nightSource = source
        refreshTheme()
    }

    /** Always night or always day. */
    fun setNight(night: Boolean) = setNightSource(GlassNightSource.fixed(night))

    /**
     * Asks the night source again (call it on a configuration change, or when the launcher's theme pick changes).
     * A switch re-bakes each widget's static layers once, for the [GlassTheme] tokens of the new mode; the glass
     * engine has no cross-fade of its own.
     */
    fun refreshTheme() {
        if (released) return
        val n = nightSource.isNight()
        if (env.theme.night == n) return
        env.theme = GlassTheme.of(n)
        // custom widgets' colour expressions read the theme: every one runs again, as in the overlay
        val values = data.signals()
        for (i in hosted.indices) {
            val v = hosted[i].view
            v.themeChanged()
            if (v is GlassCustomView && values != null) v.bind(values, animate = false, force = true)
        }
    }

    val night: Boolean get() = env.theme.night

    /** The language changed: labels are looked up again and every widget redraws with them. */
    fun relocalize() {
        if (released) return
        GlassStrings.attach(context, localize)
        // the cards' separator follows the host's language, as in init, before they lay out again
        val lang = try { localize(context) } catch (t: Throwable) { context }
        com.overdrive.glasskit.card.CardTxt.localeChanged(lang.resources.configuration.locales[0])
        updateCaption()
        for (i in hosted.indices) hosted[i].view.themeChanged()
    }

    /** Ambient and drive loops stop and every change lands at once. */
    var reduceMotion: Boolean
        get() = env.reduceMotion
        set(v) {
            if (env.reduceMotion == v) return
            env.reduceMotion = v
            for (i in hosted.indices) hosted[i].view.envChanged()
        }

    /**
     * lv2-weather: the host is short of GPU (FidelityGate below full: core records, a warm head unit, low memory):
     * ambient scenes such as the weather sky run slower and lighter.
     */
    var lowFidelity: Boolean
        get() = env.lowFidelity
        set(v) {
            if (env.lowFidelity == v) return
            env.lowFidelity = v
            for (i in hosted.indices) hosted[i].view.envChanged()
        }

    /**
     * lv2-weather: someone is using the screen (a touch, the home coming into view): ambient scenes run for [holdMs]
     * more, then hold still until the next wake. Cheap to call on every touch.
     */
    fun wakeAmbient(holdMs: Long) {
        val now = android.os.SystemClock.uptimeMillis()
        val expired = env.ambientUntilMs != 0L && now >= env.ambientUntilMs
        env.ambientUntilMs = now + holdMs
        ambientHoldMs = holdMs
        if (expired) for (i in hosted.indices) hosted[i].view.envChanged()
    }

    // lv2-weather: the last wake's hold, given again when a drive ends (nobody touches the screen while driving)
    private var ambientHoldMs = 0L

    /**
     * The home rests its ambient scenes (the weather sky, a Widget Builder pulse) while the car is off and nobody uses
     * it: they hold still on the frame they show and go on from it once let go ([GlassEnv.ambientHeld]). Apart from that,
     * the ambient rules above stay as they are.
     */
    var ambientHeld: Boolean
        get() = env.ambientHeld
        set(v) {
            if (env.ambientHeld == v) return
            env.holdAmbient(v, android.os.SystemClock.uptimeMillis())
            for (i in hosted.indices) hosted[i].view.envChanged()
        }

    /**
     * lv2-weather: ambient scenes such as the weather sky keep moving while driving, at their slowest rate (on by
     * default); off, they hold still while driving.
     */
    var ambientWhileDriving: Boolean
        get() = env.ambientWhileDriving
        set(v) {
            if (env.ambientWhileDriving == v) return
            env.ambientWhileDriving = v
            for (i in hosted.indices) hosted[i].view.envChanged()
        }

    /** The Clock card's hours: 24 (true) or 12 (false), or null to follow Android's setting. */
    var clock24: Boolean?
        get() = env.clock24
        set(v) {
            if (env.clock24 == v) return
            env.clock24 = v
            clockChanged()
        }

    /**
     * The time's format, the wall clock or its zone changed (or a debug pin): the Clock cards format the time again now,
     * not at their next minute.
     */
    fun clockChanged() {
        if (updateCaption()) forCards { it.invalidate() } // the readings' "As of" caption, in the new hours
        forCards { if (it.face is com.overdrive.glasskit.card.ClockFace) it.relocalize() }
    }

    /** The glass body's opacity, 0.7–0.95 as the overlay offers it (0.82 by default). */
    var tint: Float
        get() = env.tint
        set(v) {
            val t = v.coerceIn(0.7f, 0.95f)
            if (env.tint == t) return
            env.tint = t
            for (i in hosted.indices) hosted[i].view.invalidate()
        }

    /**
     * Tyre pressures in [tyreUnit] ("bar", "psi" or "kpa", the app's notification setting) and distances,
     * speeds and heights in miles when [miles]; lv2-units: the cards' temperatures in °F when [fahrenheit].
     * Re-applies every figure in the new units.
     */
    fun setUnits(tyreUnit: String, miles: Boolean, fahrenheit: Boolean = env.fahrenheit) {
        val unitsChanged = env.units != tyreUnit
        val milesChanged = env.miles != miles
        val tempChanged = env.fahrenheit != fahrenheit
        if (!unitsChanged && !milesChanged && !tempChanged) return
        env.units = tyreUnit
        env.miles = miles
        env.fahrenheit = fahrenheit
        for (i in hosted.indices) {
            when (val v = hosted[i].view) {
                is GlassBatteryView, is GlassTripView, is GlassDriveView, is GlassRoadSenseView ->
                    if (milesChanged) bind(v, GlassDataSource.ALL, animate = false, force = true)
                is GlassPowerView -> if (unitsChanged) bind(v, GlassDataSource.ALL, animate = false, force = true)
                is GlassCustomView -> bind(v, GlassDataSource.ALL, animate = false, force = true)
                is GlassCardView -> v.unitsChanged() // lv2-units: every face formats again, the ones that bind once too
            }
        }
    }

    // ── binding ──────────────────────────────────────────────────────────────

    /**
     * The car's state every widget reads: driving, whether its readings come live, whether core is away, and when the
     * readings were taken. Nothing fogs while core is away: every widget keeps its look, what says the car is doing
     * something now holds still ([GlassEnv.carLive]) and the cards caption old readings with their time.
     */
    private fun syncCar() {
        val driving = data.driving()
        val live = data.live()
        val away = data.offline()
        val at = data.readingsAtMs()
        val drivingChanged = env.driving != driving
        // the readings' time alone matters only through the caption (it moves with every update while live)
        val carChanged = env.carLive != live || env.coreOffline != away
        env.driving = driving
        env.carLive = live
        env.coreOffline = away
        env.readingsAtMs = at
        val captionChanged = updateCaption()
        // lv2-weather: a drive's end counts as use, so a sky that moved all the way doesn't stop as the car parks
        if (drivingChanged && !driving && ambientHoldMs > 0L && env.ambientUntilMs != 0L) {
            env.ambientUntilMs = android.os.SystemClock.uptimeMillis() + ambientHoldMs
        }
        if (drivingChanged || carChanged || captionChanged) for (i in hosted.indices) hosted[i].view.envChanged()
        scheduleAge()
    }

    // ── the readings' age ────────────────────────────────────────────────────

    /** The cards' caption for the readings now ([CardAge]): "As of 18:42" while core is away and they are old; true when it changed. */
    private fun updateCaption(): Boolean {
        val now = System.currentTimeMillis()
        var text = ""
        var short = ""
        if (CardAge.captioned(env.coreOffline, env.readingsAtMs, now)) {
            val is24 = env.clock24 ?: android.text.format.DateFormat.is24HourFormat(context)
            val zone = java.util.TimeZone.getDefault()
            text = GlassStrings.get(com.overdrive.glasskit.R.string.glass_card_as_of,
                CardAge.time(env.readingsAtMs, now, is24, zone, GlassStrings.locale))
            short = CardAge.shortTime(env.readingsAtMs, now, is24, zone, GlassStrings.locale)
        }
        if (text == env.readingsCaption && short == env.readingsCaptionShort) return false
        env.readingsCaption = text
        env.readingsCaptionShort = short
        return true
    }

    /** The caption changes by itself (the readings turn old, a new day comes): a check is posted for then. */
    private fun scheduleAge() {
        main.removeCallbacks(ageTick)
        if (paused || released || !env.coreOffline) return
        val now = System.currentTimeMillis()
        val next = CardAge.nextChangeMs(env.coreOffline, env.readingsAtMs, now, java.util.TimeZone.getDefault())
        if (next == CardAge.NEVER) return
        main.postDelayed(ageTick, (next - now + 500L).coerceIn(1_000L, AGE_CHECK_MAX_MS))
    }

    // the parts of [parts] that [v] shows, from the source; a part it has no value for is left as it is
    private fun bind(v: GlassWidgetView, parts: Int, animate: Boolean, force: Boolean = false) {
        when (v) {
            is GlassBatteryView -> if (parts and GlassDataSource.BATTERY != 0) data.battery()?.let { v.bind(it, animate, force) }
            is GlassChargingView -> if (parts and GlassDataSource.CHARGING != 0) data.charging()?.let { v.bind(it, animate, force) }
            is GlassTripView -> if (parts and GlassDataSource.TRIP != 0) data.trip()?.let { v.bind(it, animate, force) }
            is GlassDriveView -> if (parts and GlassDataSource.DRIVE != 0) data.drive()?.let { v.bind(it, animate, force) }
            is GlassPowerView -> if (parts and GlassDataSource.POWER != 0) data.power()?.let { v.bind(it, animate, force) }
            is GlassControlsView -> if (parts and GlassDataSource.CONTROLS != 0) data.controls()?.let { v.bind(it, animate) }
            is GlassRoadSenseView -> if (parts and GlassDataSource.ROAD != 0) data.road()?.let { v.bind(it, animate, force) }
            is GlassShortcutsView -> if (parts and GlassDataSource.SHORTCUTS != 0) data.shortcuts()?.let { v.bind(it, animate) }
            is GlassSeatsView -> if (parts and GlassDataSource.SEATS != 0) data.seats()?.let { v.bind(it, animate) }
            is GlassCustomView -> if (parts and GlassDataSource.SIGNALS != 0) data.signals()?.let { v.bind(it, animate, force) }
            is GlassCardView -> v.bindData(data, parts)
        }
    }

    // while the car's readings aren't live nothing goes to it: a press is answered "not done" at once, never sent later
    private fun wire(v: GlassWidgetView) {
        val a = actions
        when (v) {
            is GlassControlsView -> v.onCommand = if (a == null) null else { cmd, done -> if (env.carLive) a.command(cmd, done) else done(false) }
            is GlassShortcutsView -> {
                v.onRun = if (a == null) null else { slot, id, done -> if (env.carLive) a.runShortcut(slot, id, done) else done(false) }
                v.onEdit = if (a == null) null else { slot -> a.editShortcut(slot) }
            }
            is GlassSeatsView -> {
                v.onApply = if (a == null) null else { id -> if (env.carLive) a.applySeat(id) }
                v.onMore = if (a == null) null else { -> a.moreSeats() }
            }
        }
    }

    // the widgets made from a doc that changed are taken out first, since their replacements join the list's end
    private fun docsChanged(ids: Set<String>) {
        var gone: ArrayList<Hosted>? = null
        var i = 0
        while (i < hosted.size) {
            val h = hosted[i]
            if (h.fromDocs && h.id in ids) { hosted.removeAt(i); (gone ?: ArrayList<Hosted>(2).also { gone = it }).add(h) } else i++
        }
        val list = gone ?: return
        for (h in list) {
            val sizeK = h.view.sizeK
            h.view.release()
            val next = create(h.id)?.also { it.sizeK = sizeK }
            onReplace?.invoke(h.id, h.view, next)
        }
    }

    companion object {
        private const val DRIVE_SAMPLE_MS = 900L
        private const val DYNAMICS_SAMPLE_MS = 250L
        /** The longest wait between checks of the readings' caption (the clock may be set meanwhile). */
        private const val AGE_CHECK_MAX_MS = 15 * 60_000L

        /**
         * Sizes [view] for a [boxW]×[boxH] px box: its glass as large as fits at its design aspect, between
         * [GlassWidgetSpec.MIN_SCALE] and [maxScale] of its design size (at the global scale 1). Returns the scale.
         */
        fun fit(view: GlassWidgetView, boxW: Int, boxH: Int, maxScale: Float = GlassWidgetSpec.MAX_SCALE): Float {
            val density = view.resources.displayMetrics.density
            val k = min(boxW / (view.baseW * density), boxH / (view.baseH * density))
                .coerceIn(GlassWidgetSpec.MIN_SCALE, maxScale)
            view.sizeK = k
            return k
        }

        /**
         * Where [view] goes for its glass to sit centred in a [boxW]×[boxH] px box: its left and top relative to
         * the box's, into [out]. From the view's measured size, so call it from onLayout: a widget that changes
         * shape (RoadSense shrinks to a pill on a clear road) measures again, and stays centred while it morphs.
         */
        fun place(view: GlassWidgetView, boxW: Int, boxH: Int, out: Point) {
            val u = view.unitPx
            out.x = ((boxW - view.measuredWidth) / 2f + (GlassWidgetView.PAD_R - GlassWidgetView.PAD_L) * u / 2f).roundToInt()
            out.y = ((boxH - view.measuredHeight) / 2f + (GlassWidgetView.PAD_B - GlassWidgetView.PAD_T) * u / 2f).roundToInt()
        }
    }
}

/**
 * What a host does when a hosted widget is pressed. Every callback comes on the main thread; each `done`
 * must be called back on the main thread, once. Without actions the widgets show their keys but do nothing.
 */
interface GlassActions {
    /** A vehicle-controls key: send [command]; [done] says whether the car carried it out. */
    fun command(command: GlassControlsView.Command, done: (Boolean) -> Unit) = done(false)

    /** Shortcut key [slot] runs automation [id]; [done] gets true (it ran), false (it failed) or null (it no longer exists). */
    fun runShortcut(slot: Int, id: String, done: (Boolean?) -> Unit) = done(false)

    /** A long press on key [slot]: let the user pick its automation. */
    fun editShortcut(slot: Int) {}

    /** Move the seat to the saved position [id]. */
    fun applySeat(id: String) {}

    /** Show every saved seat position. */
    fun moreSeats() {}
}
