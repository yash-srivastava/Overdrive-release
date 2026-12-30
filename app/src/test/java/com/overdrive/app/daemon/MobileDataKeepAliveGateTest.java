package com.overdrive.app.daemon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** The parked mobile-data keep-alive runs its commands unless both reads say on, failing open. */
public class MobileDataKeepAliveGateTest {

    // Only the first value is on: off, unreadable and anything not exactly "1" run the commands.
    private static final String[] VALUES = {"1", "0", MobileDataKeepAliveGate.UNREADABLE, null,
            "null", "", " 1", "1\n", "11", "true"};

    @Test
    public void skipsOnlyWhenBothReadsAreOnAndOffTheBlindTicks() {
        for (int d = 0; d < VALUES.length; d++) {
            for (int a = 0; a < VALUES.length; a++) {
                MobileDataKeepAliveGate state = new MobileDataKeepAliveGate(VALUES[d], VALUES[a]);
                boolean allOn = d == 0 && a == 0;
                assertEquals(allOn, state.isAllOn());
                for (long tick = 0; tick <= 270; tick++) {
                    assertEquals(tick % WifiKeepAliveGate.BLIND_EVERY_TICKS == 0 || !allOn, state.shouldRunEnable(tick));
                }
            }
        }
    }

    @Test
    public void onlyARecentReadOfOneIsReusedForAMinute() {
        assertFalse(MobileDataKeepAliveGate.reuseAlwaysOn(0L, 5_000L));
        assertTrue(MobileDataKeepAliveGate.reuseAlwaysOn(1_000L, 1_000L));
        assertTrue(MobileDataKeepAliveGate.reuseAlwaysOn(1_000L, 60_999L));
        assertFalse(MobileDataKeepAliveGate.reuseAlwaysOn(1_000L, 61_000L));
        // A clock that went backwards reads again.
        assertFalse(MobileDataKeepAliveGate.reuseAlwaysOn(10_000L, 9_999L));
    }

