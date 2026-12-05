package com.overdrive.app.services;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import org.junit.Test;

/** Pins the notification texts that must follow the app language after an upgrade or a switch. */
public class NotificationLanguageContractTest {

    @Test
    public void guardedChannelsAreReRegisteredSoTheirNameIsRefreshed() throws Exception {
        String overlay = read("overlay/MessageOverlayService.java");
        String voice = read("services/RemoteVoiceService.java");

        assertFalse(overlay.contains("getNotificationChannel(CHANNEL_ID)"));
        assertFalse(voice.contains("getNotificationChannel(CHANNEL_ID)"));
        assertTrue(overlay.contains("R.string.notif_channel_onscreen_messages"));
        assertTrue(voice.contains("R.string.notif_channel_remote_voice"));
    }

    @Test
    public void languagePickRepostsTheKeepaliveNotifications() throws Exception {
        String picker = read("ui/dialog/LanguagePickerDialog.kt");
        String keepalive = read("services/DaemonKeepaliveService.kt");

        assertTrue(picker.contains("DaemonKeepaliveService.relocalizeIfRunning()"));
        int hook = keepalive.indexOf("fun relocalizeIfRunning()");
        assertTrue(hook >= 0);
        String body = keepalive.substring(hook, keepalive.indexOf("private var wakeLock", hook));
        assertTrue(body.contains("s.createNotificationChannel()"));
        assertTrue(body.contains("s.createSummaryChannel()"));
        assertTrue(body.contains("notify(NOTIFICATION_ID, s.buildNotification())"));
        assertTrue(body.contains("s.postOrUpdateSummary()"));
    }

    private static String read(String path) throws Exception {
        return new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/overdrive/app/" + path)), StandardCharsets.UTF_8);
    }
}
