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
 * @property tile a Car value or Car control tile's own options ([CardTile]).
 */
data class CardStyle(
    val glass: Boolean = true,
    val weight: Weight = Weight.REGULAR,
    val align: Align = Align.LEFT,
    val date: Boolean = true,
    val amPm: Boolean = true,
    val accent: Boolean = false,
    val tile: CardTile = CardTile.DEFAULT,
) {
    enum class Weight { LIGHT, REGULAR, BOLD }

    /** Where the content sits across the card (on the screen, whatever the language's direction). */
    enum class Align { LEFT, CENTRE, RIGHT }

    /** The options a kind can offer ([CardCatalog.Kind.styles]). */
    enum class Option { GLASS, WEIGHT, ALIGN, DATE, AM_PM, COLOUR }

    companion object {
        @JvmField val DEFAULT = CardStyle()
    }
}

/**
 * A Car value or Car control tile's options (its placement's flat config): how a value draws ([style], one of
 * com.overdrive.glasskit.car.CarValueFormat's styles; null: its reading's default), the owner's [label] instead of the
 * reading's name (null: the name), its [decimals] (-1: the reading's own), and for a control [hold]: a hold confirms
 * every press (a risky control always needs one).
 */
data class CardTile(
    val style: String? = null,
    val label: String? = null,
    val decimals: Int = -1,
    val hold: Boolean = false,
) {
    companion object {
        @JvmField val DEFAULT = CardTile()
    }
}
