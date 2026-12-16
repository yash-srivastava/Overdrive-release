package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.json.JSONObject;
import org.junit.Test;

/**
 * Remote cabin listening asks for Face ID or fingerprint like play-audio and speak: turning the
 * listener on, lifting Emergency disable, and opening /ws/cabin-audio (through a one-time ticket,
 * since a browser WebSocket can't send X-OD-StepUp). Turning on cabin audio in recordings asks
 * too. Turning things off never asks.
 */
public class CabinListenStepUpTest {

    @Test
    public void aTicketWorksOnceAndOnlyForTheSessionThatGotIt() {
        String ticket = CabinAudioWebSocket.issueTicket("fakeSessionAlpha");
        assertFalse(CabinAudioWebSocket.takeTicket(ticket + "x", "fakeSessionAlpha"));
        assertTrue(CabinAudioWebSocket.takeTicket(ticket, "fakeSessionAlpha"));
        assertFalse("a ticket is single use", CabinAudioWebSocket.takeTicket(ticket, "fakeSessionAlpha"));

        String other = CabinAudioWebSocket.issueTicket("fakeSessionAlpha");
        assertFalse("bound to its session", CabinAudioWebSocket.takeTicket(other, "fakeSessionBeta"));
        assertFalse("burnt by a wrong try", CabinAudioWebSocket.takeTicket(other, "fakeSessionAlpha"));

        assertFalse(CabinAudioWebSocket.takeTicket("", "fakeSessionAlpha"));
        assertFalse(CabinAudioWebSocket.takeTicket(null, "fakeSessionAlpha"));
    }

    @Test
    public void manyTicketsKeepTheNewest() {
        String oldest = CabinAudioWebSocket.issueTicket("fakeSessionAlpha");
        String newest = oldest;
        for (int i = 0; i < 40; i++) newest = CabinAudioWebSocket.issueTicket("fakeSessionAlpha");
        assertFalse(CabinAudioWebSocket.takeTicket(oldest, "fakeSessionAlpha"));
        assertTrue(CabinAudioWebSocket.takeTicket(newest, "fakeSessionAlpha"));
    }

    @Test
    public void settingsAskBeforeSavingOnlyWhenTheyOpenTheMic() throws Exception {
        String api = read("app/src/main/java/com/overdrive/app/server/RemoteCommunicationApiHandler.java");
        int update = api.indexOf("private static void updateSettings(");
        int ask = api.indexOf("StepUpGate.requireBundle(\"cabinAudio\"", update);
        int save = api.indexOf("RemoteCommunicationSettings.update(", update);
        assertTrue("settings are not gated", update > 0 && ask > update && save > ask);
        String gate = api.substring(update, save);
        // Decided from the request, never from the stored value.
        assertTrue(gate.contains("boolean liftsKillSwitch = Boolean.FALSE.equals(emergency);"));
        assertTrue(gate.contains("boolean enablesListener = Boolean.TRUE.equals(listener);"));
        assertFalse(gate.contains("RemoteCommunicationSettings.load()"));
        assertTrue(gate.contains("VehicleControlApiHandler.isRemoteCaller()"));
        // The generic settings writer asks for this section too.
        String unified = read("app/src/main/java/com/overdrive/app/server/QualitySettingsApiHandler.java");
        int sections = unified.indexOf("STEP_UP_SECTIONS = java.util.Set.of(");
        int listed = unified.indexOf("\"remoteCommunication\"", sections);
        assertTrue("unified writer is not gated",
                sections > 0 && listed > sections && listed < unified.indexOf(';', sections));
        // The kill switch itself stays one tap away.
        int stop = api.indexOf("\"/api/communicate/emergency-stop\"");
        int stopEnd = api.indexOf("return true;", stop);
        assertFalse(api.substring(stop, stopEnd).contains("StepUpGate"));
    }

    @Test
    public void recordingCabinAudioAsksOnlyWhenTheRequestTurnsItOn() throws Exception {
        String api = read("app/src/main/java/com/overdrive/app/server/QualitySettingsApiHandler.java");
        int helper = api.indexOf("private static boolean mayRecordCabinAudio(");
        String gate = api.substring(helper, api.indexOf('}', helper));
        assertTrue(gate.contains("!VehicleControlApiHandler.isRemoteCaller()"));
        assertTrue(gate.contains(
                "StepUpGate.requireBundle(\"cabinAudio\", Messages.get(\"stepup.record_cabin_audio\"), out)"));
        // The Record Cabin Audio switch.
        int post = api.indexOf("private static void handleAudioRecordingPost(");
        int ask = api.indexOf("if (enabled && !mayRecordCabinAudio(out)) return;", post);
        int save = api.indexOf("UnifiedConfigManager.setRecording(", post);
        assertTrue("audio-recording is not gated", post > 0 && ask > post && save > ask);
        // The generic writer, for the recording section only, before anything is written.
        int unified = api.indexOf("private static void handleUnifiedConfigPost(");
        int sectionAsk = api.indexOf("if (\"recording\".equals(section) && data.optBoolean(\"audioEnabled\", false)\n"
                + "                    && !mayRecordCabinAudio(out)) {", unified);
        int write = api.indexOf("UnifiedConfigManager.updateSection(", unified);
        assertTrue("unified recording is not gated", unified > 0 && sectionAsk > unified && write > sectionAsk);
    }

    @Test
    public void theUpgradeNeedsATicketFromAGatedPost() throws Exception {
        String api = read("app/src/main/java/com/overdrive/app/server/RemoteCommunicationApiHandler.java");
        int route = api.indexOf("\"/api/communicate/listen-ticket\"");
        int ask = api.indexOf("StepUpGate.requireBundle(\"cabinAudio\"", route);
        int mint = api.indexOf("CabinAudioWebSocket.issueTicket(", route);
        assertTrue("ticket route is not gated", route > 0 && ask > route && mint > ask);

        String ws = read("app/src/main/java/com/overdrive/app/server/CabinAudioWebSocket.java");
        assertTrue(ws.contains("if (!VehicleControlApiHandler.isRemoteCaller() || !StepUpGate.anyGated()\n"
                + "                || StepUpGate.callerExempt()) return true;"));

        String server = read("app/src/main/java/com/overdrive/app/server/HttpServer.java");
        int branch = server.indexOf("wsPathOnly.equals(\"/ws/cabin-audio\")");
        int admits = server.indexOf("CabinAudioWebSocket.admits(", branch);
        int handle = server.indexOf("CabinAudioWebSocket.handle(", branch);
        assertTrue("upgrade is not checked", branch > 0 && admits > branch && handle > admits);

        String browser = read("app/src/main/assets/web/shared/cabin-audio.js");
        int fetch = browser.indexOf("fetch('/api/communicate/listen-ticket'");
        assertTrue(fetch > 0 && browser.indexOf("new WebSocket(websocketUrl(ticket))") > fetch);
        assertTrue(browser.contains("params.push('ticket=' + encodeURIComponent(ticket))"));
        assertTrue(read("app/src/main/assets/web/shared/auth.js").contains("cabinAudio: true"));
    }

    @Test
    public void everyPromptHasItsOwnText() throws Exception {
        JSONObject stepup = new JSONObject(read("app/src/main/assets/server-i18n/en.json"))
                .getJSONObject("stepup");
        for (String key : new String[] {
                "listen_to_the_cabin", "turn_off_emergency_disable", "turn_on_cabin_listener",
                "record_cabin_audio"}) {
            assertTrue(key, stepup.optString(key, "").length() > 0);
        }
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
