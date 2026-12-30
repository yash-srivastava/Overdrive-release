package com.overdrive.rails.bar;

import android.content.Intent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;

/**
 * The main app's status chips for the home's header ({@link BarContract#ACTION_HOME_STATUS}): one per segment its
 * floating pill shows, in the pill's order, each a kind, a tone and the pill's own label (already in the app's
 * language), and optionally the main app's page a tap on it opens. The recording chip is always there while the car is
 * on: Settings → Status overlay's camera switch is the floating pill's, over other apps, and the chip is the way into
 * the home's recording controls. Immutable; {@link #of} drops anything malformed, so a bad extra shows nothing rather
 * than garbage. It also carries the voice assistant's talk state for the launcher's talk buttons ({@link #voice()},
 * {@link VoiceTalk}), so a change of that alone is a change the home hears.
 */
public final class HomeStatus {
    /** Dashcam recording (its label is the mode: off, recording or proximity). */
    public static final int KIND_REC = 1;
    /**
     * OverDrive's microphone, open for any reason: the cabin audio recorded with the video, the web console's cabin
     * listener or the voice assistant.
     */
    public static final int KIND_MIC = 2;
    /** An instant-replay clip. */
    public static final int KIND_CLIP = 3;
    /** Trip detection. */
    public static final int KIND_TRIP = 4;
    /** Wireless charging pads (left/right state in {@link #EXTRA_PAD_STATES}); icon-only, no label drawn. */
    public static final int KIND_PAD = 5;
    /** Pad-state bit: left pad on. */
    public static final int PAD_LEFT = 1;
    /** Pad-state bit: right pad on. */
    public static final int PAD_RIGHT = 2;

    /** Off or idle (the pill's grey); the microphone's while only the voice assistant's wake word listens. */
    public static final int TONE_OFF = 0;
    /** Running as it should (green); the microphone's while its audio is heard or kept. */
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
    /**
     * Optional, parallel to the kinds: the main app's page a tap on each chip opens (its navigate_to name), or null for
     * the home's own choice. A home that doesn't know it ignores it, and an older main app doesn't send it.
     */
    public static final String EXTRA_TARGETS = "com.overdrive.app.extra.STATUS_TARGETS";
    /** A Messenger whose binder dies with the main app's process: the home then drops the chips. */
    public static final String EXTRA_ALIVE = "com.overdrive.app.extra.STATUS_ALIVE";
    /** Optional, parallel to the kinds: {@link #PAD_LEFT}/{@link #PAD_RIGHT} bits for {@link #KIND_PAD}; absent/unknown reads 0. */
    public static final String EXTRA_PAD_STATES = "com.overdrive.app.extra.STATUS_PAD_STATES";

    /** At most this many chips, one per kind. */
    public static final int MAX = 5;
    /** Labels are cut to this many characters. */
    public static final int MAX_LABEL = 12;
    /** A target is a page name of at most this many lower-case letters and '_'; anything else is no target. */
    public static final int MAX_TARGET = 32;

    public static final HomeStatus NONE = new HomeStatus(new int[0], new int[0], new String[0], new String[0],
            new int[0], VoiceTalk.NONE);

    private final int[] kinds;
    private final int[] tones;
    private final String[] labels;
    private final String[] targets;
    private final int[] padStates;
    private final int voice;

    private HomeStatus(int[] kinds, int[] tones, String[] labels, String[] targets, int[] padStates, int voice) {
        this.kinds = kinds;
        this.tones = tones;
        this.labels = labels;
        this.targets = targets;
        this.padStates = padStates;
        this.voice = voice;
    }

    /** Chips without targets: {@link #of(int[], int[], String[], String[])}. */
    @NonNull
    public static HomeStatus of(@Nullable int[] kinds, @Nullable int[] tones, @Nullable String[] labels) {
        return of(kinds, tones, labels, null);
    }

    /**
     * Chips from parallel arrays. Entries with an unknown kind or tone, a kind already taken or no label are dropped;
     * the kinds, tones and labels may be null or of different lengths (the shortest decides). [targets] is optional: a
     * missing array or entry, or one that isn't a page name, is no target.
     */
    @NonNull
    public static HomeStatus of(@Nullable int[] kinds, @Nullable int[] tones, @Nullable String[] labels,
                                @Nullable String[] targets) {
        return of(kinds, tones, labels, targets, VoiceTalk.NONE);
    }

    /**
     * Chips with the voice assistant's talk state [voice] ({@link VoiceTalk}; one it doesn't define is none). No chips
     * and no state is {@link #NONE}; a state alone is not.
     */
    @NonNull
    public static HomeStatus of(@Nullable int[] kinds, @Nullable int[] tones, @Nullable String[] labels,
                                @Nullable String[] targets, int voice) {
        return of(kinds, tones, labels, targets, voice, null);
    }

