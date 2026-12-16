package com.overdrive.app.monitor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public class WifiStateProbeTest {
    @Test public void tokens() {
        assertEquals("wifi=connected", WifiStateProbe.token(true, null));
        assertEquals("wifi=connected", WifiStateProbe.token(true, Boolean.FALSE));
        assertEquals("wifi=on_not_connected", WifiStateProbe.token(false, Boolean.TRUE));
        assertEquals("wifi=off", WifiStateProbe.token(false, Boolean.FALSE));
        assertEquals("wifi=unknown", WifiStateProbe.token(false, null));
    }

    @Test public void settingsValues() {
        assertEquals(Boolean.TRUE, WifiStateProbe.parseWifiOn("1\n"));
        assertEquals(Boolean.TRUE, WifiStateProbe.parseWifiOn("2"));
        assertEquals(Boolean.FALSE, WifiStateProbe.parseWifiOn(" 0 "));
        assertNull(WifiStateProbe.parseWifiOn("null"));
        assertNull(WifiStateProbe.parseWifiOn(null));
    }

    @Test public void theAsyncProbeNeverHoldsTheCallerAndStillDeliversTheToken() throws Exception {
        CountDownLatch shellRead = new CountDownLatch(1);
        CountDownLatch delivered = new CountDownLatch(1);
        AtomicReference<String> token = new AtomicReference<>();
        Thread caller = new Thread(() -> WifiStateProbe.describeAsync(() -> {
            try {
                shellRead.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return "wifi=off";
        }, value -> {
            token.set(value);
            delivered.countDown();
        }));

        caller.start();
        caller.join(2_000L);
        assertFalse("the caller returned while the shell read was still running", caller.isAlive());
        assertNull(token.get());

        shellRead.countDown();
        assertTrue(delivered.await(5, TimeUnit.SECONDS));
        assertEquals("wifi=off", token.get());
    }

    @Test public void aProbeThatThrowsStillDeliversUnknown() throws Exception {
        CountDownLatch delivered = new CountDownLatch(1);
        AtomicReference<String> token = new AtomicReference<>();

        WifiStateProbe.describeAsync(() -> {
            throw new IllegalStateException("shell gone");
        }, value -> {
            token.set(value);
            delivered.countDown();
        });

        assertTrue(delivered.await(5, TimeUnit.SECONDS));
        assertEquals("wifi=unknown", token.get());
    }
}
