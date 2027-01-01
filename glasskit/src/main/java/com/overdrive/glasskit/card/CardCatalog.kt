package com.overdrive.glasskit.card

import android.content.Context
import androidx.annotation.StringRes
import com.overdrive.glasskit.GlassShape
import com.overdrive.glasskit.GlassSpan
import com.overdrive.glasskit.R

/**
 * Every home grid card kind: its id (the layouts' wire id), name, the shapes it lays out for, the span it is
 * dropped at, and its face. The glass widgets' ids ("battery", "charging", "trip", ...) are kinds here too: the grid
 * shows them in its own look at any span, while the app's overlay keeps their original glass. An app tile's id is
 * [APP_PREFIX] plus its package; a Car value tile's [VALUE_PREFIX] plus its reading's key
 * (com.overdrive.glasskit.car.CarSignals), a Car control tile's [CONTROL_PREFIX] plus its control's id (CarControls).
 */
object CardCatalog {
    enum class Group {
        /** One of the glass widgets, in the grid's look. */
        GLASS,
        /** A kind only the home grid has. */
        NEW,
    }

    class Kind(
        val id: String,
        @StringRes val labelRes: Int,
        val group: Group,
        /** The shapes this kind lays out for; the grid offers spans of these. */
        val shapes: Set<GlassShape>,
        /** Where it goes when dropped on the grid. */
        val preferred: GlassSpan,
        /** The largest span it still uses well. */
        val maxCols: Int = 12,
        val maxRows: Int = 4,
        /**
         * The looks an owner can pick for this kind ([CardStyle]): no glass behind it ([CardStyle.Option.GLASS]) only
         * for a kind of large figures and few words, which stays legible on a photo with its halo alone; a dense card,
         * or one whose controls need the glass to be seen and pressed, keeps its glass. None for most.
         */
        val styles: Set<CardStyle.Option> = emptySet(),
        internal val face: (Context) -> CardFace,
    ) {
        fun allows(span: GlassSpan): Boolean =
            span.cols <= maxCols && span.rows <= maxRows && CardFace.shapeOf(span.cols, span.rows) in shapes

        override fun toString() = id
    }

    const val APP_PREFIX = "app:"
    /** Car values: "value:<key>", a catalog reading's key (CarSignals). */
    const val VALUE_PREFIX = "value:"
    /** Car controls: "control:<id>", a catalog control's id (CarControls). */
    const val CONTROL_PREFIX = "control:"

    private val ALL_SHAPES = setOf(GlassShape.PILL, GlassShape.STRIP, GlassShape.SQUARE, GlassShape.CARD, GlassShape.LARGE)
    private val NO_PILL = setOf(GlassShape.STRIP, GlassShape.SQUARE, GlassShape.CARD, GlassShape.LARGE)
    private val WIDE = setOf(GlassShape.STRIP, GlassShape.CARD, GlassShape.LARGE)
    private val TILES = setOf(GlassShape.PILL, GlassShape.STRIP, GlassShape.SQUARE)

    private fun span(c: Int, r: Int) = GlassSpan(c, r)

    /** No glass behind it: its large figures on the wallpaper. */
    private val BARE = setOf(CardStyle.Option.GLASS)
    /** The Clock: every look of its own ([CardStyle]); another kind's option (the Trip card's) is not the Clock's. */
    private val CLOCK_STYLES = setOf(CardStyle.Option.GLASS, CardStyle.Option.WEIGHT, CardStyle.Option.ALIGN,
        CardStyle.Option.DATE, CardStyle.Option.AM_PM, CardStyle.Option.COLOUR)

