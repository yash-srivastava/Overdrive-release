package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.cloud.BydCloudClient;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

import org.json.JSONObject;
import org.junit.Test;

/** Ensures a cloud-account lifecycle cannot leave a prior remote HVAC session visible. */
public class BydCloudApiHandlerContractTest {

    @Test
    public void credentialReplacementAndClearResetRemoteClimateState() throws IOException {
        String source = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/server/BydCloudApiHandler.java");

        int setupSave = source.indexOf("BydCloudConfig.saveCredentials(username");
        int clear = source.indexOf("private static void handleClear");
        assertTrue(setupSave >= 0);
        assertTrue(clear >= 0);
        assertTrue(source.substring(0, setupSave).contains(
                "VehicleCommandRouter.getInstance().clearRemoteClimateSession()"));
        assertTrue(source.substring(clear).contains(
                "VehicleCommandRouter.getInstance().clearRemoteClimateSession()"));
    }

    @Test
    public void cloudMergeWriteReportsPersistenceFailure() throws IOException {
        String source = readRepositoryFile(
                "app/src/main/java/com/overdrive/app/server/BydCloudApiHandler.java");

        int settings = source.indexOf("private static void handleSettings");
        int setup = source.indexOf("private static void handleSetup", settings);
        assertTrue(settings >= 0);
        assertTrue(setup > settings);
        String body = source.substring(settings, setup);
        assertTrue(body.contains(
                "boolean persisted = UnifiedConfigManager.updateSection(\"bydCloud\", delta);"));
        assertTrue(body.contains("JSONObject delta = new JSONObject();"));
        assertTrue(body.contains("if (!persisted)"));
        assertTrue(body.contains("Messages.get(\"errors.bydcloud_settings_save_failed\")"));
    }

    @Test
    public void signInFailuresShowCatalogTextInsteadOfTheExceptionText() throws Exception {
        Messages.invalidate();
        Field field = Messages.class.getDeclaredField("CATALOGS");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, JSONObject> catalogs = (Map<String, JSONObject>) field.get(null);
        synchronized (Messages.class) {
            catalogs.put("en", new JSONObject(readRepositoryFile("app/src/main/assets/server-i18n/en.json")));
        }
        try {
            assertEquals("Couldn't sign in to BYD cloud (code 1005). Check the email, password and country.",
                    signInText(new BydCloudClient.ReplyCodeException("Login failed: code=1005 message=x", "1005")));
            assertEquals("BYD cloud is temporarily unavailable. Try again in a few minutes.", signInText(
                    new BydCloudClient.ReplyCodeException("BYD cloud temporarily unavailable (1009)", "1009")));
            assertEquals("Couldn't sign in to BYD cloud. Check the connection and try again.",
                    signInText(new IOException("HTTP 502 /app/account/login")));
        } finally {
            Messages.invalidate();
        }
    }

    private static String signInText(Exception e) {
        return Messages.withLocale("en", () -> BydCloudApiHandler.signInErrorText(e));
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
