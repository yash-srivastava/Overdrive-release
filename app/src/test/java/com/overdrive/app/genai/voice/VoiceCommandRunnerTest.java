package com.overdrive.app.genai.voice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.genai.GenAiVoiceCommand;
import com.overdrive.app.voice.daemon.VoiceIntentExecutor;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The status mapping and the refusals of the command runner, over a stand-in executor: no
 * test reaches a real vehicle command.
 */
public class VoiceCommandRunnerTest {

    private static final String SESSION = "session-1";
    private static final String LANGUAGE = "x-test";

    @Test
    public void completedIsReportedWithTheRequestSessionId() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        executor.response = response(VoiceIntentExecutor.DONE, "", "", "");
        VoiceCommandRunner runner = new VoiceCommandRunner(
                SESSION, LANGUAGE, true, 1_000L, executor);
        try {
            JSONObject result = runner.run(arguments("climate.power"), "call_1");
            assertEquals(GenAiVoiceCommand.STATUS_COMPLETED, result.getString("status"));
            assertEquals(1, executor.requests.size());
            assertEquals(SESSION + "#call_1",
                    executor.requests.get(0).getString("utteranceId"));
            assertEquals("climate.power", executor.requests.get(0).getString("intent"));
        } finally {
            runner.close();
        }
    }

    @Test
    public void needsConfirmationCarriesItsToken() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        executor.response = response(VoiceIntentExecutor.NEEDS_CONFIRMATION, "", "tok-9", "");
        VoiceCommandRunner runner = new VoiceCommandRunner(
                SESSION, LANGUAGE, true, 1_000L, executor);
        try {
            JSONObject result = runner.run(arguments("vehicle.unlock"), "call_1");
            assertEquals(GenAiVoiceCommand.STATUS_NEEDS_CONFIRMATION,
                    result.getString("status"));
            assertEquals("tok-9", result.getString("confirm_token"));
        } finally {
            runner.close();
        }
    }

    @Test
    public void aTokenIsNotSentWithAnotherStatus() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        executor.response = response(VoiceIntentExecutor.DONE, "", "tok-9", "");
        VoiceCommandRunner runner = new VoiceCommandRunner(
                SESSION, LANGUAGE, true, 1_000L, executor);
        try {
            JSONObject result = runner.run(arguments("climate.power"), "call_1");
            assertEquals(GenAiVoiceCommand.STATUS_COMPLETED, result.getString("status"));
            assertFalse(result.has("confirm_token"));
        } finally {
            runner.close();
        }
    }

    @Test
    public void aMissingFieldGivesNeedsDetail() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        executor.response = response(VoiceIntentExecutor.UNSUPPORTED, "", "", "on");
        VoiceCommandRunner runner = new VoiceCommandRunner(
                SESSION, LANGUAGE, true, 1_000L, executor);
        try {
            JSONObject result = runner.run(arguments("lights.drl"), "call_1");
            assertEquals(GenAiVoiceCommand.STATUS_NEEDS_DETAIL, result.getString("status"));
            assertTrue(result.getString("detail").contains("on"));
        } finally {
            runner.close();
        }
    }

    @Test
    public void anUnknownIntentIsRefusedAndNothingRuns() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        VoiceCommandRunner runner = new VoiceCommandRunner(
                SESSION, LANGUAGE, true, 1_000L, executor);
        try {
            JSONObject result = runner.run(arguments("not.an.intent"), "call_1");
            assertEquals(GenAiVoiceCommand.STATUS_REFUSED, result.getString("status"));
            assertTrue("the executor must not run", executor.requests.isEmpty());
        } finally {
            runner.close();
        }
    }

    @Test
    public void anEmptyCallIdIsRefusedAndNothingRuns() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        VoiceCommandRunner runner = new VoiceCommandRunner(
                SESSION, LANGUAGE, true, 1_000L, executor);
        try {
            JSONObject result = runner.run(arguments("climate.power"), "");
            assertEquals(GenAiVoiceCommand.STATUS_REFUSED, result.getString("status"));
            assertTrue("the executor must not run", executor.requests.isEmpty());
        } finally {
            runner.close();
        }
    }

    @Test
    public void anExecutorFailureIsFailed() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        executor.failure = new IllegalStateException("boom");
        VoiceCommandRunner runner = new VoiceCommandRunner(
                SESSION, LANGUAGE, true, 1_000L, executor);
        try {
            JSONObject result = runner.run(arguments("climate.power"), "call_1");
            assertEquals(GenAiVoiceCommand.STATUS_FAILED, result.getString("status"));
        } finally {
            runner.close();
        }
    }

    @Test
    public void aTimeoutIsUnknownAndRunsOnce() throws Exception {
        FakeExecutor executor = new FakeExecutor();
        executor.holdMs = 5_000L;
        VoiceCommandRunner runner = new VoiceCommandRunner(
                SESSION, LANGUAGE, true, 300L, executor);
        try {
            long started = System.currentTimeMillis();
            JSONObject result = runner.run(arguments("climate.power"), "call_1");
            assertTrue("the wait must stay bounded",
                    System.currentTimeMillis() - started < 3_000L);
            assertEquals(GenAiVoiceCommand.STATUS_UNKNOWN, result.getString("status"));
            assertTrue("the command must have started", executor.entered.await(3, TimeUnit.SECONDS));
            assertEquals("never a second run", 1, executor.started);
        } finally {
            runner.close();
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private static JSONObject arguments(String intent) throws JSONException {
        return new JSONObject().put("intent", intent);
    }

    private static JSONObject response(String code, String message, String token,
            String missing) throws JSONException {
        JSONObject out = new JSONObject().put("code", code).put("message", message);
        if (!token.isEmpty()) out.put("confirmToken", token);
        if (!missing.isEmpty()) out.put("missing", missing);
        return out;
    }

    /** A stand-in for the in-process executor; records the requests it was given. */
    private static final class FakeExecutor implements VoiceCommandRunner.Executor {
        final List<JSONObject> requests = new ArrayList<>();
        final CountDownLatch entered = new CountDownLatch(1);
        JSONObject response = new JSONObject();
        Exception failure;
        long holdMs;
        volatile int started;

        @Override
        public JSONObject execute(JSONObject request) throws Exception {
            requests.add(request);
            started++;
            entered.countDown();
            if (holdMs > 0) Thread.sleep(holdMs);
            if (failure != null) throw failure;
            return response;
        }
    }
}
