package com.overdrive.rails.bar;

import android.content.Intent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;

/**
 * The main app's status chips for the home's header ({@link BarContract#ACTION_HOME_STATUS}): one per segment its
 * floating pill shows, in the pill's order, each a kind, a tone and the pill's own label (already in the app's
 * language). The recording chip is always there while the car is on: Settings → Status overlay's camera switch is the
 * floating pill's, over other apps, and the chip is the way into the home's recording controls. Immutable; {@link #of}
 * drops anything malformed, so a bad extra shows nothing rather than garbage.
 */
public final class HomeStatus {
    /** Dashcam recording (its label is the mode: off, recording or proximity). */
    public static final int KIND_REC = 1;
    /** The cabin microphone recording with the video. */
    public static final int KIND_MIC = 2;
    /** An instant-replay clip. */
    public static final int KIND_CLIP = 3;
    /** Trip detection. */
    public static final int KIND_TRIP = 4;

    /** Off or idle (the pill's grey). */
    public static final int TONE_OFF = 0;
    /** Running as it should (green). */
    public static final int TONE_LIVE = 1;
    /** Armed, waiting (amber). */
    public static final int TONE_ARMED = 2;
    /** Should run and doesn't (red). */
    public static final int TONE_FAULT = 3;
    /** Just saved (blue). */
    public static final int TONE_SAVED = 4;

    public static final String EXTRA_KINDS = "com.overdrive.app.extra.STATUS_KINDS";
    public static final String EXTRA_TONES = "com.overdrive.app.extra.STATUS_TONES";
    public static final String EXTRA_LABELS = "com.overdrive.app.extra.STATUS_LABELS";
    /** A Messenger whose binder dies with the main app's process: the home then drops the chips. */
    public static final String EXTRA_ALIVE = "com.overdrive.app.extra.STATUS_ALIVE";

    /** At most this many chips, one per kind. */
    public static final int MAX = 4;
    /** Labels are cut to this many characters. */
    public static final int MAX_LABEL = 12;

    public static final HomeStatus NONE = new HomeStatus(new int[0], new int[0], new String[0]);

    private final int[] kinds;
    private final int[] tones;
    private final String[] labels;

    private HomeStatus(int[] kinds, int[] tones, String[] labels) {
        this.kinds = kinds;
        this.tones = tones;
        this.labels = labels;
    }

    /**
     * Chips from parallel arrays. Entries with an unknown kind or tone, a kind already taken or no label are dropped;
     * the arrays may be null or of different lengths (the shortest decides).
     */
    @NonNull
    public static HomeStatus of(@Nullable int[] kinds, @Nullable int[] tones, @Nullable String[] labels) {
        if (kinds == null || tones == null || labels == null) return NONE;
        int n = Math.min(kinds.length, Math.min(tones.length, labels.length));
        int[] k = new int[MAX];
        int[] t = new int[MAX];
        String[] l = new String[MAX];
        int out = 0;
        for (int i = 0; i < n && out < MAX; i++) {
            int kind = kinds[i];
            int tone = tones[i];
            String label = labels[i] == null ? "" : labels[i].trim();
            if (kind < KIND_REC || kind > KIND_TRIP || tone < TONE_OFF || tone > TONE_SAVED || label.isEmpty()) continue;
            boolean taken = false;
            for (int j = 0; j < out; j++) taken |= k[j] == kind;
            if (taken) continue;
            k[out] = kind;
            t[out] = tone;
            l[out] = label.length() > MAX_LABEL ? label.substring(0, MAX_LABEL) : label;
            out++;
        }
        if (out == 0) return NONE;
        return new HomeStatus(Arrays.copyOf(k, out), Arrays.copyOf(t, out), Arrays.copyOf(l, out));
    }

    /** Reads the chips {@link #writeTo} put on [intent]. */
    @NonNull
    public static HomeStatus from(@Nullable Intent intent) {
        if (intent == null) return NONE;
        return of(intent.getIntArrayExtra(EXTRA_KINDS), intent.getIntArrayExtra(EXTRA_TONES),
                intent.getStringArrayExtra(EXTRA_LABELS));
    }

    /** Puts the chips on [intent]. */
    public void writeTo(@NonNull Intent intent) {
        intent.putExtra(EXTRA_KINDS, kinds.clone())
                .putExtra(EXTRA_TONES, tones.clone())
                .putExtra(EXTRA_LABELS, labels.clone());
    }

    public int size() {
        return kinds.length;
    }

    public boolean isEmpty() {
        return kinds.length == 0;
    }

    public int kind(int i) {
        return kinds[i];
    }

    public int tone(int i) {
        return tones[i];
    }

    @NonNull
    public String label(int i) {
        return labels[i];
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof HomeStatus)) return false;
        HomeStatus s = (HomeStatus) o;
        return Arrays.equals(kinds, s.kinds) && Arrays.equals(tones, s.tones) && Arrays.equals(labels, s.labels);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * Arrays.hashCode(kinds) + Arrays.hashCode(tones)) + Arrays.hashCode(labels);
    }

    @NonNull
    @Override
    public String toString() {
        StringBuilder b = new StringBuilder("HomeStatus[");
        for (int i = 0; i < kinds.length; i++) {
            if (i > 0) b.append(", ");
            b.append(kinds[i]).append(':').append(tones[i]).append(':').append(labels[i]);
        }
        return b.append(']').toString();
    }
}
