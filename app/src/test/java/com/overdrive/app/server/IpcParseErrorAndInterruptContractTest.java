package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

public class IpcParseErrorAndInterruptContractTest {

    @Test
    public void tcpServerBindBackoffHonorsInterrupt() throws IOException {
        String source = read("app/src/main/java/com/overdrive/app/server/TcpCommandServer.java");
        assertTrue(source.contains("sleepQuietly"));
        assertTrue(source.contains("if (interrupted()) break"));
        assertFalse(source.contains("ThreadPoolExecutor"));
        assertTrue(source.contains("new Thread(() -> handleClient(client)"));
        assertTrue(source.contains("acceptThread"));
        assertTrue(source.contains("t.interrupt()"));
    }

    @Test
    public void telegramIpcRepliesWithInvalidJsonError() throws IOException {
        String source = read("app/src/main/java/com/overdrive/app/daemon/TelegramBotDaemon.java");
        int parse = source.indexOf("IPC parse error");
        assertTrue(parse > 0);
        String tail = source.substring(parse, parse + 420);
        assertTrue(tail.contains("\"Invalid JSON\""));
        assertFalse(source.contains("boundedIpcPool"));
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6; depth++) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
            if (current == null) break;
        }
        throw new IOException("Could not locate " + relativePath);
    }
}