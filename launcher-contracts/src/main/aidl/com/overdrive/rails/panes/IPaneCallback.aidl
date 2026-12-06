package com.overdrive.rails.panes;

import com.overdrive.rails.panes.PaneState;
import com.overdrive.rails.panes.PaneSurface;

/** Core to the launcher, one way. Calls for one pane arrive in order. */
oneway interface IPaneCallback {
    /** The pane's output layer: show it. A new generation replaces the old one once onFrame names it. */
    void onSurface(in PaneSurface surface);

    /** The pane's phase, app, focus or IME changed. */
    void onState(in PaneState state);

    /** Content is on screen in layer {@code generation}: after a launch, a resize or waking a parked pane. */
    void onFrame(int paneId, int generation);
}
