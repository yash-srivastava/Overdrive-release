package com.overdrive.rails.models;

/** Names and codes of the rails "models" extension ({@link IRailsModels}). */
public final class RailsModels {
    /** The extension's name for {@code ILauncherRails.extension} and {@code RailsClient.addExtensionListener}. */
    public static final String EXTENSION = "models";
    /** Interface version; calls are only ever appended. */
    public static final int VERSION = 1;

    /** requestDownload: a download started, or one is already running. */
    public static final int STATUS_STARTED = 0;
    /** requestDownload: the model is already on the device (downloaded or bundled). */
    public static final int STATUS_READY = 1;
    /** The caller is not signed like the main app. */
    public static final int STATUS_REFUSED = 2;
    /** The manifest has no model with that id. */
    public static final int STATUS_UNKNOWN = 3;
    /** Core has no manifest, or cannot download right now. */
    public static final int STATUS_UNAVAILABLE = 4;

    private RailsModels() {}

    /** Whether {@code id} is safe to look up: a manifest id, never a path. */
    public static boolean validId(String id) {
        if (id == null || id.isEmpty() || id.length() > 64) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '_')) return false;
        }
        return true;
    }
}
