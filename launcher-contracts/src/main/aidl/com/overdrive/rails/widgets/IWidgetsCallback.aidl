package com.overdrive.rails.widgets;

import com.overdrive.rails.widgets.WidgetsState;

/** Core's widgets extension to an attached launcher, one way, in the order core sent them. */
oneway interface IWidgetsCallback {
    /** The widgets' state: every section after attach, then the sections that changed (state.changed). */
    void onState(in WidgetsState state);

    /** The Widget Builder widgets changed: ask IRailsWidgets.docIndex() again. */
    void onDocsChanged(long version);

    /**
     * An action's progress (IRailsWidgets.act): phase is a CommandResult PHASE_*, reason a CommandResult REASON_*,
     * message an English diagnostic, not for display.
     */
    void onResult(long requestId, int phase, int reason, String message);
}
