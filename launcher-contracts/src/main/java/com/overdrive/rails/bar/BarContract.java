package com.overdrive.rails.bar;

/**
 * Names and codes of the system bar extension ({@link IRailsBar}), shared by core and the launcher.
 *
 * <p>How it fits together: core registers {@link IRailsBar} as rails extension {@link #EXTENSION}. While the bar is
 * enabled core also holds the launcher's provider {@link #KEEPALIVE_AUTHORITY}, which starts the launcher process and
 * keeps it at foreground priority: the bar must draw over every app. The launcher attaches with a {@link BarSpec};
 * core adds its windows at the bottom of display 0 and hands their surfaces to the launcher; on the bar's first frame
 * core hides BYD's bar and reserves the band, journaled, and restores it on every way out.
 */
public final class BarContract {
    /**
     * Contract version. Parcels only ever append fields; IRailsBar only ever appends calls. 2: launchCore. 3:
     * renewSurface. 4: {@link BarState#screenOff}. 5: core runs {@link com.overdrive.rails.VehicleCommand#ROTATE_SCREEN}
     * (the bar's Rotate screen key), so a launcher shows that key only with a core this new or newer, and says in
     * {@link BarState#screenRotate} whether this head unit's screen turns. 6: core runs
     * {@link com.overdrive.rails.VehicleCommand#SEAT_MEMORY_RECALL} and {@code SEAT_MEMORY_SAVE} (the bar's Seat memory
     * key) and says in {@link BarState#seatMemory} whether this car has seat memory. 7: the top band
     * ({@link #SURFACE_TOP}) over BYD's status bar on every app, {@link BarSpec#topBar}, the top fields of
     * {@link BarState} and {@link IRailsBar#openPullDown}. 8: {@link BarState#nativeMode}, what our bar does over BYD's
     * camera view, and {@link BarState#heldTaps}, the taps core holds off on it in R. 9: {@link BarState#fitPx}, the
     * bar drawn at BYD's own bar's height at the bottom of a band that reaches up to BYD's camera view. 10:
     * {@link IRailsBar#setLayer}, a surface's layer made opaque while every pixel the launcher draws into it is. 11:
     * the band may reach over the home's window ({@link #VERSION_SLIM_BAND}), so core keeps nothing from apps beyond
     * BYD's own bar and our bar over them is that bar's height. 12: core switches the lights
     * ({@link com.overdrive.rails.VehicleCommand#HEADLIGHTS}, {@code REAR_FOG_LAMP} and {@code DAYTIME_LIGHTS}: the bar's
     * Lights key) and says in the vehicle snapshot where their switches stand.
     */
    public static final int VERSION = 12;

    /** The first {@link #VERSION} whose core runs {@link com.overdrive.rails.VehicleCommand#ROTATE_SCREEN}. */
    public static final int VERSION_ROTATE_SCREEN = 5;

    /** The first {@link #VERSION} whose core runs the seat-memory commands and fills {@link BarState#seatMemory}. */
    public static final int VERSION_SEAT_MEMORY = 6;

    /** The first {@link #VERSION} whose core shows the top band ({@link #SURFACE_TOP}) and opens BYD's pull-down. */
    public static final int VERSION_TOP_BAR = 7;

    /**
     * The first {@link #VERSION} whose core says what our bar does over BYD's camera view ({@link BarState#nativeMode})
     * and counts the taps it holds off there in R ({@link BarState#heldTaps}).
     */
    public static final int VERSION_HELD_TAPS = 8;

    /**
     * The first {@link #VERSION} whose core keeps our band over BYD's camera view up to where that view ends, all of
     * BYD's own bar under it, and says in {@link BarState#fitPx} how tall the bar itself is drawn at the band's bottom;
     * a launcher this new draws it there, its own ground filling the band above it. Core keeps the older fit (the band
     * itself at BYD's bar's height) for a launcher that doesn't say it is this new.
     */
    public static final int VERSION_BAR_FIT = 9;

    /**
     * The first {@link #VERSION} whose core takes {@link IRailsBar#setLayer}: a band whose every pixel is opaque gets an
     * opaque layer, so SurfaceFlinger leaves out what lies under it (BYD's status and navigation bars).
     */
    public static final int VERSION_LAYER = 10;

