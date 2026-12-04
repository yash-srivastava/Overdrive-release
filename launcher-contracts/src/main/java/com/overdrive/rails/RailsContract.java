package com.overdrive.rails;

/**
 * Names, flags and status codes shared by core (the shell-UID camera daemon), the main app's broker and the launcher.
 *
 * <p>Transport: core creates an {@link ILauncherRails} and registers it with the main app by
 * {@code ContentResolver.call(AUTHORITY, METHOD_REGISTER)}, the binder in {@link #EXTRA_RAILS}. The main app accepts that
 * only from {@link #SHELL_UID}, and vends the binder to clients through {@link IRailsBroker}, a bound service protected by
 * the signature permission {@link #PERMISSION}. Core checks every call's UID against the main app's signing certificate.
 */
public final class RailsContract {
    /**
     * Contract version. Parcels are forward compatible: fields are only ever appended to a group, and calls only ever
     * appended to {@link ILauncherRails}. 2 added {@code extension(name)}.
     */
    public static final int VERSION = 2;

    /** The main app: broker host and signing-certificate reference. */
    public static final String CORE_PACKAGE = "com.overdrive.app";
    /** Signature permission that protects the broker service. */
    public static final String PERMISSION = "com.overdrive.permission.LAUNCHER_RAILS";
    /** The broker's bound service in {@link #CORE_PACKAGE}. */
    public static final String BROKER_SERVICE = "com.overdrive.app.rails.broker.RailsBrokerService";
    /** Registration provider authority in {@link #CORE_PACKAGE}. */
    public static final String AUTHORITY = "com.overdrive.app.rails";

    /** Provider call: register core's rails ({@link #EXTRA_RAILS}, {@link #EXTRA_VERSION}). */
    public static final String METHOD_REGISTER = "register";
    /** Provider call: forget core's rails, if it is still the registered one ({@link #EXTRA_RAILS}). */
    public static final String METHOD_UNREGISTER = "unregister";
    public static final String EXTRA_RAILS = "rails";
    public static final String EXTRA_VERSION = "version";
    /** Register reply: a binder in the main app's process, which core watches to re-register after the app restarts. */
    public static final String EXTRA_TOKEN = "token";
    /** Register reply: the broker's registration count. */
    public static final String EXTRA_GENERATION = "generation";

    /** Interface descriptors, as AIDL derives them. */
    public static final String RAILS_DESCRIPTOR = "com.overdrive.rails.ILauncherRails";
    public static final String CALLBACK_DESCRIPTOR = "com.overdrive.rails.IRailsCallback";
    public static final String BROKER_DESCRIPTOR = "com.overdrive.rails.IRailsBroker";

    /** The only UID the registration provider accepts. */
    public static final int SHELL_UID = 2000;

    /** attach flags. */
    public static final int FLAG_SNAPSHOTS = 1;
    public static final int FLAG_TRAFFIC = 1 << 1;

    /** Status codes of attach and command. */
    public static final int STATUS_OK = 0;
    /** The caller is not signed with the main app's certificate. */
    public static final int STATUS_REFUSED = 1;
    /** Client and core versions cannot talk. */
    public static final int STATUS_INCOMPATIBLE = 2;
    /** Too many clients, or too many commands in flight. */
    public static final int STATUS_BUSY = 3;
    /** Core does not know this command type. */
    public static final int STATUS_UNSUPPORTED = 4;
    /** A malformed argument. */
    public static final int STATUS_INVALID = 5;
    /** The callback is not attached. */
    public static final int STATUS_NOT_ATTACHED = 6;
    /** Core is shutting down. */
    public static final int STATUS_UNAVAILABLE = 7;

    private RailsContract() {}

    /** A short English name of a STATUS_* code, for logs. */
    public static String statusName(int status) {
        switch (status) {
            case STATUS_OK: return "ok";
            case STATUS_REFUSED: return "refused";
            case STATUS_INCOMPATIBLE: return "incompatible";
            case STATUS_BUSY: return "busy";
            case STATUS_UNSUPPORTED: return "unsupported";
            case STATUS_INVALID: return "invalid";
            case STATUS_NOT_ATTACHED: return "not attached";
            case STATUS_UNAVAILABLE: return "unavailable";
            default: return "status " + status;
        }
    }
}
