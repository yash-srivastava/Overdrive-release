package com.overdrive.app.server;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.junit.Test;

public class HttpResponseErrorTest {
    @Test
    public void translatedErrorKeepsAnAsciiStatusLineAndAUtf8Body() throws Exception {
        String message = "Échec de l'enregistrement — vérifiez l'espace libre.\nRéessayez";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HttpResponse.sendError(out, 500, message);
        byte[] raw = out.toByteArray();
        int lineEnd = indexOf(raw, "\r\n".getBytes(StandardCharsets.US_ASCII));
        String statusLine = new String(raw, 0, lineEnd, StandardCharsets.US_ASCII);
        assertEquals("HTTP/1.1 500 ?chec de l'enregistrement ? v?rifiez l'espace libre. R?essayez", statusLine);
        for (int i = 0; i < lineEnd; i++) assertTrue(raw[i] >= 0x20 && raw[i] <= 0x7E);
        String head = new String(raw, StandardCharsets.UTF_8);
        assertTrue(head.contains("\r\nContent-Type: text/plain; charset=utf-8\r\n"));
        int bodyStart = indexOf(raw, "\r\n\r\n".getBytes(StandardCharsets.US_ASCII)) + 4;
        assertArrayEquals(message.getBytes(StandardCharsets.UTF_8), Arrays.copyOfRange(raw, bodyStart, raw.length));
    }

    @Test
    public void emptyMessageStillGivesAReasonPhrase() throws Exception {
        assertEquals("Error", HttpResponse.reasonPhrase(""));
        assertEquals("Error", HttpResponse.reasonPhrase(" \r\n "));
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) if (haystack[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }
}
