package com.overdrive.app.daemon.proxy;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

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

    /**
     * A VLESS outbound written out with real values: a UUID, a Reality public key or a short id
     * next to its JSON key, in Kotlin raw strings or escaped Java strings alike.
     */
    private static final Pattern HARD_CODED_VLESS = Pattern.compile(
            "\\\\?\"(uuid|public_key|short_id)\\\\?\"\\s*:\\s*\\\\?\""
                    + "([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
                    + "|[A-Za-z0-9_-]{40,}|[0-9a-fA-F]{8,16}\\\\?\")");

    @Test
    public void theCheckSeesAHardCodedOutbound() {
        // Built at run time so no credential-shaped literal sits in this file.
        String uuid = String.join("-", "00000000", "0000", "4000", "8000", "000000000000");
        assertTrue(HARD_CODED_VLESS.matcher("\"uuid\": \"" + uuid + "\"").find());
        assertTrue(HARD_CODED_VLESS.matcher("\\\"uuid\\\": \\\"" + uuid + "\\\"").find());
        assertTrue(HARD_CODED_VLESS.matcher("\"short_id\": \"" + "0123abcd" + "\"").find());
        assertTrue(HARD_CODED_VLESS.matcher("\"public_key\": \"" + "A".repeat(43) + "\"").find());
        assertFalse(HARD_CODED_VLESS.matcher("\"uuid\": \"$UUID\"").find());
        assertFalse(HARD_CODED_VLESS.matcher("\"public_key\": \"" + "\" + <PUBLIC_KEY>() + \"" + "\"").find());
    }

    @Test
    public void noSourceFileCarriesAHardCodedVlessOutbound() throws Exception {
        List<String> hits = new ArrayList<>();
        for (String root : new String[] {"app/src/main/java", "app/src/oss/java", "app/src/debug/java"}) {
            Path dir = locate(root);
            if (dir == null) continue;
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path p : (Iterable<Path>) files::iterator) {
                    String name = p.getFileName().toString();
                    if (!name.endsWith(".java") && !name.endsWith(".kt")) continue;
                    Matcher m = HARD_CODED_VLESS.matcher(
                            new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
                    if (m.find()) hits.add(dir.relativize(p) + " (" + m.group(1) + ")");
                }
            }
        }
        assertTrue("hard-coded VLESS credentials in: " + hits, hits.isEmpty());
    }

    @Test
    public void theAdbFallbackLauncherUsesTheConfiguredProxy() throws Exception {
        String launcher = read("app/src/main/java/com/overdrive/app/launcher/SingboxLauncher.kt");
        int refuse = launcher.indexOf("if (!com.overdrive.app.daemon.proxy.ProxyConfiguration.isConfigured()) {");
        int launch = launcher.indexOf("adbShellExecutor.execute(", refuse);
        assertTrue("the fallback starts without a configured server", refuse > 0 && launch > refuse);
        assertTrue(launcher.contains("val config = com.overdrive.app.daemon.GlobalProxyDaemon.buildConfig()"));
        // The command carries the credentials, so it must not be logged.
        int write = launcher.indexOf("adbShellExecutor.executeSensitive(", launcher.indexOf("val config ="));
        assertTrue("the config write is logged", write > 0);
    }

    private static Path locate(String relativePath) {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isDirectory(candidate)) return candidate;
        }
        return null;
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
