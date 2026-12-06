package com.overdrive.app.safekeep;

import static org.junit.Assert.assertTrue;

import com.overdrive.app.server.LocaleManager;
import com.overdrive.app.server.Messages;
import com.overdrive.app.trips.TripRecord;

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

/** Track names and the KML balloon use the app language's decimal mark; the track data stays US. */
public class TripExporterLabelLocaleTest {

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
    public void clearLocaleAndCatalogs() {
        LocaleManager.invalidateCaches();
    }

    @Test
    public void englishLabelsReadAsBefore() throws Exception {
        pinAppLanguage("en");
        TripRecord trip = trip();
        assertTrue(TripExporter.title(trip).endsWith(" · 12.3 km"));
        assertTrue(TripExporter.kml(trip, null).contains("<description>12.3 km · 25 min</description>"));
    }

    @Test
    public void frenchLabelsUseTheDecimalCommaWhileTrackDataKeepsThePoint() throws Exception {
        pinAppLanguage("fr");
        TripRecord trip = trip();
        assertTrue(TripExporter.title(trip).endsWith(" · 12,3 km"));
        assertTrue(TripExporter.kml(trip, null).contains("<description>12,3 km · 25 min</description>"));
        String gpx = TripExporter.gpx(trip, null);
        assertTrue(gpx.contains(" · 12,3 km</name>"));
        assertTrue(gpx.contains("distanceKm=\"12.340\""));
    }

    private static TripRecord trip() {
        TripRecord trip = new TripRecord();
        trip.distanceKm = 12.34;
        trip.durationSeconds = 25 * 60 + 30;
        return trip;
    }

    /** LocaleManager reads the persisted pick; the test holds its cache on one language instead. */
    private static void pinAppLanguage(String lang) throws Exception {
        Field locale = LocaleManager.class.getDeclaredField("cachedLocale");
        Field at = LocaleManager.class.getDeclaredField("cachedAt");
        locale.setAccessible(true);
        at.setAccessible(true);
        locale.set(null, lang);
        at.setLong(null, Long.MAX_VALUE);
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
