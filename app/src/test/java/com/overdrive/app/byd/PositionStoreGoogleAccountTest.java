package com.overdrive.app.byd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class PositionStoreGoogleAccountTest {
    @Test
    public void onlyPlainEmailsAreAccepted() {
        assertTrue(PositionStore.isValidGoogleAccount("driver.one+car@gmail.com"));
        assertFalse(PositionStore.isValidGoogleAccount("driver"));
        assertFalse(PositionStore.isValidGoogleAccount("a@b"));
        assertFalse(PositionStore.isValidGoogleAccount("a b@example.com"));
        assertFalse(PositionStore.isValidGoogleAccount("a@example.com; rm -rf"));
        assertFalse(PositionStore.isValidGoogleAccount(null));
    }

    @Test
    public void entryWithoutAccountReadsAsNone() throws Exception {
        assertNull(PositionStore.googleAccount(new JSONObject()));
        assertNull(PositionStore.googleAccount(new JSONObject().put("googleAccount", " ")));
        assertEquals("a@example.com", PositionStore.googleAccount(new JSONObject().put("googleAccount", "a@example.com")));
    }
}
