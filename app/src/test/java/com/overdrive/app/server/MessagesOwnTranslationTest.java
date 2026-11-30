package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.Test;

public class MessagesOwnTranslationTest {
    @Test
    public void englishAlwaysHasItsOwnText() {
        assertTrue(Messages.withLocale("en", () -> Messages.hasOwnTranslation("notifications.motion.actor_at")));
    }

    @Test
    public void aLocaleWithoutTheKeyReportsTheEnglishFallback() {
        assertFalse(Messages.withLocale("fr", () -> Messages.hasOwnTranslation("test.only.missing_key")));
    }

    @Test
    public void theFinalMotionPushTakesAllItsTextFromOneCatalog() throws Exception {
        String engine = new String(Files.readAllBytes(new File(
                "src/main/java/com/overdrive/app/surveillance/SurveillanceEngineGpu.java").toPath()),
                StandardCharsets.UTF_8);
        String block = engine.substring(engine.indexOf("// ---- Title (severity tier + threat class + camera) ----"),
                engine.indexOf("// Place suffix"));
        assertFalse("the final motion title/body must not mix catalogs", block.contains("notifText("));
        assertTrue(block.contains("motionText(\"notifications.camera_\" + camHint, camHint)"));
    }
}
