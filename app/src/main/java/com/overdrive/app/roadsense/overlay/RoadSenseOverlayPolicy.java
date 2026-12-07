package com.overdrive.app.roadsense.overlay;

/**
 * Pure visibility policy for the RoadSense floating overlay.
 *
 * Keeping this predicate Android-free makes the lifecycle invariant explicit and
 * unit-testable: a remembered overlay preference never overrides the RoadSense
 * master switch.
 */
public final class RoadSenseOverlayPolicy {
    private RoadSenseOverlayPolicy() {}

    public static boolean shouldShow(boolean roadSenseEnabled, boolean overlayVisible) {
        return roadSenseEnabled && overlayVisible;
    }

    /**
     * The pill steps aside on OverDrive's own home while it has nothing to warn about: its idle or scanning pill sat on
     * the home's readings (Clear's speed). A live hazard ahead, a detection waiting to be confirmed and the card the
     * driver opened still show there; over every other app the pill always shows, so it is never out of reach.
     */
    public static boolean quietOnHome(boolean homeInFront, boolean expanded, boolean hazardAhead,
                                      boolean confirmPending) {
        return homeInFront && !expanded && !hazardAhead && !confirmPending;
    }
}