    val KINDS: List<Kind> = listOf(
        // the glass widgets
        Kind("battery", R.string.glass_card_battery, Group.GLASS, ALL_SHAPES, span(5, 2), styles = BARE, face = ::BatteryFace),
        Kind("charging", R.string.glass_card_charging, Group.GLASS, ALL_SHAPES, span(7, 2), face = ::ChargingFace),
        Kind("trip", R.string.glass_card_trip, Group.GLASS, ALL_SHAPES, span(5, 2),
            styles = setOf(CardStyle.Option.TRIP_DETAILS), face = ::TripFace),
        Kind("drive", R.string.glass_card_drive_live, Group.GLASS, setOf(GlassShape.PILL, GlassShape.STRIP, GlassShape.CARD, GlassShape.LARGE), span(4, 2), face = ::DriveFace),
        Kind("dynamics", R.string.glass_card_dynamics, Group.GLASS, ALL_SHAPES, span(3, 2), face = ::DynamicsFace),
        Kind("roadsense", R.string.glass_card_roadsense, Group.GLASS, NO_PILL, span(3, 2), maxRows = 3, face = ::RoadFace),
        Kind("power", R.string.glass_card_power, Group.GLASS, ALL_SHAPES, span(3, 2), styles = BARE, face = ::PowerFace),
        // small (a 2×2 square), medium (a card) and large (the car from above beside the keys), and a strip
        Kind("controls", R.string.glass_card_controls, Group.GLASS, NO_PILL, span(5, 2), maxRows = 4, face = ::ControlsFace),
        Kind("shortcuts", R.string.glass_card_shortcuts, Group.GLASS, setOf(GlassShape.PILL, GlassShape.STRIP, GlassShape.SQUARE, GlassShape.CARD), span(3, 2), maxRows = 3, face = ::ShortcutsFace),
        Kind("seats", R.string.glass_card_seats, Group.GLASS, setOf(GlassShape.STRIP, GlassShape.SQUARE, GlassShape.CARD), span(3, 2), maxRows = 3, face = ::SeatsFace),
        // the grid's own
        Kind("climate", R.string.glass_card_climate, Group.NEW, ALL_SHAPES, span(3, 2), face = ::ClimateFace),
        // lv2-weather: small (a pill, a strip or a 2×2 square), medium (a card) and large, the sky drawn live
        Kind("weather", R.string.glass_card_weather, Group.NEW, ALL_SHAPES, span(4, 2), maxCols = 8, face = ::WeatherFace),
        // the time and date, large: a strip, a card or a large card
        Kind("clock", R.string.glass_card_clock, Group.NEW, WIDE, span(6, 2), maxCols = 12, styles = CLOCK_STYLES, face = ::ClockFace),
        Kind("music", R.string.glass_card_music, Group.NEW, ALL_SHAPES, span(2, 2), maxRows = 5, face = ::MusicFace),
        Kind("phone", R.string.glass_card_phone, Group.NEW, ALL_SHAPES, span(3, 2), face = ::PhoneFace),
        Kind("places", R.string.glass_card_where_to, Group.NEW, ALL_SHAPES, span(3, 2), face = ::PlacesFace),
        Kind("departure", R.string.glass_card_departure, Group.NEW, setOf(GlassShape.PILL, GlassShape.STRIP, GlassShape.SQUARE, GlassShape.CARD, GlassShape.LARGE), span(3, 2), maxRows = 3, face = ::DepartureFace),
        Kind("sentry", R.string.glass_card_sentry, Group.NEW, ALL_SHAPES, span(4, 2), maxRows = 3, face = ::SentryFace),
        Kind("speed", R.string.glass_card_speed, Group.NEW, ALL_SHAPES, span(2, 2), styles = BARE, face = ::SpeedFace),
        Kind("session", R.string.glass_card_session, Group.NEW, WIDE, span(7, 2), maxRows = 3, face = ::SessionFace),
        Kind("wait", R.string.glass_card_wait, Group.NEW, setOf(GlassShape.STRIP, GlassShape.CARD, GlassShape.LARGE), span(5, 2), maxRows = 3, face = ::WaitFace),
        Kind("target", R.string.glass_card_target, Group.NEW, setOf(GlassShape.STRIP, GlassShape.CARD, GlassShape.LARGE), span(5, 2), maxRows = 3, face = ::TargetFace),
        Kind("lock", R.string.glass_card_lock, Group.NEW, TILES, span(1, 1), maxCols = 6, maxRows = 2, face = { CarControlFace(it, CarControlFace.LOCK) }),
        Kind("trunk", R.string.glass_card_boot, Group.NEW, TILES, span(1, 1), maxCols = 6, maxRows = 2, face = { CarControlFace(it, CarControlFace.TRUNK) }),
        Kind("windows", R.string.glass_card_windows, Group.NEW, TILES, span(1, 1), maxCols = 6, maxRows = 2, face = { CarControlFace(it, CarControlFace.WINDOWS) }),
        Kind("findcar", R.string.glass_card_find_car, Group.NEW, TILES, span(1, 1), maxCols = 6, maxRows = 2, face = { CarControlFace(it, CarControlFace.FIND) }),
        // lv2-fixmisc: all four tyres at once
        Kind("tyres", R.string.glass_card_tyres, Group.NEW, setOf(GlassShape.STRIP, GlassShape.SQUARE, GlassShape.CARD, GlassShape.LARGE), span(3, 2), maxRows = 4, face = ::TyresFace),
    )

