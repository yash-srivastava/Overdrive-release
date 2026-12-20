package com.overdrive.app.mcp;

import com.overdrive.app.auth.AuthManager;
import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.util.ScratchRoot;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Agent access, daemon side: the kill switch, "Allow vehicle control", and the agent tokens, in one owner-only
 * (0600) file under the scratch root, never in the unified config or a backup.
 *
 * <p>A token is {@code odm_} and 43 base64url characters (32 random bytes). Only its SHA-256 is kept. It works
 * while the switch is on, its entry exists, it hasn't expired, and it was made with the current device secret.
 * A row that can never work again (expired, or made with another secret) is deleted as soon as it is seen, and
 * expiry is judged against the latest time the store has seen too, so neither a clock set back nor an older secret
 * coming back (a restored backup) revives a token.
 *
 * <p>A change that couldn't be written (a sign-out, a token made read-only, a switch turned off) still holds in memory
 * and is written again on every later check until it lands; the file is never read over it. Sign-outs and read-only
 * changes are also kept in a sidecar until then, so a restart doesn't undo them. Giving access (a switch turned on,
 * vehicle control for a token) holds only once written. A file that can't be read or parsed means "off, no tokens"
 * (fail closed) until it reads again or the next change replaces it.
 */
public final class McpStore {

    public static final int MAX_TOKENS = 10;
    /** Every agent token starts with this. */
    public static final String TOKEN_PREFIX = "odm_";
    static final int MAX_LABEL = 40;
    /** lastUsed (and the latest time seen) is kept in memory on every use and written at most this often. */
    static final long LAST_USED_PERSIST_SEC = 10 * 60;

    private static final int TOKEN_BYTES = 32;
    private static final int TOKEN_LENGTH = TOKEN_PREFIX.length() + 43;
    private static final int ID_BYTES = 6;
    private static final int MAX_FILE_BYTES = 64 * 1024;
    private static final int MAX_ROWS = 64;
    private static final int MAX_LINK = 16;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    /** Tokens deleted for good but not yet written out, kept at most. */
    private static final int MAX_TOMBSTONES = 64;
    /** A temp file left this long by a write that never finished is removed. */
    private static final long STALE_TMP_MS = 60_000L;
    /** This process in temp-file names: two daemons may write the file, never through the same temp file. */
    private static final String TMP_OWNER = processTag();

    /** Makes a file owner-only; replaced in tests (the Android call isn't available there). */
    interface Chmod {
        void ownerOnly(String path) throws Exception;
    }

    /** Flushes a directory entry after a rename (a car loses power without warning); replaced in tests. */
    interface DirSync {
        void sync(String dir);
    }

    /** The current device-secret tag, or null while there is none. */
    interface KeyTags {
        String current();
    }

    interface LogSink {
        void line(String message);
    }

    static volatile String file = ScratchRoot.path(".overdrive_mcp.json");
    static volatile Chmod chmod = path -> android.system.Os.chmod(path, 0600);
    static volatile DirSync dirSync = McpStore::fsyncDir;
    static volatile KeyTags keyTags = AuthManager::deviceSecretTag;
    /** Wall clock in seconds, for a new token's created time. */
    static volatile LongSupplier clock = () -> System.currentTimeMillis() / 1000L;
    static volatile LogSink logSink = message -> CameraDaemon.log("MCP: " + message);
    /** How often the readers look at the file for an outside change (and retry an unsaved change). */
    static volatile long recheckNanos = 1_000_000_000L;

    /** One token's listing; never the token. */
    public static final class TokenInfo {
        public final String id;
        public final String label;
        public final McpScope scope;
        public final long createdSec;
        /** 0 = never. */
        public final long expiresSec;
        /** 0 = never used. */
        public final long lastUsedSec;
        /** The link of the last use ({@code McpCallContext.LINK_*}), or null. */
        public final String lastUsedLink;

        TokenInfo(String id, String label, McpScope scope, long createdSec, long expiresSec, long lastUsedSec,
                  String lastUsedLink) {
            this.id = id;
            this.label = label;
            this.scope = scope;
            this.createdSec = createdSec;
            this.expiresSec = expiresSec;
            this.lastUsedSec = lastUsedSec;
            this.lastUsedLink = lastUsedLink;
        }

