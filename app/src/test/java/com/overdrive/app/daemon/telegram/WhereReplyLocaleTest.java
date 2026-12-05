package com.overdrive.app.daemon.telegram;

import static org.junit.Assert.assertEquals;

import com.overdrive.app.parking.ParkingNotifier;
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

/** The /where reply's park time and level in the app language; English reads as before. */
public class WhereReplyLocaleTest {

    private static final long HOUR_MS = 3_600_000L;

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
    public void longParkUsesTheDayUnitOfTheAppLanguage() {
        long ms = (3 * 24 + 5) * HOUR_MS;
        assertEquals("3 d 5 h", Messages.withLocale("en", () -> WhereCommandHandler.duration(ms)));
        assertEquals("3 j 5 h", Messages.withLocale("fr", () -> WhereCommandHandler.duration(ms)));
    }

    @Test
    public void groundAndBasementCodesReadAsWords() throws Exception {
        JSONObject ground = new JSONObject().put("level", "G").put("bay", "142");
        JSONObject basement = new JSONObject().put("level", "B2");
        JSONObject lowerGround = new JSONObject().put("level", "LG");
        assertEquals("G · Bay 142", Messages.withLocale("en", () -> ParkingNotifier.signageLabel(ground, null)));
        assertEquals("B2", Messages.withLocale("en", () -> ParkingNotifier.signageLabel(basement, null)));
        assertEquals("Rez-de-chaussée · Place 142",
                Messages.withLocale("fr", () -> ParkingNotifier.signageLabel(ground, null)));
        assertEquals("Niveau -2", Messages.withLocale("fr", () -> ParkingNotifier.signageLabel(basement, null)));
        assertEquals("LG", Messages.withLocale("fr", () -> ParkingNotifier.signageLabel(lowerGround, null)));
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
