package com.overdrive.app.daemon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.net.wifi.WifiManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** The parked Wi-Fi keep-alive runs the enable command only when Wi-Fi is not on, failing open. */
public class WifiKeepAliveGateTest {

    private static final int[] NOT_ON = {WifiManager.WIFI_STATE_DISABLING,
            WifiManager.WIFI_STATE_DISABLED, WifiManager.WIFI_STATE_UNKNOWN,
            WifiKeepAliveGate.STATE_UNREADABLE, 42};

    @Test
    public void skipsOnlyWhileOnOrEnablingAndOffTheBlindTicks() {
        for (long tick = 0; tick <= 400; tick++) {
            boolean blind = tick % WifiKeepAliveGate.BLIND_EVERY_TICKS == 0;
            assertEquals(blind,
                    WifiKeepAliveGate.shouldRunEnable(WifiManager.WIFI_STATE_ENABLED, tick));
            assertEquals(blind,
                    WifiKeepAliveGate.shouldRunEnable(WifiManager.WIFI_STATE_ENABLING, tick));
            for (int state : NOT_ON) {
                assertTrue(WifiKeepAliveGate.shouldRunEnable(state, tick));
            }
        }
    }

    @Test
    public void blindRunIsEvery15MinutesAtTheTenSecondTick() {
        assertEquals(90, WifiKeepAliveGate.BLIND_EVERY_TICKS);
        assertTrue(WifiKeepAliveGate.shouldRunEnable(WifiManager.WIFI_STATE_ENABLED, 0));
        assertFalse(WifiKeepAliveGate.shouldRunEnable(WifiManager.WIFI_STATE_ENABLED, 30));
        assertTrue(WifiKeepAliveGate.shouldRunEnable(WifiManager.WIFI_STATE_ENABLED, 90));
    }

    @Test
    public void enableCommandStaysBehindSuppressionGenerationAndFailOpenRead() throws Exception {
        String daemon = read("app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        int start = daemon.indexOf(
                "private static void ensureWifiEnabled(long transitionGeneration, long tick)");
        String body = daemon.substring(start, daemon.indexOf("\n    }\n", start));
        int suppressed = body.indexOf("UnifiedConfigManager.isWifiKeepAliveSuppressed()");
        int generation = body.indexOf("isKeepAliveCommitCurrent(transitionGeneration)");
        int state = body.indexOf("readKeepAliveWifiState()");
        int gate = body.indexOf("if (WifiKeepAliveGate.shouldRunEnable(wifiState, tick)) {\n"
                + "            ShellResult result = execShellResult(\n"
                + "                    CMD_WIFI_ENABLE(),");
        assertTrue(start > 0 && suppressed > 0 && generation > suppressed && state > generation);
        assertTrue(gate > state && !body.substring(state).contains("return"));
        assertTrue(daemon.contains("ensureWifiEnabled(transitionGeneration, tick);"));

        int read = daemon.indexOf("private static int readKeepAliveWifiState()");
        String reader = daemon.substring(read, start);
        assertTrue(reader.contains("return wm != null ? wm.getWifiState()"
                + " : WifiKeepAliveGate.STATE_UNREADABLE;\n        } catch (Throwable t) {"));
        assertTrue(reader.contains(
                "            return WifiKeepAliveGate.STATE_UNREADABLE;\n        }\n    }"));
        assertEquals(2, reader.split("return ", -1).length - 1);
        assertFalse(reader.contains("dumpsys") || body.contains("dumpsys"));
    }

    private static String read(String path) throws Exception {
        for (Path dir = Paths.get("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path file = dir.resolve(path);
            if (Files.isRegularFile(file)) {
                return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Could not locate " + path);
    }
}
