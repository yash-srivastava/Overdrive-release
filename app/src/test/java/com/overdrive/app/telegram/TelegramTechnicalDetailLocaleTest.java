package com.overdrive.app.telegram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.server.LocaleManager;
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

/** French maps the common English failures, keeps other details and the /update release notes. */
public class TelegramTechnicalDetailLocaleTest {

    @Before
    public void seedMessageCatalogs() throws Exception {
        Messages.invalidate();
        Field catalogsField = Messages.class.getDeclaredField("CATALOGS");
        catalogsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, JSONObject> catalogs = (Map<String, JSONObject>) catalogsField.get(null);
        synchronized (Messages.class) {
            for (String lang : new String[] {"en", "fr", "pt-BR"}) {
                catalogs.put(lang, new JSONObject(
                        read("app/src/main/assets/server-i18n/" + lang + ".json")));
            }
        }
    }

    @After
    public void resetLocale() {
        LocaleManager.invalidateCaches();
    }

    @Test
    public void frenchMapsCommonEnglishFailures() throws Exception {
        useLocale("fr");
        assertEquals("Une connexion réseau n'a pas pu être établie.",
                TelegramMessages.technicalDetail("Unable to resolve host \"api.github.com\""));
        assertEquals("L'opération a expiré.", TelegramMessages.technicalDetail("connect timed out"));
        assertEquals("erreur inconnue", TelegramMessages.technicalDetail("unknown (see head unit)"));
        assertEquals("OverDrive a refusé cette demande du bot. Redémarrez OverDrive et réessayez.",
                TelegramMessages.technicalDetail("Not permitted for this caller"));
    }

    @Test
    public void frenchKeepsServerMessagesAndUnmatchedDetails() throws Exception {
        useLocale("fr");
        assertEquals("Échec de la vérification avant installation : Impossible de joindre GitHub",
                TelegramMessages.technicalDetail(
                        "Échec de la vérification avant installation : Impossible de joindre GitHub"));
        assertEquals("Ce journal est vide ou absent.",
                TelegramMessages.technicalDetail("Ce journal est vide ou absent."));
        assertEquals("Invalid release payload", TelegramMessages.technicalDetail("Invalid release payload"));
        assertFalse("French /update keeps the release notes", TelegramMessages.mapsTechnicalDetails());
    }

    @Test
    public void englishAndPortugueseAreUnchanged() throws Exception {
        useLocale("en");
        assertEquals("connect timed out", TelegramMessages.technicalDetail("connect timed out"));
        useLocale("pt-BR");
        assertEquals("Veja os logs do dispositivo para detalhes.",
                TelegramMessages.technicalDetail("Invalid release payload"));
        assertTrue(TelegramMessages.mapsTechnicalDetails());
    }

    private static void useLocale(String lang) throws Exception {
        Field locale = LocaleManager.class.getDeclaredField("cachedLocale");
        Field at = LocaleManager.class.getDeclaredField("cachedAt");
        locale.setAccessible(true);
        at.setAccessible(true);
        locale.set(null, lang);
        at.setLong(null, System.currentTimeMillis());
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
