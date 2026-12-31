package com.overdrive.app.logging;

import android.util.Log;

import com.overdrive.app.BuildConfig;

import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Reads a daemon log file, redacts it, adds a privacy-filtered settings snapshot,
 * and uploads it to the Cloudflare log-upload Worker (see cloud/log-upload-worker/),
 * returning a short retrieval code the customer reads back to the maintainer.
 *
 * Only meaningful in the braveheart build, where {@link BuildConfig#LOG_CAPTURE}
 * is true (DaemonLogger calls survive R8 and write to /data/local/tmp/&lt;tag&gt;.log)
 * AND {@link BuildConfig#LOG_UPLOAD_URL} points at the deployed Worker. When the
 * URL is empty (plain release/debug), {@link #isUploadConfigured()} is false and
 * callers fall back to the local share-sheet path.
 *
 * Process-agnostic: a plain {@code File} read works in both the daemon process
 * (UID 2000, owns /data/local/tmp) and the app process (the files are
 * world-readable). Network goes through {@link com.overdrive.app.mqtt.ProxyHelper}
 * so it shares the sing-box/Tailscale proxy the rest of the app uses.
 */
public final class LogUploader {

    private static final String TAG = "LogUploader";

    /** Preserve the full diagnostic tail; the Worker request cap is 8 MB. */
    private static final long MAX_TAIL_BYTES = 1_500_000; // ~1.5 MB
    private static final MediaType TEXT = MediaType.parse("text/plain; charset=utf-8");

    private LogUploader() {}

    /** A line a feature puts at the top of every uploaded log, as "name: value". It must never carry a secret. */
    public interface HeaderLine {
        /** The line now, or null for none. */
        String line();
    }

    private static final java.util.concurrent.CopyOnWriteArrayList<HeaderLine> HEADER_LINES =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Adds a header line to every upload from this process. Any thread. */
    public static void addHeaderLine(HeaderLine source) {
        if (source != null) HEADER_LINES.addIfAbsent(source);
    }

    /** The header lines now, each kept to one line of at most 200 characters; "" when there are none. */
    static String header() {
        StringBuilder b = new StringBuilder();
        for (HeaderLine h : HEADER_LINES) {
            String l;
            try {
                l = h.line();
            } catch (Exception broken) {
                continue;
            }
            if (l == null) continue;
            l = l.replace('\r', ' ').replace('\n', ' ').trim();
            if (l.isEmpty()) continue;
            b.append(l.length() > 200 ? l.substring(0, 200) : l).append('\n');
        }
        return b.toString();
    }

    /** The log as uploaded: the header lines, then the log, redacted together. */
    static String withHeader(String content) {
        return redact(header() + content);
    }

    /** True when this build has a Worker URL configured (braveheart). */
    public static boolean isUploadConfigured() {
        return BuildConfig.LOG_UPLOAD_URL != null && !BuildConfig.LOG_UPLOAD_URL.isEmpty();
    }

    public static final class Result {
        public final boolean ok;
        public final String code;   // e.g. "7F3K-9QX2" on success
        public final String error;  // non-null on failure, English (logs, IPC)
        /** Stable failure code: unavailable, read_failed, empty, rejected, no_code, network. */
        public final String reason;
        private Result(boolean ok, String code, String error, String reason) {
            this.ok = ok; this.code = code; this.error = error; this.reason = reason;
        }
        static Result success(String code) { return new Result(true, code, null, null); }
        static Result failure(String reason, String error) { return new Result(false, null, error, reason); }
    }

    /**
     * Read → redact → upload, synchronously. Call OFF the main thread.
     *
     * @param logFilePath absolute path of the daemon log (e.g. /data/local/tmp/cam_daemon.log)
     * @param daemonLabel short label for the Worker key/metadata (e.g. "camera")
     * @param appVersion  display version for metadata (may be null)
     */
    public static Result upload(String logFilePath, String daemonLabel, String appVersion) {
        if (!isUploadConfigured()) {
            return Result.failure("unavailable", "Upload not configured in this build");
        }
        String content;
        try {
            content = readTailWithPrevious(logFilePath, MAX_TAIL_BYTES);
        } catch (Exception e) {
            return Result.failure("read_failed", "Could not read log: " + e.getMessage());
        }
        if (content == null || content.trim().isEmpty()) {
            return Result.failure("empty", "Log is empty or missing");
        }
        String settingsJson = null;
        try {
            settingsJson = readSupportSettingsSnapshot();
        } catch (Exception unavailable) {
            // Keep the log upload available if the config snapshot cannot be read.
        }
        content = withSupportSettings(withHeader(content), settingsJson);

        try {
            return doUpload(content, daemonLabel, appVersion);
        } catch (Exception e) {
            Log.w(TAG, "Upload failed: " + e.getMessage());
            return Result.failure("network", e.getMessage() != null ? e.getMessage() : "upload failed");
        }
    }

    /**
     * #1911: before a daemon restart the launcher moves the last run's log to
     * {@code logs/<name>-<stamp>.log} and gzips it there; without gzip, or past 5 MB, it becomes
     * {@code <log>.1}. When the current file is shorter than the budget, the rest comes from the
     * end of those, the newest first for as long as there is room (#2807: the night a car died was
     * two restarts back), older text on top and marked, so a restart doesn't hide what led up to
     * it. One that can't be read is left out.
     */
    static String readTailWithPrevious(String path, long maxBytes) throws Exception {
        String current = readTail(path, maxBytes);
        java.util.ArrayDeque<String> parts = new java.util.ArrayDeque<>();
        if (current != null) parts.addFirst(current);
        long used = bytes(current);
        String below = "current";
        for (File source : previousLogs(path)) {
            long room = maxBytes - used - PREVIOUS_LOG_MARKER_BYTES;
            if (room < MIN_PREVIOUS_LOG_BYTES) break;
            String previous;
            try {
                previous = source.getName().endsWith(".gz")
                        ? readGzipTail(source, room) : readTail(source.getPath(), room);
            } catch (Exception unreadable) {
                continue;
            }
            if (previous == null || previous.isEmpty()) continue;
            previous = previous + (previous.endsWith("\n") ? "" : "\n")
                    + "----- previous log above (" + source.getName() + "); " + below + " log below -----\n";
            parts.addFirst(previous);
            used += bytes(previous);
            below = "next";
        }
        return parts.isEmpty() ? null : String.join("", parts);
    }

    private static long bytes(String s) {
        return s == null ? 0 : s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    /**
     * The previous generations of {@code path}, the newest first: {@code <log>.1}, and the archived
     * {@code logs/<name>-YYYYMMDD-HHMMSS.log[.gz]} next to it. A plain archive wins over its
     * {@code .gz} twin, which may still be mid-compression.
     */
    private static java.util.List<File> previousLogs(String path) {
        File log = new File(path);
        java.util.Map<File, Long> found = new java.util.HashMap<>();
        File rotated = new File(path + ".1");
        if (rotated.isFile() && rotated.length() > 0) found.put(rotated, rotated.lastModified());
        String base = log.getName().endsWith(".log")
                ? log.getName().substring(0, log.getName().length() - 4) : log.getName();
        File dir = log.getAbsoluteFile().getParentFile();
        File[] archived = dir == null ? null : new File(dir, "logs").listFiles();
        if (archived != null) {
            java.util.regex.Pattern name = java.util.regex.Pattern.compile(
                    java.util.regex.Pattern.quote(base) + "-\\d{8}-\\d{6}\\.log(\\.gz)?");
            for (File f : archived) {
                if (!f.isFile() || f.length() == 0 || !name.matcher(f.getName()).matches()) continue;
                if (f.getName().endsWith(".gz")
                        && new File(f.getParentFile(), f.getName().substring(0, f.getName().length() - 3)).isFile()) {
                    continue; // plain twin still there: gzip has not finished
                }
                found.put(f, f.lastModified());
            }
        }
        java.util.List<File> newestFirst = new java.util.ArrayList<>(found.keySet());
        newestFirst.sort((a, b) -> Long.compare(found.get(b), found.get(a)));
        return newestFirst.subList(0, Math.min(newestFirst.size(), MAX_PREVIOUS_LOGS));
    }

    /** Cap on decompressed bytes scanned for a gzipped tail, so a huge archive can't stall an upload. */
    private static final long MAX_GZIP_SCAN_BYTES = 64L * 1024 * 1024;

    /** The last {@code maxBytes} of a gzipped log (UTF-8), partial first line dropped. */
    static String readGzipTail(File gz, long maxBytes) throws Exception {
        int cap = (int) Math.max(1, Math.min(maxBytes, Integer.MAX_VALUE - 8));
        byte[] ring = new byte[cap];
        long total = 0;
        try (java.io.InputStream in = new java.util.zip.GZIPInputStream(
                new java.io.BufferedInputStream(new java.io.FileInputStream(gz)))) {
            byte[] chunk = new byte[64 * 1024];
            int n;
            while ((n = in.read(chunk)) > 0) {
                for (int i = 0; i < n; i++) ring[(int) ((total + i) % cap)] = chunk[i];
                total += n;
                if (total > MAX_GZIP_SCAN_BYTES) break;
            }
        }
        if (total == 0) return null;
        int len = (int) Math.min(total, cap);
        byte[] out = new byte[len];
        long start = total - len;
        for (int i = 0; i < len; i++) out[i] = ring[(int) ((start + i) % cap)];
        String s = new String(out, java.nio.charset.StandardCharsets.UTF_8);
        if (start > 0) {
            int nl = s.indexOf('\n');
            s = nl >= 0 ? s.substring(nl + 1) : "";
        }
        return s;
    }

    private static final long PREVIOUS_LOG_MARKER_BYTES = 128;
    /** Not worth adding less than this of a previous generation. */
    private static final long MIN_PREVIOUS_LOG_BYTES = 16 * 1024;
    /** A daemon that keeps restarting leaves many short ones. */
    static final int MAX_PREVIOUS_LOGS = 30;

    /** Read at most {@code maxBytes} from the END of the file (UTF-8). */
    static String readTail(String path, long maxBytes) throws Exception {
        File f = new File(path);
        if (!f.exists() || f.length() == 0) return null;
        long len = f.length();
        long start = Math.max(0, len - maxBytes);
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(start);
            int toRead = (int) Math.min(maxBytes, len - start);
            byte[] buf = new byte[toRead];
            raf.readFully(buf);
            // If we started mid-file, drop the partial first line.
            String s = new String(buf, java.nio.charset.StandardCharsets.UTF_8);
            if (start > 0) {
                int nl = s.indexOf('\n');
                s = nl >= 0 ? s.substring(nl + 1) : "";
            }
            return s;
        }
    }

    // ---- Redaction ----
    // Strip values that could leak from a log shared on a public channel.
    // Conservative + line-oriented: we replace the VALUE after a known
    // key-ish token, and mask anything shaped like a bot token / bearer.
    private static final Pattern[] REDACTORS = new Pattern[] {
        // Telegram bot token: 8-10 digits : 30+ base64-ish chars. NO leading
        // \b — the token is usually preceded by "bot" in the API URL
        // (https://api.telegram.org/bot123:AAH…), where t→1 is word-to-word so
        // \b never matches. A digit run that long followed by ':' + a 30-char
        // secret is unambiguous enough to mask without an anchor.
        Pattern.compile("\\d{8,10}:[A-Za-z0-9_-]{30,}"),
        // Bearer / Authorization tokens
        Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._-]{12,}"),
        // key=value or "key":"value" / key: value for sensitive key names.
        // No leading \\b: prefixed keys (access_token, wifiPassword, client_secret,
        // geminiApiKey) must stay masked. Bare `device` is handled by the prose rule below.
        Pattern.compile("(?i)(token|secret|password|passwd|apikey|api_key|auth|deviceid|device_id|did|chat_?id)" +
                "(\"?\\s*[:=]\\s*\"?)([A-Za-z0-9._:\\-]{4,})"),
    };

    // "Device: <id>" prose (AuthManager). Skips camelCase keys (SpecialDevice:) and dotted
    // FQN values, but still masks an id that ends a sentence.
    private static final Pattern PROSE_DEVICE_ID_REDACTOR =
            Pattern.compile("(?i)(?<![A-Za-z0-9_.])(device)(\\s*:\\s*)([A-Za-z0-9_\\-]{4,})(?![A-Za-z0-9_]|\\.[A-Za-z0-9_])");

    // Signed thumb / parking-asset tokens in a logged request line: /thumb/x.jpg?t=<jws>.
    // The key name is a bare "t" so the sensitive-key pattern above misses it. Length bound
    // keeps a short, harmless t= param readable. Held in its own field rather than appended
    // to REDACTORS: that array is applied by INDEX, so a future insertion would either make
    // this a silent no-op or pair a "$1" template with a group-less pattern and throw.
    private static final Pattern QUERY_TOKEN_REDACTOR =
            Pattern.compile("([?&]t=)[A-Za-z0-9._~-]{20,}");

    // The notification body includes a user-configured phone label and free-form reason.
    // Preserve its localized title, severity and tag, without parsing translated body text.
    private static final Pattern REMOTE_ACCESS_BODY_REDACTOR = Pattern.compile(
            "(?m)^((?:NotificationBus: \\[[^\\r\\n\\]]+\\]|\\[[^\\r\\n\\]]+\\] \\[[A-Z]+\\] \\[NotificationBus\\])"
                    + " notification [A-Z]+ vehicle\\.security\\.remote_access \\[remote-access-(?:lock|unlock)\\] "
                    + "[^\\r\\n]*? — )[^\\r\\n]*");

    // Redact exported network locations, not the live logs or tunnel configuration.
    private static final Pattern URL_REDACTOR = Pattern.compile(
            // Stop before a JSON-escaped quote as well as a literal quote.
            "(?i)\\b[a-z][a-z0-9+.-]*://(?:(?!\\\\\")[^\\s\"'<>])++");
    private static final Pattern IPV4_REDACTOR = Pattern.compile(
            // Go JSON logs escape '>' in socket arrows; its final hex digit is a word character.
            "(?:(?<![\\w.])|(?<=\\\\u003[eE]))(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?!\\w|\\.[0-9])");
    private static final Pattern IPV6_CANDIDATE = Pattern.compile(
            "(?i)(?<![\\w:])(?:[0-9a-f]{0,4}:){2,8}"
                    + "(?:[0-9]{1,3}(?:\\.[0-9]{1,3}){3}|[0-9a-f]{0,4})"
                    + "(?:%[\\w.~-]+)?(?![\\w:])");
    private static final Pattern HOST_PORT_REDACTOR = Pattern.compile(
            "(?i)(?<![\\w.-])(?:[a-z0-9-]+\\.){1,20}"
                    + "(?!(?:java|kt|kts|go|cpp|c|h|js|ts|xml|json|so|py):)[a-z][a-z0-9-]*"
                    + "(?=:[0-9]{1,5}\\b)");
    private static final Pattern DNS_HOST_REDACTOR = Pattern.compile(
            "(?i)(\\b(?:lookup|unable to resolve host)\\s+[\"']?)([a-z0-9-]+(?:\\.[a-z0-9-]+){1,20})");
    private static final Pattern ZROK_HOST_REDACTOR = Pattern.compile(
            "(?i)(?<![\\w.-])[a-z0-9-]+\\.share\\.zrok\\.io(?![\\w.-])");
    // Cloud MQTT topics contain the account identifier; zrok JSON records can expose
    // the reserved share name even after its URL has been masked.
    private static final Pattern CLOUD_TOPIC_REDACTOR = Pattern.compile(
            "(?i)(?<![\\w/])((?:oversea|dynasty)/res/)[A-Za-z0-9._-]+");
    private static final Pattern TUNNEL_ID_REDACTOR = Pattern.compile(
            "(?i)(\"(?:serviceName|sessionId)\"\\s*:\\s*\")"
                    + "(?:[^\"\\\\\\r\\n]|\\\\.)*(\")");
    // Go's JSON logger includes absolute source paths from the build machine.
    // Keep the rest of the source path and line number, but not the home account name.
    private static final Pattern SOURCE_HOME_REDACTOR = Pattern.compile(
            "(\"file\"\\s*:\\s*\"/(?:Users|home)/)[^/\"\\\\\\r\\n]+(?=/)");
    // OpenZiti also writes the service name under "service" and repeats IDs in msg.
    private static final Pattern ZITI_SERVICE_REDACTOR = Pattern.compile(
            "(?m)^(?=[^\\r\\n]*\"func\"\\s*:\\s*\"github\\.com/openziti/)"
                    + "([^\\r\\n]*?\"service\"\\s*:\\s*\")"
                    + "(?:[^\"\\\\\\r\\n]|\\\\.)*(\")");
    private static final Pattern ZITI_MESSAGE_REDACTOR = Pattern.compile(
            "(\"msg\"\\s*:\\s*\"(?:failure creating (?:Bind|Dial) session to service "
                    + "|failed to (?:to )?refresh session ))[A-Za-z0-9._-]+(?=\")");
    private static final String COORDINATE = "[+-]?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?";
    private static final Pattern GPS_PAIR_REDACTOR = Pattern.compile(
            "(?i)((?:\\bGPS|\\bloaded\\s+GPS\\s+from\\s+[^:\\r\\n]+|\\bGpsMonitor:[^:\\r\\n]*?\\bcached)\\s*:\\s*)"
                    + COORDINATE + "\\s*,\\s*" + COORDINATE);
    private static final Pattern GPS_FIELD_REDACTOR = Pattern.compile(
            "(?i)(\\b(?:lat(?:itude)?|lon(?:gitude)?|lng)\"?\\s*[:=]\\s*\"?)" + COORDINATE);

    // Full vehicle identifiers in collector diagnostics; leave already masked VINs alone.
    private static final Pattern VIN_REDACTOR = Pattern.compile(
            "(?i)(\\bvin\"?\\s*[:=]\\s*\"?)[A-HJ-NPR-Z0-9]{17}(?![A-Za-z0-9])");

    // A 6-group MAC (aa:bb:cc:dd:ee:ff or aa-bb-…); never part of a longer hex run, so hex dumps stay whole.
    private static final Pattern MAC_REDACTOR = Pattern.compile(
            "(?i)(?<![0-9a-f]|[0-9a-f][:-])(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}(?![0-9a-f]|[:-][0-9a-f])");

    /** Replaces MAC-shaped tokens with {@code [REDACTED_MAC]}. */
    public static String redactMacs(String s) {
        return s == null ? null : MAC_REDACTOR.matcher(s).replaceAll("[REDACTED_MAC]");
    }

    /** The upload redaction, for a log line written by code outside this package. */
    public static String redactLine(String s) {
        return redact(s);
    }

    // Validate colon-separated candidates without DNS or confusing timestamps/MACs with IPv6.
    private static String redactIpv6(String text) {
        Matcher matcher = IPV6_CANDIDATE.matcher(text);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String literal = matcher.group();
            String address = literal.split("%", 2)[0];
            boolean compressed = address.contains("::");
            int groups = 0;
            for (String part : address.split(":")) {
                if (!part.isEmpty()) groups += part.contains(".") ? 2 : 1;
            }
            if (compressed ? groups < 8 : groups == 8) {
                matcher.appendReplacement(out, "[REDACTED_IP]");
            }
        }
        matcher.appendTail(out);
        return out.toString();
    }

    static String redact(String s) {
        if (s == null) return null;
        String out = REMOTE_ACCESS_BODY_REDACTOR.matcher(s).replaceAll("$1[REDACTED]");
        out = URL_REDACTOR.matcher(out).replaceAll("[REDACTED_URL]");
        // Telegram token → mask whole match outside already-redacted URLs.
        out = REDACTORS[0].matcher(out).replaceAll("[REDACTED_TOKEN]");
        out = REDACTORS[1].matcher(out).replaceAll("$1[REDACTED]");
        out = redactIpv6(out); // before IPv4, to cover IPv4-mapped IPv6 literals
        out = out.replace("[[REDACTED_IP]]", "[REDACTED_IP]");
        out = redactMacs(out);
        out = IPV4_REDACTOR.matcher(out).replaceAll("[REDACTED_IP]");
        out = HOST_PORT_REDACTOR.matcher(out).replaceAll("[REDACTED_HOST]");
        out = DNS_HOST_REDACTOR.matcher(out).replaceAll("$1[REDACTED_HOST]");
        out = ZROK_HOST_REDACTOR.matcher(out).replaceAll("[REDACTED_HOST]");
        out = CLOUD_TOPIC_REDACTOR.matcher(out).replaceAll("$1[REDACTED]");
        out = TUNNEL_ID_REDACTOR.matcher(out).replaceAll("$1[REDACTED]$2");
        out = SOURCE_HOME_REDACTOR.matcher(out).replaceAll("$1[REDACTED]");
        out = ZITI_SERVICE_REDACTOR.matcher(out).replaceAll("$1[REDACTED]$2");
        out = ZITI_MESSAGE_REDACTOR.matcher(out).replaceAll("$1[REDACTED]");
        // key=value → keep the key, mask the value.
        Matcher m = REDACTORS[2].matcher(out);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + m.group(2) + "[REDACTED]"));
        }
        m.appendTail(sb);
        out = sb.toString();
        out = PROSE_DEVICE_ID_REDACTOR.matcher(out).replaceAll("$1$2[REDACTED]");
        // Query-param thumb tokens → keep the key, mask the value.
        out = QUERY_TOKEN_REDACTOR.matcher(out).replaceAll("$1[REDACTED]");
        out = GPS_PAIR_REDACTOR.matcher(out).replaceAll("$1[REDACTED_COORDINATE]");
        out = GPS_FIELD_REDACTOR.matcher(out).replaceAll("$1[REDACTED_COORDINATE]");
        return VIN_REDACTOR.matcher(out).replaceAll("$1[REDACTED]");
    }

    /**
     * Read a bounded local tail and apply the same secret redaction used by
     * support uploads. This performs no upload and opens no network client.
     */
    public static String readRedactedTail(
            String path, long requestedMaxBytes) throws Exception {
        long maxBytes = Math.max(
                1L, Math.min(requestedMaxBytes, MAX_TAIL_BYTES));
        return redact(readTail(path, maxBytes));
    }

    /**
     * Redacted log-only export for local downloads. Settings are deliberately
     * excluded because these files are commonly attached to public issue reports.
     */
    public static String readRedactedForSupport(String logFilePath) throws Exception {
        String content = readTailWithPrevious(logFilePath, MAX_TAIL_BYTES);
        if (content == null || content.trim().isEmpty()) return null;
        return withHeader(content);
    }

    /** The allowlisted, non-restorable settings snapshot used only by the support uploader. */
    private static String readSupportSettingsSnapshot() throws Exception {
        String model = android.os.Build.MODEL;
        return com.overdrive.app.config.ConfigBackupService.buildSupportSettingsSnapshot(
                BuildConfig.VERSION_NAME,
                model == null || model.isEmpty() ? "unknown" : model,
                System.currentTimeMillis()).toString(2);
    }

    /**
     * Frame an already-redacted log with the already-allowlisted settings JSON.
     * Do not run the log redactor over the JSON: it can turn valid booleans into
     * strings and corrupt the snapshot. The snapshot is safe by construction.
     */
    static String withSupportSettings(String content, String settingsJson) {
        if (content == null) return null;
        if (settingsJson == null || settingsJson.trim().isEmpty()) return content;
        return "----- redacted support settings (not a restorable backup) -----\n"
                + settingsJson + "\n\n----- redacted support log -----\n" + content;
    }

    private static Result doUpload(String content, String daemonLabel, String appVersion)
            throws Exception {
        String url = BuildConfig.LOG_UPLOAD_URL;
        if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        url = url + "/upload";

        // Proxy-aware, mirroring AppUpdater.downloadApkOkHttp: try the shared
        // sing-box/Tailscale proxy first (the head unit's egress often REQUIRES
        // it on CN firmware / captive SIMs), then — if that attempt fails —
        // invalidate the 60s proxy probe cache (the proxy may have died
        // mid-flight) and retry once DIRECT. The Worker is a public CF endpoint
        // reachable both ways, so a direct retry is a legitimate fallback.
        java.net.Proxy proxy = com.overdrive.app.mqtt.ProxyHelper.getHttpProxy();
        boolean usedProxy = proxy != null && proxy.type() != java.net.Proxy.Type.DIRECT;
        try {
            return postOnce(url, content, daemonLabel, appVersion, proxy);
        } catch (Exception primary) {
            if (!usedProxy) throw primary;
            Log.w(TAG, "Upload via proxy failed (" + primary.getMessage() + "); retrying direct");
            com.overdrive.app.mqtt.ProxyHelper.invalidateCache();
            try {
                return postOnce(url, content, daemonLabel, appVersion, java.net.Proxy.NO_PROXY);
            } catch (Exception retry) {
                // Surface the proxy-attempt error (what the user is likelier to
                // recognize) with the direct-retry detail appended.
                throw new java.io.IOException(
                        primary.getMessage() + " (direct retry: " + retry.getMessage() + ")");
            }
        }
    }

    /** Single POST attempt with an explicit proxy (or NO_PROXY). */
    private static Result postOnce(String url, String content, String daemonLabel,
                                   String appVersion, java.net.Proxy proxy) throws Exception {
        // callTimeout bounds the WHOLE attempt (connect+write+read) so the
        // daemon always replies within the IPC client's read window. Two
        // attempts max (proxy → direct retry) → ≤ 2×callTimeout must stay under
        // the IPC read timeout (UPLOAD_IPC_TIMEOUT_MS, 30s). 12s × 2 = 24s < 30s.
        // The per-phase timeouts are kept as inner bounds.
        OkHttpClient.Builder b = new OkHttpClient.Builder()
                .callTimeout(12, TimeUnit.SECONDS)
                .connectTimeout(8, TimeUnit.SECONDS)
                .writeTimeout(12, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .followRedirects(true);
        if (proxy != null && proxy.type() != java.net.Proxy.Type.DIRECT) {
            b.proxy(proxy);
        }
        OkHttpClient client = b.build();

        Request.Builder rb = new Request.Builder()
                .url(url)
                .post(RequestBody.create(content, TEXT))
                .header("X-Overdrive-Daemon", daemonLabel != null ? daemonLabel : "unknown");
        if (appVersion != null && !appVersion.isEmpty()) {
            rb.header("X-Overdrive-Version", appVersion);
        }

        try (Response resp = client.newCall(rb.build()).execute()) {
            String body = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                String err = "HTTP " + resp.code();
                try {
                    String je = new JSONObject(body).optString("error", "");
                    if (!je.isEmpty()) err = je;
                } catch (Exception ignored) {}
                // Non-2xx is a definitive server verdict, not a transport
                // failure — don't trigger the direct-retry for it.
                return Result.failure("rejected", err);
            }
            String code = new JSONObject(body).optString("code", "");
            if (code.isEmpty()) return Result.failure("no_code", "No code returned");
            return Result.success(code);
        }
    }
}