    /**
     * slimband: the first {@link #VERSION} whose launcher lays its home out for a band ({@link BarState#bandPx}) that
     * may lie partly over the home's window instead of all below it. For one this new, core keeps only BYD's own
     * navigation bar's height from every app and the home alike, with no overscan, and our bar over an app is exactly
     * that tall; an older launcher's home would end up under the bar, so it keeps the whole band below its window.
     */
    public static final int VERSION_SLIM_BAND = 11;

    /** The first {@link #VERSION} whose core runs the light commands and fills the snapshot's light switches. */
    public static final int VERSION_LIGHTS = 12;

    // ── Our bar over BYD's own screens (BarState.nativeMode, from VERSION_HELD_TAPS) ──────────────────────────────
    /** No BYD screen holds the bar (or an older core): our bar as ever. */
    public static final int NATIVE_NONE = 0;
    /**
     * BYD's camera view (or R) holds the bar and BYD's bar shows in our band: our bar stays drawn over it, exactly as
     * ever (in R core takes its taps). Back from away it shows at once, over BYD's bar coming back: no slide.
     */
    public static final int NATIVE_SHOWN = 1;
    /** The same, but the launcher can't draw ours: core paints the band plain over BYD's bar. */
    public static final int NATIVE_COVER = 2;
    /** Nothing of BYD's in our band (the view hides the navigation bar itself): ours slides away, the view whole. */
    public static final int NATIVE_AWAY = 3;

    /** {@link IRailsBar#launchCore}: the extra the main app's MainActivity reads its page from. */
    public static final String EXTRA_CORE_PAGE = "navigate_to";
    /** {@link IRailsBar#launchCore}: the main app's activity that takes {@link #EXTRA_CORE_PAGE}. */
    public static final String CORE_MAIN_ACTIVITY = "com.overdrive.app.ui.MainActivity";

    /** The rails extension name (RailsExtensions / RailsClient.addExtensionListener). */
    public static final String EXTENSION = "bar";

    /** The launcher, and the exported entry core starts it through for {@link IRailsBar#launchSelf}. */
    public static final String LAUNCHER_PACKAGE = "com.overdrive.launcher";
    public static final String LAUNCHER_ENTRY = "com.overdrive.launcher.LauncherIconAlias";
    /**
     * The launcher's keep-alive provider, readable only with android.permission.DUMP (the shell and the system). Core
     * holds it as an external reference while the bar is enabled.
     */
    public static final String KEEPALIVE_AUTHORITY = "com.overdrive.launcher.bar";

    /** {@link IRailsBar#launchSelf}: the intent action and extra core sends to the launcher's home activity. */
    public static final String ACTION_OPEN = "com.overdrive.launcher.action.OPEN";
    public static final String EXTRA_OPEN = "com.overdrive.launcher.extra.OPEN";

