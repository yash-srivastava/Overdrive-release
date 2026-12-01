package com.overdrive.app.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** #1670: Cloudflared token from the web, via the same validation as the in-car dialog. */
public class CloudflaredWebConfigTest {

    private static final String TOKEN = "eyJhIjoiYWJjIiwidCI6ImRlZiIsInMiOiJnaGkifQ=="; // gitleaks:allow (dummy: base64 of {"a":"abc","t":"def","s":"ghi"})

    @Test
    public void whitespaceIsStrippedAndShellMetacharactersRefused() {
        assertEquals(TOKEN, CloudflaredPaidConfig.normalizeToken(" eyJhIjoiYWJjIiwidCI6\n ImRlZiIsInMiOiJnaGkifQ==\t"));
        assertEquals("", CloudflaredPaidConfig.normalizeToken(null));
        assertNull(CloudflaredPaidConfig.validate(true, TOKEN));
        assertNull(CloudflaredPaidConfig.validate(false, ""));
        assertEquals(CloudflaredPaidConfig.SaveResult.TOKEN_REQUIRED, CloudflaredPaidConfig.validate(true, ""));
        for (String bad : new String[] {"abc'; rm -rf /", "a\"b", "a`b`", "a$(b)", "a;b", "a|b", "a b"}) {
            assertEquals(bad, CloudflaredPaidConfig.SaveResult.TOKEN_INVALID, CloudflaredPaidConfig.validate(true, bad));
        }
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i <= CloudflaredPaidConfig.MAX_TOKEN_LENGTH; i++) huge.append('a');
        assertEquals(CloudflaredPaidConfig.SaveResult.TOKEN_INVALID,
                CloudflaredPaidConfig.validate(true, huge.toString()));
    }

    @Test
    public void apiNeverReturnsOrLogsTheTokenAndAsksForStepUpBeforeSaving() throws Exception {
        String api = read("app/src/main/java/com/overdrive/app/server/CloudflaredConfigApiHandler.java");
        // GET/POST responses carry only whether a token exists.
        assertTrue(api.contains("o.put(\"hasToken\", !CloudflaredPaidConfig.getToken().isEmpty());"));
        assertFalse(api.contains("o.put(\"token\""));
        assertFalse(api.contains("+ token +"));
        assertFalse(api.contains("+ body"));
        int stepUp = api.indexOf("StepUpGate.requireWhenEnabled(\"tunnel\"");
        int save = api.indexOf("CloudflaredPaidConfig.save(paid, token)");
        assertTrue(stepUp > 0 && save > stepUp);
        String server = read("app/src/main/java/com/overdrive/app/server/HttpServer.java");
        assertTrue(server.contains("return CloudflaredConfigApiHandler.handle(method, path, body, out);"));
        // Not on the public allowlist: every /api/ route needs the session JWT.
        String auth = read("app/src/main/java/com/overdrive/app/server/AuthMiddleware.java");
        assertFalse(auth.contains("/api/daemons/cloudflared"));
    }

    @Test
    public void dialogAndApiShareOneSavePath() throws Exception {
        String cfg = read("app/src/main/java/com/overdrive/app/config/CloudflaredPaidConfig.kt");
        assertTrue(cfg.contains("val result = save(paid, token)"));
        assertTrue(cfg.contains("if (token.isNotEmpty() && !CredentialCipher.isEncrypted(encrypted)) return SaveResult.ENCRYPT_FAILED"));
        String page = read("app/src/main/assets/web/local/daemons.html");
        assertTrue(page.contains("<input type=\"password\" id=\"cfToken\""));
        assertTrue(page.contains("input.value = '';"));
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
