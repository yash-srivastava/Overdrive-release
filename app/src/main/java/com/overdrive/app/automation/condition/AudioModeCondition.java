package com.overdrive.app.automation.condition;

import android.content.Context;
import android.media.AudioManager;

import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.automation.value.StringValue;
import com.overdrive.app.automation.value.Value;

/**
 * Condition: Android's audio mode right now: "normal", "ringtone" (a call is ringing),
 * "in_call" or "in_communication" (a call is in progress). Read LIVE (AudioManager.getMode)
 * when the condition is evaluated; CONDITION-ONLY.
 *
 * <p>Example: a mapped key + audio mode == normal -> open a dialer window; while a call rings
 * or runs, the same automation does nothing and the car handles the call as before.
 */
public class AudioModeCondition extends EventCondition {
    public static final String TYPE = "audioMode";

    public AudioModeCondition() {
        super(new Label(TYPE, "automation.audio_mode"), "automation.audio_mode_description",
                new EnumType(new Label("state", "automation.state"),
                        new Label("normal", "automation.audio_mode_normal"),
                        new Label("ringtone", "automation.audio_mode_ringtone"),
                        new Label("in_call", "automation.audio_mode_in_call"),
                        new Label("in_communication", "automation.audio_mode_in_communication")));
    }

    @Override
    public boolean canTrigger() { return false; }

    public static Value liveValue(EventData key) {
        try {
            Context ctx = com.overdrive.app.daemon.CameraDaemon.getAppContext();
            if (ctx == null) return null;
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            switch (am.getMode()) {
                case AudioManager.MODE_RINGTONE: return new StringValue("ringtone");
                case AudioManager.MODE_IN_CALL: return new StringValue("in_call");
                case AudioManager.MODE_IN_COMMUNICATION: return new StringValue("in_communication");
                default: return new StringValue("normal");
            }
        } catch (Throwable t) {
            return null;
        }
    }
}