    /**
     * The launcher's home tells the main app when it comes to the front and leaves it (an explicit broadcast to
     * {@link com.overdrive.rails.RailsContract#CORE_PACKAGE}, both ends holding the rails' signature permission, or on
     * a contributor's build {@link #EXTRA_HOME_SENDER}), so the main app's floating status chip steps aside instead of
     * covering the home's clock and cards. {@link #EXTRA_HOME_FRONT} is a boolean; {@link #EXTRA_HOME_ALIVE} a Messenger
     * whose binder dies with the launcher's process, so a home that dies in front never leaves the chip hidden.
     */
    public static final String ACTION_HOME_FRONT = "com.overdrive.app.action.HOME_FRONT";
    public static final String EXTRA_HOME_FRONT = "com.overdrive.app.extra.HOME_FRONT";
    public static final String EXTRA_HOME_ALIVE = "com.overdrive.app.extra.HOME_ALIVE";
    /**
     * lv2-contribaudit: on {@link #ACTION_HOME_FRONT}, the launcher's own immutable PendingIntent (a broadcast of
     * {@link #ACTION_HOME_SENDER} to itself, which nothing hears), so the main app can tell who sent it: the system
     * vouches for a PendingIntent's creator. A main app that carries no launcher (a contributor's build, signed with
     * another key) can't give the official launcher the rails' signature permission, and takes the broadcast from it
     * only with this. The launcher adds it on such a core alone; an older launcher never does.
     */
    public static final String EXTRA_HOME_SENDER = "com.overdrive.app.extra.HOME_SENDER";
    /** {@link #EXTRA_HOME_SENDER}'s intent: an action nothing listens for, so sending it does nothing. */
    public static final String ACTION_HOME_SENDER = "com.overdrive.launcher.action.HOME_SENDER";
    /** The main app asks again (its overlay service started while the home may be in front): sent to the launcher. */
    public static final String ACTION_HOME_FRONT_QUERY = "com.overdrive.launcher.action.HOME_FRONT_QUERY";
    /**
     * {@link #ACTION_HOME_FRONT}: the home's look is dark (Glass at night), so the main app's floating windows over it
     * take their night look too. An older home leaves it out: they keep the app's own theme.
     */
    public static final String EXTRA_HOME_NIGHT = "com.overdrive.app.extra.HOME_NIGHT";
    /**
     * {@link #ACTION_HOME_FRONT}: px at the bottom of the home's window its own bar takes (DiLink 4/5, where core's bar
     * is not supported; 0 while core's bar lies below the window), so the main app's bottom-anchored windows sit above
     * it.
     */
    public static final String EXTRA_HOME_BOTTOM = "com.overdrive.app.extra.HOME_BOTTOM";
    /**
     * {@link #ACTION_HOME_FRONT}: px at the top of the screen the home's status strip takes while it shows (0 when the
     * layout has none), so the main app's top-anchored windows (a top toast, the remote voice pill) start below it.
     */
    public static final String EXTRA_HOME_TOP = "com.overdrive.app.extra.HOME_TOP";
    /**
     * {@link #ACTION_HOME_FRONT}: the home shows the main app's status chips in its own header
     * ({@link #ACTION_HOME_STATUS}), so the main app's floating status pill stays off it. An older home leaves it out:
     * the pill then shows over it as over any app.
     */
    public static final String EXTRA_HOME_SHOWS_STATUS = "com.overdrive.app.extra.HOME_SHOWS_STATUS";
    /**
     * On {@link #ACTION_HOME_FRONT}, from {@link #VERSION_TOP_BAR}: the launcher's top band over apps shows the main
     * app's status chips now, so its floating status pill steps aside while this is true and the broadcast's binder lives.
     */
    public static final String EXTRA_TOP_SHOWS_STATUS = "com.overdrive.app.extra.TOP_SHOWS_STATUS";
    /**
     * On {@link #ACTION_HOME_FRONT}: OverDrive's layouts on the driver's cluster follow the launcher's day or night (its
     * "Cluster follows day / night", on unless the owner switches it off): true night, false day, by the launcher's
     * Day / night setting (Glass Day's look stays light, its day or night still switches). Said in front and away, on
     * every change. Left out while the setting is off, and by an older launcher: the cluster decides itself, as it does
     * once the broadcast's binder dies.
     */
    public static final String EXTRA_CLUSTER_NIGHT = "com.overdrive.app.extra.CLUSTER_NIGHT";
    /**
     * On {@link #ACTION_HOME_FRONT}: the launcher's look, {@link #THEME_LOOK_GLASS}, {@link #THEME_LOOK_GLASS_DAY} or
     * {@link #THEME_LOOK_CLEAR}, so the main app's floating glass widgets over other apps draw in the launcher's theme
     * (its day or night is {@link #EXTRA_HOME_NIGHT}: Glass Day says day at night too). Said in front and away, on every
     * change, with the {@code EXTRA_THEME_*} extras below. An older launcher says none of them: the widgets keep their own
     * theme, and so they do once the broadcast's binder dies.
     */
    public static final String EXTRA_THEME_LOOK = "com.overdrive.app.extra.THEME_LOOK";
    public static final String THEME_LOOK_GLASS = "glass";
    public static final String THEME_LOOK_GLASS_DAY = "glass_day";
    public static final String THEME_LOOK_CLEAR = "clear";
    /** {@link #EXTRA_THEME_LOOK}: the launcher's accent as it shows it now (ARGB int): after Pace, the ambient light or the wallpaper. */
    public static final String EXTRA_THEME_ACCENT = "com.overdrive.app.extra.THEME_ACCENT";
    /** {@link #EXTRA_THEME_LOOK}: the Glass family's glass, {@link #THEME_STYLE_FROSTED} or {@link #THEME_STYLE_LENS}. */
    public static final String EXTRA_THEME_STYLE = "com.overdrive.app.extra.THEME_STYLE";
    public static final String THEME_STYLE_FROSTED = "frosted";
    public static final String THEME_STYLE_LENS = "lens";
    /** {@link #EXTRA_THEME_LOOK}: the glass's transparency, int 0 (nearly solid) to 100 (very clear); 50 is today's glass. */
    public static final String EXTRA_THEME_TRANSPARENCY = "com.overdrive.app.extra.THEME_TRANSPARENCY";
    /** {@link #EXTRA_THEME_LOOK}: the glass's blur, int px 0 to 32. */
    public static final String EXTRA_THEME_BLUR = "com.overdrive.app.extra.THEME_BLUR";
    /**
     * The main app tells the home its status chips ({@link HomeStatus}): what its floating pill shows over other apps
     * (recording, microphone, instant replay, trip), an explicit broadcast to {@link #LAUNCHER_PACKAGE}, both ends
     * holding the rails' signature permission (a contributor's build sends it to the official launcher without asking
     * it to hold the permission, which it can't there). Sent on every change while the home is in front and when it
     * comes to the front; no chips clears them, and so does the main app's process dying ({@link HomeStatus#EXTRA_ALIVE}).
     */
    public static final String ACTION_HOME_STATUS = "com.overdrive.launcher.action.HOME_STATUS";
    public static final String OPEN_HOME = "home";
    public static final String OPEN_DRAWER = "drawer";
    public static final String OPEN_BAR_EDITOR = "bar_editor";
    public static final String OPEN_CLIMATE = "climate";
    /** The home with the Modes PIN sheet: the top band's mode chip (the PIN lives in the home). */
    public static final String OPEN_MODES = "modes";