        /** {@code {id, label, scope, createdSec, expiresSec, lastUsedSec, lastUsedLink}}; times in epoch seconds. */
        public JSONObject toJson() {
            try {
                return new JSONObject()
                        .put("id", id)
                        .put("label", label)
                        .put("scope", scope.wire)
                        .put("createdSec", createdSec)
                        .put("expiresSec", expiresSec)
                        .put("lastUsedSec", lastUsedSec)
                        .put("lastUsedLink", lastUsedLink == null ? JSONObject.NULL : lastUsedLink);
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    /** A new token: {@link #token} is shown once and never stored. */
    public static final class Created {
        public final String token;
        public final TokenInfo info;

        Created(String token, TokenInfo info) {
            this.token = token;
            this.info = info;
        }

        @Override
        public String toString() {
            return "Created{" + info.id + "}";
        }
    }

    /** What {@link #setScope} did. */
    public static final class ScopeChange {
        public enum Outcome {
            /** Changed and saved (or already so). */
            OK,
            /**
             * Made read-only, and that holds at once, but it isn't written yet: it is written again on every check
             * and kept in the sidecar meanwhile (a restart keeps it if that could be written). Only a lowering waits.
             */
            PENDING,
            /** Vehicle control couldn't be written, so it wasn't given: the token is still read-only. */
            NOT_SAVED,
            /** Not a live token: unknown, expired, another secret's, or signed out. Nothing changed. */
            NOT_FOUND,
            /** The file can't be read (or there is no device secret yet). Nothing changed. */
            UNAVAILABLE
        }

        public final Outcome outcome;
        /** The token's listing with its scope now; null for NOT_FOUND and UNAVAILABLE. */
        public final TokenInfo info;

        ScopeChange(Outcome outcome, TokenInfo info) {
            this.outcome = outcome;
            this.info = info;
        }
    }

    private static final class Entry {
        final String id;
        final byte[] hash;
        final String label;
        /** Changed in place by setScope and by a kept lowering (guarded by McpStore.class). */
        McpScope scope;
        final long createdSec;
        final long expiresSec;
        final String keyTag;
        long lastUsedSec;
        String lastUsedLink;

        Entry(String id, byte[] hash, String label, McpScope scope, long createdSec, long expiresSec,
              String keyTag, long lastUsedSec, String lastUsedLink) {
            this.id = id;
            this.hash = hash;
            this.label = label;
            this.scope = scope;
            this.createdSec = createdSec;
            this.expiresSec = expiresSec;
            this.keyTag = keyTag;
            this.lastUsedSec = lastUsedSec;
            this.lastUsedLink = lastUsedLink;
        }

        /** Can never work again at {@code atSec}: expired, or made with another secret ({@code tag} null: unknown). */
        boolean deadAt(long atSec, String tag) {
            return (expiresSec != 0L && atSec >= expiresSec) || (tag != null && !keyTag.equals(tag));
        }

        TokenInfo info() {
            return new TokenInfo(id, label, scope, createdSec, expiresSec, lastUsedSec, lastUsedLink);
        }
    }

    /** What the per-request checks read without the lock. */
    private static final class View {
        final boolean enabled;
        final boolean control;
        final long checkedAtNanos;

        View(boolean enabled, boolean control, long checkedAtNanos) {
            this.enabled = enabled;
            this.control = control;
            this.checkedAtNanos = checkedAtNanos;
        }
    }

    private static final class Parsed {
        final boolean enabled;
        final boolean control;
        final long seenSec;
        final Map<String, Entry> tokens;

        Parsed(boolean enabled, boolean control, long seenSec, Map<String, Entry> tokens) {
            this.enabled = enabled;
            this.control = control;
            this.seenSec = seenSec;
            this.tokens = tokens;
        }
    }

    // Guarded by McpStore.class.
    private static final Map<String, Entry> tokens = new LinkedHashMap<>();
    private static boolean enabled;
    private static boolean controlAllowed;
    /** The latest wall-clock second seen while a row expires; expiry is judged against it too. */
    private static long seenSec;
    /** {@link #seenSec} as last written. */
    private static long seenWrittenSec;
    /** Memory holds a change the file doesn't (a write failed): written again on every check, never read over. */
    private static boolean unsaved;
    /**
     * Ids deleted for good (signed out, expired, another secret's) that the file may still hold: dropped from every
     * read until a write without them lands. Kept in a sidecar file too, so a restart or another daemon keeps them.
     */
    private static final java.util.LinkedHashSet<String> tombstones = new java.util.LinkedHashSet<>();
    /**
     * Ids made read-only that the file may still hold with vehicle control: every read lowers them, until a write
     * lands. Kept in the sidecar with the tombstones, so a restart doesn't undo them. Only a lowering ever waits
     * (vehicle control is given only by a write that landed), so nothing kept here can raise a token.
     */
    private static final java.util.LinkedHashSet<String> pendingReadOnly = new java.util.LinkedHashSet<>();
    /** The sidecar lacks some of {@link #tombstones} or {@link #pendingReadOnly}. */
    private static boolean tombstonesDirty;
    // The sidecar as this process last merged or wrote it (only that one may be deleted).
    private static boolean sideExists;
    private static long sideMtime;
    private static long sideLength;
    private static boolean sideChecked;
    // A sidecar that couldn't be parsed: not read again until it changes, never counted as merged.
    private static long sideBadMtime = -1L;
    private static long sideBadLength = -1L;
    /** Old temp files were looked for (once per process, at its first write). */
    private static boolean tempsSwept;
    /** The file exists but couldn't be read: retried on every check. */
    private static boolean readFailed;
    private static boolean checkedOnce;
    private static long checkedAtNanos;
    private static boolean stampExists;
    private static long stampMtime;
    private static long stampLength;
    /** The caller's clock when a use last triggered a write. */
    private static long lastUsedWrittenSec;
    private static String reportedProblem;

    private static volatile View view;

    private McpStore() {}

    // ---- switches ----------------------------------------------------------------------------------------------

    /** The kill switch; off until the owner turns it on. */
    public static boolean isEnabled() {
        View v = view;
        if (v != null && System.nanoTime() - v.checkedAtNanos < recheckNanos) return v.enabled;
        String tag = currentTag();
        long now = clock.getAsLong();
        synchronized (McpStore.class) {
            refreshLocked(false, tag, now);
            return enabled;
        }
    }

    /** "Allow vehicle control"; off until the owner turns it on. The kill switch is checked separately. */
    public static boolean isControlAllowed() {
        View v = view;
        if (v != null && System.nanoTime() - v.checkedAtNanos < recheckNanos) return v.control;
        String tag = currentTag();
        long now = clock.getAsLong();
        synchronized (McpStore.class) {
            refreshLocked(false, tag, now);
            return controlAllowed;
        }
    }

    /**
     * False when it couldn't be saved. Turning on then stays off; turning off holds at once and is written again
     * on every later check until it lands.
     */
    public static boolean setEnabled(boolean on) {
        return setSwitch(true, on);
    }

    /** As {@link #setEnabled}, for "Allow vehicle control". */
    public static boolean setControlAllowed(boolean on) {
        return setSwitch(false, on);
    }

    private static boolean setSwitch(boolean master, boolean on) {
        String tag = currentTag();
        long now = clock.getAsLong();
        synchronized (McpStore.class) {
            refreshLocked(true, tag, now);
            boolean cur = master ? enabled : controlAllowed;
            // Unchanged needs no write, unless memory is ahead of the file: then this is the retry.
            if (cur == on && !unsaved && !readFailed) return true;
            setLocked(master, on);
            boolean saved;
            if (on) {
                saved = persistLocked();
                if (!saved) setLocked(master, cur);
            } else {
                saved = saveLocked();
            }
            publishLocked();
            log((master ? "Agent access " : "Agent vehicle control ") + (on ? "on" : "off")
                    + (saved ? "" : " not saved"));
            return saved;
        }
    }

    private static void setLocked(boolean master, boolean on) {
        if (master) {
            enabled = on;
        } else {
            controlAllowed = on;
        }
    }

    // ---- tokens ------------------------------------------------------------------------------------------------

    /**
     * A new token for {@code scope}, expiring at {@code expiresSec} (epoch seconds; 0 = never). Null when
     * {@link #MAX_TOKENS} live tokens exist, there is no device secret yet, {@code expiresSec} is not after the
     * latest time seen ({@link #latestSeenSec}), or it couldn't be saved.
     */
    public static Created create(String label, McpScope scope, long expiresSec) {
        if (scope == null || expiresSec < 0L) return null;
        String tag = currentTag();
        if (tag == null) return null;
        long now = clock.getAsLong();
        String token = newToken();
        byte[] hash = sha256(token);
        if (hash == null) return null;
        synchronized (McpStore.class) {
            refreshLocked(true, tag, now);
            if (expiresSec != 0L && expiresSec <= Math.max(now, seenSec)) return null;
            // The refresh deleted every row that can't work again: what is left is live.
            if (tokens.size() >= MAX_TOKENS) return null;
            String id = newId();
            while (tokens.containsKey(id) || tombstones.contains(id)) id = newId();
            Entry e = new Entry(id, hash, cleanLabel(label), scope, now, expiresSec, tag, 0L, null);
            tokens.put(id, e);
            if (!persistLocked()) {
                tokens.remove(id);
                return null;
            }
            log("Created an agent token (" + scope.wire + ")");
            return new Created(token, e.info());
        }
    }

    /**
     * The token's listing when {@code bearer} (the token, with or without "Bearer ") is live and the switch is on;
     * otherwise null. Records the use ({@code link}: {@code McpCallContext.LINK_*}). Never logs the token.
     */
    public static TokenInfo authenticate(String bearer, String link, long nowSec) {
        String token = bareToken(bearer);
        if (token == null) return null;
        byte[] hash = sha256(token);
        String tag = currentTag();
        if (hash == null || tag == null) return null;
        synchronized (McpStore.class) {
            refreshLocked(false, tag, nowSec);
            if (!enabled) return null;
            // Rows that can never work again go first, this one included.
            boolean write = sweepLocked(nowSec, tag);
            Entry match = null;
            for (Entry e : tokens.values()) {
                // Every entry is compared, in constant time, whatever matched before.
                if (MessageDigest.isEqual(e.hash, hash)) match = e;
            }
            if (match != null) {
                match.lastUsedSec = nowSec;
                match.lastUsedLink = cleanLink(link);
                // abs: a clock set back writes once more, then waits again.
                if (Math.abs(nowSec - lastUsedWrittenSec) >= LAST_USED_PERSIST_SEC) {
                    lastUsedWrittenSec = nowSec;
                    write = true;
                }
            }
            if (write) saveLocked();
            return match == null ? null : match.info();
        }
    }

    /**
     * Signs one token out. False when it isn't listed (and no earlier sign-out waits to be written), when it couldn't
     * be saved (it stays out in memory and is written again on every later check), or when the file can't be read
     * ({@link #isUnreadable}: the id is dropped from every read until a write lands). Retrying an unsaved sign-out
     * (the token already gone) is true once the write lands.
     */
    public static boolean revoke(String id) {
        String tag = currentTag();
        long now = clock.getAsLong();
        synchronized (McpStore.class) {
            boolean pending = unsaved;
            refreshLocked(true, tag, now);
            if (readFailed) {
                // The file may hold it: it is dropped from every read (a restart too) until a write lands.
                if (validId(id)) {
                    tokens.remove(id);
                    tombstoneLocked(id);
                    writeTombstonesLocked();
                }
                log("A sign-out waits: agent settings can't be read");
                return false;
            }
            boolean removed = validId(id) && tokens.remove(id) != null;
            if (removed) tombstoneLocked(id);
            if (!removed && !pending) return false;
            // (the refresh already retried a pending write; written again only if that failed too)
            boolean saved = (removed || unsaved) ? saveLocked() : true;
            log((removed ? "Revoked an agent token" : "Saved an earlier sign-out") + (saved ? "" : " (not saved)"));
            return saved;
        }
    }

    /**
     * Signs every token out: how many were live, or -1 when it couldn't be saved (they stay out in memory and are
     * written again on every later check).
     */
    public static int revokeAll() {
        String tag = currentTag();
        long now = clock.getAsLong();
        synchronized (McpStore.class) {
            boolean pending = unsaved;
            refreshLocked(true, tag, now);
            // With a known secret the refresh left only live rows.
            int live = tag == null ? 0 : tokens.size();
            // Over an unreadable file the empty list is written too, so none can come back when it reads again.
            boolean mustWrite = !tokens.isEmpty() || readFailed || unsaved;
            if (!mustWrite && !pending) return 0;
            for (String id : tokens.keySet()) tombstoneLocked(id);
            tokens.clear();
            boolean saved = !mustWrite || saveLocked();
            log("Revoked " + live + " agent token(s)" + (saved ? "" : " (not saved)"));
            return saved ? live : -1;
        }
    }

    /**
     * Sets a live token's scope in place: its id, hash, label, created and expiry times, secret tag and last use stay.
     * {@code nowSec} judges expiry, as for {@link #list}. As for the switches: vehicle control is given only once it
     * is written (NOT_SAVED: still read-only); read-only holds at once, and when it can't be written yet (PENDING)
     * it is kept in the sidecar and written again on every check until it lands.
     */
    public static ScopeChange setScope(String id, McpScope scope, long nowSec) {
        if (scope == null) throw new IllegalArgumentException("scope required");
        String tag = currentTag();
        if (tag == null) return new ScopeChange(ScopeChange.Outcome.UNAVAILABLE, null);
        synchronized (McpStore.class) {
            refreshLocked(true, tag, nowSec);
            if (readFailed) return new ScopeChange(ScopeChange.Outcome.UNAVAILABLE, null);
            // The refresh deleted every row that can't work again (expired, another secret's, signed out).
            Entry e = validId(id) ? tokens.get(id) : null;
            if (e == null) return new ScopeChange(ScopeChange.Outcome.NOT_FOUND, null);
            if (e.scope == scope) {
                // Already so, and on disk unless its lowering waits (which the refresh just tried to write).
                return new ScopeChange(pendingReadOnly.contains(id) ? ScopeChange.Outcome.PENDING
                        : ScopeChange.Outcome.OK, e.info());
            }
            if (scope != McpScope.READ) {
                // Raised: only once written, like a switch turned on. The sidecar isn't touched, so a failure
                // leaves any earlier lowering of it kept there.
                boolean waited = pendingReadOnly.remove(id);
                McpScope before = e.scope;
                e.scope = scope;
                if (persistLocked()) {
                    log("Agent token access set to " + scope.wire);
                    return new ScopeChange(ScopeChange.Outcome.OK, e.info());
                }
                e.scope = before;
                if (waited) pendingReadOnly.add(id);
                log("Agent token access not set to " + scope.wire + " (not saved)");
                return new ScopeChange(ScopeChange.Outcome.NOT_SAVED, e.info());
            }
            // Lowered: holds at once, like a switch turned off.
            e.scope = McpScope.READ;
            pendingReadOnly.add(id);
            tombstonesDirty = true;
            boolean saved = saveLocked();
            log("Agent token access set to " + McpScope.READ.wire + (saved ? "" : " (not saved)"));
            return new ScopeChange(saved ? ScopeChange.Outcome.OK : ScopeChange.Outcome.PENDING, e.info());
        }
    }

    /** Live tokens, oldest first. Never contains a token. */
    public static List<TokenInfo> list(long nowSec) {
        String tag = currentTag();
        if (tag == null) return Collections.emptyList();
        synchronized (McpStore.class) {
            refreshLocked(false, tag, nowSec);
            if (sweepLocked(nowSec, tag)) saveLocked();
            List<TokenInfo> out = new ArrayList<>();
            for (Entry e : tokens.values()) out.add(e.info());
            return Collections.unmodifiableList(out);
        }
    }

    /**
     * The device secret is now the one tagged {@code currentTag} (a new access code, a restored backup): rows made
     * with any other secret are deleted now, so that secret coming back later can't revive them. Daemon side. This
     * also runs in daemons that don't serve agents: only the secret decides (no clock), the file is read fresh and
     * written only when something was deleted, and a failed write is not retried from here (the serving daemon
     * deletes such rows whenever it sees them).
     */
    public static void purgeStaleKeyTags(String currentTag) {
        if (currentTag == null || currentTag.isEmpty()) return;
        synchronized (McpStore.class) {
            if (unsaved && checkedOnce) {
                // This process's own changes wait to be written: the cut joins them, and they are tried again now.
                cutOtherSecretsLocked(currentTag);
                saveLocked();
            } else {
                // What is on disk now, whoever wrote it; written back only with a cut, and a failed write leaves
                // nothing pending that could later replay this copy over a newer file.
                forgetLocked();
                readTombstonesLocked();
                boolean write = reloadLocked(true);
                if (cutOtherSecretsLocked(currentTag)) write = true;
                // A failed write keeps the cut rows tombstoned: every later read drops them, every check writes again.
                if (write && !readFailed) {
                    writeTombstonesLocked();
                    persistLocked();
                }
            }
            checkedAtNanos = System.nanoTime();
            checkedOnce = true;
            publishLocked();
        }
    }

    /** True while a change holds in memory that the file doesn't have yet (its write failed, or it can't be read). */
    public static boolean hasUnsavedChanges() {
        synchronized (McpStore.class) {
            return unsaved || !tombstones.isEmpty() || !pendingReadOnly.isEmpty();
        }
    }

    /** True while the file exists but can't be read: everything reads as off, and a sign-out can't be confirmed. */
    public static boolean isUnreadable() {
        synchronized (McpStore.class) {
            return readFailed;
        }
    }

    /** The latest wall-clock second the store has seen while a token expires; 0 when none. */
    public static long latestSeenSec() {
        synchronized (McpStore.class) {
            return seenSec;
        }
    }

    // ---- token format ------------------------------------------------------------------------------------------

    /** Whether {@code s} is shaped like an agent token (prefix, length, base64url). Says nothing about validity. */
    public static boolean looksLikeToken(String s) {
        if (s == null || s.length() != TOKEN_LENGTH || !s.startsWith(TOKEN_PREFIX)) return false;
        for (int i = TOKEN_PREFIX.length(); i < s.length(); i++) {
            if (!base64Url(s.charAt(i))) return false;
        }
        return true;
    }

    static String bareToken(String bearer) {
        if (bearer == null) return null;
        String t = bearer.trim();
        if (t.regionMatches(true, 0, "Bearer ", 0, 7)) t = t.substring(7).trim();
        return looksLikeToken(t) ? t : null;
    }

    static boolean base64Url(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
    }

    static boolean validId(String id) {
        return isHex(id, ID_BYTES * 2);
    }

    private static String newToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String newId() {
        byte[] bytes = new byte[ID_BYTES];
        RANDOM.nextBytes(bytes);
        return hex(bytes);
    }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            out[2 * i] = HEX[(bytes[i] >> 4) & 0xf];
            out[2 * i + 1] = HEX[bytes[i] & 0xf];
        }
        return new String(out);
    }

