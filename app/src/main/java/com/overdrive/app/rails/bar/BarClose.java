package com.overdrive.app.rails.bar;

import androidx.annotation.NonNull;

/** How one of the bar's windows closes ({@link BarWindows} makes the calls). Pure. */
final class BarClose {
    /** The window calls closing takes. */
    interface Windows {
        void setTouchable(int id, boolean touchable);

        void hide(int id);

        void remove(int id);
    }

    private BarClose() {}

    /**
     * Closes window id: hidden, its window kept for a fast reopen, while a launcher draws it; with none to (gone, or
     * not answering) it takes no touch from this moment and is removed at once, so no touch on the app under it is
     * swallowed meanwhile. Window thread.
     */
    static void close(@NonNull Windows w, int id, boolean launcherGone) {
        if (!launcherGone) {
            w.hide(id);
            return;
        }
        w.setTouchable(id, false);
        w.remove(id);
    }
}
