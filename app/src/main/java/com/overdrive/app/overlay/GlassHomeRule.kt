package com.overdrive.app.overlay

/**
 * Home-screen decision for the glass widgets' Home Screen mode when only the accessibility reading is
 * available (the daemon's foreground probe hasn't answered). Pure, so it can be tested without a service.
 *
 * Before home has been confirmed once (its home activity seen, or the daemon answered at least once),
 * the rule errs towards HIDING: right after start the top app is often unknown and the launcher's own
 * app drawer or source picker would otherwise count as home, and the overlay would cover them and take
 * their taps (#1592). Once confirmed, it keeps the earlier lenient fallback, so a launcher whose
 * reported class never matches still shows the widgets while the daemon is briefly unreachable.
 */
internal object GlassHomeRule {

    /**
     * The widgets stay off the screen: in Home Screen mode while no launcher's home is on top ([homeHidden]), and in
     * either mode while OverDrive's own home is in front ([ourHomeInFront]): it has its own cards for the same data
     * (battery, charging, trip, power), and its app drawer and editors open in the same window, so floating widgets
     * would cover its cards and car and take their taps. Over any other app, and over another launcher's home, nothing
     * changes.
     */
    fun awayFromScreen(homeHidden: Boolean, ourHomeInFront: Boolean): Boolean = homeHidden || ourHomeInFront

    fun accessibilityHome(
        pkg: String?,
        cls: String?,
        homePackages: Set<String>,
        homeActivities: Set<String>,
        homeActivitySeen: Boolean,
        daemonAnswered: Boolean,
    ): Boolean {
        val confirmed = homeActivitySeen || daemonAnswered
        // nothing known: show only once home has been confirmed
        if (pkg == null) return confirmed
        if (pkg !in homePackages) return false
        if (cls == null) return confirmed
        // no home activities resolved yet: a launcher window can't be told apart from home
        if (homeActivities.isEmpty()) return confirmed
        if (cls in homeActivities) return true
        // another launcher activity (app drawer, source picker, launcher settings)
        return !homeActivitySeen && daemonAnswered
    }
}