    // ── Status of attach and calls ─────────────────────────────────────────────────────────────────────────────────
    public static final int STATUS_OK = 0;
    /** The caller is not signed like the main app. */
    public static final int STATUS_REFUSED = 1;
    public static final int STATUS_INVALID = 2;
    /** This head unit cannot host the bar (see {@link BarState#platform}). */
    public static final int STATUS_UNSUPPORTED = 3;
    /** Core is stopping. */
    public static final int STATUS_UNAVAILABLE = 4;
    /** The callback is not the attached renderer. */
    public static final int STATUS_NOT_ATTACHED = 5;

    // ── Surfaces ───────────────────────────────────────────────────────────────────────────────────────────────────
    /** The band at the bottom of display 0: the bar itself. */
    public static final int SURFACE_BAR = 0;
    /** Full screen above every app while expanded: the climate panel, menus. */
    public static final int SURFACE_SHEET = 1;
    /**
     * From {@link #VERSION_TOP_BAR}: the band exactly over BYD's status bar at the top of display 0, over every app but
     * the home. BYD's status bar stays shown under it; nothing about the display changes.
     */
    public static final int SURFACE_TOP = 2;

    // ── A surface's layer ({@link IRailsBar#setLayer}, from {@link #VERSION_LAYER}) ──────────────────────────────────
    /** As core made it: blended over whatever lies under it. */
    public static final int LAYER_TRANSLUCENT = 0;
    /** Every pixel opaque: SurfaceFlinger leaves out what the surface covers. */
    public static final int LAYER_OPAQUE = 1;
    /** {@link IBarCallback#onLayer}'s epoch when this core can't change layers on this head unit: don't ask again. */
    public static final int LAYER_EPOCH_NONE = -1;

    // ── Keys ───────────────────────────────────────────────────────────────────────────────────────────────────────
    public static final int KEY_BACK = 1;
    public static final int KEY_HOME = 2;
    public static final int KEY_RECENTS = 3;
    /**
     * The panel's backlight off while the head unit stays awake, as BYD's own bar does it; a touch or a key brings it
     * back. Only where {@link BarState#screenOff} is {@link #SCREEN_OFF_BACKLIGHT}: never the head unit to sleep.
     */
    public static final int KEY_SCREEN_OFF = 4;

