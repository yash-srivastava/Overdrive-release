package com.overdrive.app.rails.host;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.rails.RailsContract;
import com.overdrive.rails.RailsSigners;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

/**
 * lv2-contribcore: core's rails caller check also accepts the official launcher on a core signed with another key, and
 * nothing else: only the launcher package, alone in its UID, signed with the official certificate alone.
 */
public class OfficialLauncherTest {
    private static final String LAUNCHER = "com.overdrive.launcher";
    private static final String OFFICIAL = RailsSigners.OFFICIAL_SHA256;
    /** Two other certificates: a contributor's and a machine's debug one (made-up digests). */
    private static final String OTHER_CERT = "5d2e9a4c7b1f0e3d6a8c2b4f1e7d9a3c5b0f2e4d6a8c1b3f5e7d9a2c4b6f8e0d";
    private static final String DEBUG_CERT = "3f1c2b0d9e8a7f6e5d4c3b2a1908f7e6d5c4b3a291807f6e5d4c3b2a19080706";

    private static String[] of(String... s) {
        return s;
    }

    @Test
    public void theLauncherSignedWithTheOfficialCertificateIsAccepted() {
        assertTrue(OfficialLauncher.accepts(of(LAUNCHER), of(OFFICIAL)));
        assertTrue("hex case doesn't matter", OfficialLauncher.accepts(of(LAUNCHER), of(OFFICIAL.toUpperCase())));
    }

    @Test
    public void anyOtherPackageIsNot() {
        for (String pkg : of("com.example.home", "com.overdrive.app", "com.overdrive.launcher.debug", "")) {
            assertFalse(pkg, OfficialLauncher.accepts(of(pkg), of(OFFICIAL)));
        }
        // A UID shared with another package isn't the launcher's alone.
        assertFalse(OfficialLauncher.accepts(of(LAUNCHER, "com.example.home"), of(OFFICIAL)));
        assertFalse(OfficialLauncher.accepts(null, of(OFFICIAL)));
        assertFalse(OfficialLauncher.accepts(of(), of(OFFICIAL)));
    }

    @Test
    public void theLauncherSignedWithAnyOtherKeyIsNot() {
        for (String cert : of(OTHER_CERT, DEBUG_CERT, "", "c4469339")) {
            assertFalse(cert, OfficialLauncher.accepts(of(LAUNCHER), of(cert)));
        }
        assertFalse("a second signer", OfficialLauncher.accepts(of(LAUNCHER), of(OFFICIAL, DEBUG_CERT)));
        assertFalse("unreadable", OfficialLauncher.accepts(of(LAUNCHER), null));
        assertFalse("none", OfficialLauncher.accepts(of(LAUNCHER), of()));
    }

    @Test
    public void onlyIsTheOneCertificateAndNoOther() {
        assertTrue(RailsSigners.only(of(OFFICIAL), OFFICIAL));
        assertFalse(RailsSigners.only(of(OFFICIAL, OFFICIAL), OFFICIAL));
        assertFalse(RailsSigners.only(new String[] {null}, OFFICIAL));
        assertFalse(RailsSigners.only(of(OTHER_CERT), OFFICIAL));
    }

    /**
     * lv2-contribaudit: a broadcast to the launcher asks its receiver for the rails' permission, except from a build
     * that carries no launcher to the official launcher (which can't hold it there), and to nothing else.
     */
    @Test
    public void broadcastsToTheLauncherAskForThePermissionUnlessOfficialFromABuildWithoutOne() {
        String p = RailsContract.PERMISSION;
        // the official build carries the launcher: always the permission, the official launcher's included
        assertEquals(p, OfficialLauncher.receiverPermission(true, of(OFFICIAL)));
        assertEquals(p, OfficialLauncher.receiverPermission(true, of(OTHER_CERT)));
        assertEquals(p, OfficialLauncher.receiverPermission(true, null));
        // a contributor's build: none for the official launcher alone
        assertNull(OfficialLauncher.receiverPermission(false, of(OFFICIAL)));
        assertNull("hex case doesn't matter", OfficialLauncher.receiverPermission(false, of(OFFICIAL.toUpperCase())));
        for (String cert : of(OTHER_CERT, DEBUG_CERT, "", "c4469339")) {
            assertEquals(cert, p, OfficialLauncher.receiverPermission(false, of(cert)));
        }
        assertEquals("a second signer", p, OfficialLauncher.receiverPermission(false, of(OFFICIAL, DEBUG_CERT)));
        assertEquals("not installed or unreadable", p, OfficialLauncher.receiverPermission(false, null));
        assertEquals("none", p, OfficialLauncher.receiverPermission(false, of()));
        // without a package manager to ask: the permission
        assertEquals(p, OfficialLauncher.launcherReceiverPermission(null, false));
        assertEquals(p, OfficialLauncher.launcherReceiverPermission(null, true));
    }

    /** lv2-contribaudit: no PendingIntent, no creator: nobody sent it. */
    @Test
    public void noPendingIntentIsNobodys() {
        assertEquals(-1, OfficialLauncher.creatorOf(null));
        assertFalse(OfficialLauncher.sentBy(null, null));
        assertFalse(OfficialLauncher.isCaller(null, 10_123));
    }

    @Test
    public void certificatesAreNamedByTheirSha256AsApksignerPrintsIt() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", RailsSigners.sha256(new byte[0]));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                RailsSigners.sha256("abc".getBytes(StandardCharsets.US_ASCII)));
    }
}
