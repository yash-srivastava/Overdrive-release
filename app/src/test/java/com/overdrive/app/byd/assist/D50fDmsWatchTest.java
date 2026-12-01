package com.overdrive.app.byd.assist;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * #1252: after a BYD-app pre-heat the one-shot pass ran at the pre-heat wake and the car restored
 * DMS at the real start. The applier now watches while stationary and re-applies a bounded number
 * of times.
 */
public class D50fDmsWatchTest {

    @Test
    public void onlyCleanOnReadingsCountAsOn() {
        assertTrue(D50fDmsOffApplier.isOn("dms", 0));
        assertTrue(D50fDmsOffApplier.isOn("dms", 1));
        assertFalse(D50fDmsOffApplier.isOn("dms", 2));
        assertFalse(D50fDmsOffApplier.isOn("dms", 3));
        assertFalse(D50fDmsOffApplier.isOn("dms", -1));
        assertTrue(D50fDmsOffApplier.isOn("fatigue", 1));
        assertFalse(D50fDmsOffApplier.isOn("fatigue", 2));
        assertFalse(D50fDmsOffApplier.isOn("distraction", 0));
        assertFalse(D50fDmsOffApplier.isOn("distraction", Integer.MIN_VALUE));
    }

    @Test
    public void watchIsBoundedAndEndsWhenMoving() throws Exception {
        assertEquals(3, D50fDmsOffApplier.MAX_REAPPLY);
        assertEquals(10_000L, D50fDmsOffApplier.WATCH_POLL_MS);
        assertEquals(45L * 60_000L, D50fDmsOffApplier.WATCH_MAX_MS);
        String src = read("app/src/main/java/com/overdrive/app/byd/assist/D50fDmsOffApplier.java");
        assertTrue(src.contains("watch(dms, cycle);"));
        assertTrue(src.contains("logger.info(\"D50F DMS off: car moving (\" + motion + \"), watch ended\");"));
        assertTrue(src.contains("if (!isOn(SWITCHES[i][0], state) || dmsReapplied[i] >= MAX_REAPPLY) continue;"));
        assertTrue(src.contains("read(dms.device, dms.studyId) == 1"));
        assertFalse(src.contains("SLW_RECHECK_MS"));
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