    @NonNull
    public static HomeStatus of(@Nullable int[] kinds, @Nullable int[] tones, @Nullable String[] labels,
                                @Nullable String[] targets, int voice, @Nullable int[] padStates) {
        if (kinds == null || tones == null || labels == null) return NONE;
        int v = VoiceTalk.known(voice) ? voice : VoiceTalk.NONE;
        int n = Math.min(kinds.length, Math.min(tones.length, labels.length));
        int[] k = new int[MAX];
        int[] t = new int[MAX];
        String[] l = new String[MAX];
        String[] g = new String[MAX];
        int[] p = new int[MAX];
        int out = 0;
        for (int i = 0; i < n && out < MAX; i++) {
            int kind = kinds[i];
            int tone = tones[i];
            String label = labels[i] == null ? "" : labels[i].trim();
            if (kind < KIND_REC || kind > KIND_PAD || tone < TONE_OFF || tone > TONE_SAVED || label.isEmpty()) continue;
            boolean taken = false;
            for (int j = 0; j < out; j++) taken |= k[j] == kind;
            if (taken) continue;
            k[out] = kind;
            t[out] = tone;
            l[out] = label.length() > MAX_LABEL ? label.substring(0, MAX_LABEL) : label;
            g[out] = targets != null && i < targets.length ? page(targets[i]) : null;
            int state = padStates != null && i < padStates.length ? padStates[i] : 0;
            p[out] = kind == KIND_PAD && (state & (PAD_LEFT | PAD_RIGHT)) != 0
                    ? state & (PAD_LEFT | PAD_RIGHT) : 0;
            out++;
        }
        if (out == 0 && v == VoiceTalk.NONE) return NONE;
        return new HomeStatus(Arrays.copyOf(k, out), Arrays.copyOf(t, out), Arrays.copyOf(l, out),
                Arrays.copyOf(g, out), Arrays.copyOf(p, out), v);
    }

    /** [s] when it is a page name (lower-case letters and '_', at most {@link #MAX_TARGET}), else null. */
    @Nullable
    private static String page(@Nullable String s) {
        if (s == null || s.isEmpty() || s.length() > MAX_TARGET) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c == '_')) return null;
        }
        return s;
    }

    /** Reads the chips {@link #writeTo} put on [intent]. */
    @NonNull
    public static HomeStatus from(@Nullable Intent intent) {
        if (intent == null) return NONE;
        return of(intent.getIntArrayExtra(EXTRA_KINDS), intent.getIntArrayExtra(EXTRA_TONES),
                intent.getStringArrayExtra(EXTRA_LABELS), intent.getStringArrayExtra(EXTRA_TARGETS),
                intent.getIntExtra(VoiceTalk.EXTRA_VOICE, VoiceTalk.NONE),
                intent.getIntArrayExtra(EXTRA_PAD_STATES));
    }

    /** Puts the chips on [intent] (the targets only when a chip has one, the talk state only when there is one). */
    public void writeTo(@NonNull Intent intent) {
        intent.putExtra(EXTRA_KINDS, kinds.clone())
                .putExtra(EXTRA_TONES, tones.clone())
                .putExtra(EXTRA_LABELS, labels.clone());
        if (voice != VoiceTalk.NONE) intent.putExtra(VoiceTalk.EXTRA_VOICE, voice);
        for (int state : padStates) {
            if (state != 0) {
                intent.putExtra(EXTRA_PAD_STATES, padStates.clone());
                break;
            }
        }
        for (String target : targets) {
            if (target == null) continue;
            intent.putExtra(EXTRA_TARGETS, targets.clone());
            break;
        }
    }

    public int size() {
        return kinds.length;
    }

    /** No chips (a talk state may still come with none). */
    public boolean isEmpty() {
        return kinds.length == 0;
    }

    /** No chips and no talk state: {@link #NONE}'s. */
    public boolean isNone() {
        return kinds.length == 0 && voice == VoiceTalk.NONE;
    }

    /** The voice assistant's talk state ({@link VoiceTalk}), {@link VoiceTalk#NONE} from an older main app. */
    public int voice() {
        return voice;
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

    /** The main app's page a tap on chip [i] opens (a navigate_to name), or null for the home's own choice. */
    @Nullable
    public String target(int i) {
        return targets[i];
    }

    /** {@link #PAD_LEFT}/{@link #PAD_RIGHT} bits for chip [i]; 0 when not a pad chip or no state sent. */
    public int padState(int i) {
        return padStates[i];
    }

    /** The pad-state bits of the {@link #KIND_PAD} chip, or 0 when it doesn't show. */
    public int padStateOf(int kind) {
        for (int i = 0; i < kinds.length; i++) {
            if (kinds[i] == kind) return padStates[i];
        }
        return 0;
    }

    /** The target of the chip of [kind], or null when it has none or doesn't show. */
    @Nullable
    public String targetOf(int kind) {
        for (int i = 0; i < kinds.length; i++) {
            if (kinds[i] == kind) return targets[i];
        }
        return null;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof HomeStatus)) return false;
        HomeStatus s = (HomeStatus) o;
        return Arrays.equals(kinds, s.kinds) && Arrays.equals(tones, s.tones) && Arrays.equals(labels, s.labels)
                && Arrays.equals(targets, s.targets) && Arrays.equals(padStates, s.padStates) && voice == s.voice;
    }

    @Override
    public int hashCode() {
        return 31 * (31 * (31 * (31 * (31 * Arrays.hashCode(kinds) + Arrays.hashCode(tones))
                + Arrays.hashCode(labels)) + Arrays.hashCode(targets)) + Arrays.hashCode(padStates)) + voice;
    }

    @NonNull
    @Override
    public String toString() {
        StringBuilder b = new StringBuilder("HomeStatus[");
        for (int i = 0; i < kinds.length; i++) {
            if (i > 0) b.append(", ");
            b.append(kinds[i]).append(':').append(tones[i]).append(':').append(labels[i]);
            if (padStates[i] != 0) b.append('!').append(padStates[i]);
            if (targets[i] != null) b.append('>').append(targets[i]);
        }
        if (voice != VoiceTalk.NONE) b.append(kinds.length > 0 ? ", " : "").append("voice:").append(VoiceTalk.name(voice));
        return b.append(']').toString();
    }
}
