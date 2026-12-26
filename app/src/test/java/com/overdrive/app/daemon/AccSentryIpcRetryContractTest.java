package com.overdrive.app.daemon;

import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

public class AccSentryIpcRetryContractTest {
    @Test
    public void retryChecksOwnershipAndClosesSocketBeforeBackoff() throws Exception {
        String source = readSource();
        int call = source.indexOf("sendSurveillanceCommandRaw(cmd, () -> {");
        int after = source.indexOf("SentryTransitionState afterSend", call);
        assertTrue(call >= 0 && after > call);
        String ownership = source.substring(call, after);
        assertTrue(ownership.contains("current.generation == transitionGeneration"));
        assertTrue(ownership.contains("current.sentryMode == accOff"));
        assertTrue(ownership.contains("accNotifyReconciler.isDesired(transitionGeneration, accOff)"));

        int start = source.indexOf("JSONObject command, java.util.function.BooleanSupplier isCurrent)");
        int end = source.indexOf("// ==================== TELEGRAM DAEMON AUTO-START", start);
        assertTrue(start >= 0 && end > start);
        String retry = source.substring(start, end);
        int loop = retry.indexOf("for (int attempt = 0; attempt < 2; attempt++)");
        int check = retry.indexOf("!isCurrent.getAsBoolean()", loop);
        int socket = retry.indexOf("try (Socket socket = new Socket())", check);
        int sendCheck = retry.indexOf("!isCurrent.getAsBoolean()", socket);
        int send = retry.indexOf("writer.println(command.toString())", sendCheck);
        int catchEnd = retry.indexOf("// The failed socket has already closed", send);
        int backoffCheck = retry.indexOf("!isCurrent.getAsBoolean()", catchEnd);
        int sleep = retry.indexOf("Thread.sleep(1000L)", backoffCheck);
        assertTrue(loop >= 0 && check > loop && socket > check && sendCheck > socket
                && send > sendCheck && catchEnd > send && backoffCheck > catchEnd && sleep > backoffCheck);
        assertTrue(retry.contains("SURVEILLANCE_IPC_PORT), 2000)"));
        assertTrue(retry.contains("socket.setSoTimeout(5000)"));
        assertTrue(source.contains("return sendSurveillanceCommandRaw(command, () -> true);"));
    }

    private static String readSource() throws Exception {
        String relative = "app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java";
        for (Path dir = Paths.get("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path file = dir.resolve(relative);
            if (Files.isRegularFile(file)) {
                return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Could not locate " + relative);
    }
}
