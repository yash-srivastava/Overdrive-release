package com.overdrive.app.trips;

import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** #1676: the Kazakhstani tenge is offered on both currency pickers (they share one list). */
public class CurrencyOptionsTest {

    @Test
    public void tengeIsOfferedOnTripsAndCharging() throws Exception {
        for (String page : new String[] {"trips.html", "charging.html"}) {
            String html = read("app/src/main/assets/web/local/" + page);
            assertTrue(page, html.contains("<option value=\"₸\">₸ KZT</option>"));
        }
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
