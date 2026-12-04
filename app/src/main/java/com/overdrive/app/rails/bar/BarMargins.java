package com.overdrive.app.rails.bar;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The bottom margins apps get while our system bar is up, as offsets in px from the bar's band: a default for every
 * app and per-app overrides, for apps that pad themselves wrongly for the bar (a gap above it, or controls under it).
 * The main app edits them (Settings → Appearance → Bottom margin) and stores them in one global setting, which it may
 * write (WRITE_SECURE_SETTINGS) and core, the shell, reads; core applies the margin of the app in front.
 *
 * <p>Format: {@code key=offset} entries joined by {@code ;}, where the key {@code *} is the default and every other key
 * is a package name. Offsets outside {@link #MIN_OFFSET}..{@link #MAX_OFFSET} are clamped; anything unparsable is
 * skipped. Not thread-safe: one owner per instance.
 */
public final class BarMargins {
    /** The global setting. */
    public static final String SETTING = "overdrive_bar_margins";
    public static final String DEFAULT_KEY = "*";
    public static final int MIN_OFFSET = -200;
    public static final int MAX_OFFSET = 200;

    private final Map<String, Integer> offsets = new LinkedHashMap<>();
    @Nullable private String raw;

    /** Replaces the contents with {@code text}'s; returns whether anything changed. */
    public boolean set(@Nullable String text) {
        if (text == null ? raw == null : text.equals(raw)) return false;
        raw = text;
        offsets.clear();
        if (text == null) return true;
        for (String e : text.split(";")) {
            int i = e.indexOf('=');
            if (i <= 0 || i == e.length() - 1) continue;
            String key = e.substring(0, i).trim();
            if (!validKey(key)) continue;
            try {
                offsets.put(key, clamp(Integer.parseInt(e.substring(i + 1).trim())));
            } catch (NumberFormatException skipped) {
                // Not a number: ignored.
            }
        }
        return true;
    }

    /** The offset for {@code pkg}: its own, else the default, else 0. */
    public int offsetFor(@Nullable String pkg) {
        Integer own = pkg != null ? offsets.get(pkg) : null;
        if (own != null) return own;
        Integer all = offsets.get(DEFAULT_KEY);
        return all != null ? all : 0;
    }

    /** The default offset (0 when unset). */
    public int defaultOffset() {
        Integer all = offsets.get(DEFAULT_KEY);
        return all != null ? all : 0;
    }

    /** Package overrides, in their stored order (a copy). */
    @NonNull
    public Map<String, Integer> overrides() {
        Map<String, Integer> out = new LinkedHashMap<>(offsets);
        out.remove(DEFAULT_KEY);
        return out;
    }

    public void put(@NonNull String key, int offset) {
        if (!validKey(key)) return;
        offsets.put(key, clamp(offset));
        raw = format();
    }

    public void remove(@NonNull String key) {
        offsets.remove(key);
        raw = format();
    }

    /** The setting's text, or null when nothing is set (the setting is then deleted). */
    @Nullable
    public String format() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : offsets.entrySet()) {
            if (e.getKey().equals(DEFAULT_KEY) && e.getValue() == 0) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static boolean validKey(String key) {
        if (key.equals(DEFAULT_KEY)) return true;
        if (key.isEmpty() || key.length() > 255) return false;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '.' || c == '_')) {
                return false;
            }
        }
        return true;
    }

    private static int clamp(int v) {
        return Math.max(MIN_OFFSET, Math.min(MAX_OFFSET, v));
    }
}
