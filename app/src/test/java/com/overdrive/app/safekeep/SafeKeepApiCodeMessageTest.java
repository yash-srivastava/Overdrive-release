package com.overdrive.app.safekeep;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;

import com.overdrive.app.server.Messages;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class SafeKeepApiCodeMessageTest {

    @Before
    public void seedMessageCatalogs() throws Exception {
        Messages.invalidate();
        Field catalogsField = Messages.class.getDeclaredField("CATALOGS");
        catalogsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, JSONObject> catalogs = (Map<String, JSONObject>) catalogsField.get(null);
        synchronized (Messages.class) {
            catalogs.put("en", new JSONObject(read("app/src/main/assets/server-i18n/en.json")));
            catalogs.put("fr", new JSONObject(read("app/src/main/assets/server-i18n/fr.json")));
        }
    }

    @After
    public void clearMessageCatalogs() {
        Messages.invalidate();
    }

    @Test
    public void codesAPageShowsAreSentInTheAppLanguage() {
        for (String code : new String[] {"timeout", "destination_unavailable", "trips_unavailable",
                "save_failed", "secure_store_failed", "not_found", "unsupported", "file_too_large"}) {
            String en = Messages.withLocale("en", () -> SafeKeepApi.codeMessage(code));
            String fr = Messages.withLocale("fr", () -> SafeKeepApi.codeMessage(code));
            assertNotEquals(code, en);
            assertNotEquals(code, fr);
            assertNotEquals(code, en, fr);
        }
        assertEquals("Clip introuvable", Messages.withLocale("fr", () -> SafeKeepApi.codeMessage("not_found")));
    }

    @Test
    public void codesWithoutTextAreSentUnchanged() {
        assertEquals("link_expired", Messages.withLocale("fr", () -> SafeKeepApi.codeMessage("link_expired")));
        assertEquals("provider_error:access_denied",
                Messages.withLocale("fr", () -> SafeKeepApi.codeMessage("provider_error:access_denied")));
        assertEquals("java.lang.Error: boom", Messages.withLocale("fr", () -> SafeKeepApi.codeMessage("java.lang.Error: boom")));
        assertNull(Messages.withLocale("fr", () -> SafeKeepApi.codeMessage(null)));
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
