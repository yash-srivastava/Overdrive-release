package com.overdrive.app.genai.voice;

import com.overdrive.app.genai.GenAiConfig;
import com.overdrive.app.genai.GenAiRuntime;
import com.overdrive.app.genai.GenAiText;
import com.overdrive.app.logging.DaemonLogger;

import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * One hands-free conversation turn at a time: 16 kHz PCM16 mono in from one reader thread,
 * events and reply audio out from the turn's own thread.
 *
 * <p>This joins the three steps and nothing else; no socket lives here. The reader asks for a
 * turn, a turn runs transcribe, reply and speak in order, and a listener hears about it. A test
 * scripts the three steps, so it needs no network and cannot reach a vehicle command. Nothing
 * heard, said or recorded is logged.
 */
public final class CloudVoiceConversation {

    /** The events a session sees; all callbacks happen on the conversation's threads. */
    public interface Listener {
        void speechStarted();

        void thinking(String reason);

        void heard(String text);

        /** Nothing usable was heard; listening() always follows unless the conversation ended. */
        void notHeard();

        void replied(String text, boolean jobDone);

        void audio(byte[] pcm24k);

        void speechUnavailable(String code);

        void listening();

        void failed(String code, String userMessage);
    }

    /** The transcription step; a test stands in for it. */
    interface Transcriber {
        String transcribe(short[] pcm16k, GenAiRuntime.Cancellation cancellation)
                throws GenAiRuntime.GenAiException;
    }

    /** The chat step together with the outcome of the turn's car work. */
    interface Replier {
        Reply reply(String heard, GenAiRuntime.Cancellation cancellation)
                throws GenAiRuntime.GenAiException;
    }

    /** The speech step; a test stands in for it. */
    interface Speaker {
        byte[] speak(String text, GenAiRuntime.Cancellation cancellation)
                throws GenAiRuntime.GenAiException;
    }

    /** One reply and what the car did in that turn. */
    static final class Reply {
        final String text;
        final boolean jobDone;
        final boolean commandRan;

        Reply(String text, boolean jobDone, boolean commandRan) {
            this.text = text == null ? "" : text;
            this.jobDone = jobDone;
            this.commandRan = commandRan;
        }
    }

    private static final DaemonLogger logger = DaemonLogger.getInstance("CloudVoice");

    static final int SAMPLE_RATE = 16_000;
    /** The most audio one turn keeps, in samples. */
    static final int MAX_TURN_SAMPLES = 30 * SAMPLE_RATE;
    /** Audio kept from before speech was detected, so the first word is not cut. */
    static final int PRE_ROLL_SAMPLES = SAMPLE_RATE * 600 / 1000;
    /** One audio event's size at the output rate. */
    static final int AUDIO_CHUNK_BYTES = 4800;
    /** Input is looked at in slices this large, so one call ends within a slice. */
    private static final int SLICE_BYTES = 320 * 2;
    /** How often a long step repeats its working note. */
    static final long DEFAULT_WORKING_MS = 4_000L;
    /** Consecutive failed transcriptions that end the conversation. */
    static final int MAX_TRANSCRIPTION_FAILURES = 3;
    /** The pause before the one retry of a transcription that failed transiently. */
    static final long TRANSCRIBE_RETRY_MS = 300L;
    /** A transcription failure that took longer than this is not sent again: the driver has waited long enough. */
    static final long TRANSCRIBE_RETRY_WITHIN_MS = 5_000L;

    private final Object lock = new Object();
    /** Held for one listener call at a time, so close() can wait for the last event out. */
    private final Object eventLock = new Object();
    private final Endpointer endpointer;
    private final Transcriber transcriber;
    private final Replier replier;
    private final Speaker speaker;
    private final Listener listener;
    private final long workingMs;
    private final GenAiRuntime.Cancellation cancellation;
    private final Runnable onClose;

    private final short[] preroll = new short[PRE_ROLL_SAMPLES];
    private int prerollLength;
    private short[] turnBuffer = new short[0];
    private int turnLength;

