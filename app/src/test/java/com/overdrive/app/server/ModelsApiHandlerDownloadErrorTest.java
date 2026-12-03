package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import javax.net.ssl.SSLHandshakeException;

/** A failed model download reaches the web page as a code it can show in the page language. */
public class ModelsApiHandlerDownloadErrorTest {

    @Test
    public void connectionFailuresAreNetworkErrors() {
        assertEquals("network", ModelsApiHandler.downloadErrorCode(new SocketTimeoutException("timeout")));
        assertEquals("network", ModelsApiHandler.downloadErrorCode(new UnknownHostException("github.com")));
        assertEquals("network", ModelsApiHandler.downloadErrorCode(new ConnectException("refused")));
        assertEquals("network", ModelsApiHandler.downloadErrorCode(new SSLHandshakeException("handshake")));
        assertEquals("failed", ModelsApiHandler.downloadErrorCode(new IOException("ENOSPC")));
        assertEquals("failed", ModelsApiHandler.downloadErrorCode(new IllegalStateException()));
    }

    @Test
    public void everyMappedCodeHasAnEnglishMessage() throws Exception {
        String script = read("app/src/main/assets/web/shared/vehicle-control.js");
        JSONObject vehicle = new JSONObject(read("app/src/main/assets/web/i18n/en.json"))
                .getJSONObject("vehicle");
        for (String code : new String[] {"storage", "corrupt", "network"}) {
            assertTrue(code, script.contains(code + ": 'vehicle.download_failed_" + code + "'"));
            assertTrue(code, vehicle.has("download_failed_" + code));
        }
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            for (Path candidate : new Path[] {
                    current.resolve(relativePath),
                    current.resolve(relativePath.replaceFirst("^app/", ""))}) {
                if (Files.isRegularFile(candidate)) {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                }
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate repository file: " + relativePath);
    }
}
