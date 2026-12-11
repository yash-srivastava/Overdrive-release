package com.overdrive.app.overlay;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.overdrive.app.audio.AppAudioCaptureController;

import org.json.JSONObject;

/**
 * Debug builds only: scripts the status pill's state on an emulator, which has no car (ACC is always off there).
 *
 * <pre>
 * am broadcast -a com.overdrive.app.debug.STATUS_OVERLAY_DEMO -n com.overdrive.app/.overlay.StatusOverlayDemoReceiver \
 *     --es state rec|prox|proxrec|fault|standby|off|accoff|core [--ez mic true] [--ez trip false] \
 *     [--ez tripActive false] [--es clip idle|recording|saved|failed] \
 *     [--ez capture true] [--ez listener true] [--es voice wake|hearing]
 * </pre>
 * {@code core} hands the pill back to core's /status. The microphone: {@code mic} is the recording's cabin audio
 * switch and {@code capture} its capture running, {@code listener} the web console's cabin listener, {@code voice}
 * the voice assistant's capture with only its wake word listening or hearing a command; with none of the last three
 * the real captures show.
 */
public final class StatusOverlayDemoReceiver extends BroadcastReceiver {
    private static final String TAG = "StatusOverlayDemo";

    @Override
    public void onReceive(Context context, Intent intent) {
        String state = intent.getStringExtra("state");
        if (state == null || "core".equals(state)) {
            StatusOverlayService.debugFakeStatus(null, null, 0, false);
            Log.i(TAG, "status pill: core's /status again");
            return;
        }
        try {
            JSONObject rec = new JSONObject();
            String mode = "CONTINUOUS";
            boolean recording = false;
            String gear = "D";
            boolean acc = true;
            switch (state) {
                case "rec": recording = true; break;
                case "prox": mode = "PROXIMITY_GUARD"; break;
                case "proxrec": mode = "PROXIMITY_GUARD"; recording = true; break;
                case "fault": break;
                case "standby": mode = "DRIVE_MODE"; gear = "P"; break;
                case "off": mode = "NONE"; break;
                case "accoff": acc = false; gear = "P"; break;
                default: Log.w(TAG, "unknown state " + state); return;
            }
            rec.put("configuredMode", mode);
            rec.put("isRecording", recording);
            rec.put("modeActive", recording);
            rec.put("pipelineRunning", true);
            rec.put("gear", gear);
            rec.put("accOn", acc);
            rec.put("wedged", false);
            rec.put("camViewActive", false);
            rec.put("bsCardShowing", false);
            JSONObject status = new JSONObject();
            status.put("status", "ok");
            status.put("acc", acc);
            status.put("recordingStatus", rec);
            JSONObject trip = new JSONObject();
            trip.put("enabled", intent.getBooleanExtra("trip", true));
            trip.put("tripActive", intent.getBooleanExtra("tripActive", true));
            status.put("tripStatus", trip);
            String clip = intent.getStringExtra("clip");
            JSONObject replay = new JSONObject();
            replay.put("configured", clip != null);
            replay.put("state", clip != null ? clip : "idle");
            replay.put("stateAgeMs", 0);
            status.put("replay", replay);
            Boolean mic = intent.hasExtra("mic") ? intent.getBooleanExtra("mic", false) : null;
            String voice = intent.getStringExtra("voice");
            // none of the three: the real captures (the web console's listener, say)
            int micUse = intent.hasExtra("capture") || intent.hasExtra("listener") || voice != null ? 0 : -1;
            if (intent.getBooleanExtra("capture", false)) micUse |= AppAudioCaptureController.MIC_RECORDING;
            if (intent.getBooleanExtra("listener", false)) micUse |= AppAudioCaptureController.MIC_LISTENER;
            if ("wake".equals(voice) || "hearing".equals(voice)) micUse |= AppAudioCaptureController.MIC_VOICE;
            StatusOverlayService.debugFakeStatus(status, mic, micUse, "hearing".equals(voice));
            StatusOverlayService.startIfPermitted(context);
            Log.i(TAG, "status pill: " + state + " mic=" + mic + " micUse=" + micUse + " voice=" + voice
                    + " clip=" + clip);
        } catch (Exception e) {
            Log.w(TAG, "demo failed: " + e.getMessage());
        }
    }
}
