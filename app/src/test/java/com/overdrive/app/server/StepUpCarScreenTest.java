package com.overdrive.app.server;

import static com.overdrive.app.server.LoopbackPeerAuthTest.IMPOSTOR;
import static com.overdrive.app.server.LoopbackPeerAuthTest.LAUNCHER;
import static com.overdrive.app.server.LoopbackPeerAuthTest.MAIN_APP;
import static com.overdrive.app.server.LoopbackPeerAuthTest.OTHER_APP;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.function.IntSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The step-up lock treats a request as the car screen only when it comes over loopback, untunnelled,
 * from OverDrive's app or launcher, the callers AuthMiddleware's no-JWT tier admits. A shell or
 * other-app process holding a session gets asked like a remote caller.
 */
public class StepUpCarScreenTest {

    private final LoopbackPeerAuthTest.FakePackages packages = new LoopbackPeerAuthTest.FakePackages();

    @Before public void installPackages() {
        OverDriveApps.setPackagesForTest(packages);
    }

    @After public void restore() {
        OverDriveApps.setPackagesForTest(null);
    }

    private static HttpServer.CallerFacts facts(boolean loopback, boolean tunnel, IntSupplier uid) {
        return new HttpServer.CallerFacts(loopback, tunnel, "127.0.0.1", "fakeSessionValue", null, "POST",
                "/api/vehicle/unlock", false, null, null, "", uid);
    }

    private static boolean car(int uid) {
        return StepUpGate.fromCarScreen(facts(true, false, () -> uid));
    }

    @Test public void overDrivesAppsOverLoopbackAreTheCarScreen() {
        assertTrue(car(MAIN_APP));
        assertTrue(car(1_000_000 + MAIN_APP));
        assertTrue(car(LAUNCHER));
    }

    @Test public void theShellOtherAppsAndUnknownPeersAreNot() {
        assertFalse(car(OverDriveApps.SHELL_UID));
        assertFalse(car(0));
        assertFalse(car(1000));
        assertFalse(car(OTHER_APP));
        assertFalse(car(IMPOSTOR));
        assertFalse(car(PeerUid.UNKNOWN));
        assertFalse(StepUpGate.fromCarScreen(facts(true, false, null)));
        assertFalse(StepUpGate.fromCarScreen(null));
    }

    @Test public void theAppThroughATunnelOrTheNetworkIsNotAndIsNotLookedUp() {
        int[] asked = {0};
        IntSupplier counting = () -> { asked[0]++; return MAIN_APP; };
        assertFalse(StepUpGate.fromCarScreen(facts(true, true, counting)));
        assertFalse(StepUpGate.fromCarScreen(facts(false, false, counting)));
        assertEquals(0, asked[0]);
    }

    @Test public void aPackageServiceThatCannotAnswerFailsClosed() {
        packages.broken = true;
        OverDriveApps.setPackagesForTest(packages);
        assertFalse(car(MAIN_APP));
        assertFalse(car(LAUNCHER));
    }

    @Test public void everyCarScreenCheckGoesThroughThePeerUid() throws Exception {
        String gate = read("app/src/main/java/com/overdrive/app/server/StepUpGate.java");
        int helper = gate.indexOf("static boolean fromCarScreen(");
        assertTrue(helper > 0);
        String outside = gate.substring(0, helper) + gate.substring(gate.indexOf("\n    }\n", helper));
        // loopbackOnly, where present, accepts any loopback caller on purpose (the head unit's restart callers).
        int anyLoopback = outside.indexOf("static boolean loopbackOnly(");
        if (anyLoopback > 0) {
            outside = outside.substring(0, anyLoopback) + outside.substring(outside.indexOf("\n    }\n", anyLoopback));
        }
        assertFalse("a loopback check skips the peer UID", outside.contains("f.loopback"));
        String vehicle = read("app/src/main/java/com/overdrive/app/server/VehicleControlApiHandler.java");
        assertTrue(vehicle.contains("return f != null && !StepUpGate.fromCarScreen(f);"));
        String server = read("app/src/main/java/com/overdrive/app/server/HttpServer.java");
        assertEquals(2, count(server, "client.getInetAddress(), body, peerUid));"));
        // The lock's own settings, pairing and status texts use the same car-screen test.
        String stepUpApi = read("app/src/main/java/com/overdrive/app/server/StepUpApiHandler.java");
        assertFalse("a car-screen check skips the peer UID", stepUpApi.contains("f != null && f.loopback"));
        assertEquals(4, count(stepUpApi, "StepUpGate.fromCarScreen(f)"));
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
