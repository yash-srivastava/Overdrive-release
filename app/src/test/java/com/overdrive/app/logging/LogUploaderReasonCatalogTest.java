package com.overdrive.app.logging;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;
import org.junit.Test;

public class LogUploaderReasonCatalogTest {

    @Test
    public void everyFailureReasonHasAToastText() throws Exception {
        String source = read("src/main/java/com/overdrive/app/logging/LogUploader.java");
        JSONObject errors = new JSONObject(read("src/main/assets/server-i18n/en.json"))
                .getJSONObject("errors");
        Matcher reason = Pattern.compile("Result\\.failure\\(\"([a-z_]+)\"").matcher(source);
        int reasons = 0;
        for (; reason.find(); reasons++) {
            assertTrue(reason.group(1), errors.has("logs_upload_" + reason.group(1)));
        }
        assertEquals(6, reasons);
        assertTrue(read("src/main/java/com/overdrive/app/server/LogsApiHandler.java")
                .contains("Messages.get(\"errors.logs_upload_\" + res.reason)"));
        // The native Daemons screen uploads through IPC and toasts this localized message.
        assertTrue(read("src/main/java/com/overdrive/app/server/SurveillanceIpcServer.java")
                .contains("response.put(\"message\", Messages.get(\"errors.logs_upload_\" + res.reason))"));
    }

    private static String read(String relativePath) throws Exception {
        Path direct = Paths.get("").toAbsolutePath().resolve(relativePath);
        Path file = Files.exists(direct)
                ? direct : Paths.get("app").toAbsolutePath().resolve(relativePath);
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