    private static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    private static boolean isHex(String s, int length) {
        if (s == null || s.length() != length) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    /** Printable text of up to {@link #MAX_LABEL} UTF-16 units: no control, line-separator or bidi characters. */
    static String cleanLabel(String label) {
        if (label == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < label.length(); ) {
            int cp = label.codePointAt(i);
            i += Character.charCount(cp);
            if (!printable(cp)) continue;
            if (sb.length() + Character.charCount(cp) > MAX_LABEL) break;
            sb.appendCodePoint(cp);
        }
        return sb.toString().trim();
    }

    static boolean printable(int cp) {
        if (cp < 0x20 || (cp >= 0x7f && cp < 0xa0)) return false;
        if (cp == 0x2028 || cp == 0x2029 || cp == 0x200e || cp == 0x200f || cp == 0x061c) return false;
        if ((cp >= 0x202a && cp <= 0x202e) || (cp >= 0x2066 && cp <= 0x2069)) return false;
        return Character.getType(cp) != Character.SURROGATE;
    }

    /** {@code [a-z0-9_-]{1,16}}, lower-cased, or null. */
    static String cleanLink(String link) {
        if (link == null) return null;
        String l = link.trim().toLowerCase(Locale.ROOT);
        if (l.isEmpty() || l.length() > MAX_LINK) return null;
        for (int i = 0; i < l.length(); i++) {
            char c = l.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-')) return null;
        }
        return l;
    }

    // Called before taking the lock: AuthManager may call purgeStaleKeyTags while holding its own.
    private static String currentTag() {
        try {
            String tag = keyTags.current();
            return tag == null || tag.isEmpty() ? null : tag;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---- file --------------------------------------------------------------------------------------------------

    /**
     * Looks at the file (at most every {@link #recheckNanos} unless forced) and deletes the rows that can never
     * work again at {@code nowSec} for {@code tag} (null: the secret is unknown). While a change is unsaved, the
     * file is written again instead of read.
     */
    private static void refreshLocked(boolean force, String tag, long nowSec) {
        long now = System.nanoTime();
        if (!force && checkedOnce && now - checkedAtNanos < recheckNanos) return;
        readTombstonesLocked();
        // Memory ahead of the file is written again, never read over; else the file is read.
        boolean write = (unsaved && checkedOnce) || reloadLocked(false);
        if (tokens.keySet().removeAll(tombstones)) write = true;
        if (lowerPendingLocked(tokens)) write = true;
        if (sweepLocked(nowSec, tag)) write = true;
        // A sign-out or lowering kept over an unreadable file is written once the file reads again.
        if ((!tombstones.isEmpty() || !pendingReadOnly.isEmpty()) && !readFailed) write = true;
        if (write) saveLocked();
        checkedAtNanos = now;
        checkedOnce = true;
        publishLocked();
    }

    /**
     * Reads the file when it changed ({@code force}: always). A missing file means the defaults (off, no tokens);
     * an unreadable one is retried on every check; an unparsable one is not re-read until it changes. True when a
     * kept sign-out or lowering was applied to what was read, so the file must be written.
     */
    private static boolean reloadLocked(boolean force) {
        File f = new File(file);
        boolean exists = f.exists();
        long mtime = exists ? f.lastModified() : 0L;
        long length = exists ? f.length() : 0L;
        if (!force && checkedOnce && !readFailed && exists == stampExists && mtime == stampMtime
                && length == stampLength) {
            return false;
        }
        if (!exists) {
            clearLocked();
            readFailed = false;
            reportedProblem = null;
            stamp(false, 0L, 0L);
            return false;
        }
        String text = readFile(f);
        if (text == null) {
            clearLocked();
            readFailed = true;
            problem("Agent settings can't be read; agent access is off");
            return false;
        }
        Parsed p = parse(text);
        boolean dropped = false;
        if (p == null) {
            clearLocked();
            problem("Agent settings are damaged; agent access is off until they are changed");
        } else {
            for (Entry e : p.tokens.values()) {
                Entry known = tokens.get(e.id);
                if (known != null && known.lastUsedSec > e.lastUsedSec) {
                    e.lastUsedSec = known.lastUsedSec;
                    e.lastUsedLink = known.lastUsedLink;
                }
            }
            dropped = p.tokens.keySet().removeAll(tombstones);
            if (lowerPendingLocked(p.tokens)) dropped = true;
            tokens.clear();
            tokens.putAll(p.tokens);
            enabled = p.enabled;
            controlAllowed = p.control;
            seenSec = Math.max(seenSec, p.seenSec);
            seenWrittenSec = p.seenSec;
            reportedProblem = null;
        }
        readFailed = false;
        stamp(true, mtime, length);
        return dropped;
    }

    /** Deletes (and tombstones) the rows made with another secret than {@code tag}; true when any was. */
    private static boolean cutOtherSecretsLocked(String tag) {
        boolean dropped = false;
        Iterator<Entry> it = tokens.values().iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (!e.keyTag.equals(tag)) {
                it.remove();
                tombstoneLocked(e.id);
                dropped = true;
            }
        }
        return dropped;
    }

    /** Memory is nothing, so the next read takes the file as it is (no merge with this copy). */
    private static void forgetLocked() {
        clearLocked();
        seenSec = 0L;
        seenWrittenSec = 0L;
    }

    private static void tombstoneLocked(String id) {
        pendingReadOnly.remove(id);
        tombstones.remove(id);
        tombstones.add(id);
        Iterator<String> it = tombstones.iterator();
        while (tombstones.size() > MAX_TOMBSTONES && it.hasNext()) {
            it.next();
            it.remove();
        }
        tombstonesDirty = true;
    }

    /**
     * Makes the rows in {@code rows} that a kept lowering names read-only; true when any changed. A lowering stays
     * until a write lands or its token is signed out, also while its row isn't there (an unreadable file reads as
     * none).
     */
    private static boolean lowerPendingLocked(Map<String, Entry> rows) {
        boolean lowered = false;
        for (String id : pendingReadOnly) {
            Entry e = rows.get(id);
            if (e != null && e.scope != McpScope.READ) {
                e.scope = McpScope.READ;
                lowered = true;
            }
        }
        return lowered;
    }

    private static File sidecar() {
        return new File(file + ".revoked");
    }

    // Takes in the sidecar's ids when it changed (another daemon's cut, or this one's before a restart). Its stamp
    // is kept only once its ids are merged, so a sidecar this process hasn't read is never deleted.
    private static void readTombstonesLocked() {
        File side = sidecar();
        boolean exists = side.exists();
        long mtime = exists ? side.lastModified() : 0L;
        long length = exists ? side.length() : 0L;
        if (sideChecked && exists == sideExists && mtime == sideMtime && length == sideLength) return;
        if (!exists) {
            markSideLocked(false, 0L, 0L);
            return;
        }
        if (mtime == sideBadMtime && length == sideBadLength) return;
        // (a read error is tried again next time)
        String text = readFile(side);
        if (text == null) return;
        JSONArray ids;
        JSONArray readOnly;
        try {
            JSONObject root = new JSONObject(text);
            ids = root.optJSONArray("ids");
            readOnly = root.optJSONArray("readOnly");
        } catch (Throwable damaged) {
            // Adds nothing, and stays until the next sidecar write replaces it.
            sideBadMtime = mtime;
            sideBadLength = length;
            return;
        }
        for (int i = 0; ids != null && i < ids.length(); i++) {
            Object id = ids.opt(i);
            if (id instanceof String && validId((String) id) && !tombstones.contains(id)) {
                tombstones.add((String) id);
            }
        }
        // (a signed-out id needs no lowering)
        for (int i = 0; readOnly != null && i < readOnly.length() && pendingReadOnly.size() < MAX_ROWS; i++) {
            Object id = readOnly.opt(i);
            if (id instanceof String && validId((String) id) && !tombstones.contains(id)) {
                pendingReadOnly.add((String) id);
            }
        }
        Iterator<String> it = tombstones.iterator();
        while (tombstones.size() > MAX_TOMBSTONES && it.hasNext()) {
            it.next();
            it.remove();
        }
        // Changed while it was read: merged again next time, so it isn't taken for this content.
        if (side.lastModified() == mtime && side.length() == length) markSideLocked(true, mtime, length);
    }

    private static void markSideLocked(boolean exists, long mtime, long length) {
        sideChecked = true;
        sideExists = exists;
        sideMtime = mtime;
        sideLength = length;
    }

    // Owner-only, written whole then renamed in, before the main file is written. False when it couldn't be.
    private static boolean writeTombstonesLocked() {
        if (!tombstonesDirty) return true;
        File side = sidecar();
        File tmp = tempFor(side);
        try {
            JSONArray ids = new JSONArray();
            for (String id : tombstones) ids.put(id);
            JSONArray readOnly = new JSONArray();
            for (String id : pendingReadOnly) readOnly.put(id);
            byte[] content = new JSONObject().put("v", 1).put("ids", ids).put("readOnly", readOnly).toString()
                    .getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                chmod.ownerOnly(tmp.getPath());
                out.write(content);
                out.getFD().sync();
            }
            if (!tmp.renameTo(side)) {
                tmp.delete();
                return false;
            }
            dirSync.sync(side.getAbsoluteFile().getParent());
            tombstonesDirty = false;
            markSideLocked(true, side.lastModified(), side.length());
            return true;
        } catch (Throwable t) {
            tmp.delete();
            return false;
        }
    }

    // A write of memory (which never holds a tombstoned row, and has every kept lowering) landed: the tombstones and
    // lowerings go, and their sidecar if it is still the one this process merged or wrote (a newer one, another
    // daemon's, is merged first).
    private static void clearTombstonesLocked() {
        tombstones.clear();
        pendingReadOnly.clear();
        tombstonesDirty = false;
        File side = sidecar();
        if (!side.exists()) {
            markSideLocked(false, 0L, 0L);
        } else if (sideChecked && sideExists && side.lastModified() == sideMtime && side.length() == sideLength
                && side.delete()) {
            markSideLocked(false, 0L, 0L);
        }
    }

    // A unique temp file beside target; at this process's first write, old ones a crash left are removed.
    private static File tempFor(File target) {
        if (!tempsSwept) {
            tempsSwept = true;
            sweepTemps(new File(file));
        }
        return new File(target.getPath() + "." + TMP_OWNER + "-" + Long.toHexString(RANDOM.nextLong()) + ".tmp");
    }

    private static void sweepTemps(File main) {
        try {
            File dir = main.getAbsoluteFile().getParentFile();
            final String prefix = main.getName() + ".";
            File[] old = dir == null ? null
                    : dir.listFiles((d, name) -> name.startsWith(prefix) && name.endsWith(".tmp"));
            long cutoff = System.currentTimeMillis() - STALE_TMP_MS;
            for (int i = 0; old != null && i < old.length; i++) {
                if (old[i].lastModified() < cutoff) old[i].delete();
            }
        } catch (Throwable ignored) {
            // Only tidiness.
        }
    }

    /**
     * Deletes the rows that can never work again (expired at the later of {@code nowSec} and the latest time seen,
     * or made with another secret than {@code tag}) and records {@code nowSec} as seen. True when the file must be
     * written: something was deleted, or the latest time seen moved on far enough to keep.
     */
    private static boolean sweepLocked(long nowSec, String tag) {
        if (nowSec <= 0L && tag == null) return false;
        // (no time known: only the secret decides)
        long at = nowSec > 0L ? Math.max(nowSec, seenSec) : Long.MIN_VALUE;
        boolean dropped = false;
        boolean expiring = false;
        Iterator<Entry> it = tokens.values().iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (e.deadAt(at, tag)) {
                it.remove();
                tombstoneLocked(e.id);
                dropped = true;
            } else if (e.expiresSec != 0L) {
                expiring = true;
            }
        }
        if (nowSec > 0L) {
            // With nothing left that expires the mark guards nothing: it follows the clock, so a wrong clock
            // can't stick.
            seenSec = expiring ? Math.max(seenSec, nowSec) : nowSec;
        }
        return dropped || (expiring && seenSec - seenWrittenSec >= LAST_USED_PERSIST_SEC);
    }

