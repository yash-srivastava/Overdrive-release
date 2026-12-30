package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** BYD100F holds every lock and unlock setting off and keeps detection available. */
public class RemoteAccessSettingsLockedActionsTest {
    private static final String[] LOCKED = {
            "unlockEnabled", "lockEnabled", "keyFobLockEnabled", "phonePriority",
            "lockWithKeyInside", "restrictLockToOutsideSafeZones", "restrictUnlockToOutsideSafeZones",
            "parkedBluetoothSafeZoneEnabled", "notifyPush", "notifyTelegram"};

    private static JSONObject allOn() throws Exception {
        JSONObject settings = RemoteAccessSettings.defaults().put("enabled", true).put("dryRun", false)
                .put("cloudFallback", true).put("keyFobEnabled", true);
        for (String key : LOCKED) settings.put(key, true);
        return settings;
    }

    @Test
    public void savedActionsAreHeldOffAndDetectionStays() throws Exception {
        JSONObject locked = RemoteAccessSettings.lockActions(allOn());
        for (String key : LOCKED) assertFalse(key, locked.getBoolean(key));
        assertFalse("preview stays the user's choice", locked.getBoolean("dryRun"));
        assertTrue(locked.getBoolean("enabled"));
        assertTrue(locked.getBoolean("keyFobEnabled"));
        assertTrue("shared with the dashboard buttons", locked.getBoolean("cloudFallback"));
    }

    @Test
    public void presenceIsNeverPublishedWithLockedActions() throws Exception {
        JSONObject settings = allOn().put("keepBluetoothOn", true);
        assertTrue(RemoteAccessSettings.publishesPresence(settings, false));
        assertFalse(RemoteAccessSettings.publishesPresence(settings, true));
        assertFalse(RemoteAccessSettings.publishesPresence(settings.put("keepBluetoothOn", false), false));
    }

    @Test
    public void saveRequestsCannotTurnActionsOn() throws Exception {
        JSONObject patch = new JSONObject().put("dryRun", false).put("cloudFallback", false)
                .put("keyFobEnabled", true);
        for (String key : LOCKED) patch.put(key, true);
        JSONObject result = RemoteAccessSettings.lockedPatch(patch);
        for (String key : LOCKED) assertFalse(key, result.getBoolean(key));
        assertFalse(result.getBoolean("dryRun"));
        assertTrue(result.getBoolean("keyFobEnabled"));
        assertEquals(1, RemoteAccessSettings.lockedPatch(
                new JSONObject().put("keepBluetoothOn", true)).length());
    }

    @Test
    public void saveRequestsKeepTheCloudFallbackChoiceForTheDashboardButtons() throws Exception {
        assertFalse(RemoteAccessSettings.lockedPatch(new JSONObject().put("cloudFallback", false))
                .optBoolean("cloudFallback", true));
        assertTrue(RemoteAccessSettings.lockedPatch(new JSONObject().put("cloudFallback", true))
                .optBoolean("cloudFallback", false));
    }
}
