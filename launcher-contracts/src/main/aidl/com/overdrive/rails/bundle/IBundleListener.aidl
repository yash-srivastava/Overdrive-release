package com.overdrive.rails.bundle;

import com.overdrive.rails.bundle.BundleStatus;

/** Core's bundle extension to a listener, one way, in the order core sent them. */
oneway interface IBundleListener {
    /** The status changed (a check, an install, an action, or someone else changed the packages). */
    void onStatus(in BundleStatus status);

    /**
     * The end of an IRailsBundle.request: result is a BundleContract.RESULT_* code, detail an English diagnostic, and
     * status the status after it.
     */
    void onResult(int action, int result, String detail, in BundleStatus status);
}
