package com.overdrive.app.genai.voice;

import com.overdrive.app.genai.GenAiContext;
import com.overdrive.app.genai.GenAiRuntime;
import com.overdrive.app.genai.GenAiVoiceCommand;
import com.overdrive.app.genai.GenAiWebSearch;
import com.overdrive.app.logging.DaemonLogger;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * One cloud voice turn after transcription: the heard text goes to the text model, which may
 * call the car-command tool, ask for the weather or search the web, and a short reply comes back
 * to be spoken.
 *
 * <p>All HTTP goes through {@link Transport} so the JVM tests can script model replies; the
 * production transport is {@link GenAiRuntime#postChat}. A command runs at most once per call
 * and never twice: a request is sent again only when it failed, once per turn, and a failed
 * request has no answer to run a command from. Nothing heard, said, sent or returned is
 * logged.
 */
final class VoiceChat {

    /** The provider call; a test stands in for the network. */
    interface Transport {
        JSONObject post(JSONObject body) throws GenAiRuntime.GenAiException;
    }

    /** Runs one car command and returns {@code {"status":..,"detail":..,"confirm_token"?:..}}. */
    interface Commands {
        JSONObject run(JSONObject arguments, String callId);
    }

    /** Answers a read-only reader (the weather or a web search); it is not car work. */
    interface Context {
        JSONObject read(JSONObject arguments);
    }

    private static final DaemonLogger logger = DaemonLogger.getInstance("CloudVoice");

    static final int MAX_HISTORY_MESSAGES = 12;
    static final int MAX_TOOL_ROUNDS = 3;
    static final int MAX_REPLY_CHARS = 600;
    /** Web searches per turn: more of them would spend the rounds on double-checking. */
    static final int MAX_SEARCHES_PER_TURN = 2;
    /** Sent with the last allowed search's result, so the model answers from what it has. */
    static final String LAST_SEARCH_NEXT =
            "This was the last search for this question. Answer now from the results you"
                    + " have, and say it if they do not settle it.";
    /** The result of a search call past the turn's limit; it is never run. */
    static final String NO_MORE_SEARCHES_DETAIL =
            "No more searches for this question. Answer now from the results you have.";
    /** The result of confirming a risky command before the driver could answer; it is never run. */
    static final String NOT_ANSWERED_DETAIL =
            "The driver has not answered yet. Ask the question and wait for a clear yes.";
    /** The tool the model calls, alone, to end the conversation. */
    static final String END_TOOL_NAME = "end_conversation";
    /** A failure that took longer than this is not sent again: the driver has waited long enough. */
    private static final long RETRY_WITHIN_MS = 5_000;
    /** The pause before the second try; the tests set 0. */
    long retryPauseMs = 500;

    private final Transport transport;
    private final Commands commands;
    /** The weather tool's reader; null when the tool is not offered. */
    private final Context context;
    /** The web search's reader; null when it is not offered. */
    private final Context search;
    private final String model;
    private final int maxTokens;
    /** The optional chat temperature; the key is omitted when it is null. */
    private final Double temperature;
    private final String instructions;

    private final List<JSONObject> history = new ArrayList<>();
    /** The last tool round's command statuses, for {@link #jobDone()}. */
    private final List<String> lastToolRoundStatuses = new ArrayList<>();
    /** At least one car command ran in the current reply(). */
    private boolean commandRanThisTurn;
    /** The model ended the conversation in the current reply(). */
    private boolean endedThisTurn;
    /** A request was already sent a second time in the current reply(). */
    private boolean retriedThisTurn;
    /** Web searches run in the current reply(); reset on every reply(). */
    private int searchesThisTurn;
    /** The statuses of every command run in the current reply(), for the failure note. */
    private final List<String> turnStatuses = new ArrayList<>();
    /** Confirm tokens given out in the current reply(): only the driver's next words may use them. */
    private final List<String> tokensThisTurn = new ArrayList<>();
    /** Goes up on every reply(), so a command id is unique even when provider ids repeat. */
    private int turnCounter;
    /**
     * Set once a provider refused a tool call's missing fields; later requests of this
     * conversation then require only {@code intent}, since missing fields count as unused.
     */
    private boolean intentOnlyTools;

    VoiceChat(Transport transport, Commands commands, String model, int maxTokens,
              String instructions) {
        this(transport, commands, model, maxTokens, null, instructions);
    }

    VoiceChat(Transport transport, Commands commands, String model, int maxTokens,
              Double temperature, String instructions) {
        this(transport, commands, null, model, maxTokens, temperature, instructions);
    }

    VoiceChat(Transport transport, Commands commands, Context context, String model,
              int maxTokens, Double temperature, String instructions) {
        this(transport, commands, context, null, model, maxTokens, temperature, instructions);
    }

    VoiceChat(Transport transport, Commands commands, Context context, Context search,
              String model, int maxTokens, Double temperature, String instructions) {
        this.transport = transport;
        this.commands = commands;
        this.context = context;
        this.search = search;
        this.model = model == null ? "" : model;
        this.maxTokens = maxTokens;
        this.temperature = temperature;
        this.instructions = instructions == null ? "" : instructions;
    }

    /** Answers one user turn, running any car commands the model asks for. */
    String reply(String heard, GenAiRuntime.Cancellation cancellation)
            throws GenAiRuntime.GenAiException {
        commandRanThisTurn = false;
        endedThisTurn = false;
        retriedThisTurn = false;
        searchesThisTurn = 0;
        lastToolRoundStatuses.clear();
        turnStatuses.clear();
        tokensThisTurn.clear();
        int turn = ++turnCounter;
        String heardText = heard == null ? "" : heard.trim();
        if (heardText.isEmpty()) return "";
        history.add(textMessage("user", heardText));
        trimHistory();
        int requests = 0;
        try {
            String answer = "";
            for (int round = 0; round <= MAX_TOOL_ROUNDS; round++) {
                boolean allowTools = round < MAX_TOOL_ROUNDS;
                if (cancelled(cancellation)) throw cancelledFailure();
                JSONObject response = post(requestBody(allowTools), cancellation);
                requests++;
                JSONObject message = firstMessage(response);
                if (message == null) break;
                JSONArray toolCalls = allowTools ? message.optJSONArray("tool_calls") : null;
                if (toolCalls == null || toolCalls.length() == 0) {
                    answer = contentOf(message);
                    break;
                }
                String goodbye = endCallGoodbye(toolCalls);
                // A lone end call ends the turn only when every command ran this turn completed;
                // otherwise it is answered like any other call, so the result is still said.
                if (!goodbye.isEmpty() && allCommandsCompleted()) {
                    // An end call is spoken, not answered: no call or result goes in the history.
                    endedThisTurn = true;
                    answer = goodbye;
                    logger.info("Voice chat end call");
                    break;
                }
                List<String> historyIds = toolCallIds(toolCalls, turn, round);
                history.add(assistantToolMessage(message, toolCalls, historyIds));
                if (hasCarWork(toolCalls)) lastToolRoundStatuses.clear();
                List<String> answeredIds = new ArrayList<>();
                for (int i = 0; i < toolCalls.length(); i++) {
                    JSONObject call = toolCalls.optJSONObject(i);
                    if (call == null) continue;
                    if (cancelled(cancellation)) throw cancelledFailure();
                    JSONObject function = call.optJSONObject("function");
                    String name = function == null ? "" : function.optString("name", "");
                    String rawArgs = function == null ? "" : function.optString("arguments", "");
                    String providerId = call.optString("id", "").trim();
                    ToolOutcome outcome = runTool(name, generatedId(turn, round, i), rawArgs,
                            providerId, answeredIds);
                    String status = outcome.result.optString("status", "");
                    // An end call or a reader call (weather, search) is not car work: it never
                    // decides job done.
                    if (isCarWork(name)) lastToolRoundStatuses.add(status);
                    if (outcome.ran) {
                        commandRanThisTurn = true;
                        turnStatuses.add(status);
                    }
                    history.add(toolMessage(historyIds.get(i), outcome.result));
                }
                trimHistory();
            }
            String text = spoken(answer);
            if (text.isEmpty()) {
                // Never store a blank assistant message; the turn ends up as after a failure.
                rollback();
                logger.info("Voice chat turn: requests=" + requests
                        + " messages=" + history.size() + " empty=true");
                return "";
            }
            history.add(textMessage("assistant", text));
            trimHistory();
            logger.info("Voice chat turn: requests=" + requests
                    + " messages=" + history.size());
            return text;
        } catch (GenAiRuntime.GenAiException e) {
            rollback();
            throw e;
        } catch (RuntimeException e) {
            rollback();
            throw e;
        }
    }

    /** One request; a quick temporary failure of the provider is sent again, once per turn. */
    private JSONObject post(JSONObject body, GenAiRuntime.Cancellation cancellation)
            throws GenAiRuntime.GenAiException {
        long startedAt = System.nanoTime();
        try {
            return transport.post(body);
        } catch (GenAiRuntime.GenAiException e) {
            if (toolArgumentsRejected(e, body)) {
                intentOnlyTools = true;
                logger.info("Provider rejected the tool call's missing fields; sending again "
                        + "with only intent required");
                JSONObject copy;
                try {
                    copy = new JSONObject(body.toString()).put("tools", chatTools(true));
                } catch (JSONException json) {
                    throw new GenAiRuntime.GenAiException(400, "chat_body_failed",
                            "Could not build the chat request.");
                }
                if (cancelled(cancellation)) throw cancelledFailure();
                return transport.post(copy);
            }
            long tookMs = (System.nanoTime() - startedAt) / 1_000_000L;
            boolean temporary = e.status == 503 && "provider_error".equals(e.code);
            if (!temporary || retriedThisTurn || tookMs > RETRY_WITHIN_MS) throw e;
            retriedThisTurn = true;
            logger.info("Voice chat request failed: status=" + e.status + " ms=" + tookMs + ", sending it again");
        }
        try {
            Thread.sleep(retryPauseMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancelledFailure();
        }
        if (cancelled(cancellation)) throw cancelledFailure();
        return transport.post(body);
    }

    /** True when the provider refused a tool call whose arguments left out a required field. */
    private boolean toolArgumentsRejected(GenAiRuntime.GenAiException e, JSONObject body) {
        if (e.status != 400 || intentOnlyTools || !body.has("tools")) return false;
        String message = e.getMessage();
        return message != null
                && message.toLowerCase(Locale.ROOT).contains("tool call validation failed");
    }

    /**
     * True once the turn's work is finished. When a car command ran, the last tool round must
     * have ended with every command completed: a queued or unconfirmed one is not done. When none
     * ran, the model must have ended the conversation.
     */
    boolean jobDone() {
        if (!commandRanThisTurn) return endedThisTurn;
        if (lastToolRoundStatuses.isEmpty()) return false;
        for (String status : lastToolRoundStatuses) {
            if (!GenAiVoiceCommand.STATUS_COMPLETED.equals(status)) return false;
        }
        return true;
    }

    /** True when no command ran this turn, or every one of them completed. */
    private boolean allCommandsCompleted() {
        for (String status : turnStatuses) {
            if (!GenAiVoiceCommand.STATUS_COMPLETED.equals(status)) return false;
        }
        return true;
    }

    /** True when at least one car command ran in the current reply(). */
    boolean commandRan() {
        return commandRanThisTurn;
    }

    private JSONObject requestBody(boolean allowTools) throws GenAiRuntime.GenAiException {
        try {
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject().put("role", "system").put("content", instructions));
            for (JSONObject message : history) messages.put(message);
            JSONObject body = new JSONObject()
                    .put("model", model)
                    .put("messages", messages)
                    .put("max_tokens", maxTokens);
            if (temperature != null) {
                body.put("temperature", temperature.doubleValue());
            }
            if (allowTools) {
                body.put("tools", chatTools(intentOnlyTools));
                body.put("tool_choice", "auto");
            }
            return body;
        } catch (JSONException e) {
            throw new GenAiRuntime.GenAiException(400, "chat_body_failed",
                    "Could not build the chat request.");
        }
    }

    /**
     * One call of the car-command tool. A blank provider id is replaced by this call's own id;
     * a repeated non-blank id in the same answer is refused. Only a call handed to
     * {@link Commands#run} counts as run.
     */
    private ToolOutcome runTool(String name, String generatedId, String rawArgs,
            String providerId, List<String> answeredIds) {
        if (!providerId.isEmpty() && answeredIds.contains(providerId)) {
            return new ToolOutcome(refused("This call was already answered."), false);
        }
        if (!providerId.isEmpty()) answeredIds.add(providerId);
        if (END_TOOL_NAME.equals(name)) {
            // The end call reached here, so it was not accepted: say why, by the reason.
            String detail = allCommandsCompleted()
                    ? "Call this alone, with a short goodbye, after everything else is finished."
                    : "Not ended: a command this turn did not complete. Tell the driver its "
                            + "result first.";
            return new ToolOutcome(refused(detail), false);
        }
        Context reader = readerFor(name);
        if (reader != null) {
            // A read (the weather or a web search) is read-only and never counted as car work.
            JSONObject arguments = parseArguments(rawArgs);
            if (arguments == null) {
                return new ToolOutcome(refused("Arguments were not valid JSON."), false);
            }
            boolean weather = GenAiContext.REALTIME_TOOL_NAME.equals(name);
            boolean nowSearch = GenAiWebSearch.TOOL_NAME.equals(name);
            // A blank query is refused before a search counts, so it never uses one up.
            boolean blankQuery = nowSearch && GenAiWebSearch.query(arguments).isEmpty();
            if (nowSearch && !blankQuery && searchesThisTurn >= MAX_SEARCHES_PER_TURN) {
                // The rounds must not all go on double-checking; the model answers now.
                // "rejected" is the search reader's own status for a call it would not run.
                return new ToolOutcome(result("rejected", NO_MORE_SEARCHES_DETAIL), false);
            }
            boolean lastSearch = nowSearch && !blankQuery
                    && searchesThisTurn + 1 >= MAX_SEARCHES_PER_TURN;
            if (nowSearch && !blankQuery) searchesThisTurn++;
            long startedAt = System.nanoTime();
            JSONObject result;
            try {
                result = reader.read(arguments);
            } catch (RuntimeException e) {
                result = null;
            }
            if (result == null) {
                result = failed(weather
                        ? "The weather could not be read."
                        : "The search could not be completed.");
            }
            // The last allowed search says so, whether it worked or failed. withNext copies,
            // so a reader's own object never gains the field.
            if (lastSearch) result = withNext(result, LAST_SEARCH_NEXT);
            long tookMs = (System.nanoTime() - startedAt) / 1_000_000L;
            logger.info("Voice chat read call: tool=" + (weather ? "weather" : "search")
                    + " status=" + result.optString("status", "") + " ms=" + tookMs);
            return new ToolOutcome(result, false);
        }
        if (!GenAiVoiceCommand.TOOL_NAME.equals(name)) {
            return new ToolOutcome(refused("Unknown tool."), false);
        }
        JSONObject arguments = parseArguments(rawArgs);
        if (arguments == null) {
            return new ToolOutcome(refused("Arguments were not valid JSON."), false);
        }
        // The model must not say yes for the driver, whatever it read on a web page.
        if (tokensThisTurn.contains(confirmToken(arguments))) {
            logger.info("Voice chat tool call: confirmed before the driver answered, refused");
            return new ToolOutcome(refused(NOT_ANSWERED_DETAIL), false);
        }
        JSONObject result;
        try {
            result = commands.run(arguments, generatedId);
        } catch (RuntimeException e) {
            logger.warn("Voice command runner failed: " + e.getClass().getSimpleName());
            result = null;
        }
        if (result == null) result = failed("The command could not be completed.");
        String token = confirmToken(result);
        if (!token.isEmpty()) tokensThisTurn.add(token);
        String intent = GenAiVoiceCommand.knownIntent(arguments);
        logger.info("Voice chat tool call: intent=" + (intent == null ? "unknown" : intent)
                + " status=" + result.optString("status", ""));
        return new ToolOutcome(result, true);
    }

    /**
     * The tool call's arguments; a blank value is an empty object, and invalid JSON is null, so
     * the caller refuses it the same way for every tool.
     */
    private static JSONObject parseArguments(String rawArgs) {
        try {
            return rawArgs == null || rawArgs.trim().isEmpty()
                    ? new JSONObject() : new JSONObject(rawArgs);
        } catch (JSONException e) {
            return null;
        }
    }

    /** The confirm token in a call or a result, as the executor compares it; "" without one. */
    private static String confirmToken(JSONObject json) {
        return json.optString("confirm_token", "").trim().toUpperCase(Locale.ROOT);
    }

    /**
     * Whether a tool call is car work. The end call and a read-only call (the weather, a web
     * search) are not: none of them decides whether the job is done.
     */
    private boolean isCarWork(String name) {
        if (END_TOOL_NAME.equals(name)) return false;
        return readerFor(name) == null;
    }

    /** The reader of a read-only tool, or null when that tool is not offered here. */
    private Context readerFor(String name) {
        if (GenAiContext.REALTIME_TOOL_NAME.equals(name)) return context;
        if (GenAiWebSearch.TOOL_NAME.equals(name)) return search;
        return null;
    }

    /**
     * Takes the unfinished turn out again, so the next turn never starts with a tool result
     * without its call. When a command already ran, the user turn and a short note stay, so
     * the model does not run it a second time.
     */
    private void rollback() {
        int start = lastUserIndex();
        if (start < 0) return;
        while (history.size() > start + 1) history.remove(history.size() - 1);
        if (commandRanThisTurn) {
            // The command did its work; the model is told so it does not run it again.
            history.add(textMessage("assistant", commandNote()));
        } else {
            history.remove(start);
        }
        trimHistory();
    }

    private String commandNote() {
        if (turnStatuses.isEmpty()) {
            return "The car command ran but its status is unknown.";
        }
        return "The car command already ran and reported: "
                + String.join(", ", turnStatuses) + ".";
    }

    /** At most {@link #MAX_HISTORY_MESSAGES} messages, cut only at whole turns. */
    private void trimHistory() {
        while (history.size() > MAX_HISTORY_MESSAGES) {
            int next = nextUserIndex(1);
            if (next < 0) return;
            while (next > 0) {
                history.remove(0);
                next--;
            }
        }
    }

    private int nextUserIndex(int from) {
        for (int i = from; i < history.size(); i++) {
            if ("user".equals(history.get(i).optString("role", ""))) return i;
        }
        return -1;
    }

    private int lastUserIndex() {
        for (int i = history.size() - 1; i >= 0; i--) {
            if ("user".equals(history.get(i).optString("role", ""))) return i;
        }
        return -1;
    }

    /** The reply text: line breaks to spaces, at most {@link #MAX_REPLY_CHARS} characters. */
    static String spoken(String raw) {
        String text = raw == null ? "" : raw.replace('\r', ' ').replace('\n', ' ').trim();
        if (text.length() <= MAX_REPLY_CHARS) return text;
        return CloudSpeech.cut(text, MAX_REPLY_CHARS).trim();
    }

    /**
     * The realtime tool declaration in chat-completions shape, keeping name, text and schema.
     * With {@code intentOnly}, a copy of the schema requires only {@code intent}. The weather
     * tool is added next, and the web search last, each only when its reader was given.
     */
    private JSONArray chatTools(boolean intentOnly) throws JSONException {
        JSONObject tool = GenAiVoiceCommand.openAiTool();
        JSONObject parameters = tool.optJSONObject("parameters");
        if (intentOnly && parameters != null) {
            parameters = new JSONObject(parameters.toString())
                    .put("required", new JSONArray().put("intent"));
        }
        JSONArray tools = new JSONArray().put(new JSONObject()
                .put("type", "function")
                .put("function", new JSONObject()
                        .put("name", tool.optString("name", ""))
                        .put("description", tool.optString("description", ""))
                        .put("parameters", parameters == null ? new JSONObject() : parameters)));
        tools.put(endTool());
        if (context != null) tools.put(VoiceContext.tool());
        if (search != null) tools.put(GenAiWebSearch.chatTool());
        return tools;
    }

    /** The end-of-conversation tool: one short goodbye, no other argument. */
    private static JSONObject endTool() throws JSONException {
        return new JSONObject()
                .put("type", "function")
                .put("function", new JSONObject()
                        .put("name", END_TOOL_NAME)
                        .put("description",
                                "Ends the conversation and stops listening. Call it alone, and "
                                        + "only when the driver clearly shows they are finished, "
                                        + "in any language, such as thanking you with nothing "
                                        + "more to ask, saying goodbye, or saying that is all or "
                                        + "never mind. Do not call it when the driver asks for "
                                        + "anything, answers your question, or was not clearly "
                                        + "heard.")
                        .put("parameters", new JSONObject()
                                .put("type", "object")
                                .put("properties", new JSONObject().put("goodbye",
                                        new JSONObject()
                                                .put("type", "string")
                                                .put("description",
                                                        "A very short closing in the driver's "
                                                                + "language, a few words, read "
                                                                + "out loud. Not a question.")))
                                .put("required", new JSONArray().put("goodbye"))
                                .put("additionalProperties", false)));
    }

    /** The goodbye of a lone end call, trimmed; "" when the answer is anything else. */
    private static String endCallGoodbye(JSONArray toolCalls) {
        if (toolCalls.length() != 1) return "";
        JSONObject call = toolCalls.optJSONObject(0);
        JSONObject function = call == null ? null : call.optJSONObject("function");
        if (function == null || !END_TOOL_NAME.equals(function.optString("name", ""))) return "";
        String raw = function.optString("arguments", "");
        JSONObject arguments;
        try {
            arguments = raw.trim().isEmpty() ? new JSONObject() : new JSONObject(raw);
        } catch (JSONException e) {
            return "";
        }
        if (!arguments.has("goodbye") || arguments.isNull("goodbye")) return "";
        return arguments.optString("goodbye", "").trim();
    }

    /** Whether the answer holds at least one call that is car work. */
    private boolean hasCarWork(JSONArray toolCalls) {
        for (int i = 0; i < toolCalls.length(); i++) {
            JSONObject call = toolCalls.optJSONObject(i);
            JSONObject function = call == null ? null : call.optJSONObject("function");
            if (function != null && isCarWork(function.optString("name", ""))) return true;
        }
        return false;
    }

    /** The message text, or "" when content is missing or JSON null. */
    static String contentOf(JSONObject message) {
        if (message == null || !message.has("content") || message.isNull("content")) return "";
        return message.optString("content", "");
    }

    private static JSONObject firstMessage(JSONObject response) {
        JSONArray choices = response == null ? null : response.optJSONArray("choices");
        JSONObject first = choices == null || choices.length() == 0
                ? null : choices.optJSONObject(0);
        return first == null ? null : first.optJSONObject("message");
    }

    /** The id each call is known by in the turn's messages: the provider's, or this call's own. */
    private static List<String> toolCallIds(JSONArray toolCalls, int turn, int round) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < toolCalls.length(); i++) {
            JSONObject call = toolCalls.optJSONObject(i);
            String providerId = call == null ? "" : call.optString("id", "").trim();
            ids.add(providerId.isEmpty() ? generatedId(turn, round, i) : providerId);
        }
        return ids;
    }

    /** Unique in this VoiceChat; the part before '#' is the session, so no '#' goes in here. */
    private static String generatedId(int turn, int round, int index) {
        return "t" + turn + "r" + round + "c" + index;
    }

    private static JSONObject assistantToolMessage(JSONObject message, JSONArray toolCalls,
            List<String> callIds) {
        JSONObject assistant = new JSONObject();
        try {
            assistant.put("role", "assistant");
            assistant.put("content", contentOf(message));
            JSONArray kept = new JSONArray();
            for (int i = 0; i < toolCalls.length(); i++) {
                JSONObject call = toolCalls.optJSONObject(i);
                if (call == null) continue;
                JSONObject function = call.optJSONObject("function");
                kept.put(new JSONObject()
                        .put("id", callIds.get(i))
                        .put("type", "function")
                        .put("function", new JSONObject()
                                .put("name", function == null
                                        ? "" : function.optString("name", ""))
                                .put("arguments", function == null
                                        ? "" : function.optString("arguments", ""))));
            }
            assistant.put("tool_calls", kept);
        } catch (JSONException ignored) {
            // Strings only; the object cannot fail to take them.
        }
        return assistant;
    }

    private static JSONObject textMessage(String role, String text) {
        try {
            return new JSONObject().put("role", role).put("content", text == null ? "" : text);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static JSONObject toolMessage(String callId, JSONObject result) {
        try {
            return new JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", callId == null ? "" : callId)
                    .put("content", result.toString());
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static JSONObject refused(String detail) {
        return result(GenAiVoiceCommand.STATUS_REFUSED, detail);
    }

    /** A copy of {@code toolResult} with the last-search note, so the reader's own object stays as it is. */
    private static JSONObject withNext(JSONObject toolResult, String next) {
        try {
            return new JSONObject(toolResult.toString()).put("next", next);
        } catch (JSONException e) {
            return toolResult;
        }
    }

    private static JSONObject failed(String detail) {
        return result(GenAiVoiceCommand.STATUS_FAILED, detail);
    }

    private static JSONObject result(String status, String detail) {
        try {
            return new JSONObject().put("status", status)
                    .put("detail", detail == null ? "" : detail);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static boolean cancelled(GenAiRuntime.Cancellation cancellation) {
        return cancellation != null && cancellation.isCancelled();
    }

    private static GenAiRuntime.GenAiException cancelledFailure() {
        return new GenAiRuntime.GenAiException(
                409, "request_cancelled", "The request was cancelled.");
    }

    /** One tool call's result, and whether it reached {@link Commands#run}. */
    private static final class ToolOutcome {
        final JSONObject result;
        final boolean ran;

        ToolOutcome(JSONObject result, boolean ran) {
            this.result = result;
            this.ran = ran;
        }
    }
}
