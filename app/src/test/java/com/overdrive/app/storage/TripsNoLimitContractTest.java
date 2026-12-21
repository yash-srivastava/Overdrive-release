package com.overdrive.app.storage;

import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/** Zero trips storage limit means No Limit and must survive save, load and volume changes (#2477). */
public class TripsNoLimitContractTest {

    @Test
    public void tripsZeroLimitSurvivesSaveLoadAndStorageTypeChange() throws IOException {
        String source = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/storage/StorageManager.java");

        assertTrue(methodBody(source, "public void setTripsLimitMb")
                .contains("tripsLimitMb = limitMb == 0 ? 0 : Math.max("));
        assertTrue(methodBody(source, "private void loadConfig")
                .contains("tripsLimitMb        = tripsLimitMb == 0 ? 0 : Math.max("));
        assertTrue(methodBody(source, "public boolean setTripsStorageType")
                .contains("tripsLimitMb = tripsLimitMb == 0 ? 0 : Math.max("));
    }

    @Test
    public void storagePageOffersNoLimitForTrips() throws IOException {
        String html = readRepositoryFile("app/src/main/assets/web/local/storage.html");
        int start = html.indexOf("id=\"tripStorageCard\"");
        int end = html.indexOf("id=\"sdFormatCard\"", start);
        assertTrue("trip storage card is missing", start >= 0 && end > start);

        String tripCard = html.substring(start, end);
        assertTrue("Trips card needs a No Limit checkbox", tripCard.contains(
                "<input type=\"checkbox\" id=\"tripsNoLimit\" "
                        + "onchange=\"StoragePage.setNoLimit('trips', this.checked)\">"));
        assertTrue(tripCard.contains("data-i18n=\"storage.no_limit\""));
    }

    private static String methodBody(String source, String signature) {
        int start = source.indexOf(signature);
        if (start < 0) throw new AssertionError("Could not locate " + signature);
        int openingBrace = source.indexOf('{', start);
        int depth = 0;
        for (int i = openingBrace; i < source.length(); i++) {
            char current = source.charAt(i);
            if (current == '{') depth++;
            if (current == '}' && --depth == 0) {
                return source.substring(openingBrace, i + 1);
            }
        }
        throw new AssertionError("Unbalanced method body for " + signature);
    }

    private static String readRepositoryFile(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir"))
                .toAbsolutePath().normalize();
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
