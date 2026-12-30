package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.cloud.BydCloudClient;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

/** The PIN step only says "check the PIN" for a wrong PIN, and the log never holds a full login. */
public class BydCloudPinStepMessageTest {

    @Before
    public void seedEnglishCatalog() throws Exception {
        Messages.invalidate();
        Field catalogsField = Messages.class.getDeclaredField("CATALOGS");
        catalogsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, JSONObject> catalogs = (Map<String, JSONObject>) catalogsField.get(null);
        synchronized (Messages.class) {
            catalogs.put("en", new JSONObject(read("app/src/main/assets/server-i18n/en.json")));
        }
    }

    @After
    public void clearCatalogs() {
        Messages.invalidate();
    }

    @Test
    public void wrongPinCodesAskToCheckThePin() {
        for (String code : new String[]{"5005", "5006", "5011", "3", "15", "16"}) {
            String text = Messages.withLocale("en", () -> BydCloudApiHandler.pinStepErrorText(
                    new BydCloudClient.ReplyCodeException("log", code, "")));
            assertTrue(code + ": " + text, text.contains("Check the PIN"));
            assertTrue(text.contains(code));
        }
    }

    @Test
    public void ownerOnlyRefusalShowsBydsReasonAndNoPinAdvice() {
        String text = Messages.withLocale("en", () -> BydCloudApiHandler.pinStepErrorText(
                new BydCloudClient.ReplyCodeException("log", "240", "该功能需要车主认证")));
        assertFalse(text, text.contains("Check the PIN"));
        assertTrue(text, text.contains("240"));
        assertTrue(text, text.contains("该功能需要车主认证"));

        String bare = Messages.withLocale("en", () -> BydCloudApiHandler.pinStepErrorText(
                new BydCloudClient.ReplyCodeException("log", "240", "")));
        assertFalse(bare, bare.contains("Check the PIN"));
        assertFalse(bare, bare.contains("{1}"));
        assertTrue(bare, bare.contains("240"));
    }

    @Test
    public void busyCloudKeepsTheTryAgainText() {
        String text = Messages.withLocale("en", () -> BydCloudApiHandler.pinStepErrorText(
                new BydCloudClient.ReplyCodeException("log", "1009", "")));
        assertEquals(Messages.withLocale("en",
                () -> Messages.get("errors.bydcloud_temporarily_unavailable")), text);
    }

    @Test
    public void loginIsMaskedForEmailsAndPhoneNumbers() {
        assertEquals("a***@example.com", BydCloudApiHandler.maskAccount("alice@example.com"));
        String phone = BydCloudApiHandler.maskAccount("13100000017");
        assertEquals("***17", phone);
        assertFalse(phone.contains("1310000"));
        assertEquals("***", BydCloudApiHandler.maskAccount("123"));
        assertEquals("***", BydCloudApiHandler.maskAccount(""));
        assertEquals("***", BydCloudApiHandler.maskAccount(null));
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
        throw new IOException("Missing " + relativePath);
    }
}