    // ── Screen off ({@link BarState#screenOff}) ────────────────────────────────────────────────────────────────────
    /** Core can't turn the panel off on this head unit (or is older than VERSION 4): the launcher dims its own screen. */
    public static final int SCREEN_OFF_NONE = 0;
    /**
     * {@link #KEY_SCREEN_OFF} turns the backlight off through BYD's power manager. The car's input policy turns it on
     * again at the next touch (which does nothing else) or key; core does too for a gear change, a call, another app in
     * front, a blind-spot or camera view, ACC on, and after a while.
     */
    public static final int SCREEN_OFF_BACKLIGHT = 1;

    // ── Rotate screen ({@link BarState#screenRotate}) ──────────────────────────────────────────────────────────────
    /** The Rotate screen key can't turn the screen here: a core older than VERSION 5, or one that found it doesn't. */
    public static final int SCREEN_ROTATE_NONE = 0;
    /**
     * {@link com.overdrive.rails.VehicleCommand#ROTATE_SCREEN} turns the screen the other way. Core goes back to this a
     * day after it found the screen didn't, or with a new core version.
     */
    public static final int SCREEN_ROTATE_TOGGLE = 1;

    // ── Seat memory ({@link BarState#seatMemory}) ──────────────────────────────────────────────────────────────────
    /**
     * No seat memory the launcher can reach: a core older than VERSION 6, or a car that says it has none (the Vehicle
     * screen's seat-memory tiles are off there too).
     */
    public static final int SEAT_MEMORY_NONE = 0;
    /**
     * The driver's seat recalls and saves memory positions 1 and 2 through
     * {@link com.overdrive.rails.VehicleCommand#SEAT_MEMORY_RECALL} and {@code SEAT_MEMORY_SAVE}: the car hasn't said
     * it has none.
     */
    public static final int SEAT_MEMORY_DRIVER = 1;

    // ── Auto-hide ──────────────────────────────────────────────────────────────────────────────────────────────────
    public static final int AUTOHIDE_OFF = 0;
    /** Slide away over full-screen and immersive apps; an edge swipe brings the bar back for a while. */
    public static final int AUTOHIDE_FULLSCREEN = 1;

    // ── Phases ─────────────────────────────────────────────────────────────────────────────────────────────────────
    public static final int PHASE_OFF = 0;
    /** Enabled; waiting for the launcher to attach. BYD's bar is shown. */
    public static final int PHASE_WAITING = 1;
    /** Our windows are up; waiting for the bar's first frame before BYD's bar goes. */
    public static final int PHASE_STARTING = 2;
    /** Our bar is the system bar. */
    public static final int PHASE_UP = 3;
    /** The launcher stopped answering: BYD's bar is back and ours is hidden until it answers again. */
    public static final int PHASE_SUSPENDED = 4;
    /** The bar could not be shown (see {@link BarState#reason}). BYD's bar is shown. */
    public static final int PHASE_FAILED = 5;

    // ── Top band ({@link #SURFACE_TOP}) ───────────────────────────────────────────────────────────────────────────
    /** {@link BarState#topSupport}: the top band can run on this head unit (core's self-check passed). */
    public static final int TOP_OK = 0;
    /** Launcher-side only: core is older than {@link #VERSION_TOP_BAR}. */
    public static final int TOP_OLD_CORE = 1;
    /** Android older than 10 or newer than 13. */
    public static final int TOP_SDK = 2;
    /** The window manager refused the top band's window. */
    public static final int TOP_NO_WINDOW = 3;
    /** No status bar frame could be read, or the window didn't land exactly on it. */
    public static final int TOP_NO_FRAME = 4;
    /** Android 12+: the band's surface couldn't be made a trusted overlay (apps would see obscured touches). */
    public static final int TOP_NOT_TRUSTED = 5;
    /** No known pull-down window (BydQSBar, NotificationShade, or the expanding StatusBar). */
    public static final int TOP_NO_PULLDOWN = 6;
    /** BYD's pull-down didn't open from the band, by the status bar service nor a replayed swipe: off until core restarts. */
    public static final int TOP_PULLDOWN_FAILED = 7;
    /** Not checked yet (the band was never asked for since core started). */
    public static final int TOP_UNCHECKED = 8;

