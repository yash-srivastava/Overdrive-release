package com.overdrive.app.server;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/**
 * Bounded HTTP/1 request-head reader and framing validator.
 *
 * <p>Read the head directly from the same buffered byte stream that will be
 * used to read the body. A BufferedReader may read ahead into the body, and
 * its readLine() has no size limit. Neither is appropriate for unauthenticated
 * network input on the always-on camera daemon.
 *
 * <p>The daemon accepts one request per connection and supports Content-Length
 * framing or a lone {@code chunked} transfer coding (tunnels such as
 * cloudflared forward body-less POSTs that way). Be strict about
 * contradictory framing before dispatching any API handler.
 */
final class HttpRequestHead {
    static final int MAX_REQUEST_LINE_BYTES = 8192;
    static final int MAX_HEADER_LINE_BYTES = 16384;
    static final int MAX_HEAD_BYTES = 32768;
    static final int MAX_HEADER_FIELDS = 100;
    /** Content-Length bodies up to this size are read whole, then decoded once. */
    static final int BUFFERED_BODY_MAX_BYTES = 64 * 1024;
    private static final long MAX_HEAD_NANOS = 15_000_000_000L;

    private final InputStream input;
    private final long startedNanos;
    private LineBuffer headLine = new LineBuffer(128);
    private int bytesRead;
    private int requestLineCount;
    private int headerCount;
    private boolean headersComplete;

    HttpRequestHead(InputStream input) {
        if (input == null) throw new IllegalArgumentException("input");
        this.input = input;
        this.startedNanos = System.nanoTime();
    }

    /** Allow one HTTP request line, plus one trusted PROXY v1 preamble. */
    String readRequestLine() throws IOException {
        if (headerCount != 0 || headersComplete || requestLineCount >= 2) {
            throw new IllegalStateException("Request line read out of order");
        }
        requestLineCount++;
        return readLine(MAX_REQUEST_LINE_BYTES, 414);
    }

    /** Read one header line, returning the empty string at the terminator. */
    String readHeaderLine() throws IOException {
        if (requestLineCount == 0 || headersComplete) {
            throw new IllegalStateException("Headers read out of order");
        }
        String line = readLine(MAX_HEADER_LINE_BYTES, 431);
        if (line == null) throw new HeadException(400, "Incomplete request headers");
        if (line.isEmpty()) {
            headersComplete = true;
            headLine = null; // Do not retain a large header buffer during response streaming.
            return line;
        }
        if (++headerCount > MAX_HEADER_FIELDS) {
            throw new HeadException(431, "Too many request headers");
        }
        return line;
    }

    private String readLine(int lineLimit, int oversizedStatus) throws IOException {
        LineBuffer line = headLine;
        line.reset();
        while (true) {
            // Socket SO_TIMEOUT bounds a single blocked read. This independent
            // elapsed budget also stops a peer that trickles one byte per read.
            if (System.nanoTime() - startedNanos >= MAX_HEAD_NANOS) {
                throw new HeadException(408, "Request headers timed out");
            }
            int b;
            try {
                b = input.read();
            } catch (SocketTimeoutException timedOut) {
                throw new HeadException(408, "Request headers timed out");
            }
            if (b < 0) {
                if (line.size() == 0) return null;
                throw new HeadException(400, "Incomplete request line");
            }
            if (++bytesRead > MAX_HEAD_BYTES) {
                throw new HeadException(431, "Request headers too large");
            }
            if (b == '\n') {
                // Decode directly from the reusable request-local buffer.
                return line.decodeLine(StandardCharsets.UTF_8, "Invalid request header characters");
            }
            if (line.size() >= lineLimit) {
                throw new HeadException(oversizedStatus, "Request line or header too long");
            }
            line.write(b);
        }
    }

    /**
     * Decode exactly the Content-Length bytes, without guessing byte counts
     * from character chunks (which can split multi-byte UTF-8 sequences), and
     * without consuming any byte of another HTTP message. A small body (the
     * relays, settings saves) is read whole and decoded once; a larger one is
     * decoded while it streams in, so it is never held twice, as bytes and text.
     */
    static String readUtf8Body(InputStream input, int contentLength) throws IOException {
        if (contentLength < 0) throw new IllegalArgumentException("contentLength");
        if (contentLength == 0) return null;
        if (contentLength > BUFFERED_BODY_MAX_BYTES) return readStreamedUtf8Body(input, contentLength);
        byte[] bytes = new byte[contentLength];
        int length = 0;
        while (length < contentLength) {
            int count = input.read(bytes, length, contentLength - length);
            if (count < 0) throw new HeadException(400, "Incomplete request body");
            // InputStreamReader's own guard, kept so a stream that cannot progress fails the same way.
            if (count == 0) throw new IOException("Underlying input stream returned zero bytes");
            length += count;
        }
        return decodeUtf8(bytes, length);
    }

