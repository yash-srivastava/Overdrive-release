package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** #1773: a force-restart that didn't get the a11y service bound isn't repeated until a bind is seen. */
public class KeymapWatchdogRestartTest {

    @Test
    public void onlyOneUnproductiveRestart() {
        assertTrue(KeymapApiHandler.restartMayHelp(0));
        assertFalse(KeymapApiHandler.restartMayHelp(1));
        assertFalse(KeymapApiHandler.restartMayHelp(5));
    }

    @Test
    public void aBindReArmsRecoveryAndARestartCounts() throws Exception {
        Path p = Paths.get("app/src/main/java/com/overdrive/app/server/KeymapApiHandler.java");
        if (!Files.exists(p)) p = Paths.get("..").resolve(p);
        String src = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        String tick = src.substring(src.indexOf("private static int watchdogTick(int notBound) {"));
        tick = tick.substring(0, tick.indexOf("private static void forceRestartAppForA11y()"));
        int bound = tick.indexOf("if (isAccessibilityServiceBound()) {");
        assertTrue(tick.indexOf("restartsWithoutBind = 0;", bound) > bound);
        int gate = tick.indexOf("if (!restartMayHelp(restartsWithoutBind)) {");
        int restart = tick.indexOf("forceRestartAppForA11y();");
        assertTrue(gate > 0 && restart > gate);
        assertTrue(tick.indexOf("restartsWithoutBind++;", restart) > restart);
        // DiLink 5 keeps its own no-restart branch ahead of this.
        assertTrue(tick.indexOf("DiLink5Platform.isSelected()") < gate);
    }
}
