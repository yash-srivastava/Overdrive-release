package com.overdrive.glasskit.card

/**
 * How one home grid card looks: the owner's pick for that card on that layout (the launcher's Edit home keeps it in the
 * placement). [DEFAULT] draws every card as it always was. A kind lists the options it honours in
 * [CardCatalog.Kind.styles]; a card ignores the rest.
 *
 * @property glass the glass panel behind the card. Off, the card draws straight on the wallpaper with a soft halo that
 *   keeps its text legible ([CardBare]): only kinds that list [Option.GLASS], and never Clear's flat cards.
 * @property weight the Clock's type weight.
 * @property align the Clock's alignment in its card.
 * @property date the Clock's date line.
 * @property amPm the Clock's AM/PM, in 12 hours.
 * @property accent the Clock's time in the accent instead of the ink.
 * @property tripDetails the Trip card's average speed, battery start to now and efficiency bar (#2907); off, the
 *   card is as it always was.
 * @property tile a Car value or Car control tile's own options ([CardTile]).
 */
data class CardStyle(
    val glass: Boolean = true,
    val weight: Weight = Weight.REGULAR,
    val align: Align = Align.LEFT,
    val date: Boolean = true,
    val amPm: Boolean = true,
    val accent: Boolean = false,
    val tripDetails: Boolean = false,
    val tile: CardTile = CardTile.DEFAULT,
) {
    enum class Weight { LIGHT, REGULAR, BOLD }

    /** Where the content sits across the card (on the screen, whatever the language's direction). */
    enum class Align { LEFT, CENTRE, RIGHT }

    /** The options a kind can offer ([CardCatalog.Kind.styles]). */
    enum class Option { GLASS, WEIGHT, ALIGN, DATE, AM_PM, COLOUR, TRIP_DETAILS }

    companion object {
        @JvmField val DEFAULT = CardStyle()
    }
}

/**
 * A Car value or Car control tile's options (its placement's flat config): how a value draws ([style], one of
 * com.overdrive.glasskit.car.CarValueFormat's styles; null: its reading's default), round or boxed ([circle], only at
 * a square span), the owner's [label] instead of the reading's name (null: the name), its [decimals] (-1: the
 * reading's own), its [unit] (null: the car's own display units; else a CarValueFormat.unitChoices wire), its glyph
 * ([iconHidden]), a gauge or bar's own range ([min], [max], NaN: the catalog's) and the bounds past which it shows in
 * the warning colour ([warnBelow], [warnAbove], NaN: none), all in the reading's catalog unit; for a control what a
 * tap sends ([tap]: null toggles or steps through; "on", "off" or one of its choices sends just that), [hold]: a
 * hold confirms every press (a risky control always needs one) and [showLevels]: level bars under a seat
 * heating/ventilation key (off by default).
 */
data class CardTile(
    val style: String? = null,
    val label: String? = null,
    val decimals: Int = -1,
    val hold: Boolean = false,
    val circle: Boolean = false,
    val unit: String? = null,
    val iconHidden: Boolean = false,
    val min: Double = Double.NaN,
    val max: Double = Double.NaN,
    val warnBelow: Double = Double.NaN,
    val warnAbove: Double = Double.NaN,
    val tap: String? = null,
    val showLevels: Boolean = false,
) {
    companion object {
        @JvmField val DEFAULT = CardTile()
    }
}
