package com.overdrive.app.daemon.telegram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.telegram.TelegramCommands;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * A Telegram command a feature added: the camera daemon's registry answers it, the bot relays a command its own
 * handlers don't know over the session-checked IPC, and with nothing registered the bot says "unknown" as before.
 */
public class FeatureCommandRelayTest {

    /** The bot's context, with the camera daemon answering through {@link TelegramCommands} as its IPC does. */
    static final class FakeBot implements CommandContext {
        final List<String> sent = new ArrayList<>();
        final List<JSONObject> asked = new ArrayList<>();
        boolean daemonDown;

        @Override public boolean sendMessage(long chatId, String text) {
            sent.add(text);
            return true;
        }

        @Override public boolean sendMessageWithButtons(long chatId, String text, String[][][] buttons) {
            return sendMessage(chatId, text);
        }

        @Override public boolean sendVideo(long chatId, String videoPath, String caption) {
            return false;
        }

        @Override public JSONObject sendIpcCommand(int port, JSONObject command) {
            asked.add(command);
            if (daemonDown) return null;
            try {
                String[] args = new String[command.getJSONArray("args").length()];
                for (int i = 0; i < args.length; i++) args[i] = command.getJSONArray("args").getString(i);
                String reply = TelegramCommands.run(command.getString("name"), args);
                JSONObject r = new JSONObject().put("success", true).put("handled", reply != null);
                if (reply != null) r.put("text", reply);
                return r;
            } catch (Exception e) {
                return null;
            }
        }

        @Override public String execShell(String command) {
            return "";
        }

        @Override public void log(String message) { }
    }

    private final FakeBot bot = new FakeBot();

    @After
    public void unregister() {
        TelegramCommands.unregister("testcmd");
    }

    @Test
    public void nothingRegisteredMeansNoCommand() {
        assertNull(TelegramCommands.run("testcmd", new String[] {"/testcmd"}));
        assertEquals(Boolean.FALSE, FeatureCommandRelay.relay(1L, new String[] {"/testcmd"}, bot));
        assertTrue(bot.sent.isEmpty());
    }

    @Test
    public void aRegisteredCommandIsAnsweredWithItsArguments() throws Exception {
        List<String> heard = new ArrayList<>();
        assertTrue(TelegramCommands.register("testcmd", args -> {
            heard.add(String.join(" ", args));
            return "Lights on";
        }));
        assertEquals(Boolean.TRUE, FeatureCommandRelay.relay(7L, new String[] {"/TestCmd", "on", "front"}, bot));
        assertEquals(List.of("/TestCmd on front"), heard);
        assertEquals(List.of("Lights on"), bot.sent);
        JSONObject asked = bot.asked.get(0);
        assertEquals("FEATURE_COMMAND", asked.getString("command"));
        assertEquals("testcmd", asked.getString("name"));
    }

    @Test
    public void aDaemonThatDoesNotAnswerIsToldApart() {
        bot.daemonDown = true;
        assertNull(FeatureCommandRelay.relay(1L, new String[] {"/testcmd"}, bot));
        // Not even asked for a name that can't be a command.
        assertEquals(Boolean.FALSE, FeatureCommandRelay.relay(1L, new String[] {"/"}, bot));
        assertEquals(Boolean.FALSE, FeatureCommandRelay.relay(1L, new String[] {"/bad-name!"}, bot));
        assertEquals(1, bot.asked.size());
    }

    @Test
    public void aHandlerThatFailsStillAnswersAndRepliesAreCapped() {
        TelegramCommands.register("testcmd", args -> {
            throw new IllegalStateException("feature bug");
        });
        String failed = TelegramCommands.run("testcmd", new String[] {"/testcmd"});
        assertTrue(failed != null && !failed.isEmpty() && !failed.contains("feature bug"));
        TelegramCommands.register("testcmd", args -> "x".repeat(10_000));
        assertEquals(TelegramCommands.MAX_REPLY, TelegramCommands.run("testcmd", null).length());
        assertFalse(TelegramCommands.register("Bad", args -> ""));
        assertFalse(TelegramCommands.register("testcmd", null));
    }

    @Test
    public void theIpcNeedsTheBotsSessionAndTheRouterFallsBack() throws Exception {
        String policy = read("src/main/java/com/overdrive/app/server/IpcCallerPolicy.java");
        int session = policy.indexOf("SHELL_COMMANDS_NEEDING_SESSION =");
        assertTrue(policy.indexOf("\"FEATURE_COMMAND\"", session) > session);
        String ipc = read("src/main/java/com/overdrive/app/server/SurveillanceIpcServer.java");
        assertTrue(ipc.contains("case \"FEATURE_COMMAND\":"));
        assertTrue(ipc.contains("com.overdrive.app.telegram.TelegramCommands.run(name, args)"));
        String router = read("src/main/java/com/overdrive/app/daemon/telegram/CommandRouter.java");
        int relay = router.indexOf("FeatureCommandRelay.relay(chatId, args, context)");
        int unknown = router.indexOf("\"router.unknown_command\"");
        assertTrue(relay > 0 && unknown > relay);
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            for (Path candidate : new Path[] {current.resolve(relativePath), current.resolve("app").resolve(relativePath)}) {
                if (Files.isRegularFile(candidate)) {
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