    /** Stands in for a Widget Builder widget whose doc isn't available; never offered in a tray. */
    const val MISSING = "_missing"
    private val missing = Kind(MISSING, R.string.glass_card_my_widget, Group.NEW, ALL_SHAPES, span(3, 2), face = ::MissingFace)

    /** The app tile: one kind for every package. */
    val APP = Kind(APP_PREFIX, R.string.glass_card_app, Group.NEW, TILES, span(1, 1), maxCols = 4, maxRows = 2, face = { AppTileFace(it, "") })

    private val VALUE_SHAPES = setOf(GlassShape.PILL, GlassShape.STRIP, GlassShape.SQUARE, GlassShape.CARD, GlassShape.LARGE)

    /**
     * Car values: one kind for every reading, as small as a pill and as large as a 4×4 gauge; a square when added. Which
     * spans a tile takes is its style's and shape's (com.overdrive.glasskit.car.CarTileSpans); this is all of them.
     * Its glass can go ([CardStyle.Option.GLASS]) and its figures take the accent ([CardStyle.Option.COLOUR]).
     */
    val VALUE = Kind(VALUE_PREFIX, R.string.glass_card_car_value, Group.NEW, VALUE_SHAPES, span(2, 2), maxCols = 6, maxRows = 4,
        styles = setOf(CardStyle.Option.GLASS, CardStyle.Option.COLOUR), face = { ValueFace(it, "") })

    /** Car controls: one kind for every control, 1×1 to 3×2 (CarTileSpans); a 2×2 square when added. */
    val CONTROL = Kind(CONTROL_PREFIX, R.string.glass_card_car_control, Group.NEW, setOf(GlassShape.PILL, GlassShape.STRIP, GlassShape.SQUARE, GlassShape.CARD),
        span(2, 2), maxCols = 3, maxRows = 2, styles = setOf(CardStyle.Option.GLASS, CardStyle.Option.COLOUR), face = { ControlFace(it, "") })

    private val byId = KINDS.associateBy { it.id }

    /** The kind of [id], app tiles and Car value and control tiles included; null for an unknown id. */
    fun kind(id: String): Kind? = when {
        id.startsWith(APP_PREFIX) -> APP.takeIf { id.length > APP_PREFIX.length }
        id.startsWith(VALUE_PREFIX) -> VALUE.takeIf { valueKey(id) != null }
        id.startsWith(CONTROL_PREFIX) -> CONTROL.takeIf { controlId(id) != null }
        id == MISSING -> missing
        else -> byId[id]
    }

    /** The package of an app tile's [id], or null. */
    fun appPackage(id: String): String? = if (id.startsWith(APP_PREFIX) && id.length > APP_PREFIX.length) id.substring(APP_PREFIX.length) else null

    /** Car values: the reading key of a Car value tile's [id] ("value:<key>", a valid key), or null. */
    fun valueKey(id: String): String? =
        if (id.startsWith(VALUE_PREFIX)) id.substring(VALUE_PREFIX.length).takeIf { com.overdrive.glasskit.car.CarSignals.KEY.matches(it) } else null

    /** Car controls: the control id of a Car control tile's [id] ("control:<id>", a valid id), or null. */
    fun controlId(id: String): String? =
        if (id.startsWith(CONTROL_PREFIX)) id.substring(CONTROL_PREFIX.length).takeIf { com.overdrive.glasskit.car.CarSignals.KEY.matches(it) } else null

    internal fun face(id: String, context: Context): CardFace? {
        appPackage(id)?.let { return AppTileFace(context, it) }
        valueKey(id)?.let { return ValueFace(context, it) }
        controlId(id)?.let { return ControlFace(context, it) }
        if (id == MISSING) return MissingFace(context)
        return byId[id]?.face?.invoke(context)
    }
}