    @Test
    public void enableCommandsStayBehindSuppressionGenerationAndFailOpenReads() throws Exception {
        String daemon = read("app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java");
        int start = daemon.indexOf(
                "private static void ensureMobileDataEnabled(long transitionGeneration, long tick)");
        String body = daemon.substring(start, daemon.indexOf("\n    }\n", start));
        int suppressed = body.indexOf("UnifiedConfigManager.isDataKeepAliveSuppressed()");
        int generation = body.indexOf("isKeepAliveCommitCurrent(transitionGeneration)");
        String readState = "state = readKeepAliveDataState(transitionGeneration);\n"
                + "        if (state == null) {\n            return;\n";
        int state = body.indexOf(readState);
        int gate = body.indexOf("if (state.shouldRunEnable(tick)) {");
        int owner = body.indexOf("ShellOwnership ownership = () -> isKeepAliveCommitCurrent(transitionGeneration)");
        int enable = body.indexOf("execShellResult(CMD_DATA_ENABLE(), DEFAULT_SHELL_TIMEOUT_MS, ownership)");
        int remaining = body.indexOf("long remaining = deadline - android.os.SystemClock.elapsedRealtime();");
        int alwaysOnWrite = body.indexOf("execShellResult(CMD_DATA_ALWAYS_ON(), remaining, ownership)");
        assertTrue(gate > state && owner > gate && enable > owner
                && remaining > enable && alwaysOnWrite > remaining);
        assertTrue(body.contains("long deadline = android.os.SystemClock.elapsedRealtime() + DEFAULT_SHELL_TIMEOUT_MS;"));
        assertTrue(body.contains("&& !com.overdrive.app.config.UnifiedConfigManager.isDataKeepAliveSuppressed();"));
        assertTrue(body.contains("if (!enable.canceled && remaining > 0L && isShellOwnershipCurrent(ownership))"));
        assertTrue(body.contains("if (!enable.success && !enable.canceled)"));
        assertTrue(body.contains("if (!alwaysOn.success && !alwaysOn.canceled)"));
        assertTrue(body.contains("Mobile-data keepalive (svc data enable) failed:"));
        assertTrue(body.contains("Mobile-data keepalive (mobile_data_always_on) failed:"));
        assertTrue(start > 0 && suppressed > 0 && generation > suppressed && state > generation);
        // Only a canceled read returns after the read; nothing returns past the shell block.
        assertTrue(gate > state && !body.substring(state + readState.length()).contains("return"));
        assertEquals(3, body.split("return", -1).length - 1);
        assertTrue(daemon.contains("ensureMobileDataEnabled(transitionGeneration, tick);")
                && daemon.contains("cellularKeepAliveArmed ? readKeepAliveDataState("));

        // Telephony through the bounded lane (not on Android 11+), then one cmd child (no settings
        // script) only if it reads 1. It starts UNREADABLE, is set once, every return is pinned.
        int read = daemon.indexOf("static MobileDataKeepAliveGate readKeepAliveDataState(");
        String reader = daemon.substring(read, daemon.indexOf("\n    }\n", read));
        assertTrue(read > 0
                && reader.contains("String telephony = MobileDataKeepAliveGate.UNREADABLE;")
                && reader.contains("tm = context == null\n                    || android.os.Build"
                        + ".VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R ? null\n"));
        // The lane runs the call on its own thread, where the commit check is always false.
        assertTrue(reader.contains("boundedDataStateLane.invoke(\n"
                + "                    \"isDataEnabled\", 2000L,\n                    () -> "
                + "isKeepAliveGenerationCurrent(transitionGeneration), tm::isDataEnabled,\n")
                && !reader.contains("tm.isDataEnabled()"));
        int skip = reader.indexOf("if (enabled != null && enabled.value != null) telephony = "
                + "enabled.value ? \"1\" : \"0\";\n        } catch (Throwable ignored) {\n"
                + "        }\n        if (!\"1\".equals(telephony)) {\n");
        // A read of exactly 1 is reused for a minute; any other result is not kept.
        int reuse = reader.indexOf("if (MobileDataKeepAliveGate.reuseAlwaysOn(alwaysOnReadOneAtMs, now)) {\n"
                + "            return new MobileDataKeepAliveGate(telephony, \"1\");\n        }\n");
        int alwaysOn = reader.indexOf("ShellResult alwaysOn = execShellResult(\n"
                + "                \"cmd settings get global mobile_data_always_on\",\n"
                + "                DEFAULT_SHELL_TIMEOUT_MS,\n"
                + "                () -> isKeepAliveCommitCurrent(transitionGeneration));\n"
                + "        if (alwaysOn.canceled) {\n            return null;\n        }\n"
                + "        MobileDataKeepAliveGate state = new MobileDataKeepAliveGate(telephony,\n"
                + "                alwaysOn.success ? alwaysOn.output.trim() : MobileDataKeepAliveGate.UNREADABLE);\n"
                + "        alwaysOnReadOneAtMs = state.isAllOn() ? now : 0L;\n        return state;");
        assertTrue(skip > 0 && reuse > skip && alwaysOn > reuse && reader.contains(
                "return new MobileDataKeepAliveGate(telephony, \"not read\");\n        }\n"));
        assertEquals(4, reader.split("return", -1).length - 1);
        // Forgotten at each session start and after every enable command the daemon runs.
        assertEquals(3, daemon.split("alwaysOnReadOneAtMs = ", -1).length - 1);
        assertTrue(daemon.indexOf("alwaysOnReadOneAtMs = 0L;\n            MobileDataKeepAliveGate dataAtStart =") > 0);
        assertTrue(body.indexOf("alwaysOnReadOneAtMs = 0L;") > enable
                && body.indexOf("alwaysOnReadOneAtMs = 0L;") < alwaysOnWrite);
        assertEquals(2, reader.split("telephony = ", -1).length - 1);
        for (String banned : new String[] {"IContentProvider", "Class.forName", "dumpsys"}) {
            assertFalse(banned, reader.contains(banned) || body.contains(banned));
        }
        assertFalse(daemon.contains("getContentProviderExternal"));
        assertTrue(read("app/src/main/java/com/overdrive/app/daemon/MobileDataKeepAliveGate.java")
                .contains("return \"1\".equals(dataEnabled) && \"1\".equals(alwaysOn);"));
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
