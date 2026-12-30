package com.overdrive.app.navmap.cluster;

import com.overdrive.app.camera.dilink5.ClusterTransport;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The windshield HUD is available on both hosted transports, not only the DiLink 5 one. */
public class ClusterGuidanceDaemonHudTest {
    @Test public void hudIsSupportedOnDiLink5() {
        assertTrue(ClusterGuidanceDaemon.hudSupported(ClusterTransport.DILINK5));
    }

    @Test public void hudIsSupportedOnAaosHdmi() {
        assertTrue(ClusterGuidanceDaemon.hudSupported(ClusterTransport.AAOS_HDMI));
    }

    @Test public void hudIsNotSupportedOnLegacy() {
        assertFalse(ClusterGuidanceDaemon.hudSupported(ClusterTransport.LEGACY));
    }

    @Test public void hudIsNotSupportedWithoutATransport() {
        assertFalse(ClusterGuidanceDaemon.hudSupported(null));
    }

    /** The Sealion 7 resolves to AAOS_HDMI, which must count as HUD-supported. */
    @Test public void sealion7ResolvesToAHudTransport() {
        assertTrue(ClusterTransport.isAaosHdmiFirmware("DX_BYD_AUTO", 30));
    }
}