    /**
     * The bounded stream returns EOF at the declared length, so the decoding
     * buffer cannot consume bytes belonging to another HTTP message.
     */
    private static String readStreamedUtf8Body(InputStream input, int contentLength) throws IOException {
        LimitedBodyStream limited = new LimitedBodyStream(input, contentLength);
        InputStreamReader decoder = new InputStreamReader(limited, StandardCharsets.UTF_8);
        char[] chars = new char[4096];
        StringBuilder body = new StringBuilder(Math.min(contentLength, 4096));
        int count;
        while ((count = decoder.read(chars, 0, chars.length)) >= 0) {
            if (count > 0) body.append(chars, 0, count);
        }
        if (limited.remaining != 0) {
            throw new HeadException(400, "Incomplete request body");
        }
        return body.toString();
    }

    /** Body text exactly as an InputStreamReader over {@code bytes} reads it. */
    static String decodeUtf8(byte[] bytes, int length) throws IOException {
        for (int i = 0; i < length; i++) {
            if (bytes[i] < 0) return decodeUtf8WithReader(bytes, length);
        }
        // ASCII decodes to the same chars in UTF-8 and ISO-8859-1; the latter copies without a decoder.
        return new String(bytes, 0, length, StandardCharsets.ISO_8859_1);
    }

    // Non-ASCII bodies keep the InputStreamReader decoding, malformed-sequence replacement included.
    private static String decodeUtf8WithReader(byte[] bytes, int length) throws IOException {
        InputStreamReader decoder = new InputStreamReader(
                new ByteArrayInputStream(bytes, 0, length), StandardCharsets.UTF_8);
        char[] chars = new char[Math.min(length, 4096)];
        StringBuilder body = new StringBuilder(Math.min(length, 4096));
        int count;
        while ((count = decoder.read(chars, 0, chars.length)) >= 0) {
            if (count > 0) body.append(chars, 0, count);
        }
        return body.toString();
    }

    /**
     * Asked before a body is read past a size, with the size it would then reach: may it be read
     * on? A gate that answers no has sent the reply itself.
     */
    interface LargeBodyGate {
        boolean mayRead(long bodyBytes) throws IOException;
    }

    /** A {@link LargeBodyGate} refused the rest of the body; its reply is already sent. */
    static final class BodyRefused extends IOException {
        BodyRefused() {
            super("Request body refused before it was read");
        }
    }

    /**
     * Decode a {@code chunked} body (RFC 9112 §7.1) of at most {@code maxBytes};
     * chunk extensions and trailer fields are read and dropped. Returns null for an
     * empty body, as {@link #readUtf8Body} does for Content-Length 0.
     */
    static String readChunkedUtf8Body(InputStream input, int maxBytes) throws IOException {
        return readChunkedUtf8Body(input, maxBytes, Integer.MAX_VALUE, null);
    }

    /**
     * As above; {@code gate} is asked before each chunk that takes the body past
     * {@code gatedAfterBytes}, before any of that chunk is read.
     */
    static String readChunkedUtf8Body(InputStream input, int maxBytes, int gatedAfterBytes,
                                      LargeBodyGate gate) throws IOException {
        RequestBuffer body = null;
        LineBuffer line = new LineBuffer(16);
        byte[] buffer = null;
        long total = 0;
        while (true) {
            String sizeLine = readBodyLine(input, MAX_REQUEST_LINE_BYTES, line);
            if (sizeLine == null) throw new HeadException(400, "Incomplete request body");
            int semicolon = sizeLine.indexOf(';');
            String hex = (semicolon >= 0 ? sizeLine.substring(0, semicolon) : sizeLine).trim();
            if (hex.isEmpty()) throw new HeadException(400, "Invalid chunk size");
            long size = 0;
            for (int i = 0; i < hex.length(); i++) {
                int digit = Character.digit(hex.charAt(i), 16);
                if (digit < 0) throw new HeadException(400, "Invalid chunk size");
                size = size * 16 + digit;
                if (total + size > maxBytes) throw new HeadException(413, "Payload too large");
            }
            if (size == 0) break;
            if (gate != null && total + size > gatedAfterBytes && !gate.mayRead(total + size)) {
                throw new BodyRefused();
            }
            // Tunnels can send body-less POSTs as chunked requests. Do not
            // allocate the payload buffers until a nonempty chunk arrives.
            if (body == null) {
                body = new RequestBuffer(32);
                buffer = new byte[8192];
            }
            long remaining = size;
            while (remaining > 0) {
                int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (count < 0) throw new HeadException(400, "Incomplete request body");
                body.write(buffer, 0, count);
                remaining -= count;
            }
            total += size;
            String terminator = readBodyLine(input, 1, line);
            if (terminator == null || !terminator.isEmpty()) {
                throw new HeadException(400, "Invalid chunk terminator");
            }
        }
        int trailers = 0;
        while (true) {
            String trailer = readBodyLine(input, MAX_HEADER_LINE_BYTES, line);
            if (trailer == null) throw new HeadException(400, "Incomplete request body");
            if (trailer.isEmpty()) break;
            if (++trailers > MAX_HEADER_FIELDS) throw new HeadException(431, "Too many trailer fields");
        }
        return total == 0 ? null : body.decode(StandardCharsets.UTF_8);
    }

