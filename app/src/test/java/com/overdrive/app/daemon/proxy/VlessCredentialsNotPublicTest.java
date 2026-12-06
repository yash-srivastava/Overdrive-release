package com.overdrive.app.daemon.proxy;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Pattern;

import org.junit.Test;

/**
 * #1700: the public tree must not carry VLESS server credentials. Official builds get them from
 * private/official.properties through BuildConfig; the open-source build has none and the proxy
 * stays off.
 */
public class VlessCredentialsNotPublicTest {

    private static final Pattern LITERAL = Pattern.compile(
            "(PROXY_SERVER_IP|PROXY_SERVER_PORT|PROXY_UUID|PROXY_SHORT_ID|PROXY_PUBLIC_KEY|PROXY_SNI)"
                    + " = Safe\\.s\\(\"");
    private static final Pattern DAEMON_LITERAL = Pattern.compile(
            "private static String (SERVER_IP|UUID|SHORT_ID|PUBLIC_KEY|SNI)\\(\\) \\{ return Safe\\.s\\(\"");

    @Test
    public void noCredentialCiphertextsInThePublicSources() throws Exception {
        String enc = read("app/src/main/java/com/overdrive/app/daemon/proxy/Enc.java");
        assertFalse(LITERAL.matcher(enc).find());
        assertTrue(enc.contains("Safe.s(com.overdrive.app.BuildConfig.VLESS_SERVER_ENC)"));
        String daemon = read("app/src/main/java/com/overdrive/app/daemon/GlobalProxyDaemon.java");
        assertFalse(DAEMON_LITERAL.matcher(daemon).find());
        assertTrue(daemon.contains("ProxyConfiguration.INSTANCE.isConfigured()"));
    }

    @Test
    public void openSourceBuildHasNoServerAndFailsClosed() throws Exception {
        // Unit tests build without the private overlay, so this is the open-source build.
        assertFalse(ProxyConfiguration.isConfigured());
        String controller = read("app/src/main/java/com/overdrive/app/ui/daemon/SingboxController.kt");
        assertTrue(controller.contains("if (!com.overdrive.app.daemon.proxy.ProxyConfiguration.isConfigured()) {"));
        String gradle = read("app/build.gradle.kts");
        assertTrue(gradle.contains("\"VLESS_UUID_ENC\" to \"vlessUuidEnc\""));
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
