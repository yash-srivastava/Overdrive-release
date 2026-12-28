package com.overdrive.app.auth;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shortcut tokens issued from the web UI (#1483), daemon side: one entry per token so it can be
 * listed and revoked. Separate from {@link AuthSessions}, so browser sign-in eviction can never
 * drop a shortcut. Owner-only file next to the auth secret. A token is active only while its
 * entry exists, it hasn't expired, it was made with the current device secret, and its scope matches.
 */
public final class ShortcutTokens {

    static final int MAX_TOKENS = 10;
    private static final int MAX_LABEL = 48;
    /** lastUsed is kept in memory on every use and written at most this often. */
    private static final long LAST_USED_PERSIST_SEC = 10 * 60;
    private static final SecureRandom RANDOM = new SecureRandom();
    /** This process in temp-file names: two daemons may write the file, never through the same temp file. */
    private static final String TMP_OWNER = processTag();
    /** Tokens dropped by a cut but not yet written out, kept at most. */
    private static final int MAX_DROPPED = 64;
    /** A temp file left this long by a write that never finished is removed. */
    private static final long STALE_TMP_MS = 60_000L;

    /** Writes the file owner-only; replaced in tests (the Android call isn't available there). */
    interface Chmod {
        void ownerOnly(String path) throws Exception;
    }

    static volatile String file = com.overdrive.app.util.ScratchRoot.path(".overdrive_shortcut_tokens.json");
    static volatile Chmod chmod = path -> android.system.Os.chmod(path, 0600);

    private static final class Entry {
        final String id;
        final String label;
        final String scope;
        final long createdSec;
        final long expiresSec;
        final String keyTag;
        long lastUsedSec;

        Entry(String id, String label, String scope, long createdSec, long expiresSec, String keyTag,
              long lastUsedSec) {
            this.id = id;
            this.label = label;
            this.scope = scope;
            this.createdSec = createdSec;
            this.expiresSec = expiresSec;
            this.keyTag = keyTag;
            this.lastUsedSec = lastUsedSec;
        }
    }

    // Guarded by ShortcutTokens.class.
    private static final Map<String, Entry> tokens = new LinkedHashMap<>();
    private static long loadedMtime = -1L;
    private static long persistedLastUsedSec = 0L;
    /**
     * Ids a cut (dropOtherSecrets) removed that the file may still hold: dropped from every read until a write
     * without them lands, and kept in a sidecar file too, so a restart or another daemon keeps them.
     */
    private static final java.util.LinkedHashSet<String> dropped = new java.util.LinkedHashSet<>();
    /** The sidecar lacks some of {@link #dropped}. */
    private static boolean droppedDirty = false;
    // The sidecar as this process last merged or wrote it (-1: not known); only that one may be deleted.
    private static long droppedMtime = -1L;
    private static long droppedLength = -1L;
    // A sidecar that couldn't be parsed: not read again until it changes, never counted as merged.
    private static long droppedBadMtime = -1L;
    private static long droppedBadLength = -1L;
    private static boolean tempsSwept = false;

    private ShortcutTokens() {}

    /**
     * A new token's id, or null when it can't be saved or {@link #MAX_TOKENS} live tokens already
     * exist for this secret (the caller then mints nothing: fail closed).
     */
    static String register(String label, String scope, long createdSec, long expiresSec, String secret) {
        if (secret == null || secret.isEmpty() || scope == null || scope.isEmpty()) return null;
        synchronized (ShortcutTokens.class) {
            refreshLocked();
            String tag = keyTag(secret);
            Map<String, Entry> before = new LinkedHashMap<>(tokens);
            tokens.values().removeIf(e -> e.expiresSec <= createdSec || !e.keyTag.equals(tag));
            if (tokens.size() >= MAX_TOKENS) {
                tokens.clear();
                tokens.putAll(before);
                return null;
            }
            String id = newId();
            tokens.put(id, new Entry(id, cleanLabel(label), scope, createdSec, expiresSec, tag, 0L));
            if (!persistLocked()) {
                tokens.clear();
                tokens.putAll(before);
                return null;
            }
            return id;
        }
    }

    /** Whether token {@code id} is live for {@code scope} under the current secret; records its use. */
    static boolean isActive(String id, String scope, String secret, long nowSec) {
        if (!validId(id) || scope == null || secret == null || secret.isEmpty()) return false;
        synchronized (ShortcutTokens.class) {
            refreshLocked();
            Entry e = tokens.get(id);
            if (e == null || e.expiresSec <= nowSec || !e.keyTag.equals(keyTag(secret))
                    || !e.scope.equals(scope)) {
                return false;
            }
            e.lastUsedSec = nowSec;
            if (nowSec - persistedLastUsedSec >= LAST_USED_PERSIST_SEC) persistLocked();
            return true;
        }
    }

    /** Revokes one token; false when it isn't listed or the change couldn't be saved. */
    public static boolean revoke(String id) {
        if (!validId(id)) return false;
        synchronized (ShortcutTokens.class) {
            refreshLocked();
            Entry removed = tokens.remove(id);
            if (removed == null) return false;
            if (!persistLocked()) {
                tokens.put(id, removed);
                return false;
            }
            return true;
        }
    }

    /** Live tokens made with the current secret, oldest first. Never contains the token itself. */
    public static JSONArray list(String secret, long nowSec) {
        JSONArray out = new JSONArray();
        if (secret == null || secret.isEmpty()) return out;
        String tag = keyTag(secret);
        synchronized (ShortcutTokens.class) {
            refreshLocked();
            for (Entry e : tokens.values()) {
                if (e.expiresSec <= nowSec || !e.keyTag.equals(tag)) continue;
                try {
                    out.put(new JSONObject()
                            .put("id", e.id).put("label", e.label).put("scope", e.scope)
                            .put("createdAt", e.createdSec).put("expiresAt", e.expiresSec)
                            .put("lastUsedAt", e.lastUsedSec));
                } catch (Exception ignored) {}
            }
        }
        return out;
    }

    /**
     * {@code secret} is now the device secret (a new access code, a restored backup): tokens made with any other
     * are deleted now, so that secret coming back later can't revive them. True when any was. They stay deleted in
     * memory even if this write fails; the next write carries it.
     */
    static boolean dropOtherSecrets(String secret) {
        if (secret == null || secret.isEmpty()) return false;
        String tag = keyTag(secret);
        if (tag.isEmpty()) return false;
        synchronized (ShortcutTokens.class) {
            return cutLocked(tag);
        }
    }

    // The cut is applied to what is on disk now (never to an older copy, so nothing stale is written back). The ids
    // it removes stay dropped from every read, retried on every use, until a write without them lands.
    private static boolean cutLocked(String tag) {
        readDroppedLocked();
        loadedMtime = -1L;
        reloadLocked();
        boolean any = false;
        java.util.Iterator<Entry> it = tokens.values().iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (!e.keyTag.equals(tag)) {
                it.remove();
                dropLocked(e.id);
                any = true;
            }
        }
        if (any || !dropped.isEmpty()) {
            writeDroppedLocked();
            persistLocked();
        }
        return any;
    }

    private static void dropLocked(String id) {
        droppedDirty = true;
        dropped.remove(id);
        dropped.add(id);
        java.util.Iterator<String> it = dropped.iterator();
        while (dropped.size() > MAX_DROPPED && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    private static File droppedFile() {
        return new File(file + ".revoked");
    }

    // Takes in the sidecar's ids when it changed. Its stamp is kept only once its ids are merged, so a sidecar this
    // process hasn't read is never deleted.
    private static void readDroppedLocked() {
        File side = droppedFile();
        boolean exists = side.exists();
        long mtime = exists ? side.lastModified() : 0L;
        long length = exists ? side.length() : 0L;
        if (mtime == droppedMtime && length == droppedLength) return;
        if (!exists) {
            droppedMtime = 0L;
            droppedLength = 0L;
            return;
        }
        if (mtime == droppedBadMtime && length == droppedBadLength) return;
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new FileReader(side))) {
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
        } catch (Exception readError) {
            // Tried again next time.
            return;
        }
        JSONArray ids;
        try {
            ids = new JSONObject(sb.toString()).optJSONArray("ids");
        } catch (Exception damaged) {
            // Adds nothing, and stays until the next sidecar write replaces it.
            droppedBadMtime = mtime;
            droppedBadLength = length;
            return;
        }
        boolean dirty = droppedDirty;
        for (int i = 0; ids != null && i < ids.length(); i++) {
            Object id = ids.opt(i);
            if (id instanceof String && validId((String) id) && !dropped.contains(id)) dropLocked((String) id);
        }
        droppedDirty = dirty;
        // Changed while it was read: merged again next time, so it isn't taken for this content.
        if (side.lastModified() == mtime && side.length() == length) {
            droppedMtime = mtime;
            droppedLength = length;
        }
    }

    // Owner-only, written whole then renamed in, before the main file is written.
    private static void writeDroppedLocked() {
        if (!droppedDirty) return;
        File side = droppedFile();
        File tmp = tempFor(side);
        try {
            JSONArray ids = new JSONArray();
            for (String id : dropped) ids.put(id);
            String content = new JSONObject().put("v", 1).put("ids", ids).toString();
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                chmod.ownerOnly(tmp.getPath());
                out.write(content.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (!tmp.renameTo(side)) {
                tmp.delete();
                return;
            }
            droppedDirty = false;
            droppedMtime = side.lastModified();
            droppedLength = side.length();
        } catch (Exception e) {
            tmp.delete();
        }
    }

    // A unique temp file beside target; at this process's first write, old ones a crash left are removed.
    private static File tempFor(File target) {
        if (!tempsSwept) {
            tempsSwept = true;
            try {
                File main = new File(file);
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
        return new File(target.getPath() + "." + TMP_OWNER + "-" + Long.toHexString(RANDOM.nextLong()) + ".tmp");
    }

    static boolean validId(String id) {
        if (id == null || id.length() != 22) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    private static String newId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    // Which secret a token was made with, without storing the secret.
    static String keyTag(String secret) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(("overdrive-shortcut:" + secret).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format(java.util.Locale.US, "%02x", hash[i]));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String cleanLabel(String label) {
        if (label == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < label.length() && sb.length() < MAX_LABEL; i++) {
            char c = label.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }

    private static void refreshLocked() {
        readDroppedLocked();
        reloadLocked();
        if (!dropped.isEmpty()) {
            // A cut's write hasn't landed: memory stays without its ids, and it is written again now.
            tokens.keySet().removeAll(dropped);
            writeDroppedLocked();
            persistLocked();
        }
    }

    // A missing file means no tokens; an unreadable one keeps memory until it is next rewritten.
    private static void reloadLocked() {
        File f = new File(file);
        long mtime = f.exists() ? f.lastModified() : 0L;
        if (mtime == loadedMtime) return;
        if (mtime == 0L) {
            tokens.clear();
            loadedMtime = 0L;
            return;
        }
        Map<String, Entry> read = readFile(f);
        loadedMtime = mtime;
        if (read == null) return;
        read.keySet().removeAll(dropped);
        for (Entry e : read.values()) {
            Entry known = tokens.get(e.id);
            if (known != null && known.lastUsedSec > e.lastUsedSec) e.lastUsedSec = known.lastUsedSec;
        }
        tokens.clear();
        tokens.putAll(read);
    }

    private static Map<String, Entry> readFile(File f) {
        try {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
            }
            JSONArray rows = new JSONObject(sb.toString()).optJSONArray("tokens");
            Map<String, Entry> out = new LinkedHashMap<>();
            if (rows == null) return out;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject o = rows.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "");
                String scope = o.optString("p", "");
                if (!validId(id) || scope.isEmpty()) continue;
                out.put(id, new Entry(id, cleanLabel(o.optString("l", "")), scope, o.optLong("c", 0L),
                        o.optLong("e", 0L), o.optString("k", ""), o.optLong("u", 0L)));
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    // Owner-only (0600), written whole then renamed in.
    private static boolean persistLocked() {
        File f = new File(file);
        File tmp = tempFor(f);
        try {
            JSONArray rows = new JSONArray();
            long newestUse = 0L;
            for (Entry e : tokens.values()) {
                rows.put(new JSONObject().put("id", e.id).put("l", e.label).put("p", e.scope)
                        .put("c", e.createdSec).put("e", e.expiresSec).put("k", e.keyTag)
                        .put("u", e.lastUsedSec));
                newestUse = Math.max(newestUse, e.lastUsedSec);
            }
            String content = new JSONObject().put("v", 1).put("tokens", rows).toString();
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                chmod.ownerOnly(tmp.getPath());
                out.write(content.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (!tmp.renameTo(f)) {
                tmp.delete();
                return false;
            }
            loadedMtime = f.lastModified();
            persistedLastUsedSec = Math.max(persistedLastUsedSec, newestUse);
            // What was written is memory, which never holds a dropped id.
            if (!dropped.isEmpty() || droppedMtime > 0L) {
                dropped.clear();
                droppedDirty = false;
                // Deleted only while it is still the one this process merged or wrote.
                File side = droppedFile();
                if (!side.exists()) {
                    droppedMtime = 0L;
                    droppedLength = 0L;
                } else if (side.lastModified() == droppedMtime && side.length() == droppedLength && side.delete()) {
                    droppedMtime = 0L;
                    droppedLength = 0L;
                }
            }
            return true;
        } catch (Exception e) {
            tmp.delete();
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

    /** Test hook: forget the in-memory copy. */
    static void resetForTest() {
        synchronized (ShortcutTokens.class) {
            tokens.clear();
            loadedMtime = -1L;
            persistedLastUsedSec = 0L;
            dropped.clear();
            droppedDirty = false;
            droppedMtime = -1L;
            droppedLength = -1L;
            droppedBadMtime = -1L;
            droppedBadLength = -1L;
            tempsSwept = false;
        }
    }
}
