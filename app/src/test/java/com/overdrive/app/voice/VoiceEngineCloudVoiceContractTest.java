package com.overdrive.app.voice;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * Pins the cloud-voice start gate: the first audio waits for the driver's own speech after the
 * wake word (so the word's tail or dying music is never transcribed into a command), the gate
 * applies only to the cloud-voice provider, a turn the provider heard nothing in is said as
 * "not understood" and never runs a local command, a finished command closes the session after
 * its reply, and cloud voice has no barge-in.
 */
public class VoiceEngineCloudVoiceContractTest {

    private static final String ENGINE =
            "src/main/java/com/overdrive/app/voice/VoiceEngine.java";

    @Test
    public void theFirstAudioWaitsForTheDriver() throws Exception {
        String src = readProjectFile(ENGINE);
        String uplink = block(src, "    private void uplink(short[] pcm, int off, int n) {");
        assertTrue(uplink.contains("if (startGated) {"));
        assertTrue(uplink.contains("lastSpeechSample <= floor + START_TAIL_SAMPLES"));
        assertTrue(uplink.contains("else if (lastSpeechSample <= gatedAtSample)"));
        String tick = block(src, "    private void tickCloud(long now) {");
        assertTrue(tick.contains("!endpointSent && !startGated"));
        assertTrue(tick.contains("(!userSpoke || startGated)"));
    }

    @Test
    public void onlyCloudVoiceIsGated() throws Exception {
        String src = readProjectFile(ENGINE);
        String events = src.substring(src.indexOf(
                "    private final class SessionEvents implements VoiceSessionClient.Listener {"));
        String connected = events.substring(events.indexOf("public void onConnected(String provider) {"));
        connected = connected.substring(0, connected.indexOf("\n        }\n"));
        int gate = connected.indexOf("if (cloudVoice() && session != null) {");
        int release = connected.indexOf("session.releaseStart(gateUntilSpeech());");
        assertTrue(gate >= 0 && release > gate);
        assertTrue(block(src, "    private void startCloud(boolean replayUtterance) {")
                .contains("else if (cloudVoice()) {"));
    }

    @Test
    public void nothingHeardIsSaidAndNeverACommand() throws Exception {
        String src = readProjectFile(ENGINE);
        String events = src.substring(src.indexOf(
                "    private final class SessionEvents implements VoiceSessionClient.Listener {"));
        String noSpeech = events.substring(events.indexOf("public void onNoSpeech() {"));
        noSpeech = noSpeech.substring(0, noSpeech.indexOf("\n        }\n"));
        assertTrue(noSpeech.contains("R.string.voice_overlay_not_understood"));
        assertTrue(noSpeech.contains("followUpUntil > 0 || replySpeaking"));
        assertFalse(noSpeech.contains("executeLocal"));
        assertFalse(noSpeech.contains("startCloud"));
    }

    @Test
    public void theStartLeadReachesBackPastAShortFirstSyllable() throws Exception {
        String src = readProjectFile(ENGINE);
        assertTrue(src.contains("private static final int START_LEAD_SAMPLES = RATE;"));
        String uplink = block(src, "    private void uplink(short[] pcm, int off, int n) {");
        // The floor and the previous run's end still bound it, and the lead fits in the ring kept.
        assertTrue(uplink.contains(
                "long from = Math.max(Math.max(floor, previousRunEndSample),"
                        + " speechRunSample - START_LEAD_SAMPLES);"));
        assertTrue(src.contains("previousRunEndSample = lastSpeechSample"));
        assertTrue(src.contains("private final short[] cloudPcm = new short[RATE * 2];"));
    }

    @Test
    public void aFinishedCommandClosesAfterTheReply() throws Exception {
        String follow = block(readProjectFile(ENGINE), "    private void startFollowUp() {");
        int close = follow.indexOf("if (closeAfterReply) {");
        int window = follow.indexOf("followUpUntil =");
        assertTrue(close >= 0 && window > close);
    }

    @Test
    public void anUnheardAnswerReopensOneWindowInsteadOfFailing() throws Exception {
        String src = readProjectFile(ENGINE);
        String events = src.substring(src.indexOf(
                "    private final class SessionEvents implements VoiceSessionClient.Listener {"));
        String noSpeech = events.substring(events.indexOf("public void onNoSpeech() {"));
        noSpeech = noSpeech.substring(0, noSpeech.indexOf("\n        }\n"));
        int retry = noSpeech.indexOf("if (!followUpRetried) {");
        int failure = noSpeech.indexOf("failures.incrementAndGet();");
        assertTrue(retry >= 0);
        assertTrue(retry < failure);
        assertTrue(noSpeech.contains("followUpRetried = true;"));
        assertTrue(noSpeech.contains("startFollowUp();"));
        // The reopen is cued (input muted) only when a window really opened; the second miss is cued too.
        int followUp = noSpeech.indexOf("startFollowUp();");
        int wakeCue = noSpeech.indexOf(
                "mutedUntil = Math.max(mutedUntil, now + earcons.play(Earcons.WAKE, channel()) + CUE_SETTLE_MS);");
        assertTrue(followUp >= 0 && wakeCue > followUp);
        assertTrue(noSpeech.contains("if (followUpUntil > 0)"));
        int failCue = noSpeech.indexOf("earcons.play(Earcons.FAILURE");
        assertTrue(failCue >= 0 && failCue < noSpeech.indexOf("closeSession(\"cloud\");"));
        // Only after a reply was given; a first turn with nothing heard still fails as today.
        assertTrue(noSpeech.indexOf("turnReplyHeard || turnAnswered") < retry);
        // The flag is cleared for every new turn and once the driver was heard again.
        assertTrue(block(src, "    private void beginTurn(boolean manual, float gain) {")
                .contains("followUpRetried = false;"));
        String transcript = events.substring(
                events.indexOf("public void onInputTranscript(String partial, boolean done) {"));
        transcript = transcript.substring(0, transcript.indexOf("\n        }\n"));
        assertTrue(transcript.contains("followUpRetried = false;"));
    }

    @Test
    public void noBargeIn() throws Exception {
        assertTrue(block(readProjectFile(ENGINE), "    private void updateFullDuplex() {")
                .contains("cloudVoice()"));
    }

    // Otherwise the end of speech is never sent and the turn ends as cloud_no_speech
    // although the driver spoke.
    @Test
    public void openingTheGateEndsTheWait() throws Exception {
        String src = readProjectFile(ENGINE);
        String reopen = block(src, "    private void reopenUplink() {");
        assertTrue(reopen.contains("uplinkGated = false;"));
        assertTrue(reopen.contains("startGated = false;"));
        String reset = block(src, "    private void resetEndpoint() {");
        assertTrue(reset.contains("uplinkGated = false;"));
        assertTrue(reset.contains("startGated = false;"));
        String gate = block(src, "    private boolean gateUntilSpeech() {");
        assertTrue(gate.contains("uplinkGated = true;"));
        assertTrue(gate.contains("startGated = true;"));
    }

    // The second command in a row ended at once, because the first one's flag was still set.
    @Test
    public void aFinishedCommandDoesNotCloseTheNextTurn() throws Exception {
        String src = readProjectFile(ENGINE);
        String begin = block(src, "    private void beginTurn(boolean manual, float gain) {");
        int clear = begin.indexOf("closeAfterReply = false;");
        int open = begin.indexOf("openSession();");
        assertTrue(clear >= 0);
        assertTrue(open >= 0);
        assertTrue(clear < open);
    }

    private static String block(String src, String openingLine) {
        int start = src.indexOf(openingLine);
        assertTrue("missing " + openingLine.trim(), start >= 0);
        int bodyStart = start + openingLine.length();
        int end = src.indexOf("\n    }\n", bodyStart);
        assertTrue(end > bodyStart);
        return src.substring(bodyStart, end);
    }

    private static String readProjectFile(String relativePath) throws Exception {
        Path current = Paths.get("").toAbsolutePath();
        Path direct = current.resolve(relativePath);
        Path file = Files.exists(direct)
                ? direct : current.resolve("app").resolve(relativePath);
        if (!Files.exists(file)) {
            throw new AssertionError("Could not locate project file: " + relativePath);
        }
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
