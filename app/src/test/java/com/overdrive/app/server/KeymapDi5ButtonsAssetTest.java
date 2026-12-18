package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.json.JSONObject;
import org.junit.Test;

public class KeymapDi5ButtonsAssetTest {

    private static final int[] DI5_CODES = {
            65537, 65538, 65543, 65544, 65545, 65546,
            65547, 65548, 65549, 65553, 65554, 65556
    };

    @Test
    public void knownButtonsDi5ListIsPresentWithTheExpectedCodes() throws Exception {
        String keyMapping = read("app/src/main/assets/web/shared/key-mapping.js");
        assertTrue("KNOWN_BUTTONS_DI5 missing", keyMapping.contains("KNOWN_BUTTONS_DI5"));

        for (int code : DI5_CODES) {
            assertTrue("code " + code + " missing from KNOWN_BUTTONS_DI5",
                    keyMapping.contains("code: " + code));
        }
        // key 19 (cluster page) is never passed to apps, so 65555 must not appear.
        assertFalse("code 65555 must not be listed", keyMapping.contains("code: 65555"));
    }

    @Test
    public void everyDi5ButtonHasAnEnglishKeymapLabel() throws Exception {
        String keyMapping = read("app/src/main/assets/web/shared/key-mapping.js");
        int start = keyMapping.indexOf("KNOWN_BUTTONS_DI5 = [");
        assertTrue("KNOWN_BUTTONS_DI5 = [ not found", start >= 0);
        int end = keyMapping.indexOf("];", start);
        assertTrue("closing ]; of KNOWN_BUTTONS_DI5 not found", end >= 0);
        String arrayText = keyMapping.substring(start, end);

        JSONObject keymap = new JSONObject(read("app/src/main/assets/web/i18n/en.json"))
                .getJSONObject("keymap");

        Set<String> seen = new HashSet<>();
        Matcher m = Pattern.compile("i18n: '(keymap\\.[^']+)'").matcher(arrayText);
        while (m.find()) {
            String full = m.group(1);
            String key = full.substring("keymap.".length());
            assertTrue("missing keymap." + key + " in en.json", keymap.has(key));
            seen.add(full);
        }
        // 12 buttons, each with exactly one i18n entry.
        assertTrue("expected 12 i18n entries, found " + seen.size(), seen.size() == 12);
    }

    @Test
    public void htmlReferencesTheBumpedKeyMappingScript() throws Exception {
        String html = read("app/src/main/assets/web/local/key-mapping.html");
        assertTrue("key-mapping.js?v=52 not referenced", html.contains("key-mapping.js?v=52"));
    }

    @Test
    public void di5NativeSideEffectWarningExists() throws Exception {
        JSONObject keymap = new JSONObject(read("app/src/main/assets/web/i18n/en.json"))
                .getJSONObject("keymap");
        assertTrue("keymap.native_side_effect_di5_warn missing in en.json",
                keymap.has("native_side_effect_di5_warn"));
        String keyMapping = read("app/src/main/assets/web/shared/key-mapping.js");
        assertTrue("key-mapping.js must reference 'keymap.native_side_effect_di5_warn'",
                keyMapping.contains("'keymap.native_side_effect_di5_warn'"));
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
