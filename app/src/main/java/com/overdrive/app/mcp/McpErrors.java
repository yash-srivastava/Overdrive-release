package com.overdrive.app.mcp;

/**
 * Error codes a tool returns in {@code structuredContent.error.code}. The setup note and the public
 * guide document them, so an agent can act on the code without parsing the message. Never rename one.
 */
public final class McpErrors {

    /** Agent access is switched off on the car (the kill switch). */
    public static final String DISABLED = "disabled";
    /** The token is read-only and the tool needs control. */
    public static final String SCOPE_DENIED = "scope_denied";
    /** "Allow vehicle control" is off on the car. */
    public static final String CONTROL_DISABLED = "control_disabled";
    /** The owner's Face ID / fingerprint lock covers this action; a remote agent can't answer it. */
    public static final String STEPUP_REQUIRED = "stepup_required";
    /** Vehicle data isn't available yet (the car is starting, or the reading is missing). */
    public static final String CAR_UNAVAILABLE = "car_unavailable";
    /** The car is off and this needs it awake (or parked/stopped, as the message says). */
    public static final String CAR_ASLEEP = "car_asleep";
    /** This car, firmware or setup can't do it. */
    public static final String NOT_SUPPORTED = "not_supported";
    public static final String INVALID_ARGUMENT = "invalid_argument";
    public static final String NOT_FOUND = "not_found";
    /** Too many calls; {@code details.retryAfterSec} says when to retry. */
    public static final String RATE_LIMITED = "rate_limited";
    /** Working on it (cameras warming up); retry after {@code details.retryAfterSec}. */
    public static final String BUSY = "busy";
    /** The car was asked and refused or didn't confirm. */
    public static final String FAILED = "failed";
    public static final String INTERNAL = "internal";

    private McpErrors() {}
}
