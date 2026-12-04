package com.overdrive.rails.models;

import android.os.ParcelFileDescriptor;
import com.overdrive.rails.models.IRailsModelsListener;

/**
 * Core's car models, for a launcher without network access (rails extension RailsModels.EXTENSION). Core keeps the
 * model manifest and the GLBs it downloaded; bundled GLBs are read from the main app's APK instead. Every call checks
 * the caller first: a refused call returns null, 0 or RailsModels.STATUS_REFUSED and does nothing.
 */
interface IRailsModels {
    /** RailsModels.VERSION of this core. */
    int version();

    /** The manifest core uses (its newer downloaded copy, else the bundled one), read-only; null when it has none. */
    ParcelFileDescriptor manifest();

    /**
     * The downloaded GLB of model id, read-only, once it is on the device and matches the manifest's size and SHA-256;
     * null otherwise (not downloaded, stale, bundled or unknown).
     */
    ParcelFileDescriptor open(String id);

    /** Asks core to download model id. Idempotent. Returns a RailsModels.STATUS_* code. */
    int requestDownload(String id);

    /** Tells listener about finished downloads until it is removed or dies. */
    oneway void addListener(IRailsModelsListener listener);

    oneway void removeListener(IRailsModelsListener listener);
}
