package com.overdrive.app.voice;

import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;

import com.overdrive.app.camera.dilink5.DiLink5Platform;

import java.util.Locale;

/**
 * Routes the app's speech to the configured channel. DiLink 5 picks the route from the
 * AudioAttributes usage, so there the OEM stream ints would all land on the media channel; other
 * head units keep the stream types.
 */
public final class ChannelAudio {

    private ChannelAudio() {}

    /**
     * The {@link AudioAttributes#getUsage()} for {@code channel}, or -1 when the head unit keeps
     * its legacy stream for it.
     */
    static int usageFor(String channel, boolean routesByUsage) {
        if (!routesByUsage) return -1;
        String c = channel == null ? "" : channel.trim().toLowerCase(Locale.ROOT);
        if ("voice".equals(c)) return AudioAttributes.USAGE_ASSISTANT;
        if ("navigation".equals(c)) return AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE;
        return -1;
    }

    /**
     * Attributes that put {@code channel} on the right route, or null when the caller keeps its
     * legacy stream.
     */
    public static AudioAttributes attributesFor(String channel) {
        int usage = usageFor(channel, DiLink5Platform.isSelected());
        if (usage < 0) return null;
        return new AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
    }

    /** A focus request for {@code attributes} at {@code gain}. */
    public static AudioFocusRequest focusRequest(AudioAttributes attributes, int gain,
            AudioManager.OnAudioFocusChangeListener listener) {
        return new AudioFocusRequest.Builder(gain)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(listener)
                .build();
    }

    /** Puts a clip player on {@code channel}; call before setDataSource. */
    @SuppressWarnings("deprecation")
    static void route(MediaPlayer player, String channel) {
        AudioAttributes byUsage = attributesFor(channel);
        if (byUsage != null) {
            player.setAudioAttributes(byUsage);
            return;
        }
        int stream = Earcons.streamFor(channel);
        // Attributes then the direct stream type: OEM nav/voice streams need both.
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .setLegacyStreamType(stream)
                .build());
        player.setAudioStreamType(stream);
    }
}
