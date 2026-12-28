package com.overdrive.app.byd;

import java.io.File;

/** Whether the four-door write goes first on this car. A marker file, so it survives daemon restarts. */
final class FourDoorLeadStore {
    private final File marker;
    private volatile Boolean leads;

    FourDoorLeadStore(File marker) {
        this.marker = marker;
    }

    boolean leads() {
        Boolean cached = leads;
        if (cached == null) {
            try {
                cached = marker.exists();
            } catch (RuntimeException unreadable) {
                cached = false;
            }
            leads = cached;
        }
        return cached;
    }

    /** Never throws. A marker that cannot be written still leads for this process. */
    synchronized void set(boolean value) {
        leads = value;
        try {
            if (value) {
                marker.createNewFile();
            } else {
                marker.delete();
            }
        } catch (java.io.IOException | RuntimeException unwritable) {
            // Kept in memory only; the next restart learns it again.
        }
    }
}
