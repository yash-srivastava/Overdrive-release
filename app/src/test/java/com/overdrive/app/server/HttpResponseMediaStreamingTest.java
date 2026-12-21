package com.overdrive.app.server;

import static org.junit.Assert.assertArrayEquals;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

public class HttpResponseMediaStreamingTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private static final String NO_CACHE = "Cache-Control: no-cache\r\n";
    private static final String CACHED = "Cache-Control: private, max-age=86400, immutable\r\n"
            + "ETag: \"test\"\r\n";

    private static byte[] join(byte[]... parts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part);
        return out.toByteArray();
    }

    private static byte[] box(String name, byte[] payload) throws Exception {
        return join(ByteBuffer.allocate(4).putInt(8 + payload.length).array(),
                name.getBytes(StandardCharsets.US_ASCII), payload);
    }

    private static byte[] track(boolean wide, int offset) throws Exception {
        ByteBuffer table = ByteBuffer.allocate(wide ? 16 : 12).putInt(0).putInt(1);
        if (wide) table.putLong(offset);
        else table.putInt(offset);
        return box("trak", box("mdia", box("minf", box("stbl",
                box(wide ? "co64" : "stco", table.array())))));
    }

    @Test
    public void playbackMovesBothTrackIndexesAndServesTheSameViewAtEveryBoundary() throws Exception {
        byte[] head = join(box("ftyp", new byte[16]), box("free", new byte[32]));
        byte[] media = box("mdat", sampleData());
        int first = head.length + 8;
        byte[] index = box("moov", join(track(false, first), track(true, first + 12)));
        byte[] original = join(head, media, index);
        File file = writeFile(original);
        int shifted = first + index.length;
        byte[] view = join(head, box("moov", join(track(false, shifted), track(true, shifted + 12))), media);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HttpResponse.sendPlayback(out, file, view.length, null, "\"test\"");
        assertResponse(out, fullHeaders("video/mp4", view.length, CACHED), view);
        int cut = head.length + index.length;
        for (int[] range : new int[][]{{0, 1}, {20, 200}, {cut - 1, cut}, {cut, cut + 10},
                {cut + 1, view.length - 1}, {view.length - 32, view.length - 1}}) {
            out.reset();
            int start = range[0], end = range[1];
            HttpResponse.sendPlayback(out, file, view.length, new long[]{start, end}, "\"test\"");
            assertResponse(out, rangeHeaders("video/mp4", view.length, start, end, CACHED),
                    Arrays.copyOfRange(view, start, end + 1));
        }
        out.reset();
        HttpResponse.sendVideo(out, file);
        assertResponse(out, fullHeaders("video/mp4", original.length, NO_CACHE), original);
    }

    @Test
    public void unsupportedOrInvalidIndexesStayByteExact() throws Exception {
        byte[] head = box("ftyp", new byte[16]);
        byte[] media = box("mdat", new byte[32]);
        byte[] track = track(false, head.length + 8);
        byte[] index = box("moov", track);
        for (byte[] input : new byte[][]{
                join(head, index, media), join(head, media, media, index), join(head, media, index, index),
                join(head, media, box("moov", join(track, track(true, 1)))),
                join(head, media, box("moov", join(track, box("mvex", new byte[0])))),
                join(head, media, box("moov", Arrays.copyOf(track, track.length - 1)))}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            HttpResponse.sendPlayback(out, writeFile(input), input.length, null, null);
            assertResponse(out, fullHeaders("video/mp4", input.length, NO_CACHE), input);
        }
    }

    @Test
    public void fullMediaAndVideoPreserveHeadersAndBytesAcrossChunks() throws Exception {
        byte[] data = sampleData();
        File file = writeFile(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        HttpResponse.sendMediaFile(out, file, "audio/wav");
        assertResponse(out, fullHeaders("audio/wav", data.length, NO_CACHE), data);
        out.reset();
        HttpResponse.sendMediaFileRanged(out, file, "audio/wav", "items=0-5");
        assertResponse(out, fullHeaders("audio/wav", data.length, NO_CACHE), data);
        out.reset();
        HttpResponse.sendVideo(out, file);
        assertResponse(out, fullHeaders("video/mp4", data.length, NO_CACHE), data);
        out.reset();
        HttpResponse.sendVideo(out, file, "\"test\"");
        assertResponse(out, fullHeaders("video/mp4", data.length, CACHED), data);
    }

    @Test
    public void rangesPreserveOffsetsLengthsAndCachePolicy() throws Exception {
        byte[] data = sampleData();
        File file = writeFile(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int start = 13, end = 65550;
        HttpResponse.sendMediaFileRanged(out, file, "audio/wav", "bytes=" + start + "-" + end);
        assertResponse(out, rangeHeaders("audio/wav", data.length, start, end, NO_CACHE),
                Arrays.copyOfRange(data, start, end + 1));
        out.reset();
        HttpResponse.sendVideoRange(out, file, start, end, "\"test\"");
        assertResponse(out, rangeHeaders("video/mp4", data.length, start, end, CACHED),
                Arrays.copyOfRange(data, start, end + 1));
        out.reset();
        HttpResponse.sendVideoRange(out, file, data.length - 3, -1);
        assertResponse(out, rangeHeaders("video/mp4", data.length, data.length - 3, data.length - 1, NO_CACHE),
                Arrays.copyOfRange(data, data.length - 3, data.length));
        out.reset();
        HttpResponse.sendMediaFileRanged(out, file, "audio/wav", "bytes=-3");
        assertResponse(out, rangeHeaders("audio/wav", data.length, data.length - 3, data.length - 1, NO_CACHE),
                Arrays.copyOfRange(data, data.length - 3, data.length));
    }

    @Test
    public void zeroLengthFilesAndRangeErrorsRetainExistingResponses() throws Exception {
        byte[] empty = new byte[0];
        File file = writeFile(empty);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HttpResponse.sendVideo(out, file);
        assertResponse(out, fullHeaders("video/mp4", 0, NO_CACHE), empty);
        out.reset();
        HttpResponse.sendMediaFileRanged(out, file, "audio/wav", null);
        assertResponse(out, fullHeaders("audio/wav", 0, NO_CACHE), empty);
        out.reset();
        HttpResponse.sendMediaFileRanged(out, file, "audio/wav", "bytes=0-");
        byte[] error = "Range Not Satisfiable".getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Type: text/plain; charset=utf-8\r\n"
                + "Content-Range: bytes */0\r\nContent-Length: " + error.length + "\r\nConnection: close\r\n\r\n";
        assertResponse(out, headers, error);
        out.reset();
        HttpResponse.sendVideoRange(out, file, 0, 3);
        assertResponse(out, headers, error);
        out.reset();
        HttpResponse.sendMediaFileRanged(out, file, "audio/wav", "bytes=broken");
        assertPlainError(out, 400, "Invalid Range header");
    }

    @Test
    public void imageStreamingRetainsItsOwnHeadersAndMissingFileMessage() throws Exception {
        byte[] data = sampleData();
        File file = writeFile(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HttpResponse.sendImage(out, file, "image/jpeg", HttpResponse.NO_STORE);
        assertResponse(out, "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: " + data.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n", data);
        out.reset();
        File missing = new File(temp.getRoot(), "missing");
        HttpResponse.sendImage(out, missing, "image/jpeg");
        assertPlainError(out, 404, "Image not found");
        out.reset();
        HttpResponse.sendVideo(out, missing);
        assertPlainError(out, 404, "File not found");
    }

    private File writeFile(byte[] data) throws Exception {
        File file = temp.newFile();
        Files.write(file.toPath(), data);
        return file;
    }

    private static byte[] sampleData() {
        byte[] data = new byte[65536 * 2 + 7];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i * 31 + i / 256);
        return data;
    }

    private static String fullHeaders(String type, int length, String cache) {
        return "HTTP/1.1 200 OK\r\nContent-Type: " + type + "\r\nContent-Length: " + length
                + "\r\nAccept-Ranges: bytes\r\n" + cache + "Connection: close\r\n\r\n";
    }

    private static String rangeHeaders(String type, int length, int start, int end, String cache) {
        return "HTTP/1.1 206 Partial Content\r\nContent-Type: " + type + "\r\nContent-Length: " + (end - start + 1)
                + "\r\nContent-Range: bytes " + start + "-" + end + "/" + length
                + "\r\nAccept-Ranges: bytes\r\n" + cache + "Connection: close\r\n\r\n";
    }

    private static void assertPlainError(ByteArrayOutputStream out, int code, String message) throws Exception {
        assertResponse(out, "HTTP/1.1 " + code + " " + message
                + "\r\nContent-Type: text/plain; charset=utf-8\r\nConnection: close\r\n\r\n",
                message.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertResponse(ByteArrayOutputStream out, String headers, byte[] body) throws Exception {
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.write(headers.getBytes(StandardCharsets.UTF_8));
        expected.write(body);
        assertArrayEquals(expected.toByteArray(), out.toByteArray());
    }
}
