package com.overdrive.app.logging;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Header lines that features add to uploaded logs: none changes nothing; each is one short, redacted line. */
public class LogUploaderHeaderTest {
    private static volatile String line;

    static {
        LogUploader.addHeaderLine(() -> line);
        LogUploader.addHeaderLine(() -> { throw new IllegalStateException("broken source"); });
    }

    @Test
    public void withoutHeaderLinesTheLogIsUploadedAsBefore() {
        line = null;
        String log = "[2026-12-07 10:00:00.000] [INFO] [Cam] started\n";
        assertEquals(LogUploader.redact(log), LogUploader.withHeader(log));
        line = "   ";
        assertEquals(LogUploader.redact(log), LogUploader.withHeader(log));
    }

    @Test
    public void aHeaderLineComesFirstOnOneLine() {
        line = "build:\ntest\r";
        String out = LogUploader.withHeader("body\n");
        assertTrue(out.startsWith("build: test\n"));
        assertTrue(out.endsWith("body\n"));
        line = null;
    }

    @Test
    public void supportSettingsAreFramedAtTopAndRemainValidJson() throws Exception {
        String settings = "{\"notify\":{\"needsAuth\":true},\"quality\":\"HIGH\"}";
        String log = LogUploader.withHeader("log line\n");
        String exported = LogUploader.withSupportSettings(log, settings);
        String marker = "----- redacted support settings (not a restorable backup) -----\n";
        String logMarker = "\n\n----- redacted support log -----\n";

        assertTrue(exported.startsWith(marker));
        assertTrue(exported.endsWith(logMarker + log));
        String json = exported.substring(marker.length(), exported.indexOf(logMarker));
        org.json.JSONObject snapshot = new org.json.JSONObject(json);
        assertTrue(snapshot.getJSONObject("notify").getBoolean("needsAuth"));
        assertEquals("HIGH", snapshot.getString("quality"));
        assertFalse(exported.contains("[REDACTED]"));
    }

    @Test
    public void headerLinesAreCappedAndRedacted() {
        line = "token=abcdef123456 " + "x".repeat(400); // gitleaks:allow (a fake value: this test checks it is redacted)
        String header = LogUploader.header();
        assertEquals(201, header.length());
        assertFalse(LogUploader.withHeader("body").contains("abcdef123456"));
        line = null;
    }
}