    /** One CRLF- or LF-terminated line of at most {@code limit} bytes; null at EOF before any byte. */
    private static String readBodyLine(InputStream input, int limit, LineBuffer line)
            throws IOException {
        line.reset();
        while (true) {
            int b = input.read();
            if (b < 0) {
                if (line.size() == 0) return null;
                throw new HeadException(400, "Incomplete request body");
            }
            if (b == '\n') {
                return line.decodeLine(StandardCharsets.US_ASCII, "Invalid chunk framing");
            }
            if (line.size() > limit) throw new HeadException(400, "Chunk line too long");
            line.write(b);
        }
    }

    /** Payload accumulator that decodes its used range without a full byte[] copy. */
    private static final class RequestBuffer extends ByteArrayOutputStream {
        RequestBuffer(int initialCapacity) {
            super(initialCapacity);
        }

        String decode(Charset charset) {
            // String owns the decoded content; no intermediate full-payload byte[] copy.
            return new String(buf, 0, count, charset);
        }
    }

    /** Request-local scratch. The caller checks its line limit before every write. */
    private static final class LineBuffer {
        private byte[] buf;
        private int count;

        LineBuffer(int initialCapacity) {
            buf = new byte[initialCapacity];
        }

        void reset() { count = 0; }
        int size() { return count; }

        void write(int b) {
            if (count == buf.length) buf = Arrays.copyOf(buf, buf.length * 2);
            buf[count++] = (byte) b;
        }

        String decodeLine(Charset charset, String invalidMessage) throws HeadException {
            int length = count;
            // Support CRLF and the existing LF-only request compatibility.
            if (length > 0 && buf[length - 1] == '\r') length--;
            for (int i = 0; i < length; i++) {
                // Reject embedded CR, NUL, DEL and other control bytes.
                // A tab is legal within a header field value.
                int c = buf[i] & 0xff;
                if ((c < 0x20 && c != '\t') || c == 0x7f) {
                    throw new HeadException(400, invalidMessage);
                }
            }
            return new String(buf, 0, length, charset);
        }
    }

    private static final class LimitedBodyStream extends InputStream {
        private final InputStream input;
        private int remaining;

        private LimitedBodyStream(InputStream input, int contentLength) {
            this.input = input;
            this.remaining = contentLength;
        }

        @Override public int read() throws IOException {
            if (remaining == 0) return -1;
            int value = input.read();
            if (value >= 0) remaining--;
            return value;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (offset < 0 || length < 0 || offset > buffer.length - length) {
                throw new IndexOutOfBoundsException();
            }
            if (length == 0) return 0;
            if (remaining == 0) return -1;
            int count = input.read(buffer, offset, Math.min(length, remaining));
            if (count > 0) remaining -= count;
            return count;
        }
    }

    /** Reject duplicate/ambiguous HTTP framing instead of silently taking the last value. */
    static final class Framing {
        private boolean hasLength;
        private boolean chunked;
        private int contentLength;

        void accept(String line) throws HeadException {
            int colon = line.indexOf(':');
            if (colon <= 0) throw new HeadException(400, "Malformed request header");
            for (int i = 0; i < colon; i++) {
                char c = line.charAt(i);
                // RFC 9110 tchar: reject whitespace before the colon and
                // non-ASCII field names that might be parsed differently.
                boolean token = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                        || (c >= '0' && c <= '9')
                        || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
                if (!token) throw new HeadException(400, "Malformed request header name");
            }
            String name = line.substring(0, colon).toLowerCase(Locale.ROOT);
            if ("transfer-encoding".equals(name)) {
                // Only a lone "chunked" coding has a decoder; with Content-Length too the framing is ambiguous.
                if (chunked) throw new HeadException(400, "Duplicate Transfer-Encoding");
                if (!"chunked".equalsIgnoreCase(line.substring(colon + 1).trim())) {
                    throw new HeadException(400, "Transfer-Encoding is unsupported");
                }
                if (hasLength) throw new HeadException(400, "Content-Length with Transfer-Encoding");
                chunked = true;
                return;
            }
            if (!"content-length".equals(name)) return;
            if (chunked) throw new HeadException(400, "Content-Length with Transfer-Encoding");
            if (hasLength) throw new HeadException(400, "Duplicate Content-Length");
            hasLength = true;
            String value = line.substring(colon + 1).trim();
            if (value.isEmpty()) throw new HeadException(400, "Invalid Content-Length");
            for (int i = 0; i < value.length(); i++) {
                if (value.charAt(i) < '0' || value.charAt(i) > '9') {
                    throw new HeadException(400, "Invalid Content-Length");
                }
            }
            try {
                long parsed = Long.parseLong(value);
                if (parsed > Integer.MAX_VALUE) {
                    throw new HeadException(413, "Payload too large");
                }
                contentLength = (int) parsed;
            } catch (NumberFormatException e) {
                throw new HeadException(413, "Payload too large");
            }
        }

        int contentLength() {
            return contentLength;
        }

        boolean isChunked() {
            return chunked;
        }
    }

    static final class HeadException extends IOException {
        final int status;

        HeadException(int status, String message) {
            super(message);
            this.status = status;
        }
    }
}
