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
}
