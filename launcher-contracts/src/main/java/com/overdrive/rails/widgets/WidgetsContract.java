package com.overdrive.rails.widgets;

/** Names and numbers of core's "widgets" rails extension ({@link IRailsWidgets}). */
public final class WidgetsContract {
    private WidgetsContract() {}

    /** The extension's RailsExtensions name. */
    public static final String EXTENSION = "widgets";

    /**
     * This contract's version; sections and actions are only ever added. 2 (lv2-weather): the weather section
     * (WidgetsState.SECTION_WEATHER) and {@link #INTEREST_WEATHER}. 3 (lv2-aqi): {@link #INTEREST_AIR}.
     */
    public static final int VERSION = 3;

    // ── Interest: what the launcher shows, so core reads those parts more often ──────────────────────────────────
    /** The charging screen is up: the session's figures every few seconds. */
    public static final int INTEREST_CHARGING = 1;
    /** A trip card is up. */
    public static final int INTEREST_TRIP = 1 << 1;
    /**
     * lv2-weather: a weather card is in sight. Only then does core refresh the forecast for the home (every 20 min, or
     * after a 5 km move); a head unit that is idle, or parked overnight with the card out of sight, asks nothing for it.
     */
    public static final int INTEREST_WEATHER = 1 << 2;
    /**
     * lv2-aqi: with {@link #INTEREST_WEATHER}, the weather card shows the air quality (the owner hasn't hidden it), so
     * core refreshes that too, hourly. Without it core asks Open-Meteo for no air quality for the card. A client older
     * than version 3 never sends it: its weather card always showed the air quality ({@link #interestOf}).
     */
    public static final int INTEREST_AIR = 1 << 3;

    /**
     * lv2-aqi: what a client that attached with {@code clientVersion} asks for with {@code interest}: as sent, except
     * that a client older than version 3, which can't send {@link #INTEREST_AIR}, gets the air quality with its weather.
     */
    public static int interestOf(int clientVersion, int interest) {
        if (clientVersion < 3 && (interest & INTEREST_WEATHER) != 0) return interest | INTEREST_AIR;
        return interest;
    }

    // ── Actions (IRailsWidgets.act) ──────────────────────────────────────────────────────────────────────────────
    /** Runs automation {@code text} (a shortcut key; {@code arg} its slot). */
    public static final int ACTION_RUN_SHORTCUT = 1;
    /** Moves the seat to saved position {@code text}. */
    public static final int ACTION_APPLY_SEAT = 2;
    /** Sets the charge limit to {@code arg} percent. */
    public static final int ACTION_CHARGE_TARGET = 3;
    /** Battery pre-heating on ({@code arg} 1) or off (0). */
    public static final int ACTION_BATTERY_WARM = 4;
    /** Sentry armed ({@code arg} 1) or not (0). */
    public static final int ACTION_SENTRY = 5;
    /** Read the departure schedules again now (the owner just changed them elsewhere). */
    public static final int ACTION_REFRESH = 6;
    /**
     * lv2-fixmisc: puts automation {@code text} (its id) in shortcut key {@code arg} (0..2) where the glass widgets keep
     * their keys; an empty {@code text} clears the key.
     */
    public static final int ACTION_SET_SHORTCUT = 7;

    // ── lv2-sentry: the Sentry card's still (IRailsWidgets.sentryStill) ────────────────────────────────────────────
    /** The width core makes a Sentry still at, at most: about a card's width. */
    public static final int STILL_MAX_WIDTH = 480;

    /** Whether {@code id} can name a Sentry event: a recording id, 32 lowercase hex characters, never a path. */
    public static boolean validEventId(String id) {
        if (id == null || id.length() != 32) return false;
        for (int i = 0; i < 32; i++) {
            char c = id.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) return false;
        }
        return true;
    }

    /** A short English name of an ACTION_*, for logs. */
    public static String actionName(int action) {
        switch (action) {
            case ACTION_RUN_SHORTCUT: return "shortcut";
            case ACTION_APPLY_SEAT: return "seat-position";
            case ACTION_CHARGE_TARGET: return "charge-target";
            case ACTION_BATTERY_WARM: return "battery-warm";
            case ACTION_SENTRY: return "sentry";
            case ACTION_REFRESH: return "refresh";
            case ACTION_SET_SHORTCUT: return "set-shortcut";
            default: return "action-" + action;
        }
    }
}
