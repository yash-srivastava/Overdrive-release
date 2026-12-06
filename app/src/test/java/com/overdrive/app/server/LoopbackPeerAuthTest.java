package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.function.IntSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The no-JWT loopback tier admits only OverDrive's own apps, told by the UID owning the peer
 * socket: the main app (any Android user) and the OverDrive Launcher signed like it. The shell UID
 * (adb shell, the daemons, the tunnel helpers), root, other apps and an unknown UID get the 401 a
 * caller without a session gets; so does a tunnel-fingerprinted request from the main app.
 */
public class LoopbackPeerAuthTest {
    static final int MAIN_APP = 10116;
    static final int LAUNCHER = 10117;
    static final int IMPOSTOR = 10118;   // takes the launcher's package name, other signature
    static final int OTHER_APP = 10200;

    /** The package service as a car with both apps installed answers it. */
    static final class FakePackages implements OverDriveApps.Packages {
        int mainUid = MAIN_APP;
        boolean broken;

        @Override public int mainAppUid() {
            if (broken) throw new IllegalStateException("package service down");
            return mainUid;
        }

        @Override public String[] packagesFor(int uid) {
            if (broken) throw new IllegalStateException("package service down");
            if (uid % 100000 == MAIN_APP) return new String[]{OverDriveApps.MAIN_APP};
            if (uid == LAUNCHER || uid == IMPOSTOR) return new String[]{OverDriveApps.LAUNCHER};
            if (uid == OTHER_APP) return new String[]{"com.example.other"};
            return null;
        }

        @Override public boolean signedLike(int uid, int mainUid) {
            return uid == LAUNCHER && mainUid == MAIN_APP;
        }
    }

    private final FakePackages packages = new FakePackages();

    @Before public void installPackages() {
        OverDriveApps.setPackagesForTest(packages);
    }

    @After public void restore() {
        OverDriveApps.setPackagesForTest(null);
    }

    private static boolean admitted(java.net.SocketAddress peer, boolean tunnel, String origin, IntSupplier uid)
            throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean ok = AuthMiddleware.checkAuth("/api/settings/unified", null, null, out, peer, tunnel,
                origin, 8080, "127.0.0.1:8080", uid);
        if (!ok) assertTrue(out.toString("UTF-8"), out.toString("UTF-8").contains("401 Unauthorized"));
        return ok;
    }

    private static InetSocketAddress loopback() throws Exception {
        return new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 50123);
    }

    /** An ::1 peer as Android prints it (the JVM brackets the address, Android does not). */
    private static java.net.SocketAddress androidV6Loopback() {
        return new java.net.SocketAddress() {
            @Override public String toString() { return "/0:0:0:0:0:0:0:1:50123"; }
        };
    }

    @Test public void overDrivesAppsAreAdmittedWithoutAJwt() throws Exception {
        assertTrue(admitted(loopback(), false, null, () -> MAIN_APP));
        assertTrue(admitted(loopback(), false, "http://127.0.0.1:8080", () -> MAIN_APP));
        assertTrue(admitted(androidV6Loopback(), false, null, () -> MAIN_APP));
        // The main app in a headless system user's user 10.
        assertTrue(admitted(loopback(), false, null, () -> 1_000_000 + MAIN_APP));
        assertTrue(admitted(loopback(), false, null, () -> LAUNCHER));
    }

    @Test public void theShellOtherAppsAndUnknownPeersNeedAJwt() throws Exception {
        assertFalse(admitted(loopback(), false, null, () -> OverDriveApps.SHELL_UID));
        assertFalse(admitted(loopback(), false, null, () -> 0));
        assertFalse(admitted(loopback(), false, null, () -> 1000));
        assertFalse(admitted(loopback(), false, null, () -> OTHER_APP));
        assertFalse(admitted(loopback(), false, null, () -> IMPOSTOR));
        assertFalse(admitted(loopback(), false, null, () -> PeerUid.UNKNOWN));
        assertFalse(admitted(loopback(), false, null, null));
        // The overloads without the connection never reach the tier.
        assertFalse(AuthMiddleware.checkAuth("/api/settings/unified", null, null, new ByteArrayOutputStream(),
                loopback(), false));
        assertFalse(AuthMiddleware.checkAuth("/api/settings/unified", null, null, new ByteArrayOutputStream(),
                loopback(), false, null, 8080, "127.0.0.1:8080"));
    }

    @Test public void theAppIsStillRefusedThroughATunnelOrFromAForeignOrigin() throws Exception {
        assertFalse(admitted(loopback(), true, null, () -> MAIN_APP));
        assertFalse(admitted(loopback(), false, "http://evil.example", () -> MAIN_APP));
        assertFalse(admitted(new InetSocketAddress(InetAddress.getByName("192.168.43.20"), 50123), false, null,
                () -> MAIN_APP));
    }

    @Test public void aPackageServiceThatCannotAnswerFailsClosed() throws Exception {
        packages.broken = true;
        OverDriveApps.setPackagesForTest(packages);
        assertFalse(admitted(loopback(), false, null, () -> MAIN_APP));
        assertFalse(admitted(loopback(), false, null, () -> LAUNCHER));
        packages.broken = false;
        packages.mainUid = -1;
        OverDriveApps.setPackagesForTest(packages);
        assertFalse(admitted(loopback(), false, null, () -> MAIN_APP));
    }

    @Test public void theUidIsOnlyLookedUpWhenTheTierIsReached() throws Exception {
        int[] asked = {0};
        IntSupplier counting = () -> { asked[0]++; return MAIN_APP; };
        AuthMiddleware.checkAuth("/shared/app.js", null, null, new ByteArrayOutputStream(), loopback(), false,
                null, 8080, "127.0.0.1:8080", counting);
        AuthMiddleware.checkAuth("/api/settings/unified", null, null, new ByteArrayOutputStream(), loopback(), true,
                null, 8080, "127.0.0.1:8080", counting);
        assertTrue("asked " + asked[0], asked[0] == 0);
    }
}
