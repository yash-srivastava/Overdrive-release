package com.overdrive.app.byd.cloud;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.cloud.crypto.CredentialCipher;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.function.UnaryOperator;

import org.json.JSONObject;
import org.junit.Test;

/** loginKey, signPassword and commandPwd load whether stored as ENC: values or as before. */
public class BydCloudConfigLoadTest {

    // Stands in for CredentialCipher.decrypt, which needs the device id and android Base64.
    private static final UnaryOperator<String> FAKE_DECRYPT =
            s -> s.startsWith("ENC:") ? "plain-" + s.substring(4) : s;

    private static JSONObject section(String loginKey, String signPassword, String commandPwd)
            throws Exception {
        return new JSONObject()
                .put("enabled", true)
                .put("username", "driver@example.com")
                .put("loginKey", loginKey)
                .put("signPassword", signPassword)
                .put("commandPwd", commandPwd)
                .put("rawPassword", "")
                .put("vin", "fakeVinValue");
    }

    @Test
    public void encryptedValuesAreDecrypted() throws Exception {
        BydCloudConfig config = BydCloudConfig.fromSection(
                section("ENC:loginKey", "ENC:signPassword", "ENC:commandPwd"), FAKE_DECRYPT);
        assertEquals("plain-loginKey", config.loginKey);
        assertEquals("plain-signPassword", config.signPassword);
        assertEquals("plain-commandPwd", config.commandPwd);
        assertTrue(config.isVerified());
    }

    @Test
    public void plainValuesLoadUnchanged() throws Exception {
        // The real cipher: values without the ENC: marker pass through untouched.
        BydCloudConfig config = BydCloudConfig.fromSection(
                section("fakeLoginKeyValue", "fakeSignPasswordValue", "fakeCommandPwdValue"),
                CredentialCipher::decrypt);
        assertEquals("fakeLoginKeyValue", config.loginKey);
        assertEquals("fakeSignPasswordValue", config.signPassword);
        assertEquals("fakeCommandPwdValue", config.commandPwd);
        assertTrue(config.isVerified());
    }

    @Test
    public void mixedValuesLoad() throws Exception {
        BydCloudConfig config = BydCloudConfig.fromSection(
                section("ENC:loginKey", "fakeSignPasswordValue", "ENC:commandPwd"), FAKE_DECRYPT);
        assertEquals("plain-loginKey", config.loginKey);
        assertEquals("fakeSignPasswordValue", config.signPassword);
        assertEquals("plain-commandPwd", config.commandPwd);
    }

    @Test
    public void loadDecryptsAndSaveIsUnchanged() throws Exception {
        String src = read("app/src/main/java/com/overdrive/app/byd/cloud/BydCloudConfig.java");
        assertTrue(src.contains("return fromSection(bydCloud, CredentialCipher::decrypt);"));
        // Saving keeps the format every installed version reads.
        assertTrue(src.contains("bydCloud.put(\"loginKey\", loginKey);"));
        assertTrue(src.contains("bydCloud.put(\"signPassword\", signPassword);"));
        assertTrue(src.contains("bydCloud.put(\"commandPwd\", commandPwd);"));
        assertTrue(src.contains("String encPw = CredentialCipher.encrypt(rawPassword);"));
        assertTrue(src.contains("bydCloud.put(\"rawPassword\", encPw);"));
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
