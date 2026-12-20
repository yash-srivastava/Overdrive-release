package com.overdrive.app.rails.widgets;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.app.audio.source.AudioSourceHub;
import com.overdrive.rails.CommandResult;
import com.overdrive.rails.widgets.AudioSources;
import com.overdrive.rails.widgets.WidgetsContract;
import com.overdrive.rails.widgets.WidgetsState;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * audiosrc: the widgets extension's side of core's audio-source model ({@link AudioSourceHub}): while a launcher shows a
 * Music card (WidgetsContract.INTEREST_AUDIO) it holds the hub's lease, so the hub follows the car, and each change of
 * the hub's state reads the feed again (WidgetsState.SECTION_AUDIO); the open picker
 * (WidgetsContract.INTEREST_AUDIO_PICKER) has the hub list what can play afresh. With no one asking, it holds nothing
 * and the last section sent stays. {@link #run} carries out WidgetsContract.ACTION_AUDIO_SOURCE.
 *
 * <p>Threads: {@link #interest}, {@link #fill} and {@link #stop} on the widgets worker; {@link #run} on the action
 * thread, which it holds until the switch reads back.
 */
final class AudioSection {
    private final AudioSourceHub hub;
    private final AudioSourceHub.Listener listener;
    @Nullable private AudioSourceHub.Lease lease;
    private boolean picker;

    /** [changed] runs on the hub's thread whenever the hub's state changes while a launcher asks for it. */
    AudioSection(@NonNull AudioSourceHub hub, @NonNull Runnable changed) {
        this.hub = hub;
        this.listener = s -> changed.run();
    }

    /** Worker: what the attached clients ask for together (their INTEREST_* bits). */
    void interest(int interest) {
        boolean audio = (interest & WidgetsContract.INTEREST_AUDIO) != 0;
        boolean pick = audio && (interest & WidgetsContract.INTEREST_AUDIO_PICKER) != 0;
        if (audio && lease == null) {
            hub.addListener(listener);
            lease = hub.acquire("launcher");
        } else if (!audio && lease != null) {
            lease.release();
            lease = null;
            hub.removeListener(listener);
        }
        if (pick != picker) {
            picker = pick;
            hub.setPicker(pick);
        }
    }

    /** Worker: the audio section as the hub has it now, while a launcher asks for it; otherwise [into] keeps its own. */
    void fill(@NonNull WidgetsState into) {
        com.overdrive.app.audio.source.AudioSourceState s = hub.state();
        // nothing decided yet (the hub reads on its own thread): what was sent before stays until it has
        if (lease != null && s != com.overdrive.app.audio.source.AudioSourceState.NONE) s.fill(into);
    }

    /** Worker: lets go of everything (the extension stops). */
    void stop() {
        interest(0);
    }

    static boolean handles(int action) {
        return action == WidgetsContract.ACTION_AUDIO_SOURCE;
    }

    static boolean valid(int action, int arg, @Nullable String text) {
        return action == WidgetsContract.ACTION_AUDIO_SOURCE && AudioSources.validId(text)
                && arg >= WidgetsContract.AUDIO_PLAY && arg <= WidgetsContract.AUDIO_PREVIOUS;
    }

    /** Action thread: plays source [id] ([key] AUDIO_PLAY) and waits for it to read back, or sends its transport [key]. */
    @NonNull
    RecordingControls.Outcome run(@NonNull String id, int key) {
        CountDownLatch over = new CountDownLatch(1);
        AtomicReference<int[]> end = new AtomicReference<>();
        AudioSourceHub.Done d = (phase, reason) -> {
            if (phase == CommandResult.PHASE_REQUESTED) return;
            end.set(new int[]{phase, reason});
            over.countDown();
        };
        if (key == WidgetsContract.AUDIO_PLAY) hub.select(id, d);
        else hub.transport(id, key, d);
        try {
            if (!over.await(WAIT_MS, TimeUnit.MILLISECONDS)) {
                return new RecordingControls.Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_TIMEOUT, "no answer");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new RecordingControls.Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_LOST, "interrupted");
        }
        int[] r = end.get();
        String kind = AudioSources.kindOf(id);
        return new RecordingControls.Outcome(r[0], r[1], r[0] == CommandResult.PHASE_CONFIRMED ? kind + " plays"
                : r[1] == CommandResult.REASON_UNSUPPORTED ? kind + " needs its app" : kind + " not switched (" + r[1] + ")");
    }

    /** Longer than the hub's own confirmation, so its answer always comes first. */
    private static final long WAIT_MS = 9_000L;
}
