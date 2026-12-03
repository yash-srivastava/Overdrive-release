package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class PositionsApiHandlerMessagesTest {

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
    public void carOffRefusalIsShownInTheAppLanguage() throws Exception {
        JSONObject res = refused("{\"accepted\":false,\"skipped\":true,\"inert\":true,"
                + "\"movementBlocked\":false,\"reason\":\"ACC off: position motors are unpowered\"}");
        assertEquals(fr("seatpos_car_off"), res.getString("error"));
        assertEquals("ACC off: position motors are unpowered", res.getString("reason"));
        assertFalse(res.has("detail"));
    }

    @Test
    public void expiredDiLink5RequestHasItsOwnMessage() throws Exception {
        JSONObject skipped = refused("{\"skipped\":true,\"movementBlocked\":true,\"requestExpired\":true,"
                + "\"reason\":\"movement gate blocked\"}");
        assertEquals(fr("seatpos_apply_expired"), skipped.getString("error"));

        JSONObject atBatch = refused("{\"accepted\":false,\"movementBlocked\":false,"
                + "\"batch2\":{\"movementBlocked\":true,\"requestExpired\":true},"
                + "\"error\":\"movement gate became active at the seat batch boundary\"}");
        assertEquals(fr("seatpos_apply_expired"), atBatch.getString("error"));
    }

    @Test
    public void movementGateRefusalsAreShownInTheAppLanguage() throws Exception {
        JSONObject skipped = refused("{\"skipped\":true,\"movementBlocked\":true,"
                + "\"reason\":\"movement gate blocked\"}");
        assertEquals(fr("seatpos_apply_blocked"), skipped.getString("error"));

        JSONObject atBatch = refused("{\"accepted\":false,\"movementBlocked\":false,"
                + "\"batch1\":{\"movementBlocked\":true},"
                + "\"error\":\"movement gate became active at the first batch boundary\"}");
        assertEquals(fr("seatpos_apply_blocked"), atBatch.getString("error"));
        assertEquals("movement gate became active at the first batch boundary",
                atBatch.getString("detail"));
    }

    @Test
    public void deviceOrBridgeFailureKeepsItsEnglishTextAsDetail() throws Exception {
        JSONObject res = refused("{\"accepted\":false,"
                + "\"error\":\"app-process vehicle bridge unavailable\"}");
        assertEquals(fr("seatpos_seat_write_unconfirmed"), res.getString("error"));
        assertEquals("app-process vehicle bridge unavailable", res.getString("detail"));
    }

    @Test
    public void acceptedApplyIsLeftAlone() throws Exception {
        JSONObject res = refused("{\"accepted\":true,\"movementBlocked\":false}");
        assertFalse(res.has("error"));
        assertFalse(res.has("detail"));
    }

    /** A key missing from en.json would reach the page as the raw key. */
    @Test
    public void everySeatPositionErrorKeyHasAnEnglishEntry() throws Exception {
        String source = read("app/src/main/java/com/overdrive/app/server/PositionsApiHandler.java");
        JSONObject en = new JSONObject(read("app/src/main/assets/server-i18n/en.json"))
                .getJSONObject("errors");
        Matcher m = Pattern.compile("\"errors\\.(seatpos_[a-z_]+)\"").matcher(source);
        int checked = 0;
        while (m.find()) {
            assertTrue(m.group(1), en.has(m.group(1)));
            checked++;
        }
        assertTrue(checked >= 10);
    }

    private static JSONObject refused(String json) throws Exception {
        JSONObject res = new JSONObject(json);
        Messages.withLocale("fr", () -> {
            try {
                PositionsApiHandler.localizeApplyRefusal(res);
            } catch (org.json.JSONException e) {
                throw new AssertionError(e);
            }
            return null;
        });
        return res;
    }

    private static String fr(String key) throws Exception {
        return new JSONObject(read("app/src/main/assets/server-i18n/fr.json"))
                .getJSONObject("errors").optString(key);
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
