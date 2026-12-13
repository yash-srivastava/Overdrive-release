package com.overdrive.app.rails.bundle;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.rails.bundle.BundleContract;

import org.junit.Test;

/**
 * lv2-contribcore: the official release, which carries the launcher, still refuses an installed launcher signed with
 * another key; a build that carries none (a contributor's) accepts the official launcher already installed.
 */
public class LauncherSignerTest {
    @Test
    public void signedLikeTheMainAppIsOursInEveryBuild() {
        for (boolean carries : new boolean[] {true, false}) {
            for (boolean official : new boolean[] {true, false}) {
                assertEquals(BundleContract.SIGNER_MATCH, LauncherSigner.of(true, carries, official));
            }
        }
    }

    @Test
    public void aBuildThatCarriesTheLauncherStillRefusesEveryOtherSigner() {
        assertEquals(BundleContract.SIGNER_FOREIGN, LauncherSigner.of(false, true, true));
        assertEquals(BundleContract.SIGNER_FOREIGN, LauncherSigner.of(false, true, false));
    }

    @Test
    public void aBuildWithoutOneAcceptsTheOfficialLauncherOnly() {
        assertEquals(BundleContract.SIGNER_OFFICIAL, LauncherSigner.of(false, false, true));
        assertEquals(BundleContract.SIGNER_FOREIGN, LauncherSigner.of(false, false, false));
    }

    @Test
    public void coreManagesOursAndTheAcceptedOfficialOne() {
        assertTrue(LauncherSigner.accepted(BundleContract.SIGNER_MATCH));
        assertTrue(LauncherSigner.accepted(BundleContract.SIGNER_OFFICIAL));
        assertFalse(LauncherSigner.accepted(BundleContract.SIGNER_FOREIGN));
        assertFalse(LauncherSigner.accepted(BundleContract.SIGNER_UNKNOWN));
    }
}
