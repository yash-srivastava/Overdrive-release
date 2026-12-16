package com.overdrive.app.server;

import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.json.JSONObject;
import org.junit.Test;

/**
 * The backup bundle carries every credential, the device id they decrypt with and the login
 * code. With the step-up lock on, exporting it asks for Face ID or fingerprint first, like
 * restoring one does; with the lock off nothing changes.
 */
public class BackupExportStepUpTest {

    @Test
    public void exportAsksForStepUpBeforeBuildingTheBundle() throws Exception {
        String api = read("app/src/main/java/com/overdrive/app/server/ConfigBackupApiHandler.java");
        int export = api.indexOf("private static void handleExport(");
        int stepUp = api.indexOf("StepUpGate.requireWhenEnabled(\"backup\"", export);
        int build = api.indexOf("ConfigBackupService.buildBundle(", export);
        assertTrue("export is not gated", export > 0 && stepUp > export);
        assertTrue("the bundle is built before the step-up check", build > stepUp);
    }

    @Test
    public void theStepUpPromptHasItsOwnText() throws Exception {
        String api = read("app/src/main/java/com/overdrive/app/server/ConfigBackupApiHandler.java");
        assertTrue(api.contains("Messages.get(\"stepup.export_a_backup\")"));
        JSONObject en = new JSONObject(read("app/src/main/assets/server-i18n/en.json"));
        assertTrue(en.getJSONObject("stepup").getString("export_a_backup").length() > 0);
        // The web page's global fetch wrapper turns the 428 into the confirm sheet for GETs too.
        String auth = read("app/src/main/assets/web/shared/auth.js");
        assertTrue(auth.contains("if (status === 428 && code === 'step_up_required') {"));
    }

    @Test
    public void theConfirmSheetNamesTheExportInEveryLocaleThatHasStepUpText() throws Exception {
        String auth = read("app/src/main/assets/web/shared/auth.js");
        assertTrue("no sheet title for the backup gate", auth.contains("backup: 'Export a backup?'"));
        Path dir = locate("app/src/main/assets/web/i18n");
        int checked = 0;
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                if (!p.toString().endsWith(".json")) continue;
                JSONObject stepup = new JSONObject(new String(Files.readAllBytes(p), StandardCharsets.UTF_8))
                        .optJSONObject("stepup");
                if (stepup == null || !stepup.has("confirm_config")) continue;
                assertTrue(p.getFileName() + " has no stepup.confirm_backup",
                        stepup.optString("confirm_backup", "").length() > 0);
                checked++;
            }
        }
        assertTrue(checked > 1);
    }

    private static Path locate(String relativePath) {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.exists(candidate)) return candidate;
        }
        throw new AssertionError("Missing " + relativePath);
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
