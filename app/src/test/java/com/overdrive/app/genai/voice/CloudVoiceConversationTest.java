package com.overdrive.app.genai.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.genai.GenAiRuntime;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * The hands-free conversation over scripted steps: a recording listener sees the events and the
 * tests wait on latches, so no test reaches a network or a vehicle command.
 */
public class CloudVoiceConversationTest {

    /** One block is 20 ms of 16 kHz PCM16 mono. */
    private static final int BLOCK_BYTES = 640;
    private static final int BLOCK_SAMPLES = BLOCK_BYTES / 2;
    private static final int END_SILENCE_MS = 400;
    private static final long WORKING_MS = 10_000L;
    private static final long BEAT_WORKING_MS = 50L;

    /** Loud audio, full scale. */
    private static final short LOUD = 10_000;
    /** 1500 ms of pre-roll, in samples. */
    private static final int PRE_ROLL = 24_000;
    /** Loud blocks that start speech (120 ms threshold) and quiet blocks that end it (400 ms). */
    private static final int LOUD_BLOCKS = 15;
    private static final int QUIET_BLOCKS = 25;

    // ── a normal turn ───────────────────────────────────────────────────────────

    @Test
    public void aNormalTurnSendsTheExpectedEventsInOrder() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hello", "on your way", true, true, audio(10_000));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            assertSequence(recording,
                    "speechStarted", "thinking:speech_stopped", "heard:hello", "thinking:",
                    "replied:on your way:true", "thinking:",
                    "audio:4800", "audio:4800", "audio:400", "listening");
            waitForIdle(conversation);
        } finally {
            conversation.close();
        }
    }

    @Test
    public void silenceSendsNothing() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hello", "ok", false, false, audio(100));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            for (int i = 0; i < 20; i++) {
                conversation.accept(block(0));
            }
            assertTrue("silence must not open a turn", recording.queue.isEmpty());
            assertFalse(conversation.busy());
        } finally {
            conversation.close();
        }
    }

    @Test
    public void longSilenceThenSpeechKeepsOnlyTheLastPreRoll() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hello", "ok", false, false, audio(100));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            // Eight seconds of silence: the pre-roll must stay capped at 1500 ms.
            for (int i = 0; i < 400; i++) {
                conversation.accept(block(0));
            }
            // Speech, then enough quiet to end the turn.
            for (int i = 0; i < LOUD_BLOCKS; i++) {
                conversation.accept(block(LOUD));
            }
            for (int i = 0; i < QUIET_BLOCKS; i++) {
                conversation.accept(block(0));
            }
            assertTrue("the turn must run", steps.transcribeEntered.await(3, TimeUnit.SECONDS));
            assertNotNull(steps.transcribed);
            int zeros = 0;
            while (zeros < steps.transcribed.length && steps.transcribed[zeros] == 0) zeros++;
            assertTrue("the pre-speech silence must be kept", zeros >= PRE_ROLL / 2);
            assertTrue("the long silence must not fill the buffer", zeros <= PRE_ROLL);
            assertTrue("the loud audio must be kept", steps.transcribed.length > zeros);
            assertTrue("the 8 s of silence must not all be kept", steps.transcribed.length < 41_000);
        } finally {
            conversation.close();
        }
    }

    @Test
    public void shortSyllablesAtTheStartOfATurnAreKept() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hello", "ok", false, false, audio(100));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            for (int i = 0; i < 100; i++) {
                conversation.accept(block(0)); // 2 s of silence
            }
            // Only short syllables: no unbroken 200 ms, so the start comes from the window.
            acceptBlocks(conversation, 20_000, 3); // 60 ms, its own amplitude
            acceptBlocks(conversation, 0, 6);      // 120 ms stop between syllables
            acceptBlocks(conversation, LOUD, 3);   // 60 ms
            acceptBlocks(conversation, 0, 6);
            acceptBlocks(conversation, LOUD, 3);   // 60 ms: the start is reached here
            for (int i = 0; i < QUIET_BLOCKS; i++) {
                conversation.accept(block(0));
            }
            assertTrue("the turn must run", steps.transcribeEntered.await(3, TimeUnit.SECONDS));
            short[] pcm = steps.transcribed;
            assertNotNull(pcm);
            int firstBurst = 0;
            for (short value : pcm) {
                if (value == 20_000) firstBurst++;
            }
            assertEquals("the first loud burst must reach the transcriber",
                    3 * BLOCK_SAMPLES, firstBurst);
            waitForIdle(conversation);
        } finally {
            conversation.close();
        }
    }

    @Test
    public void theCapEndsTheTurn() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hello", "ok", false, false, audio(100));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            // 30 s of loud audio ends the turn at the cap, before any end-of-speech silence.
            for (int i = 0; i < 1_500; i++) {
                conversation.accept(block(LOUD));
            }
            assertTrue("the cap must end the turn", steps.transcribeEntered.await(3, TimeUnit.SECONDS));
        } finally {
            conversation.close();
        }
    }

    @Test
    public void audioDuringATurnIsDropped() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hello", "ok", false, false, audio(100));
        steps.blockTranscribe = true;
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            assertTrue("the step must be blocked", steps.transcribeEntered.await(3, TimeUnit.SECONDS));
            assertTrue(conversation.busy());
            // More audio while busy is dropped, so the assistant never hears itself.
            for (int i = 0; i < 20; i++) {
                conversation.accept(block(LOUD));
            }
            assertEquals("no second turn is opened", 1, steps.transcribeCalls);
            steps.text = "hi";
            steps.blockTranscribe = false;
            waitForIdle(conversation);
            assertEquals("no second turn is opened", 1, steps.transcribeCalls);
        } finally {
            conversation.close();
        }
    }

    // ── endOfSpeech() with and without speech ───────────────────────────────────

    @Test
    public void endOfSpeechEndsATurn() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hi", "ok", false, false, audio(100));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            for (int i = 0; i < LOUD_BLOCKS; i++) {
                conversation.accept(block(LOUD));
            }
            conversation.endOfSpeech();
            assertSequence(recording,
                    "speechStarted", "thinking:speech_stopped", "heard:hi", "thinking:",
                    "replied:ok:false", "thinking:", "audio:100", "listening");
            waitForIdle(conversation);
        } finally {
            conversation.close();
        }
    }

    @Test
    public void endOfSpeechWithoutSpeechOnlyResets() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hi", "ok", false, false, audio(100));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            conversation.endOfSpeech();
            assertSequence(recording, "notHeard", "listening");
            assertEquals("no turn runs", 0, steps.transcribeCalls);
        } finally {
            conversation.close();
        }
    }

    // ── transcripts that never reach reply() ────────────────────────────────────

    @Test
    public void anEmptyTranscriptIsNotHeard() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("", "ok", false, false, audio(100));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            assertSequence(recording,
                    "speechStarted", "thinking:speech_stopped", "notHeard", "listening");
            assertEquals("no chat request", 0, steps.replyCalls);
            waitForIdle(conversation);
        } finally {
            conversation.close();
        }
    }

    @Test
    public void aPunctuationOnlyTranscriptIsNotHeard() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("?! …", "ok", false, false, audio(100));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            assertSequence(recording,
                    "speechStarted", "thinking:speech_stopped", "notHeard", "listening");
            assertEquals("no chat request", 0, steps.replyCalls);
            waitForIdle(conversation);
        } finally {
            conversation.close();
        }
    }

    @Test
    public void aFailedTranscriptionIsNotHeard() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps(null, "ok", false, false, audio(100));
        steps.transcribeFailure = new GenAiRuntime.GenAiException(500, "provider_error", "down");
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            assertSequence(recording,
                    "speechStarted", "thinking:speech_stopped", "notHeard", "listening");
            assertEquals("no chat request", 0, steps.replyCalls);
            waitForIdle(conversation);
        } finally {
            conversation.close();
        }
    }

    @Test
    public void aPassingOutageIsTriedOnceMore() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hello", "ok", false, false, audio(100));
        steps.transcribeFailureOnce =
                new GenAiRuntime.GenAiException(503, "provider_unreachable", "down");
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            waitForIdle(conversation);
            assertEquals(2, steps.transcribeCalls);
            assertEquals(1, steps.replyCalls);
            assertFalse(recording.failed);
        } finally {
            conversation.close();
        }
    }

    @Test
    public void aLastingOutageIsTriedOnlyTwice() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hello", "ok", false, false, audio(100));
        steps.transcribeFailure =
                new GenAiRuntime.GenAiException(503, "provider_unreachable", "down");
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            waitForIdle(conversation);
            assertEquals(2, steps.transcribeCalls);
            assertEquals(0, steps.replyCalls);
        } finally {
            conversation.close();
        }
    }

    @Test
    public void onlyPassingFailuresAreRetried() throws Exception {
        assertTrue(CloudVoiceConversation.transientTranscriptionFailure(
                new GenAiRuntime.GenAiException(503, "provider_unreachable", "down")));
        assertTrue(CloudVoiceConversation.transientTranscriptionFailure(
                new GenAiRuntime.GenAiException(0, "provider_unreachable", "down")));
        // A status alone is never retried: the runtime maps provider errors to a final code.
        assertFalse(CloudVoiceConversation.transientTranscriptionFailure(
                new GenAiRuntime.GenAiException(502, "provider_error", "down")));
        assertFalse(CloudVoiceConversation.transientTranscriptionFailure(
                new GenAiRuntime.GenAiException(503, "provider_error", "down")));
        assertFalse(CloudVoiceConversation.transientTranscriptionFailure(
                new GenAiRuntime.GenAiException(504, "provider_error", "down")));
        assertFalse(CloudVoiceConversation.transientTranscriptionFailure(
                new GenAiRuntime.GenAiException(404, "provider_error", "down")));
        assertFalse(CloudVoiceConversation.transientTranscriptionFailure(
                new GenAiRuntime.GenAiException(401, "unauthorized", "no")));
        assertFalse(CloudVoiceConversation.transientTranscriptionFailure(
                new GenAiRuntime.GenAiException(429, "rate_limited", "slow down")));
        assertFalse(CloudVoiceConversation.transientTranscriptionFailure(
                new GenAiRuntime.GenAiException(500, "provider_error", "down")));
        assertFalse(CloudVoiceConversation.transientTranscriptionFailure(
                new GenAiRuntime.GenAiException(503, "stt_invalid_reply", "unreadable")));
        assertFalse(CloudVoiceConversation.transientTranscriptionFailure(null));
    }

    @Test
    public void aSlowFailureIsNotRetried() throws Exception {
        GenAiRuntime.GenAiException passing =
                new GenAiRuntime.GenAiException(503, "provider_unreachable", "down");
        assertTrue(CloudVoiceConversation.retriesTranscription(passing, 0));
        assertTrue(CloudVoiceConversation.retriesTranscription(passing, 5_000));
        assertFalse(CloudVoiceConversation.retriesTranscription(passing, 5_001));
        GenAiRuntime.GenAiException refusal =
                new GenAiRuntime.GenAiException(401, "unauthorized", "no");
        assertFalse(CloudVoiceConversation.retriesTranscription(refusal, 0));
    }

    @Test
    public void closingDuringTheRetryPauseStopsTheRetry() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hello", "ok", false, false, audio(100));
        steps.transcribeFailure =
                new GenAiRuntime.GenAiException(503, "provider_unreachable", "down");
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            assertTrue("the first attempt must start",
                    steps.transcribeEntered.await(3, TimeUnit.SECONDS));
            conversation.close();
            Thread.sleep(600);
            assertEquals(1, steps.transcribeCalls);
        } finally {
            conversation.close();
        }
    }

    // ── failures that end the conversation ──────────────────────────────────────

    @Test
    public void a401EndsTheConversation() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps(null, "ok", false, false, audio(100));
        steps.transcribeFailure = new GenAiRuntime.GenAiException(401, "unauthorized", "no");
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            assertSequence(recording,
                    "speechStarted", "thinking:speech_stopped", "failed:unauthorized:no");
            // Nothing more is accepted after failed(...): more audio opens no second turn.
            for (int i = 0; i < 40; i++) {
                conversation.accept(block(LOUD));
            }
            waitForIdle(conversation);
            assertEquals("the second turn never runs", 1, steps.transcribeCalls);
        } finally {
            conversation.close();
        }
    }

    @Test
    public void threeFailuresInARowEndItAndAGoodOneResetsTheCount() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps(null, "ok", false, false, audio(100));
        steps.transcribeFailure = new GenAiRuntime.GenAiException(500, "provider_error", "down");
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            // Two failures: notHeard, the count does not reach three.
            feedTurn(conversation);
            feedTurn(conversation);
            waitForIdle(conversation);
            assertEquals(2, steps.transcribeCalls);
            assertFalse("two failures must not end it", recording.failed);

            // A good one in between resets the count.
            steps.transcribeFailure = null;
            steps.text = "hi";
            feedTurn(conversation);
            waitForIdle(conversation);
            assertEquals(3, steps.transcribeCalls);
            assertFalse("a good transcript resets the count", recording.failed);

            // Three failures in a row now end it.
            steps.transcribeFailure = new GenAiRuntime.GenAiException(500, "provider_error", "down");
            feedTurn(conversation);
            feedTurn(conversation);
            feedTurn(conversation);
            waitForIdle(conversation);
            assertTrue("three in a row end it", recording.failed);
            assertEquals(6, steps.transcribeCalls);
        } finally {
            conversation.close();
        }
    }

    @Test
    public void aChatFailureFailsAndReplyRunsOnce() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hi", "ok", false, false, audio(100));
        steps.replyFailure = new GenAiRuntime.GenAiException(500, "provider_error", "down");
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            assertSequence(recording,
                    "speechStarted", "thinking:speech_stopped", "heard:hi", "thinking:",
                    "failed:provider_error:down");
            waitForIdle(conversation);
            assertEquals("the request is never repeated", 1, steps.replyCalls);
        } finally {
            conversation.close();
        }
    }

    // ── a failed speak goes on ──────────────────────────────────────────────────

    @Test
    public void aFailedSpeakGoesOn() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hi", "ok", false, false, audio(100));
        steps.speakFailure = new GenAiRuntime.GenAiException(500, "provider_error", "down");
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            assertSequence(recording,
                    "speechStarted", "thinking:speech_stopped", "heard:hi", "thinking:",
                    "replied:ok:false", "thinking:", "speechUnavailable:provider_error", "listening");
            // The reply and the car action already happened, so the conversation goes on.
            feedTurn(conversation);
            waitForIdle(conversation);
            assertEquals("the next turn still runs", 2, steps.transcribeCalls);
        } finally {
            conversation.close();
        }
    }

    // ── an empty reply, with and without a command ──────────────────────────────

    @Test
    public void anEmptyReplyWithoutACommandIsNotHeard() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hi", "", false, false, audio(100));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            assertSequence(recording,
                    "speechStarted", "thinking:speech_stopped", "heard:hi", "thinking:",
                    "notHeard", "listening");
            waitForIdle(conversation);
        } finally {
            conversation.close();
        }
    }

    @Test
    public void anEmptyReplyWithACommandIsReplied() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hi", "", true, true, audio(100));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            assertSequence(recording,
                    "speechStarted", "thinking:speech_stopped", "heard:hi", "thinking:",
                    "replied::true", "listening");
            waitForIdle(conversation);
        } finally {
            conversation.close();
        }
    }

    // ── the working beat ────────────────────────────────────────────────────────

    @Test
    public void aWorkingBeatWhileAStepIsBlockedAndNoneAfter() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hi", "ok", false, false, audio(100));
        steps.blockTranscribe = true;
        CloudVoiceConversation conversation = new CloudVoiceConversation(
                steps.transcriber, steps.replier, steps.speaker, recording,
                END_SILENCE_MS, BEAT_WORKING_MS, new GenAiRuntime.Cancellation(), null);
        try {
            feedTurn(conversation);
            // A beat must come while the step is blocked.
            assertTrue("a beat must come while the step is blocked",
                    recording.await("thinking:working", 3, TimeUnit.SECONDS));
            steps.text = "hi";
            steps.blockTranscribe = false;
            waitForIdle(conversation);
            List<String> rest = recording.drainTo();
            int heard = indexOf(rest, "heard:hi");
            assertTrue("the turn must reach the reply", heard >= 0);
            // The normal finish follows heard:hi; earlier working beats may stand before it.
            String[] tail = {"heard:hi", "thinking:", "replied:ok:false", "thinking:",
                    "audio:100", "listening"};
            assertEquals("no beat after the step is done", tail.length, rest.size() - heard);
            for (int i = 0; i < tail.length; i++) {
                assertEquals("event " + i, tail[i], rest.get(heard + i));
            }
            // No beat after the turn: the queue stays empty for three beat intervals.
            Thread.sleep(3 * BEAT_WORKING_MS);
            assertTrue("no beat after the turn", recording.queue.isEmpty());
        } finally {
            conversation.close();
        }
    }

    // ── close() during each of the three steps ──────────────────────────────────

    @Test
    public void closeDuringTranscribeGivesNoMoreEventsAndCancels() throws Exception {
        closeDuringStep(new Recording(), new Steps("hi", "ok", false, false, audio(100)),
                Step.TRANSCRIBE);
    }

    @Test
    public void closeDuringReplyGivesNoMoreEventsAndCancels() throws Exception {
        closeDuringStep(new Recording(), new Steps("hi", "ok", false, false, audio(100)),
                Step.REPLY);
    }

    @Test
    public void closeDuringSpeakGivesNoMoreEventsAndCancels() throws Exception {
        closeDuringStep(new Recording(), new Steps("hi", "ok", false, false, audio(100)),
                Step.SPEAK);
    }

    private void closeDuringStep(Recording recording, Steps steps, Step step) throws Exception {
        GenAiRuntime.Cancellation cancellation = new GenAiRuntime.Cancellation();
        CloudVoiceConversation conversation = new CloudVoiceConversation(
                steps.transcriber, steps.replier, steps.speaker, recording,
                END_SILENCE_MS, WORKING_MS, cancellation, null);
        try {
            step.block(steps);
            feedTurn(conversation);
            assertTrue("the step must be blocked", step.entered(steps).await(3, TimeUnit.SECONDS));
            recording.drainNow();
            conversation.close();
            step.release(steps);
            assertTrue("the step must finish", step.finished(steps).await(3, TimeUnit.SECONDS));
            waitForIdle(conversation);
            assertFalse(conversation.busy());
            assertTrue("nothing comes after close()", recording.queue.isEmpty());
            assertTrue(cancellation.isCancelled());
        } finally {
            conversation.close();
        }
    }

    // ── a throwing listener ─────────────────────────────────────────────────────

    @Test
    public void aThrowingListenerDoesNotKillTheTurnOrLeaveBusySet() throws Exception {
        Recording recording = new Recording();
        recording.throwOn = "replied";
        Steps steps = new Steps("hi", "ok", false, false, audio(100));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            // The turn still finishes and busy clears even though the listener threw.
            assertTail(conversation, recording, "thinking:", "audio:100", "listening");
        } finally {
            conversation.close();
        }
    }

    // ── the next turn works after one ───────────────────────────────────────────

    @Test
    public void theNextTurnWorksAfterOne() throws Exception {
        Recording recording = new Recording();
        Steps steps = new Steps("hi", "ok", false, false, audio(100));
        CloudVoiceConversation conversation = newConversation(recording, steps);
        try {
            feedTurn(conversation);
            feedTurn(conversation);
            waitForIdle(conversation);
            assertEquals("both turns run", 2, steps.transcribeCalls);
            assertEquals("both replies run", 2, steps.replyCalls);
        } finally {
            conversation.close();
        }
    }

    // ── asksQuestion() ──────────────────────────────────────────────────────────

    @Test
    public void asksQuestionLooksAtTheLastMeaningfulCharacter() {
        assertTrue(CloudVoiceConversation.asksQuestion("Which one?"));
        assertTrue(CloudVoiceConversation.asksQuestion("Which one? "));
        assertTrue(CloudVoiceConversation.asksQuestion("(Which one?)"));
        assertTrue(CloudVoiceConversation.asksQuestion("x" + (char) 0xFF1F));
        assertTrue(CloudVoiceConversation.asksQuestion("x" + (char) 0x061F));
        assertTrue(CloudVoiceConversation.asksQuestion("x" + (char) 0x037E));
        assertFalse(CloudVoiceConversation.asksQuestion(null));
        assertFalse(CloudVoiceConversation.asksQuestion(""));
        assertFalse(CloudVoiceConversation.asksQuestion("Done."));
        assertFalse(CloudVoiceConversation.asksQuestion("Why? Because."));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private static CloudVoiceConversation newConversation(Recording recording, Steps steps) {
        return new CloudVoiceConversation(steps.transcriber, steps.replier, steps.speaker,
                recording, END_SILENCE_MS, WORKING_MS, new GenAiRuntime.Cancellation(), null);
    }

    /**
     * Feeds one full turn of audio: loud enough to start speech, then quiet enough to end it.
     * The turn is submitted on the reader thread; a blocked step keeps it busy.
     */
    private static void feedTurn(CloudVoiceConversation conversation) throws InterruptedException {
        waitForIdle(conversation);
        for (int i = 0; i < LOUD_BLOCKS; i++) {
            conversation.accept(block(LOUD));
        }
        for (int i = 0; i < QUIET_BLOCKS; i++) {
            conversation.accept(block(0));
        }
    }

    private static void acceptBlocks(CloudVoiceConversation conversation, int value, int blocks) {
        for (int i = 0; i < blocks; i++) {
            conversation.accept(block(value));
        }
    }

    private static void waitForIdle(CloudVoiceConversation conversation) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3_000L;
        while (conversation.busy() && System.currentTimeMillis() < deadline) {
            Thread.sleep(1);
        }
        assertFalse("the conversation must be idle", conversation.busy());
    }

    private static byte[] block(int value) {
        byte[] block = new byte[BLOCK_BYTES];
        for (int i = 0; i < BLOCK_SAMPLES; i++) {
            block[i * 2] = (byte) (value & 0xFF);
            block[i * 2 + 1] = (byte) ((value >> 8) & 0xFF);
        }
        return block;
    }

    private static byte[] audio(int length) {
        byte[] pcm = new byte[length];
        for (int i = 0; i < length; i++) {
            pcm[i] = (byte) (i & 0xFF);
        }
        return pcm;
    }

    private static int indexOf(List<String> events, String event) {
        for (int i = 0; i < events.size(); i++) {
            if (event.equals(events.get(i))) return i;
        }
        return -1;
    }

    private static void assertSequence(Recording recording, String... expected) throws Exception {
        List<String> actual = recording.pollExactly(expected.length);
        for (int i = 0; i < expected.length; i++) {
            assertEquals("event " + i, expected[i], actual.get(i));
        }
    }

    private static void assertTail(CloudVoiceConversation conversation, Recording recording,
            String... expected) throws Exception {
        waitForIdle(conversation);
        List<String> actual = recording.drainTo();
        assertTrue("the tail must be present", actual.size() >= expected.length);
        for (int i = 0; i < expected.length; i++) {
            assertEquals("event " + i, expected[i],
                    actual.get(actual.size() - expected.length + i));
        }
    }

    /** Which step a close test blocks. */
    private enum Step {
        TRANSCRIBE, REPLY, SPEAK;

        void block(Steps steps) {
            switch (this) {
                case TRANSCRIBE: steps.blockTranscribe = true; break;
                case REPLY: steps.blockReply = true; break;
                case SPEAK: steps.blockSpeak = true; break;
            }
        }

        void release(Steps steps) {
            switch (this) {
                case TRANSCRIBE: steps.blockTranscribe = false; break;
                case REPLY: steps.blockReply = false; break;
                case SPEAK: steps.blockSpeak = false; break;
            }
        }

        CountDownLatch entered(Steps steps) {
            switch (this) {
                case REPLY: return steps.replyEntered;
                case SPEAK: return steps.speakEntered;
                default: return steps.transcribeEntered;
            }
        }

        CountDownLatch finished(Steps steps) {
            switch (this) {
                case REPLY: return steps.replyFinished;
                case SPEAK: return steps.speakFinished;
                default: return steps.transcribeFinished;
            }
        }
    }

    /** Records each event as a short string; tests poll it with a time limit. */
    private static final class Recording implements CloudVoiceConversation.Listener {
        final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
        volatile boolean failed;
        String throwOn;

        /** Polls exactly {@code count} events, each within the 3 s limit. */
        List<String> pollExactly(int count) throws InterruptedException {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String event = queue.poll(3, TimeUnit.SECONDS);
                if (event == null) throw new AssertionError("timed out waiting for event " + i);
                out.add(event);
            }
            return out;
        }

        /** Takes everything already queued, without waiting. */
        List<String> drainTo() {
            List<String> out = new ArrayList<>();
            String event;
            while ((event = queue.poll()) != null) {
                out.add(event);
            }
            return out;
        }

        /** Consumes the events already queued, without a long wait. */
        void drainNow() throws InterruptedException {
            while (queue.poll(50, TimeUnit.MILLISECONDS) != null) {
                // drain
            }
        }

        /** True once {@code event} is seen; earlier events are discarded. */
        boolean await(String event, long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            while (System.nanoTime() < deadline) {
                String got = queue.poll(10, TimeUnit.MILLISECONDS);
                if (event.equals(got)) return true;
            }
            return false;
        }

        @Override
        public void speechStarted() {
            queue.add("speechStarted");
        }

        @Override
        public void thinking(String reason) {
            queue.add("thinking:" + reason);
        }

        @Override
        public void heard(String text) {
            queue.add("heard:" + text);
        }

        @Override
        public void notHeard() {
            queue.add("notHeard");
        }

        @Override
        public void replied(String text, boolean jobDone) {
            if ("replied".equals(throwOn)) throw new IllegalStateException("boom");
            queue.add("replied:" + text + ":" + jobDone);
        }

        @Override
        public void audio(byte[] pcm24k) {
            queue.add("audio:" + pcm24k.length);
        }

        @Override
        public void speechUnavailable(String code) {
            queue.add("speechUnavailable:" + code);
        }

        @Override
        public void listening() {
            queue.add("listening");
        }

        @Override
        public void failed(String code, String userMessage) {
            failed = true;
            queue.add("failed:" + code + ":" + userMessage);
        }
    }

    /** The three scripted steps; a flag blocks each step until the test releases it. */
    private static final class Steps {
        final CountDownLatch transcribeEntered = new CountDownLatch(1);
        final CountDownLatch replyEntered = new CountDownLatch(1);
        final CountDownLatch speakEntered = new CountDownLatch(1);
        final CountDownLatch transcribeFinished = new CountDownLatch(1);
        final CountDownLatch replyFinished = new CountDownLatch(1);
        final CountDownLatch speakFinished = new CountDownLatch(1);
        volatile int transcribeCalls;
        volatile int replyCalls;
        volatile short[] transcribed;
        volatile String text;
        volatile String replyText;
        volatile boolean commandRan;
        volatile boolean jobDone;
        volatile byte[] audio;
        volatile GenAiRuntime.GenAiException transcribeFailure;
        volatile GenAiRuntime.GenAiException transcribeFailureOnce;
        volatile GenAiRuntime.GenAiException replyFailure;
        volatile GenAiRuntime.GenAiException speakFailure;
        volatile boolean blockTranscribe;
        volatile boolean blockReply;
        volatile boolean blockSpeak;

        Steps(String text, String replyText, boolean commandRan, boolean jobDone, byte[] audio) {
            this.text = text;
            this.replyText = replyText;
            this.commandRan = commandRan;
            this.jobDone = jobDone;
            this.audio = audio;
        }

        final CloudVoiceConversation.Transcriber transcriber = (pcm, cancellation) -> {
            try {
                transcribeCalls++;
                transcribed = pcm;
                transcribeEntered.countDown();
                blockWhile(() -> blockTranscribe);
                GenAiRuntime.GenAiException once = transcribeFailureOnce;
                if (once != null) {
                    transcribeFailureOnce = null;
                    throw once;
                }
                if (transcribeFailure != null) throw transcribeFailure;
                return text;
            } finally {
                transcribeFinished.countDown();
            }
        };

        final CloudVoiceConversation.Replier replier = (heard, cancellation) -> {
            try {
                replyCalls++;
                replyEntered.countDown();
                blockWhile(() -> blockReply);
                if (replyFailure != null) throw replyFailure;
                return new CloudVoiceConversation.Reply(replyText, jobDone, commandRan);
            } finally {
                replyFinished.countDown();
            }
        };

        final CloudVoiceConversation.Speaker speaker = (spoken, cancellation) -> {
            try {
                speakEntered.countDown();
                blockWhile(() -> blockSpeak);
                if (speakFailure != null) throw speakFailure;
                return audio;
            } finally {
                speakFinished.countDown();
            }
        };

        private static void blockWhile(BooleanSupplier flag) {
            long deadline = System.currentTimeMillis() + 5_000L;
            while (flag.getAsBoolean()) {
                if (System.currentTimeMillis() > deadline) {
                    throw new AssertionError("the step was never released");
                }
                try {
                    Thread.sleep(5);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }
}
