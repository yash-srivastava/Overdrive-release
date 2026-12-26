package com.overdrive.app.genai.voice;

import com.overdrive.app.genai.GenAiVoiceCommand;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.server.StepUpGate;
import com.overdrive.app.voice.daemon.VoiceConfirmations;
import com.overdrive.app.voice.daemon.VoiceIntentExecutor;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Production {@link VoiceChat.Commands}: runs the model's typed intent in-process exactly like
 * the realtime bridge does (step-up exemption, the same status mapping), on its own daemon
 * thread. A timeout is reported as unknown and never retried; nothing of the arguments or
 * the result is logged.
 */
final class VoiceCommandRunner implements VoiceChat.Commands {

    /** The executor call; a test stands in for it, so no test reaches a real vehicle command. */
    interface Executor {
        JSONObject execute(JSONObject request) throws Exception;
    }

    private static final DaemonLogger logger = DaemonLogger.getInstance("CloudVoice");
    static final long COMMAND_TIMEOUT_MS = 10_000L;

    private final String sessionId;
    private final String language;
    private final boolean stepUpExempt;
    private final long timeoutMs;
    private final Executor executor;
    private final ExecutorService commands = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "CloudVoiceCommand");
        thread.setDaemon(true);
        return thread;
    });

    VoiceCommandRunner(String sessionId, String language, boolean stepUpExempt) {
        this(sessionId, language, stepUpExempt, COMMAND_TIMEOUT_MS,
                VoiceIntentExecutor::execute);
    }

    /** Test/DI constructor; {@code timeoutMs} bounds the wait for the executor. */
    VoiceCommandRunner(String sessionId, String language, boolean stepUpExempt,
                       long timeoutMs, Executor executor) {
        this.sessionId = sessionId == null ? "" : sessionId;
        this.language = language == null ? "" : language;
        this.stepUpExempt = stepUpExempt;
        this.timeoutMs = timeoutMs;
        this.executor = executor;
    }

    @Override
    public void driverTurn() {
        VoiceConfirmations.driverTurn(sessionId);
    }

    @Override
    public JSONObject run(JSONObject arguments, String callId) {
        String id = callId == null ? "" : callId;
        if (id.isEmpty()) return result(GenAiVoiceCommand.STATUS_REFUSED, "A call id is required.");
        JSONObject request;
        try {
            request = GenAiVoiceCommand.toIntentRequest(
                    arguments, sessionId + "#" + id, language);
        } catch (IllegalArgumentException error) {
            return result(GenAiVoiceCommand.STATUS_REFUSED,
                    String.valueOf(error.getMessage()));
        }
        Future<JSONObject> pending;
        try {
            pending = commands.submit(() -> StepUpGate.callWithExemption(
                    stepUpExempt, () -> executor.execute(request)));
        } catch (RejectedExecutionException closed) {
            return result(GenAiVoiceCommand.STATUS_FAILED,
                    "The command could not be completed.");
        }
        String code;
        String detail;
        String token = "";
        String missing = "";
        try {
            JSONObject response = pending.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (response == null) response = new JSONObject();
            code = response.optString("code", VoiceIntentExecutor.FAILED);
            detail = response.optString("message", "");
            token = response.optString("confirmToken", "");
            missing = response.optString("missing", "");
        } catch (TimeoutException timeout) {
            code = GenAiVoiceCommand.TIMEOUT;
            detail = "OverDrive has not reported a result yet.";
        } catch (Throwable error) {
            logger.warn("Voice command failed: " + error.getClass().getSimpleName());
            code = VoiceIntentExecutor.FAILED;
            detail = "The command could not be completed.";
        }
        // A left-out field is not "not available by voice": the model is told to fill it and retry.
        String status = !missing.isEmpty() && VoiceIntentExecutor.UNSUPPORTED.equals(code)
                ? GenAiVoiceCommand.STATUS_NEEDS_DETAIL : GenAiVoiceCommand.statusFor(code, false);
        if (GenAiVoiceCommand.STATUS_NEEDS_DETAIL.equals(status)) {
            detail = "Fill the " + missing + " field from what the driver said. " + detail;
        }
        return toolResult(status, detail, token);
    }

    void close() {
        commands.shutdownNow();
    }

    /** The tool result; a confirmation token goes only with needs_confirmation. */
    private static JSONObject toolResult(String status, String detail, String token) {
        JSONObject output = result(status, detail);
        if (token != null && !token.isEmpty()
                && GenAiVoiceCommand.STATUS_NEEDS_CONFIRMATION.equals(status)) {
            try {
                output.put("confirm_token", token);
            } catch (JSONException ignored) {
                // Strings only; the object cannot fail to take them.
            }
        }
        logger.info("Voice command result: status=" + status);
        return output;
    }

    private static JSONObject result(String status, String detail) {
        try {
            return new JSONObject().put("status", status)
                    .put("detail", detail == null ? "" : detail);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }
}
