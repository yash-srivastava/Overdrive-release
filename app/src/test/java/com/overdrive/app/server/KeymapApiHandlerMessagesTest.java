package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class KeymapApiHandlerMessagesTest {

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
    public void speakPresetIsSentInTheAppLanguage() throws Exception {
        String body = Messages.withLocale("fr", () -> KeymapApiHandler.localizePresetPhrase(
                "/api/vehicle/speak", "{\"text\":\"Please fasten your seatbelt\",\"channel\":\"voice\"}"));
        JSONObject json = new JSONObject(body);
        assertEquals("Veuillez attacher votre ceinture", json.getString("text"));
        assertNotEquals("Please fasten your seatbelt", json.getString("text"));
        assertEquals("voice", json.getString("channel"));
    }

    @Test
    public void toastPresetIsSentInTheAppLanguage() throws Exception {
        String body = Messages.withLocale("fr", () -> KeymapApiHandler.localizePresetPhrase(
                "/api/vehicle/message", "{\"kind\":\"toast\",\"message\":\"Arriving soon\",\"duration\":\"short\"}"));
        JSONObject json = new JSONObject(body);
        assertEquals("Arrivée imminente", json.getString("message"));
        assertNotEquals("Arriving soon", json.getString("message"));
        assertEquals("toast", json.getString("kind"));
    }

    @Test
    public void otherTextAndOtherPathsAreSentUnchanged() {
        String custom = "{\"text\":\"Back in five minutes\",\"channel\":\"voice\"}";
        assertEquals(custom, KeymapApiHandler.localizePresetPhrase("/api/vehicle/speak", custom));
        String other = "{\"text\":\"Hello\"}";
        assertEquals(other, KeymapApiHandler.localizePresetPhrase("/api/vehicle/media", other));
        assertEquals("not json", KeymapApiHandler.localizePresetPhrase("/api/vehicle/speak", "not json"));
    }

    @Test
    public void everyKeyMappingPresetPhraseHasAnEnglishCatalogEntry() throws Exception {
        String keyMapping = read("app/src/main/assets/web/shared/key-mapping.js");
        JSONObject messages = new JSONObject(read("app/src/main/assets/server-i18n/en.json"))
                .getJSONObject("messages");
        Map<String, String> mapped = new HashMap<>();
        for (String[] preset : KeymapApiHandler.PRESET_PHRASES) mapped.put(preset[0], preset[1]);

        int checked = 0;
        for (String id : new String[] {"speak", "show_toast"}) {
            int start = keyMapping.indexOf("{ id: '" + id + "'");
            assertTrue("curated action " + id, start >= 0);
            String entry = keyMapping.substring(start, keyMapping.indexOf("] },", start));
            Matcher m = Pattern.compile("v: '([^']*)'").matcher(entry);
            while (m.find()) {
                String key = mapped.get(m.group(1));
                assertTrue("no catalog key for preset '" + m.group(1) + "'", key != null);
                assertEquals(m.group(1), messages.getString(key.substring("messages.".length())));
                checked++;
            }
        }
        assertEquals(6, checked);
    }

    @Test
    public void failedReplyForwardsTheHandlerReason() {
        String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n";
        assertEquals("Validation requise", KeymapApiHandler.replyReason(head
                + "{\"success\":false,\"error\":\"step_up_required\",\"message\":\"Validation requise\"}"));
        assertEquals("Refusé", KeymapApiHandler.replyReason(
                head + "{\"success\":false,\"error\":\"Refusé\"}"));
        assertNull(KeymapApiHandler.replyReason(head + "{\"success\":false}"));
        assertNull(KeymapApiHandler.replyReason(
                "HTTP/1.1 404 Not Found\r\nContent-Type: text/plain\r\n\r\nNot Found"));
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate repository file: " + relativePath);
    }
}
