package com.overdrive.app.rails.bar;

import android.graphics.Rect;

import androidx.annotation.Nullable;

import com.overdrive.app.util.ScratchRoot;
import com.overdrive.rails.bar.BarContract;
import com.overdrive.rails.bar.BarSpec;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Core's bar journal in scratch: BYD's original settings, written (and synced) before the bar changes anything, so
 * every way back (a clean stop, the dead-man's switch, the next start, Repair) can put them back. Also the launcher's
 * last {@link BarSpec}, so a restarted core knows to bring the launcher and the bar back up.
 *
 * <p>Bar thread only. Files are written by core alone (the shell), and readable by the main app, whose boot guard
 * restores BYD's bar before core starts: a journal another app could edit would choose what core writes back.
 */
final class BarJournal {
    private static final String DIR = "bar";

    // ── Originals (held while our changes may be in force) ───────────────────────────────────────────────────────
    /** True from just before the first change until a verified restore. */
    boolean held;
    /** policy_control was changed by us; {@link #policyOriginal} is what to put back (null = unset). */
    boolean policyTouched;
    @Nullable String policyOriginal;
    /** Display 0's overscan was changed by us; {@link #overscanOriginal} is what to put back. */
    boolean overscanTouched;
    final Rect overscanOriginal = new Rect();
    /** What we wrote, to tell our own values from someone else's later change. */
    @Nullable String policyApplied;
    final Rect overscanApplied = new Rect();
    long heldSinceMs;

    // ── The launcher's last spec ─────────────────────────────────────────────────────────────────────────────────
    final BarSpec spec = new BarSpec();

    private final File journalFile = ScratchRoot.file(DIR + "/journal.json");
    private final File specFile = ScratchRoot.file(DIR + "/spec.json");

    void load() {
        JSONObject j = read(journalFile);
        if (j != null) {
            held = j.optBoolean("held", false);
            policyTouched = j.optBoolean("policyTouched", false);
            policyOriginal = j.isNull("policyOriginal") ? null : j.optString("policyOriginal", null);
            overscanTouched = j.optBoolean("overscanTouched", false);
            rect(j.optJSONArray("overscanOriginal"), overscanOriginal);
            policyApplied = j.isNull("policyApplied") ? null : j.optString("policyApplied", null);
            rect(j.optJSONArray("overscanApplied"), overscanApplied);
            heldSinceMs = j.optLong("heldSinceMs", 0L);
        }
        JSONObject s = read(specFile);
        if (s != null) {
            spec.enabled = s.optBoolean("enabled", false);
            spec.hideByd = s.optBoolean("hideByd", true);
            spec.bandPx = s.optInt("bandPx", 0);
            spec.autoHide = s.optInt("autoHide", BarContract.AUTOHIDE_OFF);
            spec.edgePx = s.optInt("edgePx", 0);
        }
    }

    /** Writes the journal; throws when it could not be made durable (then nothing may be changed). */
    void save() throws Exception {
        JSONObject j = new JSONObject();
        j.put("v", 1);
        j.put("held", held);
        j.put("policyTouched", policyTouched);
        j.put("policyOriginal", policyOriginal == null ? JSONObject.NULL : policyOriginal);
        j.put("overscanTouched", overscanTouched);
        j.put("overscanOriginal", array(overscanOriginal));
        j.put("policyApplied", policyApplied == null ? JSONObject.NULL : policyApplied);
        j.put("overscanApplied", array(overscanApplied));
        j.put("heldSinceMs", heldSinceMs);
        write(journalFile, j);
    }

    void saveSpec(BarSpec s) {
        spec.enabled = s.enabled;
        spec.hideByd = s.hideByd;
        spec.bandPx = s.bandPx;
        spec.autoHide = s.autoHide;
        spec.edgePx = s.edgePx;
        try {
            JSONObject j = new JSONObject();
            j.put("enabled", s.enabled);
            j.put("hideByd", s.hideByd);
            j.put("bandPx", s.bandPx);
            j.put("autoHide", s.autoHide);
            j.put("edgePx", s.edgePx);
            write(specFile, j);
        } catch (Exception ignored) {
            // The spec is only a hint for the next start; the launcher pushes it again on attach.
        }
    }

    void clearHeld() {
        held = false;
        policyTouched = false;
        overscanTouched = false;
        policyOriginal = null;
        policyApplied = null;
        overscanOriginal.setEmpty();
        overscanApplied.setEmpty();
        heldSinceMs = 0L;
    }

    @Nullable
    private static JSONObject read(File f) {
        if (!f.isFile()) return null;
        try {
            byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
            return new JSONObject(new String(b, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return null;
        }
    }

    private static void write(File f, JSONObject j) throws Exception {
        File dir = f.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IllegalStateException("cannot create " + dir);
        }
        if (dir != null) {
            // 0711: the main app may traverse to the file it knows, never list or write.
            dir.setReadable(false, false);
            dir.setWritable(false, false);
            dir.setExecutable(true, false);
            dir.setReadable(true, true);
            dir.setWritable(true, true);
        }
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(j.toString().getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        readOnlyForOthers(tmp);
        if (!tmp.renameTo(f)) throw new IllegalStateException("cannot replace " + f);
    }

    /** 0644: core writes; the main app's boot guard reads. */
    private static void readOnlyForOthers(File f) {
        f.setWritable(false, false);
        f.setReadable(true, false);
        f.setWritable(true, true);
    }

    private static JSONArray array(Rect r) {
        return new JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom);
    }

    private static void rect(@Nullable JSONArray a, Rect out) {
        if (a == null || a.length() != 4) {
            out.setEmpty();
            return;
        }
        out.set(a.optInt(0), a.optInt(1), a.optInt(2), a.optInt(3));
    }
}
