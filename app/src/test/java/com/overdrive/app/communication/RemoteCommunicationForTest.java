package com.overdrive.app.communication;

/** {@link RemoteCommunicationSettings}' package-private snapshot, for tests in other packages. */
public final class RemoteCommunicationForTest {
    private RemoteCommunicationForTest() {}

    /** Remote voice and messages on, nothing emergency-disabled: talk would be ready with the car on. */
    public static RemoteCommunicationSettings.Snapshot voiceOn() {
        return new RemoteCommunicationSettings.Snapshot(true, 70, true, false);
    }

    /** Cabin listening on, nothing emergency-disabled: listening would be ready with the car on. */
    public static RemoteCommunicationSettings.Snapshot listenerOn() {
        return new RemoteCommunicationSettings.Snapshot(false, 70, false, true, false, false);
    }
}
