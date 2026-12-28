package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.function.IntSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Only OverDrive's own app, on this head unit, may turn the cluster keyboard's accessibility service on. */
public class ClusterKeyboardRouteTest {

    private final LoopbackPeerAuthTest.FakePackages packages = new LoopbackPeerAuthTest.FakePackages();

    @Before public void installPackages() {
        OverDriveApps.setPackagesForTest(packages);
    }

    @After public void restore() {
        OverDriveApps.setPackagesForTest(null);
    }

    private static HttpServer.CallerFacts facts(boolean loopback, boolean tunnel, IntSupplier uid) {
        return new HttpServer.CallerFacts(loopback, tunnel, "127.0.0.1", null, null, "POST",
                "/api/cluster/apps/keyboard", false, null, null, "", uid);
    }

    @Test
    public void theMainAppOnThisHeadUnitMayAsk() {
        assertTrue(ClusterAppToolsApiHandler.keyboardCallerAllowed(
                facts(true, false, () -> LoopbackPeerAuthTest.MAIN_APP)));
    }

    @Test
    public void everyOtherCallerIsRefused() {
        assertFalse(ClusterAppToolsApiHandler.keyboardCallerAllowed(null));
        assertFalse(ClusterAppToolsApiHandler.keyboardCallerAllowed(
                facts(true, true, () -> LoopbackPeerAuthTest.MAIN_APP)));
        assertFalse(ClusterAppToolsApiHandler.keyboardCallerAllowed(
                facts(false, false, () -> LoopbackPeerAuthTest.MAIN_APP)));
        assertFalse(ClusterAppToolsApiHandler.keyboardCallerAllowed(
                facts(true, false, () -> LoopbackPeerAuthTest.OTHER_APP)));
        assertFalse(ClusterAppToolsApiHandler.keyboardCallerAllowed(
                facts(true, false, () -> LoopbackPeerAuthTest.LAUNCHER)));
        assertFalse(ClusterAppToolsApiHandler.keyboardCallerAllowed(
                facts(true, false, () -> OverDriveApps.SHELL_UID)));
        assertFalse(ClusterAppToolsApiHandler.keyboardCallerAllowed(
                facts(true, false, () -> PeerUid.UNKNOWN)));
    }
}