    /** {@link BarState#topAside}: the band shows. */
    public static final int TOP_ASIDE_NONE = 0;
    /** The toggle is off, the band can't run here, or no renderer has drawn it yet. */
    public static final int TOP_ASIDE_OFF = 1;
    /** The screen is off. */
    public static final int TOP_ASIDE_SCREEN_OFF = 2;
    /** BYD's camera view is up or the car is in R. */
    public static final int TOP_ASIDE_NATIVE = 3;
    /** BYD's pull-down or the shade is open or closing, or a heads-up the band would cover. */
    public static final int TOP_ASIDE_PULLDOWN = 4;
    /** BYD's voice assistant (or another known BYD overlay) shows inside the strip. */
    public static final int TOP_ASIDE_OVERLAY = 5;
    /** Our home is in front: it draws its own strip. */
    public static final int TOP_ASIDE_HOME = 6;
    /** The app in front hides the status bar (fullscreen). */
    public static final int TOP_ASIDE_FULLSCREEN = 7;

    // ── Platform ───────────────────────────────────────────────────────────────────────────────────────────────────
    public static final int PLATFORM_OK = 0;
    /** Android 11+ (DiLink 5): no policy_control or overscan to hide BYD's bar with. Not yet on this head unit. */
    public static final int PLATFORM_UNSUPPORTED = 1;
    /** The window manager refused core's bar window. */
    public static final int PLATFORM_NO_WINDOW = 2;

    // ── BYD's bar ──────────────────────────────────────────────────────────────────────────────────────────────────
    public static final int BYD_UNKNOWN = 0;
    /** SystemUI's navigation bar window (TYPE_NAVIGATION_BAR). */
    public static final int BYD_NAVIGATION_BAR = 1;
    /** Another window along the bottom edge; ours covers it, it is not hidden. */
    public static final int BYD_OTHER = 2;
    /** No bar along the bottom edge. */
    public static final int BYD_NONE = 3;

    public static final int BYD_SHOWN = 0;
    public static final int BYD_HIDDEN = 1;
    public static final int BYD_COVERED = 2;

    // ── Launch results ─────────────────────────────────────────────────────────────────────────────────────────────
    public static final int LAUNCH_OK = 0;
    public static final int LAUNCH_NOT_FOUND = 1;
    public static final int LAUNCH_FAILED = 2;
    public static final int LAUNCH_REFUSED = 3;

    // ── Detach reasons ─────────────────────────────────────────────────────────────────────────────────────────────
    public static final int DETACHED_REPLACED = 1;
    public static final int DETACHED_STOPPED = 2;

    // ── Repair ─────────────────────────────────────────────────────────────────────────────────────────────────────
    /** repair() flag: after the journal, also reset bar settings to factory defaults. */
    public static final int REPAIR_FACTORY = 1;

    public static final int REPAIR_NOTHING = 0;
    public static final int REPAIR_FIXED = 1;
    public static final int REPAIR_FAILED = 2;
    public static final int REPAIR_UNSUPPORTED = 3;

    /** BarRepair found and fixed bits. */
    public static final int ITEM_POLICY_NAVIGATION = 1;
    public static final int ITEM_POLICY_FULL = 1 << 1;
    public static final int ITEM_OVERSCAN = 1 << 2;
    public static final int ITEM_JOURNAL = 1 << 3;
    /** Our own bar was up and came down for the repair. */
    public static final int ITEM_OUR_BAR = 1 << 4;

    private BarContract() {}

    /** A short English name of a phase, for logs. */
    public static String phaseName(int phase) {
        switch (phase) {
            case PHASE_OFF: return "off";
            case PHASE_WAITING: return "waiting";
            case PHASE_STARTING: return "starting";
            case PHASE_UP: return "up";
            case PHASE_SUSPENDED: return "suspended";
            case PHASE_FAILED: return "failed";
            default: return "phase-" + phase;
        }
    }
}
