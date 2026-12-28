package com.overdrive.rails.widgets;

import android.os.ParcelFileDescriptor;
import com.overdrive.rails.widgets.IWidgetsCallback;
import com.overdrive.rails.widgets.WidgetDocInfo;

/**
 * Core's "widgets" rails extension (RailsExtensions name WidgetsContract.EXTENSION): what the launcher's home widgets
 * need beyond the vehicle snapshot. Every call checks that the caller is signed like the main app; a refused call
 * returns RailsContract.STATUS_REFUSED, or null.
 */
interface IRailsWidgets {
    /** WidgetsContract.VERSION of this core. */
    int version();

    /**
     * Attaches callback; the full state follows on it, then changes. interest is a WidgetsContract.INTEREST_* mask.
     * Attaching also makes sure the launcher's media listener is allowed. Returns a RailsContract.STATUS_* code.
     */
    int attach(IWidgetsCallback callback, int clientVersion, int interest);

    /** What the attached launcher shows now (WidgetsContract.INTEREST_*): core reads those sections more often. */
    oneway void setInterest(IWidgetsCallback callback, int interest);

    oneway void detach(IWidgetsCallback callback);

    /** The Widget Builder widgets (the owner's and the ready-made ones), without their docs; null when refused. */
    List<WidgetDocInfo> docIndex();

    /** One widget's doc JSON by its car-side id ("custom:…" or "bundled:…"), or null. */
    String docJson(String id);

    /**
     * Starts action (WidgetsContract.ACTION_*) with its arguments for an attached callback. A RailsContract.STATUS_OK
     * return means its progress follows on callback.onResult with requestId: REQUESTED, then CONFIRMED or REVERTED.
     */
    int act(IWidgetsCallback callback, long requestId, int action, int arg, String text);

    /**
     * lv2-fixmisc: the automations a shortcut key can run, as JSON (a list of {id, name, glyph, mode}, as the glass
     * widgets' chooser has them), or null when refused. Added last: a core without it fails the call, read as none.
     */
    String automationsJson();

    /**
     * lv2-sentry: the still of Sentry event eventId (VehicleSnapshot.sentryLastEventId) for the launcher's Sentry card:
     * a read-only JPEG descriptor, or null when refused, when eventId is not today's latest event, or while core has no
     * still of it yet (VehicleSnapshot.sentryLastEventStill says when it has). Decode it bounded: about
     * WidgetsContract.STILL_MAX_WIDTH px wide, larger while core's own copy is not made. Added last: a core without
     * it fails the call, read as none.
     */
    ParcelFileDescriptor sentryStill(String eventId);

    /**
     * Car values (WidgetsContract.VERSION 8): the catalog keys the attached launcher's Home shows now that only core
     * reads (glasskit CarSignals with source CORE), at most WidgetsContract.VALUE_KEYS_MAX; an empty list while Home is
     * hidden or covered. Core reads only the keys some launcher asks for, once each, and sends their values in
     * WidgetsState.SECTION_VALUES. Added last: an older core ignores it.
     */
    oneway void setValueKeys(IWidgetsCallback callback, in String[] keys);

    /**
     * Car controls (version 8): this car's controls as JSON, {"controls":[{"id":…,"ok":true|false}, …]} in the catalog's
     * order (glasskit CarControls), ok false for one this car can't do; null when refused. A control core doesn't list
     * is one it doesn't know. WidgetsState.valuesControls moves when the answer may have changed.
     */
    String controlsJson();

    /**
     * Car controls (version 8): runs control {@code id} for an attached callback with {@code arg} (a toggle's
     * WidgetsContract.CONTROL_ON or CONTROL_OFF, a cycle's option index, a step's notches or target). Core runs it
     * through the automation action behind it, so every safety rule of the car's own paths applies. A
     * RailsContract.STATUS_OK return means its progress follows on callback.onResult with requestId: REQUESTED, then
     * CONFIRMED (the car's path took it) or REVERTED with a CommandResult REASON_* (BLOCKED while driving, REFUSED by a
     * Launcher Mode, STEP_UP, UNSUPPORTED, …). For a control, onResult's message is what its tile may say: the car's
     * own short words for a refusal ("Climate is off"; one line, at most 64 characters, no links), or empty.
     */
    int runControl(IWidgetsCallback callback, long requestId, String id, int arg);
}
