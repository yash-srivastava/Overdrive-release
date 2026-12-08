package com.overdrive.app.policy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.rails.host.RailsCommandRunnerAccess;
import com.overdrive.rails.RailsContract;
import com.overdrive.rails.VehicleCommand;

import org.json.JSONObject;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * The on-car veto: with none set everything is allowed, as before; a set veto is asked by the voice assistant, key
 * mapping and the launcher's vehicle commands, and never by the owner's remote API; a veto that throws allows.
 */
public class OnCarPolicyTest {

    @BeforeClass
    public static void quietLogs() {
        com.overdrive.app.logging.DaemonLogger.Config config = new com.overdrive.app.logging.DaemonLogger.Config();
        config.enableConsoleLog = false;
        config.enableFileLog = false;
        config.enableStdoutLog = true;
        com.overdrive.app.logging.DaemonLogger.configure(config);
    }

    @After
    public void noVeto() {
        OnCarPolicy.set(null);
    }

    @Test
    public void withoutAVetoEverythingIsAllowed() {
        for (String surface : new String[] {OnCarPolicy.VOICE, OnCarPolicy.KEYMAP, OnCarPolicy.RAILS, "other"}) {
            assertTrue(OnCarPolicy.allows(surface, "unlock"));
            assertTrue(OnCarPolicy.allows(surface, null));
        }
    }

    @Test
    public void aVetoDecidesPerSurfaceAndAction() {
        List<String> asked = new ArrayList<>();
        OnCarPolicy.set((surface, action) -> {
            asked.add(surface + " " + action);
            return !(OnCarPolicy.RAILS.equals(surface) && "unlock".equals(action));
        });
        assertFalse(OnCarPolicy.allows(OnCarPolicy.RAILS, "unlock"));
        assertTrue(OnCarPolicy.allows(OnCarPolicy.RAILS, "climate-defrost"));
        assertTrue(OnCarPolicy.allows(OnCarPolicy.VOICE, "unlock"));
        assertEquals(List.of("rails unlock", "rails climate-defrost", "voice unlock"), asked);
        OnCarPolicy.set(null);
        assertTrue(OnCarPolicy.allows(OnCarPolicy.RAILS, "unlock"));
    }

    @Test
    public void aVetoThatThrowsAllows() {
        OnCarPolicy.set((surface, action) -> {
            throw new IllegalStateException("veto bug");
        });
        assertTrue(OnCarPolicy.allows(OnCarPolicy.RAILS, "climate-defrost"));
        assertTrue(OnCarPolicy.allows(OnCarPolicy.VOICE, "climate.defrost_front"));
    }

    @Test
    public void theLaunchersVehicleCommandsAreRefusedBeforeTheyAreSent() {
        VehicleCommand unlock = VehicleCommand.of(VehicleCommand.UNLOCK);
        OnCarPolicy.set((surface, action) -> !(OnCarPolicy.RAILS.equals(surface) && "unlock".equals(action)));
        RailsCommandRunnerAccess.Outcome refused = RailsCommandRunnerAccess.submit(unlock);
        assertEquals(RailsContract.STATUS_REFUSED, refused.status);
        assertEquals("not even REQUESTED", 0, refused.resultsHeard);

        OnCarPolicy.set(null);
        RailsCommandRunnerAccess.Outcome allowed = RailsCommandRunnerAccess.submit(unlock);
        assertEquals(RailsContract.STATUS_OK, allowed.status);
    }

    @Test
    public void theVoiceAssistantIsRefusedBeforeItActs() throws Exception {
        OnCarPolicy.set((surface, action) -> !OnCarPolicy.VOICE.equals(surface));
        JSONObject reply = com.overdrive.app.voice.daemon.VoiceIntentExecutor.execute(
                new JSONObject().put("intent", "vehicle.unlock"));
        assertEquals("refused", reply.getString("code"));
        assertFalse(reply.getBoolean("ok"));
        assertEquals(0, reply.getJSONArray("applied").length());
        assertEquals("That isn't available on the car right now.", reply.getString("message"));
    }

    @Test
    public void onlyTheCarsOwnSurfacesAsk() throws Exception {
        String voice = read("src/main/java/com/overdrive/app/voice/daemon/VoiceIntentExecutor.java");
        assertTrue(voice.contains("OnCarPolicy.allows(com.overdrive.app.policy.OnCarPolicy.VOICE, intent)"));
        String handsFree = read("src/main/java/com/overdrive/app/server/GenAiApiHandler.java");
        assertTrue(handsFree.contains("if (voicePath && !com.overdrive.app.policy.OnCarPolicy.allows("));
        String keys = read("src/main/java/com/overdrive/app/server/KeymapApiHandler.java");
        assertTrue(keys.contains("OnCarPolicy.allows(com.overdrive.app.policy.OnCarPolicy.KEYMAP, kind)"));
        int veto = keys.indexOf("OnCarPolicy.KEYMAP, kind");
        assertTrue("before the bound action runs", veto > 0 && veto < keys.indexOf("JSONObject r = runBoundAction(req);"));
        String rails = read("src/main/java/com/overdrive/app/rails/host/RailsCommandRunner.java");
        assertTrue(rails.contains("OnCarPolicy.allows(com.overdrive.app.policy.OnCarPolicy.RAILS, name)"));
        // The owner's remote API never asks.
        for (String remote : new String[] {
                "src/main/java/com/overdrive/app/server/VehicleControlApiHandler.java",
                "src/main/java/com/overdrive/app/server/HttpServer.java",
                "src/main/java/com/overdrive/app/byd/routing/VehicleCommandRouter.java"}) {
            assertFalse(remote, read(remote).contains("OnCarPolicy"));
        }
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
