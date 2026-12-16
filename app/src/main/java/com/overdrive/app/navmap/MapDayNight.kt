package com.overdrive.app.navmap

/**
 * Which scheme the map shows, day or night (its basemap and its glass).
 *
 * - The map's own pin (its theme button's Light or Dark) always wins.
 * - On Auto, a map that OverDrive's home shows outside its own window (one of the home's panes, or a layout slot) keeps
 *   to the home's look as the home last said it ([com.overdrive.app.overlay.HomeFront.look]), so a home turned to
 *   night never frames a light map, and the map turns with it.
 * - Otherwise, and full screen, Auto is the app's own day/night (its setting, else Android's night mode), as before: full
 *   screen the map is the app in front, like every other OverDrive window over another app.
 *
 * Pure, so it is tested on the JVM.
 */
object MapDayNight {
    /**
     * Night for the map: [pin] the map's own pin (true dark, false light, null Auto); [shownByHome] the map is in one of
     * the home's panes or a layout slot; [homeNight] the home's look (null: not known); [appNight] the app's own.
     */
    fun night(pin: Boolean?, shownByHome: Boolean, homeNight: Boolean?, appNight: Boolean): Boolean =
        pin ?: if (shownByHome && homeNight != null) homeNight else appNight

    /**
     * The home's look for one map, as the home last said it. A home whose process ended (a launcher restart) says
     * nothing until it is back; a map that fell back to the app's own look meanwhile reloaded its style once each way,
     * dropping every tile twice for a look that never changed. Null only until the home first said one.
     */
    class HomeLook {
        private var last: Boolean? = null

        /** [now]: what the home says at this moment (null: nothing known); returns the look the map keeps to. */
        fun look(now: Boolean?): Boolean? {
            if (now != null) last = now
            return last
        }
    }
}