    private static void clearLocked() {
        tokens.clear();
        enabled = false;
        controlAllowed = false;
    }

    private static void stamp(boolean exists, long mtime, long length) {
        stampExists = exists;
        stampMtime = mtime;
        stampLength = length;
    }

    private static void publishLocked() {
        view = checkedOnce ? new View(enabled, controlAllowed, checkedAtNanos) : null;
    }

    private static void problem(String message) {
        if (message.equals(reportedProblem)) return;
        reportedProblem = message;
        log(message);
    }

    /** Null on a read error; "" (never valid) when the file is too large. */
    private static String readFile(File f) {
        if (f.length() > MAX_FILE_BYTES) return "";
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > MAX_FILE_BYTES) return "";
            }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Null when the content isn't a valid store. Bad token rows are skipped. */
    static Parsed parse(String text) {
        try {
            JSONObject root = new JSONObject(text);
            Object on = root.opt("enabled");
            Object control = root.opt("control");
            Object seen = root.opt("seen");
            Object rows = root.opt("tokens");
            if ((on != null && !(on instanceof Boolean)) || (control != null && !(control instanceof Boolean))
                    || (seen != null && !(seen instanceof Number))
                    || (rows != null && !(rows instanceof JSONArray))) {
                return null;
            }
            Map<String, Entry> out = new LinkedHashMap<>();
            if (rows != null) {
                JSONArray arr = (JSONArray) rows;
                for (int i = 0; i < arr.length() && out.size() < MAX_ROWS; i++) {
                    Entry e = readEntry(arr.optJSONObject(i));
                    if (e != null && !out.containsKey(e.id)) out.put(e.id, e);
                }
            }
            long seenSec = seen == null ? 0L : Math.max(0L, ((Number) seen).longValue());
            return new Parsed(Boolean.TRUE.equals(on), Boolean.TRUE.equals(control), seenSec, out);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Entry readEntry(JSONObject o) {
        if (o == null) return null;
        String id = string(o, "id");
        String hash = string(o, "h");
        McpScope scope = McpScope.fromWire(string(o, "p"));
        String tag = string(o, "k");
        Object created = o.opt("c");
        Object expires = o.opt("e");
        Object used = o.opt("u");
        if (!validId(id) || !isHex(hash, 64) || scope == null || !isHex(tag, 16)
                || !(created instanceof Number) || !(expires instanceof Number)) {
            return null;
        }
        long c = ((Number) created).longValue();
        long e = ((Number) expires).longValue();
        if (c < 0L || e < 0L) return null;
        long u = used instanceof Number ? Math.max(0L, ((Number) used).longValue()) : 0L;
        return new Entry(id, unhex(hash), cleanLabel(string(o, "l")), scope, c, e, tag, u,
                cleanLink(string(o, "ul")));
    }

    private static String string(JSONObject o, String key) {
        Object v = o.opt(key);
        return v instanceof String ? (String) v : null;
    }

    private static String serializeLocked() throws JSONException {
        JSONArray rows = new JSONArray();
        for (Entry e : tokens.values()) {
            JSONObject o = new JSONObject()
                    .put("id", e.id)
                    .put("h", hex(e.hash))
                    .put("l", e.label)
                    .put("p", e.scope.wire)
                    .put("c", e.createdSec)
                    .put("e", e.expiresSec)
                    .put("k", e.keyTag)
                    .put("u", e.lastUsedSec);
            if (e.lastUsedLink != null) o.put("ul", e.lastUsedLink);
            rows.put(o);
        }
        return new JSONObject()
                .put("v", 1)
                .put("enabled", enabled)
                .put("control", controlAllowed)
                .put("seen", seenSec)
                .put("tokens", rows)
                .toString();
    }

    /** Writes memory to the file; when that fails, memory still holds and is written again on every check. */
    private static boolean saveLocked() {
        writeTombstonesLocked();
        if (persistLocked()) return true;
        unsaved = true;
        return false;
    }

    // Owner-only (0600), written whole then renamed in. A failure changes nothing on disk.
    private static boolean persistLocked() {
        String path = file;
        File f = new File(path);
        File tmp = tempFor(f);
        try {
            byte[] content = serializeLocked().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                chmod.ownerOnly(tmp.getPath());
                out.write(content);
                out.getFD().sync();
            }
            if (!tmp.renameTo(f)) {
                tmp.delete();
                problem("Agent settings couldn't be saved");
                return false;
            }
            dirSync.sync(f.getAbsoluteFile().getParent());
            unsaved = false;
            clearTombstonesLocked();
            readFailed = false;
            reportedProblem = null;
            seenWrittenSec = seenSec;
            stamp(true, f.lastModified(), f.length());
            checkedAtNanos = System.nanoTime();
            checkedOnce = true;
            publishLocked();
            return true;
        } catch (Throwable t) {
            tmp.delete();
            problem("Agent settings couldn't be saved: " + t.getClass().getSimpleName());
            return false;
        }
    }

    // The pid when Android can say (it can't in a JVM test), for temp-file names.
    private static String processTag() {
        try {
            return Integer.toString(android.os.Process.myPid());
        } catch (Throwable t) {
            return "p";
        }
    }

    private static void fsyncDir(String dir) {
        if (dir == null) return;
        java.io.FileDescriptor fd = null;
        try {
            fd = android.system.Os.open(dir, android.system.OsConstants.O_RDONLY, 0);
            android.system.Os.fsync(fd);
        } catch (Throwable ignored) {
        } finally {
            if (fd != null) {
                try {
                    android.system.Os.close(fd);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void log(String message) {
        try {
            logSink.line(message);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Tests only: keep the store in {@code path} under a fixed secret tag ({@code keyTag}; null = no device secret),
     * with no Android calls, starting from what that file holds. {@code path} null restores the real store.
     */
    public static void useForTest(String path, final String keyTag) {
        synchronized (McpStore.class) {
            if (path == null) {
                file = ScratchRoot.path(".overdrive_mcp.json");
                chmod = p -> android.system.Os.chmod(p, 0600);
                dirSync = McpStore::fsyncDir;
                keyTags = AuthManager::deviceSecretTag;
                clock = () -> System.currentTimeMillis() / 1000L;
                logSink = message -> CameraDaemon.log("MCP: " + message);
                recheckNanos = 1_000_000_000L;
            } else {
                file = path;
                chmod = p -> { };
                dirSync = dir -> { };
                keyTags = () -> keyTag;
                logSink = message -> { };
                recheckNanos = 0L;
            }
            resetForTest();
        }
    }

    /** Tests only: forget the in-memory copy (the file stays). */
    static void resetForTest() {
        synchronized (McpStore.class) {
            tokens.clear();
            enabled = false;
            controlAllowed = false;
            seenSec = 0L;
            seenWrittenSec = 0L;
            unsaved = false;
            tombstones.clear();
            pendingReadOnly.clear();
            tombstonesDirty = false;
            sideChecked = false;
            sideExists = false;
            sideMtime = 0L;
            sideLength = 0L;
            sideBadMtime = -1L;
            sideBadLength = -1L;
            tempsSwept = false;
            readFailed = false;
            checkedOnce = false;
            checkedAtNanos = 0L;
            stamp(false, 0L, 0L);
            lastUsedWrittenSec = 0L;
            reportedProblem = null;
            view = null;
        }
    }
}
