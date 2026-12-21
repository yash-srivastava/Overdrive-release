package com.overdrive.app.rails.widgets;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.app.updater.UpdateNotice;
import com.overdrive.rails.CommandResult;
import com.overdrive.rails.widgets.WidgetsContract;
import com.overdrive.rails.widgets.WidgetsState;

import org.json.JSONObject;

/**
 * updnotice: the widgets extension's update section (WidgetsState.SECTION_UPDATE) and its install
 * (WidgetsContract.ACTION_UPDATE), for the OverDrive Launcher's update notice. The section carries core's offer
 * ({@link UpdateNotice#shown}) and, with it, the progress of an install ({@link UpdateNotice#lastProgress}); nothing
 * without an offer. The install is the main app's Update button's own INSTALL_UPDATE, only for the version offered and
 * only while the launcher sees the car parked; a start it refuses says why through the section's progress.
 */
final class UpdateControls {
    /** What the update section and its install read and do in the daemon. */
    interface Core {
        @Nullable UpdateNotice.Offer offer();

        @Nullable UpdateNotice.Progress progress();

        /** An attached launcher sees the car on and parked. */
        boolean parked();

        /** The app's Update button's install (INSTALL_UPDATE); its reply. Blocks for the release check. */
        JSONObject install() throws Exception;

        /** The install couldn't start, for {@code reason}: the section says so. */
        void failed(@NonNull String reason);

        /** An install is being started: the section says so at once (before the release check). */
        void queued();
    }

    private UpdateControls() {}

    /** The section for the widgets feed: the offer and its install's progress, or nothing. */
    static void fill(@NonNull Core core, @NonNull WidgetsState out) {
        out.reset(WidgetsState.SECTION_UPDATE);
        UpdateNotice.Offer o = core.offer();
        if (o == null) return;
        out.updateVersion = o.version;
        out.updateNotes = o.notesHash;
        for (String line : o.lines) {
            if (out.updateLineCount < WidgetsState.UPDATE_LINES) out.updateLines[out.updateLineCount++] = line;
        }
        UpdateNotice.Progress p = core.progress();
        if (p == null) return;
        out.updatePhase = p.phase;
        out.updatePercent = p.phase == WidgetsState.UPDATE_DOWNLOADING && p.percent >= 0 && p.percent <= 100
                ? p.percent : WidgetsState.UNKNOWN;
        out.updateMessage = WidgetsContract.updateText(p.message, WidgetsContract.UPDATE_MESSAGE_MAX);
    }

    static boolean handles(int action) {
        return action == WidgetsContract.ACTION_UPDATE;
    }

    static boolean valid(int action, int arg, @Nullable String text) {
        return action == WidgetsContract.ACTION_UPDATE && WidgetsContract.validUpdateVersion(text);
    }

    /** Installs {@code version} the way the app's Update button does, if it is the one offered and the car is parked. */
    static RecordingControls.Outcome run(@NonNull Core core, @NonNull String version) {
        UpdateNotice.Offer o = core.offer();
        if (o == null || !o.version.equals(version)) {
            return new RecordingControls.Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_INVALID,
                    o == null ? "no update offered" : "offered " + o.version);
        }
        if (!core.parked()) {
            return new RecordingControls.Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_BLOCKED, "not parked");
        }
        // the sheet shows this attempt at once, not an earlier failure's words; an install under way keeps its progress
        UpdateNotice.Progress was = core.progress();
        if (was == null || was.phase < WidgetsState.UPDATE_QUEUED || was.phase > WidgetsState.UPDATE_INSTALLING) core.queued();
        JSONObject reply;
        try {
            reply = core.install();
        } catch (Throwable t) {
            String why = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            core.failed(why);
            return new RecordingControls.Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_FAILED, why);
        }
        if (reply.optBoolean("success", false) || "scheduled".equals(reply.optString("status", ""))) {
            return new RecordingControls.Outcome(CommandResult.PHASE_CONFIRMED, CommandResult.REASON_OK, "scheduled");
        }
        // another surface's install runs: the sheet follows that one's progress, as the app's dialog does
        if ("update_in_progress".equals(reply.optString("code", ""))) {
            return new RecordingControls.Outcome(CommandResult.PHASE_CONFIRMED, CommandResult.REASON_OK,
                    "already under way");
        }
        String error = reply.optString("error", "");
        if (error.isEmpty()) error = "the update did not start";
        core.failed(error);
        return new RecordingControls.Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_FAILED, error);
    }

    static final Core DAEMON = new Core() {
        @Override
        public UpdateNotice.Offer offer() {
            return UpdateNotice.shown();
        }

        @Override
        public UpdateNotice.Progress progress() {
            return UpdateNotice.lastProgress();
        }

        @Override
        public boolean parked() {
            return com.overdrive.app.rails.host.RailsHost.launcherSeesParkedOn();
        }

        @Override
        public JSONObject install() throws Exception {
            return com.overdrive.app.server.SurveillanceIpcServer.installUpdate();
        }

        @Override
        public void failed(@NonNull String reason) {
            UpdateNotice.progress("error", -1, com.overdrive.app.server.Messages.get("messages.update_install_failed"),
                    reason);
        }

        @Override
        public void queued() {
            UpdateNotice.progress("queued", 0, com.overdrive.app.server.Messages.get("messages.update_queued"), null);
        }
    };
}
