package com.overdrive.rails.bundle;

import com.overdrive.rails.bundle.BundleStatus;
import com.overdrive.rails.bundle.IBundleListener;

/**
 * Core's "bundle" rails extension (BundleContract.EXTENSION): the launcher that ships inside the main app. Core keeps
 * it installed and updated, turns it on and off, and moves the HOME role. Every call checks that the caller is signed
 * like the main app; a refused call returns null or 0, or answers BundleContract.RESULT_REFUSED, and does nothing.
 */
interface IRailsBundle {
    /** BundleContract.VERSION of this core. */
    int version();

    /** A fresh status, read from the package manager on the calling thread (a few milliseconds); null when refused. */
    BundleStatus status();

    /**
     * Starts action (BundleContract.ACTION_*). Actions run one at a time, in order, on core's own thread; listener,
     * when not null, hears onResult once when this one ends.
     */
    oneway void request(int action, IBundleListener listener);

    /** Tells listener about every status change until it is removed or dies; the current status follows at once. */
    oneway void addListener(IBundleListener listener);

    oneway void removeListener(IBundleListener listener);
}
