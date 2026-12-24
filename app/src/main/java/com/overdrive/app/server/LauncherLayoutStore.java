package com.overdrive.app.server;

import com.overdrive.app.util.ScratchRoot;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Canonical launcher layout document edited from the web dashboard (#2595).
 * Drafts live in the browser; only an explicit apply reaches this store, and
 * the previous document is kept beside it for one-tap rollback. The companion
 * launcher reads this document; core never invents layout state of its own.
 */
public final class LauncherLayoutStore {
    static final int GRID_W = 12, GRID_H = 8, MAX_ITEMS = 48, MAX_BAR = 8;
    private static final String[] PROFILES = {"park", "drive", "charging"};
    private static final Set<String> TYPES = new HashSet<>(Arrays.asList("pane", "widget", "app"));
    private static final Set<String> THEMES = new HashSet<>(Arrays.asList("auto", "light", "dark"));

    private LauncherLayoutStore() {}

    private static File file() { return new File(ScratchRoot.path("launcher/layout.json")); }
    private static File backup() { return new File(ScratchRoot.path("launcher/layout.backup.json")); }

    public static synchronized JSONObject current() throws Exception {
        File f = file();
        if (!f.isFile()) return defaults();
        return validate(new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)));
    }

    /** Applies doc if expectedRevision still matches; returns the stored document. */
    public static synchronized JSONObject apply(JSONObject doc, long expectedRevision) throws Exception {
        JSONObject clean = validate(doc);
        long revision = current().optLong("revision", 0);
        if (revision != expectedRevision) throw new IllegalStateException("revision_conflict");
        clean.put("revision", revision + 1).put("updatedAt", System.currentTimeMillis());
        File f = file();
        f.getParentFile().mkdirs();
        if (f.isFile()) Files.copy(f.toPath(), backup().toPath(), StandardCopyOption.REPLACE_EXISTING);
        File tmp = new File(f.getParentFile(), "layout.json.tmp");
        Files.write(tmp.toPath(), clean.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return clean;
    }

    public static synchronized JSONObject rollback() throws Exception {
        File f = file(), b = backup();
        if (!b.isFile()) throw new IllegalStateException("no_backup");
        File tmp = new File(f.getParentFile(), "layout.rollback.tmp");
        if (f.isFile()) Files.copy(f.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
        Files.move(b.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
        if (tmp.isFile()) Files.move(tmp.toPath(), b.toPath(), StandardCopyOption.REPLACE_EXISTING);
        return current();
    }

    static JSONObject defaults() throws Exception {
        JSONObject profiles = new JSONObject();
        for (String p : PROFILES) profiles.put(p, new JSONObject()
                .put("theme", "auto").put("bar", new JSONArray()).put("items", new JSONArray()));
        return new JSONObject().put("version", 1).put("revision", 0).put("profiles", profiles);
    }

    /** Returns a normalised copy or throws IllegalArgumentException with a reason code. */
    static JSONObject validate(JSONObject doc) throws Exception {
        if (doc == null || doc.optInt("version", -1) != 1) throw bad("version");
        JSONObject in = doc.optJSONObject("profiles");
        if (in == null) throw bad("profiles");
        JSONObject profiles = new JSONObject();
        for (String name : PROFILES) {
            JSONObject p = in.optJSONObject(name);
            if (p == null) throw bad("profile_" + name);
            String theme = p.optString("theme", "auto");
            if (!THEMES.contains(theme)) throw bad("theme");
            JSONArray barIn = p.optJSONArray("bar");
            if (barIn == null || barIn.length() > MAX_BAR) throw bad("bar");
            JSONArray bar = new JSONArray();
            for (int i = 0; i < barIn.length(); i++) {
                String pkg = barIn.optString(i, "");
                if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) throw bad("bar_package");
                bar.put(pkg);
            }
            JSONArray itemsIn = p.optJSONArray("items");
            if (itemsIn == null || itemsIn.length() > MAX_ITEMS) throw bad("items");
            JSONArray items = new JSONArray();
            Set<String> ids = new HashSet<>();
            for (int i = 0; i < itemsIn.length(); i++) {
                JSONObject it = itemsIn.optJSONObject(i);
                if (it == null) throw bad("item");
                String type = it.optString("type", ""), id = it.optString("id", "");
                int x = it.optInt("x", -1), y = it.optInt("y", -1), w = it.optInt("w", 0), h = it.optInt("h", 0);
                if (!TYPES.contains(type) || !id.matches("[A-Za-z0-9_.:-]{1,128}") || !ids.add(type + ":" + id)
                        || x < 0 || y < 0 || w < 1 || h < 1 || x + w > GRID_W || y + h > GRID_H) throw bad("item_bounds");
                items.put(new JSONObject().put("type", type).put("id", id)
                        .put("x", x).put("y", y).put("w", w).put("h", h));
            }
            profiles.put(name, new JSONObject().put("theme", theme).put("bar", bar).put("items", items));
        }
        return new JSONObject().put("version", 1)
                .put("revision", Math.max(0, doc.optLong("revision", 0)))
                .put("updatedAt", Math.max(0, doc.optLong("updatedAt", 0)))
                .put("profiles", profiles);
    }

    private static IllegalArgumentException bad(String reason) { return new IllegalArgumentException(reason); }
}
