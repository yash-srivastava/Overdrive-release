package com.overdrive.app.monitor;

import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class WifiClientConnectionTest {
    @Test public void cachedScanSsidMustMatchLiteralSavedName() {
        assertTrue(WifiClientConnection.matchesScanSsid("\"Home\"", "Home"));
        assertTrue(WifiClientConnection.matchesScanSsid("\" Home \"", " Home "));
        assertFalse(WifiClientConnection.matchesScanSsid("\"Home\"", "home"));
        assertFalse(WifiClientConnection.matchesScanSsid("\"Home\"", " Home "));
        assertFalse(WifiClientConnection.matchesScanSsid("\"Home\"", ""));
        assertFalse(WifiClientConnection.matchesScanSsid("\"Home\"", null));
    }

    @Test public void expiredRequestCannotStartAnotherBinderCall() {
        assertTrue(WifiClientConnection.expired(System.nanoTime() - 1));
        assertFalse(WifiClientConnection.expired(System.nanoTime() + TimeUnit.SECONDS.toNanos(12)));
    }

    @Test public void cancelledRequestCannotStartAnotherBinderCall() {
        Thread.currentThread().interrupt();
        try {
            assertTrue(WifiClientConnection.expired(System.nanoTime() + TimeUnit.SECONDS.toNanos(12)));
        } finally {
            Thread.interrupted();
        }
    }
}
