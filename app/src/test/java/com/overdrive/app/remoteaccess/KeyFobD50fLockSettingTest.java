package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** #1860: the D50F departure lock needs both opt-ins, each exactly true. */
public class KeyFobD50fLockSettingTest {
    @Test public void needsTheExperimentAndTheLockOptIn() throws Exception {
        assertFalse(RemoteAccessSettings.keyFobD50fLock(null));
        assertFalse(RemoteAccessSettings.keyFobD50fLock(new JSONObject()));
        assertFalse(RemoteAccessSettings.keyFobD50fLock(new JSONObject().put("keyFobD50fLock", true)));
        assertFalse(RemoteAccessSettings.keyFobD50fLock(new JSONObject().put("keyFobD50fExperiment", true)));
        assertFalse(RemoteAccessSettings.keyFobD50fLock(new JSONObject()
                .put("keyFobD50fExperiment", true).put("keyFobD50fLock", "true")));
        assertTrue(RemoteAccessSettings.keyFobD50fLock(new JSONObject()
                .put("keyFobD50fExperiment", true).put("keyFobD50fLock", true)));
    }
}
