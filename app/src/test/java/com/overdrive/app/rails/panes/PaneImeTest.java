package com.overdrive.app.rails.panes;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** paneime: a pane app's keyboard on the head unit, as core logs it for the car check. */
public class PaneImeTest {
    @Test
    public void theKeyboardComingUpAndGoingIsOneLineEach() {
        assertEquals("keyboard up on the head unit (418 px)", PaneTasks.imeChange(0, 418));
        assertEquals("keyboard down", PaneTasks.imeChange(418, 0));
    }

    @Test
    public void nothingIsLoggedWhileItStaysAsItWas() {
        assertNull(PaneTasks.imeChange(0, 0));
        // a keyboard changing its height (another layout, the emoji row) is still up
        assertNull(PaneTasks.imeChange(418, 312));
    }

    @Test
    public void theWatchdogLogsWhatItPublishes() throws Exception {
        String pane = read("app/src/main/java/com/overdrive/app/rails/panes/Pane.java");
        String watch = pane.substring(pane.indexOf("void watch(@Nullable List<PaneTasks.Root> roots"));
        watch = watch.substring(0, watch.indexOf("if (roots == null)"));
        // only a focused untrusted pane's keyboard is on the head unit; a trusted pane's shows inside it
        assertTrue(watch.contains("state.imeHeight = focused && !trusted && imeHeight > 0 ? imeHeight : 0;"));
        assertTrue(watch.indexOf("int imeWas = state.imeHeight;") < watch.indexOf("state.imeHeight = focused"));
        assertTrue(watch.contains("PaneTasks.imeChange(imeWas, state.imeHeight)"));
    }

    @Test
    public void emulatorsCanMakeUntrustedPanesAsDiLink5Does() throws Exception {
        String pane = read("app/src/main/java/com/overdrive/app/rails/panes/Pane.java");
        // the property only takes the trusted try away; Android 10 never had one
        assertTrue(pane.contains("Build.VERSION.SDK_INT >= 30 && !untrustedOnly() ? new int[] {FLAGS | FLAG_TRUSTED, FLAGS}"));
        assertTrue(pane.contains(".invoke(null, \"debug.od.panes.untrusted\", \"\");"));
    }

    private static String read(String relative) throws Exception {
        java.nio.file.Path path = java.nio.file.Paths.get(System.getProperty("user.dir"), relative);
        if (!java.nio.file.Files.exists(path)) path = java.nio.file.Paths.get(System.getProperty("user.dir")).getParent().resolve(relative);
        return new String(java.nio.file.Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8);
    }
}
