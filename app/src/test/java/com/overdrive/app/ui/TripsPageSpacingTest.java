package com.overdrive.app.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/** The Trips page has to lay out on the car WebViews (Chrome 58 to 70), which have no flex gap. */
public class TripsPageSpacingTest {

    @Test
    public void fuelFillSpacingUsesMarginsNotFlexGap() throws IOException {
        String html = readRepositoryFile("app/src/main/assets/web/local/trips.html");
        assertFalse(ruleFor(html, ".trip-fill-ctl {").contains("gap:"));
        assertFalse(ruleFor(html, ".trip-fill-full {").contains("gap:"));
        assertFalse(ruleFor(html, ".trip-fill-list li {").contains("gap:"));
        assertTrue(ruleFor(html, ".trip-fill-full input {").contains("margin: 0 6px 0 0"));
        assertTrue(ruleFor(html, ".trip-fill-list li > * + * {").contains("margin-left: 12px"));
        assertTrue(ruleFor(html, "[dir=\"rtl\"] .trip-fill-list li > * + * {").contains("margin-right: 12px"));
    }

    @Test
    public void liveTripSpacingUsesPlainMargins() throws IOException {
        String html = readRepositoryFile("app/src/main/assets/web/local/trips.html");
        assertFalse(ruleFor(html, ".live-trip-head {").contains("gap:"));
        assertFalse(html.contains("margin-inline-start"));
        assertTrue(ruleFor(html, ".live-trip-dot {").contains("margin-right: 8px"));
        assertTrue(ruleFor(html, ".live-trip-since {").contains("margin-left: auto"));
        assertTrue(ruleFor(html, "[dir=\"rtl\"] .live-trip-since {").contains("margin-right: auto"));
    }

    @Test
    public void liveTripCardSaysWhenTheCarIsParked() throws IOException {
        String js = readRepositoryFile("app/src/main/assets/web/shared/trips.js");
        assertTrue(js.contains("trip.parked === true"));
        assertTrue(js.contains("'trip.live.title_parked'"));
        String strings = readRepositoryFile("app/src/main/assets/web/i18n/en.json");
        assertTrue(strings.contains("\"title_parked\": \"Parked, trip ending\""));
    }

    private static String ruleFor(String css, String selector) {
        int start = css.indexOf(selector);
        if (start < 0) return "";
        int end = css.indexOf('}', start);
        return end < 0 ? css.substring(start) : css.substring(start, end + 1);
    }

    private static String readRepositoryFile(String relativePath) throws IOException {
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
