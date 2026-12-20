package com.overdrive.app.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.notifications.CategoryRegistry;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** The owner's notices about agents: their category, and the invalid-token alert at most every 10 minutes. */
public class McpAuditEventsTest {

    @Before
    public void setUp() {
        McpEvents.resetForTest();
    }

    @After
    public void tearDown() {
        McpEvents.resetForTest();
    }

    @Test
    public void invalidTokenAlertsAtMostEveryTenMinutes() {
        long t = 5_000_000L;
        assertTrue(McpEvents.authAlertDue(t));
        assertFalse(McpEvents.authAlertDue(t + 1));
        assertFalse(McpEvents.authAlertDue(t + McpEvents.AUTH_ALERT_INTERVAL_MS - 1));
        assertTrue(McpEvents.authAlertDue(t + McpEvents.AUTH_ALERT_INTERVAL_MS));
        assertFalse(McpEvents.authAlertDue(t + McpEvents.AUTH_ALERT_INTERVAL_MS + 1));
    }

    @Test
    public void theCategoryIsRegisteredAndTranslatable() throws Exception {
        CategoryRegistry registry = CategoryRegistry.parse(read("app/src/main/assets/notifications-categories.json"));
        CategoryRegistry.Entry entry = registry.get(McpEvents.CATEGORY);
        assertNotNull(entry);
        assertEquals("Agent actions", entry.label);
        assertEquals("Security", entry.group);
        assertEquals("auto", entry.severity);
        assertTrue(entry.defaultEnabled);
        assertEquals("/muse.html", entry.defaultClickUrl);
        // Like the other categories, its label and note follow the web UI language.
        JSONObject notif = new JSONObject(read("app/src/main/assets/web/i18n/en.json")).getJSONObject("notif");
        assertEquals("web i18n notif.category_labels.remote_agent", entry.label,
                notif.getJSONObject("category_labels").optString("remote_agent", null));
        assertEquals("web i18n notif.category_notes.remote_agent", entry.note,
                notif.getJSONObject("category_notes").optString("remote_agent", null));
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            for (Path candidate : new Path[] {current.resolve(relativePath),
                    current.resolve(relativePath.replaceFirst("^app/", ""))}) {
                if (Files.isRegularFile(candidate)) {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
