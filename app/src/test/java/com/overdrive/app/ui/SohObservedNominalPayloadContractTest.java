package com.overdrive.app.ui;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/** Pins the native SOH "Use observed value" body to a '.' decimal on comma-decimal locales. */
public class SohObservedNominalPayloadContractTest {

    @Test
    public void observedNominalBodyIgnoresTheSystemLocale() throws Exception {
        String source = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/ui/MainActivity.kt");

        assertTrue(source.contains(
                "\"{\\\"nominalKwh\\\":${String.format(java.util.Locale.ROOT, \"%.1f\", observedKwh)}}\""));
        assertFalse(source.contains("\"%.1f\".format(observedKwh)"));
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
