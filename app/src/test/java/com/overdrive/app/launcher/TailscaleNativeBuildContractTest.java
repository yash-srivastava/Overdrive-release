package com.overdrive.app.launcher;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

public class TailscaleNativeBuildContractTest {

    @Test
    public void nativeBuildIsPinnedAndVerifiesHttpsSupportBeforeInstall() throws Exception {
        String script = read("tools/build-libtailscale.sh");
        String build = read("app/build.gradle.kts");

        assertTrue(script.contains("TS_VERSION=\"${1:-v1.106.7}\""));
        assertTrue(script.contains("GO_TOOLCHAIN=\"${GO_TOOLCHAIN:-go1.27.4}\""));
        assertTrue(script.contains("NDK_VERSION=\"${NDK_VERSION:-26.1.10909125}\""));
        assertFalse(script.contains("ts_omit_acme,") || script.contains("ts_omit_acme\n"));
        assertFalse(script.contains("ts_omit_androiddns,") || script.contains("ts_omit_androiddns\n"));
        assertTrue(build.contains("keepDebugSymbols += \"**/libtailscale.so\""));

        assertOrdered(
                script,
                "\"$LLVM_STRIP\" --strip-all",
                "upx --best",
                "upx -t",
                "grep -qa \"acme-v02.api.letsencrypt.org\"",
                "grep -qa \"/dev/socket/dnsproxyd\"",
                "grep -qa \"tls-terminated-tcp\"",
                "grep -qa \"proxy-protocol\"",
                "install -m 0644");
    }

    @Test
    public void localPatchKeepsAndroidControlSocketAndAcmeFallback() throws Exception {
        String patch = read("tools/patches/tailscale-tcp-socket.patch");

        assertTrue(patch.contains("func (ci *ConnIdentity) IsLoopbackTCP() bool"));
        assertTrue(patch.contains(
                "var acmeFallbackResolvers = []string{\"1.1.1.1:53\", \"8.8.8.8:53\"}"));
        assertTrue(patch.contains("func tcpAddr(path string) (string, bool)"));
        assertTrue(patch.contains("TestACMEHTTPClientFallsBackToPublicResolvers"));
    }

    /** OverDrive's servers on 127.0.0.1 trust local callers: only published ports may be reached from the tailnet. */
    @Test
    public void localPatchKeepsUnpublishedPortsClosedAndTestsIt() throws Exception {
        String patch = read("tools/patches/tailscale-tcp-socket.patch");
        String script = read("tools/build-libtailscale.sh");

        assertTrue(patch.contains("+\t\tr.Complete(true) // sends a RST"));
        assertTrue(patch.contains("+\t\tclient.Close()"));
        assertTrue(patch.contains("LocalTailscaleIPUnhandledPortIsRST"));
        assertTrue(patch.contains("TestForwardUDPNotToLoopback"));
        assertTrue(script.contains("./wgengine/netstack ./feature/acme"));
    }

    private static void assertOrdered(String text, String... needles) {
        int previous = -1;
        for (String needle : needles) {
            int current = text.indexOf(needle);
            assertTrue("missing build step: " + needle, current >= 0);
            assertTrue("build step out of order: " + needle, current > previous);
            previous = current;
        }
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get("").toAbsolutePath();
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
