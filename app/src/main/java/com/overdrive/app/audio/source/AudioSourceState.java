package com.overdrive.app.audio.source;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.rails.widgets.AudioSources;
import com.overdrive.rails.widgets.WidgetsState;

import java.util.Collections;
import java.util.List;

/**
 * audiosrc: one look at the car's audio sources, as {@link AudioSourceHub} last decided it: the sources there are, the
 * one playing (or last played) and what it tunes. Immutable; any thread may read it.
 */
public final class AudioSourceState {
    /** Nothing known yet (no one has followed the car). */
    public static final AudioSourceState NONE = new AudioSourceState(Collections.emptyList(), null, false, null, false, 0, null);

    public final List<AudioSourceRules.Source> sources;
    /** The source playing, else the one that last played; null for none. */
    @Nullable public final String current;
    public final boolean playing;
    /** What the current source tunes ("FM 101.3", a station's name), or null. */
    @Nullable public final String detail;
    /** The current source was read from the car (not carried over from an earlier read). */
    public final boolean live;
    /** AudioSources.FLAG_*. */
    public final int flags;
    /**
     * The player whose session carries the current source's track (the app, CarPlay's or Android Auto's receiver, BYD's
     * media centre or the Bluetooth stack), or null when no session does: what the cluster's music element shows.
     */
    @Nullable public final String player;

    AudioSourceState(@NonNull List<AudioSourceRules.Source> sources, @Nullable String current, boolean playing,
                     @Nullable String detail, boolean live, int flags, @Nullable String player) {
        this.sources = Collections.unmodifiableList(sources);
        this.current = current;
        this.playing = playing;
        this.detail = detail;
        this.live = live;
        this.flags = flags;
        this.player = player;
    }

    /** The source [id] among [sources], or null. */
    @Nullable
    public AudioSourceRules.Source source(@Nullable String id) {
        if (id == null) return null;
        for (AudioSourceRules.Source s : sources) if (s.id.equals(id)) return s;
        return null;
    }

    /** The current source's kind (AudioSources.*), or null. */
    @Nullable
    public String currentKind() {
        return AudioSources.kindOf(current);
    }

    /** The current source's own name: an app's label; null for the car's own kinds (the caller names them). */
    @Nullable
    public String currentLabel() {
        AudioSourceRules.Source s = source(current);
        return s == null ? null : s.label;
    }

    /** Writes this state into [into]'s audio section (reset first). */
    public void fill(@NonNull WidgetsState into) {
        into.reset(WidgetsState.SECTION_AUDIO);
        for (AudioSourceRules.Source s : sources) into.putAudio(s.id, s.kind, s.label, s.pkg, s.ready);
        into.audioCurrent = current;
        into.audioPlaying = current == null ? WidgetsState.UNKNOWN : playing ? WidgetsState.YES : WidgetsState.NO;
        into.audioDetail = AudioSources.text(detail);
        into.audioFlags = flags | (live ? AudioSources.FLAG_LIVE : 0);
    }

    boolean sameAs(@NonNull AudioSourceState o) {
        return sources.equals(o.sources) && eq(current, o.current) && playing == o.playing && eq(detail, o.detail)
                && live == o.live && flags == o.flags && eq(player, o.player);
    }

    private static boolean eq(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }

    /** For the log: kinds and counts, never a title or a station. */
    @NonNull
    @Override
    public String toString() {
        int ready = 0;
        for (AudioSourceRules.Source s : sources) if (s.ready == AudioSources.READY) ready++;
        return "audio{" + sources.size() + " sources, " + ready + " ready, current " + (current == null ? "none"
                : AudioSources.kindOf(current)) + (playing ? " playing" : "") + (live ? "" : " (kept)") + "}";
    }
}