    private final ExecutorService turns = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "CloudVoiceTurn");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledExecutorService beats = Executors.newSingleThreadScheduledExecutor(
            runnable -> {
                Thread thread = new Thread(runnable, "CloudVoiceBeat");
                thread.setDaemon(true);
                return thread;
            });

    private volatile boolean closed;
    private boolean ended;
    private boolean busy;
    private int turnCounter;
    private int beatGeneration;
    private int transcriptionFailures;

    /** Test constructor: the three steps are scripted and the working interval is set here. */
    CloudVoiceConversation(Transcriber transcriber, Replier replier, Speaker speaker,
            Listener listener, int endSilenceMs, long workingMs,
            GenAiRuntime.Cancellation cancellation, Runnable onClose) {
        this.transcriber = transcriber;
        this.replier = replier;
        this.speaker = speaker;
        this.listener = listener;
        this.endpointer = new Endpointer(SAMPLE_RATE, Math.max(0, endSilenceMs));
        this.workingMs = workingMs;
        this.cancellation = cancellation == null
                ? new GenAiRuntime.Cancellation() : cancellation;
        this.onClose = onClose;
    }

    /** Builds the real steps; the server that maps the events is not part of this class. */
    public static CloudVoiceConversation create(GenAiRuntime runtime, GenAiConfig config,
            String instructions, String sessionId, String language, boolean stepUpExempt,
            int endSilenceMs, Listener listener) {
        GenAiRuntime.Cancellation cancellation = new GenAiRuntime.Cancellation();
        CloudSpeech speech = new CloudSpeech(runtime, config.cloudVoice, language);
        VoiceCommandRunner commands = new VoiceCommandRunner(sessionId, language, stepUpExempt);
        VoiceChat chat = new VoiceChat(
                body -> runtime.postChat(body, cancellation),
                commands, config.model, config.maxOutputTokens, instructions);
        Replier replier = new Replier() {
            @Override
            public Reply reply(String heard, GenAiRuntime.Cancellation token)
                    throws GenAiRuntime.GenAiException {
                String text = chat.reply(heard, token);
                return new Reply(text, chat.jobDone(), chat.commandRan());
            }
        };
        return new CloudVoiceConversation(speech::transcribe, replier, speech::speak,
                listener, endSilenceMs, DEFAULT_WORKING_MS, cancellation, commands::close);
    }

    /**
     * One block of 16 kHz PCM16 little-endian mono from the session's single reader thread.
     * It returns quickly; a finished turn is handled on its own thread.
     */
    public void accept(byte[] pcm16k) {
        if (pcm16k == null) return;
        int bytes = pcm16k.length - (pcm16k.length & 1);
        if (bytes <= 0) return;
        boolean startedNow = false;
        short[] turn = null;
        int number = 0;
        int offset = 0;
        while (offset < bytes) {
            int length = Math.min(SLICE_BYTES, bytes - offset);
            synchronized (lock) {
                if (closed || ended || busy) return;
                boolean wasStarted = endpointer.speechStarted();
                if (!endpointer.accept(pcm16k, offset, length)) {
                    if (endpointer.capped()) resetInput();
                    return;
                }
                short[] block = samples(pcm16k, offset, length / 2);
                if (!wasStarted) {
                    appendPreroll(block, length / 2);
                    if (endpointer.speechStarted()) {
                        appendTurnFromPreroll();
                        startedNow = true;
                    } else {
                        // Long silence must not fill the buffer or the 30 s cap.
                        if (endpointer.capped()) resetInput();
                    }
                } else {
                    appendTurn(block, length / 2);
                }
                if (endpointer.capped()
                        || (endpointer.speechStarted()
                        && (endpointer.endOfSpeech() || turnLength >= MAX_TURN_SAMPLES))) {
                    number = ++turnCounter;
                    turn = Arrays.copyOf(turnBuffer, turnLength);
                    resetInput();
                    busy = true;
                }
            }
            // Outside the lock: a listener may call back in, or close the conversation.
            if (startedNow) {
                startedNow = false;
                emit(() -> listener.speechStarted());
            }
            if (turn != null) {
                submitTurn(number, turn);
                return;
            }
            offset += length;
        }
    }

    /** The client reports that the driver stopped talking; ends the turn early. */
    public void endOfSpeech() {
        short[] turn = null;
        int number = 0;
        synchronized (lock) {
            if (closed || ended || busy) return;
            if (endpointer.speechStarted()) {
                number = ++turnCounter;
                turn = Arrays.copyOf(turnBuffer, turnLength);
                resetInput();
                busy = true;
            } else {
                resetInput();
            }
        }
        if (turn != null) {
            submitTurn(number, turn);
        } else {
            emit(() -> listener.notHeard());
            emit(() -> listener.listening());
        }
    }

    /** True from the moment a turn ends until its thread is done with it. */
    public boolean busy() {
        synchronized (lock) {
            return busy;
        }
    }

    /**
     * Stops everything; idempotent, and no listener call happens after it returns. A listener
     * that writes audio may block, so the caller should close its own output first.
     */
    public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
            ended = true;
            resetInput();
        }
        // No lock at this point: a listener call in flight may still call back in here.
        // The request and the command runner stop first, so a listener stuck in a write
        // cannot keep them alive while the last wait below is out.
        cancellation.cancel();
        turns.shutdownNow();
        beats.shutdownNow();
        if (onClose != null) {
            try {
                onClose.run();
            } catch (RuntimeException e) {
                logger.warn("Close failed: " + e.getClass().getSimpleName());
            }
        }
        // The last step: waits out the last event, so none is made after close() returns.
        synchronized (eventLock) {
        }
    }

    // ── input ───────────────────────────────────────────────────────────────────

    /** Queues a turn already taken off the input; called without the lock held. */
    private void submitTurn(int number, short[] turn) {
        try {
            turns.execute(() -> runTurn(number, turn));
        } catch (RuntimeException e) {
            synchronized (lock) {
                busy = false;
            }
        }
    }

    private void resetInput() {
        endpointer.reset();
        prerollLength = 0;
        turnLength = 0;
    }

    private static short[] samples(byte[] pcmLe, int offset, int count) {
        short[] block = new short[count];
        for (int i = 0; i < count; i++) {
            block[i] = (short) ((pcmLe[offset + i * 2] & 0xFF)
                    | (pcmLe[offset + i * 2 + 1] << 8));
        }
        return block;
    }

    private void appendPreroll(short[] block, int count) {
        if (count >= PRE_ROLL_SAMPLES) {
            System.arraycopy(block, count - PRE_ROLL_SAMPLES, preroll, 0, PRE_ROLL_SAMPLES);
            prerollLength = PRE_ROLL_SAMPLES;
            return;
        }
        int drop = Math.max(0, prerollLength + count - PRE_ROLL_SAMPLES);
        if (drop > 0) {
            System.arraycopy(preroll, drop, preroll, 0, prerollLength - drop);
            prerollLength -= drop;
        }
        System.arraycopy(block, 0, preroll, prerollLength, count);
        prerollLength += count;
    }

    private void appendTurnFromPreroll() {
        ensureTurnCapacity(prerollLength);
        System.arraycopy(preroll, 0, turnBuffer, 0, prerollLength);
        turnLength = prerollLength;
        prerollLength = 0;
    }

    private void appendTurn(short[] block, int count) {
        int room = MAX_TURN_SAMPLES - turnLength;
        if (room <= 0) return;
        int take = Math.min(room, count);
        ensureTurnCapacity(turnLength + take);
        System.arraycopy(block, 0, turnBuffer, turnLength, take);
        turnLength += take;
    }

    private void ensureTurnCapacity(int needed) {
        if (turnBuffer.length >= needed) return;
        int size = Math.min(MAX_TURN_SAMPLES, Math.max(needed, SAMPLE_RATE));
        while (size < needed) {
            size = Math.min(MAX_TURN_SAMPLES, size * 2);
        }
        turnBuffer = Arrays.copyOf(turnBuffer, size);
    }

    // ── the turn ────────────────────────────────────────────────────────────────

    private void runTurn(int number, short[] turn) {
        long begin = System.currentTimeMillis();
        logger.info("turn " + number + " begin samples=" + turn.length);
        try {
            emit(() -> listener.thinking("speech_stopped"));

            GenAiRuntime.GenAiException transcribeFailure = null;
            RuntimeException transcribeCrash = null;
            String heard = null;
            long step = System.currentTimeMillis();
            ScheduledFuture<?> beat = startBeat();
            try {
                heard = transcribeWithRetry(number, turn);
            } catch (GenAiRuntime.GenAiException e) {
                transcribeFailure = e;
            } catch (RuntimeException e) {
                transcribeCrash = e;
            } finally {
                stopBeat(beat);
            }
            if (isClosed()) return;
            logger.info("turn " + number + " transcribe ms="
                    + (System.currentTimeMillis() - step));
            if (transcribeFailure != null) {
                onTranscribeFailure(number, transcribeFailure);
                return;
            }
            if (transcribeCrash != null) {
                logger.warn("turn " + number + " transcribe failed: "
                        + transcribeCrash.getClass().getSimpleName());
                fail("internal_error", GenAiText.get("genai.voice_failed",
                        "The voice session failed."));
                return;
            }
            transcriptionFailures = 0;

            String text = heard == null ? "" : heard.trim();
            if (!hasLetterOrDigit(text)) {
                logger.info("turn " + number + " empty transcript");
                emit(() -> listener.notHeard());
                emit(() -> listener.listening());
                return;
            }
            emit(() -> listener.heard(text));
            emit(() -> listener.thinking(""));

            GenAiRuntime.GenAiException replyFailure = null;
            RuntimeException replyCrash = null;
            Reply result = null;
            step = System.currentTimeMillis();
            beat = startBeat();
            try {
                result = replier.reply(text, cancellation);
            } catch (GenAiRuntime.GenAiException e) {
                replyFailure = e;
            } catch (RuntimeException e) {
                replyCrash = e;
            } finally {
                stopBeat(beat);
            }
            if (isClosed()) return;
            int replyChars = result == null ? 0 : result.text.length();
            logger.info("turn " + number + " reply ms="
                    + (System.currentTimeMillis() - step) + " chars=" + replyChars);
            if (replyFailure != null) {
                logger.warn("turn " + number + " reply failed: code=" + replyFailure.code
                        + " status=" + replyFailure.status);
                fail(replyFailure.code, replyFailure.userMessage());
                return;
            }
            if (replyCrash != null) {
                logger.warn("turn " + number + " reply failed: "
                        + replyCrash.getClass().getSimpleName());
                fail("internal_error", GenAiText.get("genai.voice_failed",
                        "The voice session failed."));
                return;
            }

            String answer = result == null ? "" : result.text;
            boolean jobDone = result != null && result.jobDone && !asksQuestion(result.text);
            boolean ran = result != null && result.commandRan;
            if (answer.isEmpty()) {
                logger.info("turn " + number + " empty reply command=" + ran);
                if (ran) {
                    emit(() -> listener.replied("", jobDone));
                } else {
                    emit(() -> listener.notHeard());
                }
                emit(() -> listener.listening());
                return;
            }
            emit(() -> listener.replied(answer, jobDone));
            emit(() -> listener.thinking(""));

            GenAiRuntime.GenAiException speakFailure = null;
            RuntimeException speakCrash = null;
            byte[] audio = null;
            step = System.currentTimeMillis();
            beat = startBeat();
            try {
                audio = speaker.speak(answer, cancellation);
            } catch (GenAiRuntime.GenAiException e) {
                speakFailure = e;
            } catch (RuntimeException e) {
                speakCrash = e;
            } finally {
                stopBeat(beat);
            }
            if (isClosed()) return;
            byte[] pcm = audio == null ? new byte[0] : audio;
            logger.info("turn " + number + " speak ms="
                    + (System.currentTimeMillis() - step) + " bytes=" + pcm.length);
            if (speakFailure != null || speakCrash != null) {
                String code = speakFailure != null
                        ? speakFailure.code : "internal_error";
                logger.warn("turn " + number + " speak failed: code=" + code
                        + (speakFailure == null ? "" : " status=" + speakFailure.status));
                emit(() -> listener.speechUnavailable(code));
                emit(() -> listener.listening());
                return;
            }
            int pieces = 0;
            for (int offset = 0; offset < pcm.length; offset += AUDIO_CHUNK_BYTES) {
                if (isClosed()) return;
                int length = Math.min(AUDIO_CHUNK_BYTES, pcm.length - offset);
                byte[] piece = Arrays.copyOfRange(pcm, offset, offset + length);
                emit(() -> listener.audio(piece));
                pieces++;
            }
            emit(() -> listener.listening());
            logger.info("turn " + number + " end ms="
                    + (System.currentTimeMillis() - begin) + " pieces=" + pieces);
        } catch (Throwable error) {
            logger.warn("turn " + number + " stopped: " + error.getClass().getSimpleName());
        } finally {
            synchronized (lock) {
                busy = false;
            }
        }
    }

    /**
     * The turn's transcription, with one retry of the same audio for a failure that can pass by
     * itself (provider_unreachable, or a status of 502, 503 or 504) and took at most
     * TRANSCRIBE_RETRY_WITHIN_MS. A refusal, missing settings, a quota or an unreadable reply is
     * final, and no retry runs after close().
     */
    private String transcribeWithRetry(int number, short[] turn)
            throws GenAiRuntime.GenAiException {
        long started = System.nanoTime();
        try {
            return transcriber.transcribe(turn, cancellation);
        } catch (GenAiRuntime.GenAiException first) {
            long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
            if (!retriesTranscription(first, elapsedMs) || !pauseForRetry()) throw first;
            logger.info("turn " + number + " transcribe retry");
            return transcriber.transcribe(turn, cancellation);
        }
    }

    /** One more go when the failure can pass by itself and the driver has not waited too long. */
    static boolean retriesTranscription(GenAiRuntime.GenAiException failure, long elapsedMs) {
        return transientTranscriptionFailure(failure) && elapsedMs <= TRANSCRIBE_RETRY_WITHIN_MS;
    }

    /** Worth one more go: the provider was unreachable or failed on its side, so it may clear. */
    static boolean transientTranscriptionFailure(GenAiRuntime.GenAiException failure) {
        if (failure == null) return false;
        // A refusal, a rate limit, missing settings or a cancelled request cannot pass by itself.
        if (failure.status >= 400 && failure.status < 500) return false;
        // The reply itself was unreadable, or too large to be a transcript: sending it again
        // cannot change that.
        if ("stt_invalid_reply".equals(failure.code)
                || "provider_response_too_large".equals(failure.code)) {
            return false;
        }
        return failure.status == 503 || failure.status == 502 || failure.status == 504
                || "provider_unreachable".equals(failure.code);
    }

    /** Waits before the retry; false (and no retry) once the conversation was closed. */
    private boolean pauseForRetry() {
        if (isClosed()) return false;
        try {
            Thread.sleep(TRANSCRIBE_RETRY_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return !isClosed();
    }

    private void onTranscribeFailure(int number, GenAiRuntime.GenAiException failure) {
        logger.warn("turn " + number + " transcribe failed: code=" + failure.code
                + " status=" + failure.status);
        if (endsConversation(failure)) {
            fail(failure.code, failure.userMessage());
            return;
        }
        transcriptionFailures++;
        if (transcriptionFailures >= MAX_TRANSCRIPTION_FAILURES) {
            fail(failure.code, failure.userMessage());
            return;
        }
        emit(() -> listener.notHeard());
        emit(() -> listener.listening());
    }

    private static boolean endsConversation(GenAiRuntime.GenAiException failure) {
        return failure.status == 401 || failure.status == 403
                || "genai_disabled".equals(failure.code)
                || "genai_not_configured".equals(failure.code);
    }

    private void fail(String code, String userMessage) {
        synchronized (lock) {
            ended = true;
        }
        logger.info("conversation ended: code=" + code);
        emit(() -> listener.failed(code, userMessage));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private ScheduledFuture<?> startBeat() {
        if (workingMs <= 0) return null;
        int generation;
        synchronized (lock) {
            if (closed) return null;
            generation = ++beatGeneration;
        }
        try {
            return beats.scheduleAtFixedRate(
                    () -> beat(generation),
                    workingMs, workingMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException closedNow) {
            return null;
        }
    }

    private void beat(int generation) {
        // Both checks under the event lock, so a late beat can never come out after close().
        synchronized (eventLock) {
            synchronized (lock) {
                // The step that asked for this beat is over, or so is the conversation.
                if (closed || generation != beatGeneration) return;
            }
            emit(() -> listener.thinking("working"));
        }
    }

    private void stopBeat(ScheduledFuture<?> beat) {
        if (beat != null) beat.cancel(false);
        synchronized (lock) {
            beatGeneration++;
        }
    }

    private boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    /** A listener call that never escapes, and never starts once close() has begun. */
    private void emit(Runnable event) {
        synchronized (eventLock) {
            if (closed) return;
            try {
                event.run();
            } catch (Throwable error) {
                logger.warn("Listener failed: " + error.getClass().getSimpleName());
            }
        }
    }

    /** The instructions make the model end every question with a question mark, whatever its language. */
    static boolean asksQuestion(String text) {
        if (text == null) return false;
        int i = text.length() - 1;
        while (i >= 0) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c) || c == (char) 0x00A0) {
                i--;
                continue;
            }
            if (c == '"' || c == '\'' || c == ')' || c == ']' || c == (char) 0x00BB
                    || c == (char) 0x201D || c == (char) 0x2019 || c == (char) 0x300D
                    || c == (char) 0x300F || c == (char) 0xFF09) {
                i--;
                continue;
            }
            return c == '?' || c == (char) 0xFF1F || c == (char) 0x061F
                    || c == (char) 0x037E || c == (char) 0x055E;
        }
        return false;
    }

    /** True when the text has at least one letter or digit, counted over code points. */
    static boolean hasLetterOrDigit(String text) {
        if (text == null) return false;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            if (Character.isLetterOrDigit(codePoint)) return true;
            i += Character.charCount(codePoint);
        }
        return false;
    }
}
