package com.overdrive.app.power;

import com.overdrive.app.util.ScratchRoot;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;

/** One-shot request/acknowledgement between the camera and ACC sentry daemons. */
public final class SdUsbRecoverySignal {
    private static final String PREPARE_REQUEST_PATH =
            ScratchRoot.path("overdrive_sd_usb_recovery.prepare.request");
    private static final String PREPARE_ACK_PATH =
            ScratchRoot.path("overdrive_sd_usb_recovery.prepare.ack");
    private static final String REQUEST_PATH =
            ScratchRoot.path("overdrive_sd_usb_recovery.request");
    private static final String ACK_PATH =
            ScratchRoot.path("overdrive_sd_usb_recovery.ack");
    private static final long MAX_REQUEST_AGE_MS = 60_000L;

    private SdUsbRecoverySignal() {}

    /** Returns a token only after the parked daemon confirms that the reset can run. */
    public static long prepareAndAwait(long timeoutMs) {
        long token = android.os.SystemClock.elapsedRealtime();
        File request = new File(PREPARE_REQUEST_PATH);
        File ack = new File(PREPARE_ACK_PATH);
        if (!writeRequest(request, ack, token)) return -1L;
        long deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            String result = readAcknowledgement(ack, token);
            if ("READY".equals(result)) return token;
            if ("FAIL".equals(result)) return -1L;
            try {
                Thread.sleep(250L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                clearRequest(request, token);
                return -1L;
            }
        }
        clearRequest(request, token);
        return -1L;
    }

    public static boolean requestAndAwait(long token, long timeoutMs) {
        File request = new File(REQUEST_PATH);
        File ack = new File(ACK_PATH);
        if (token <= 0L || !writeRequest(request, ack, token)) return false;
        long deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            String result = readAcknowledgement(ack, token);
            if ("OK".equals(result)) return true;
            if ("FAIL".equals(result)) return false;
            try {
                Thread.sleep(250L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                clearRequest(request, token);
                return false;
            }
        }
        clearRequest(request, token);
        return false;
    }

    public static long consumePrepareRequest() {
        return consumeRequest(new File(PREPARE_REQUEST_PATH), new File(PREPARE_ACK_PATH),
                android.os.SystemClock.elapsedRealtime(), MAX_REQUEST_AGE_MS);
    }

    public static long consumeRequest() {
        return consumeRequest(new File(REQUEST_PATH), new File(ACK_PATH),
                android.os.SystemClock.elapsedRealtime(), MAX_REQUEST_AGE_MS);
    }

    public static boolean acknowledgePrepared(long token, boolean ready) {
        return acknowledge(new File(PREPARE_ACK_PATH), token, ready ? "READY" : "FAIL");
    }

    public static boolean acknowledge(long token, boolean success) {
        return acknowledge(new File(ACK_PATH), token, success ? "OK" : "FAIL");
    }

    static boolean acknowledge(File ack, long token, boolean success) {
        return acknowledge(ack, token, success ? "OK" : "FAIL");
    }

    static boolean acknowledge(File ack, long token, String status) {
        if (ack.exists() && !ack.delete()) return false;
        return writeAtomically(ack, token + " " + status);
    }

    static boolean writeRequest(File request, File ack, long token) {
        if (ack.exists() && !ack.delete()) return false;
        if (request.exists() && !request.delete()) return false;
        return writeAtomically(request, Long.toString(token));
    }

    static long consumeRequest(File request, File ack, long nowMs, long maxAgeMs) {
        String value = readLine(request);
        if (value == null) return -1L;
        try {
            long token = Long.parseLong(value.trim());
            if (token <= 0L || token > nowMs || nowMs - token > maxAgeMs) {
                request.delete();
                return -1L;
            }
            if (readAcknowledgement(ack, token) != null) {
                request.delete();
                return -1L;
            }
            request.delete();
            return token;
        } catch (NumberFormatException e) {
            request.delete();
            return -1L;
        }
    }

    static String readAcknowledgement(File ack, long token) {
        String value = readLine(ack);
        if (value == null) return null;
        String prefix = token + " ";
        return value.startsWith(prefix) ? value.substring(prefix.length()).trim() : null;
    }

    private static void clearRequest(File request, long token) {
        if (Long.toString(token).equals(readLine(request))) request.delete();
    }

    private static String readLine(File file) {
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            return reader.readLine();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean writeAtomically(File file, String value) {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return false;
        File temporary = new File(file.getPath() + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary, false)) {
            output.write(value.getBytes(StandardCharsets.US_ASCII));
            output.flush();
        } catch (Exception e) {
            return false;
        }
        if (!temporary.renameTo(file)) {
            temporary.delete();
            return false;
        }
        return true;
    }
}
