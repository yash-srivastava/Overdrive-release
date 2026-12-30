package com.overdrive.app.keygrab;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Set;

public class KeySeenTest {

    @Test
    public void aPassedPressIsSeenOnceByTheBridge() {
        KeySeen s = new KeySeen();
        s.downDecided(87, true);
        s.mark(87, true, 0, 1_000);
        assertTrue(s.take(87, true, 0, 1_010));
        // The same forwarded copy can't be skipped twice.
        assertFalse(s.take(87, true, 0, 1_020));
        assertTrue(s.downPassed(87));
        s.mark(87, false, 0, 1_100);
        assertTrue(s.take(87, false, 0, 1_110));
        s.downEnded(87);
        assertFalse(s.downPassed(87));
    }

    @Test
    public void aKeyTheBridgeNeverSawIsWatchedByTheFilter() {
        KeySeen s = new KeySeen();
        // An unbound key the daemon passed alone: no mark, so the filter hands it to the exit watch.
        assertFalse(s.take(88, true, 0, 1_000));
        assertFalse(s.take(88, false, 0, 1_050));
    }

    @Test
    public void aStaleMarkDoesNotHideALaterPress() {
        KeySeen s = new KeySeen();
        s.mark(87, true, 0, 1_000);
        assertFalse(s.take(87, true, 0, 1_000 + KeySeen.WINDOW_MS + 1));
    }

    @Test
    public void downRepeatAndUpAreSeparate() {
        KeySeen s = new KeySeen();
        s.mark(87, true, 1, 1_000);
        assertFalse(s.take(87, true, 0, 1_001));
        assertTrue(s.take(87, true, 1, 1_002));
    }

    @Test
    public void theCloneIsTheNewDeviceId() {
        assertTrue(KeyGrabDaemon.isNewDevice(Set.of(5), Set.of(5, 9)));
        // A second device with the same name that was already there is not the clone.
        assertFalse(KeyGrabDaemon.isNewDevice(Set.of(5, 7), Set.of(5, 7)));
        assertFalse(KeyGrabDaemon.isNewDevice(Set.of(5), Set.of(5)));
    }
}
