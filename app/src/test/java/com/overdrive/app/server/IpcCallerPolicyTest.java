package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The surveillance IPC port (19877) takes every command from the main app, only the commands
 * OverDrive's shell daemons send from the shell UID (the sensitive ones with a session), and
 * nothing from any other UID or one it cannot read.
 */
public class IpcCallerPolicyTest {

    @Before public void fakes() {
        OverDriveApps.setPackagesForTest(new LoopbackPeerAuthTest.FakePackages());
        IpcCallerPolicy.setSessionsForTest(jwt -> "valid-session".equals(jwt));
    }

    @After public void restore() {
        OverDriveApps.setPackagesForTest(null);
        IpcCallerPolicy.setSessionsForTest(null);
    }

    private static JSONObject command(String name) throws Exception {
        return new JSONObject().put("command", name);
    }

    private static String refusal(int uid, JSONObject request) {
        return IpcCallerPolicy.refusal(IpcCallerPolicy.callerOf(uid), request.optString("command", ""), request);
    }

    @Test
    public void clientReadTreatsOnlyPeerResetAsEndOfStream() throws Exception {
        java.io.BufferedReader normal = new java.io.BufferedReader(new java.io.StringReader("command\n"));
        assertEquals("command", SurveillanceIpcServer.readClientLine(normal));
        assertEquals(null, SurveillanceIpcServer.readClientLine(normal));
        for (String message : new String[] {"Connection reset", "Connection reset by peer", "Socket closed"}) {
            java.net.SocketException failure = new java.net.SocketException(message);
            java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.StringReader("")) {
                @Override public String readLine() throws java.io.IOException {
                    throw failure;
                }
            };
            if ("Socket closed".equals(message)) {
                try {
                    SurveillanceIpcServer.readClientLine(reader);
                    org.junit.Assert.fail("Unexpectedly swallowed socket failure");
                } catch (java.io.IOException e) {
                    org.junit.Assert.assertSame(failure, e);
                }
            } else {
                assertEquals(null, SurveillanceIpcServer.readClientLine(reader));
            }
        }
    }

    @Test public void callersAreToldByTheirUid() {
        assertEquals(IpcCallerPolicy.Caller.MAIN_APP, IpcCallerPolicy.callerOf(LoopbackPeerAuthTest.MAIN_APP));
        assertEquals(IpcCallerPolicy.Caller.MAIN_APP, IpcCallerPolicy.callerOf(1_000_000 + LoopbackPeerAuthTest.MAIN_APP));
        assertEquals(IpcCallerPolicy.Caller.SHELL, IpcCallerPolicy.callerOf(OverDriveApps.SHELL_UID));
        for (int uid : new int[]{PeerUid.UNKNOWN, 0, 1000, LoopbackPeerAuthTest.LAUNCHER,
                LoopbackPeerAuthTest.IMPOSTOR, LoopbackPeerAuthTest.OTHER_APP}) {
            assertEquals("uid " + uid, IpcCallerPolicy.Caller.REFUSED, IpcCallerPolicy.callerOf(uid));
        }
    }

    @Test public void theMainAppMaySendEverything() throws Exception {
        for (String name : new String[]{"INSTALL_UPDATE", "REPLACE_CONFIG", "EXPORT_CONFIG", "UPDATE_SECTION",
                "UPDATE_VALUES", "SET_CHANNEL", "DELETE_ABRP_TOKEN", "ADD_MQTT_CONNECTION", "IMU_BATCH", "GET_STATUS"}) {
            assertNull(name, refusal(LoopbackPeerAuthTest.MAIN_APP, command(name)));
        }
        assertNull(refusal(LoopbackPeerAuthTest.MAIN_APP,
                command("SET_CONFIG").put("config", new JSONObject().put("codec", "h265"))));
    }

    @Test public void theShellSendsOnlyWhatOverDrivesDaemonsSend() throws Exception {
        int shell = OverDriveApps.SHELL_UID;
        // AccSentryDaemon.
        assertNull(refusal(shell, command("STATUS")));
        assertNull(refusal(shell, command("POWER_NOTICE").put("kind", "low12vStop")));
        assertNull(refusal(shell, command("SET_CONFIG").put("config", new JSONObject().put("enabled", true))));
        assertNull(refusal(shell, command("SET_CONFIG").put("config", new JSONObject().put("stopSurveillance", true))));
        assertNull(refusal(shell, command("SET_CONFIG").put("config", new JSONObject()
                .put("accOff", true).put("accEdgeElapsedMs", 5L).put("heldStateReplay", true))));
        assertNotNull(refusal(shell, command("SET_CONFIG").put("config", new JSONObject()
                .put("accOff", true).put("surveillanceLimitMb", 1L))));
        // TelegramBotDaemon.
        for (String name : new String[]{"CHECK_UPDATE", "LIST_VERSIONS"}) {
            assertNull(name, refusal(shell, command(name)));
        }
        for (String name : new String[]{"INSTALL_UPDATE", "SET_CHANNEL", "EXPORT_CONFIG", "UPLOAD_LOG",
                "START", "STOP", "PARKING_STATUS", "FEATURE_COMMAND"}) {
            assertNotNull(name, refusal(shell, command(name)));
            assertNotNull(name, refusal(shell, command(name).put("jwt", "forged")));
            assertNull(name, refusal(shell, command(name).put("jwt", "valid-session")));
        }
        // Nothing the daemons never send, sessions or not.
        for (String name : new String[]{"REPLACE_CONFIG", "UPDATE_SECTION", "UPDATE_VALUES", "SET_ABRP_CONFIG",
                "DELETE_ABRP_TOKEN", "ADD_MQTT_CONNECTION", "DELETE_SAFE_LOCATION", "IMU_BATCH", "UPDATE_GPS",
                "DETERRENT_INPUT_CAPTURE", "GET_CONFIG", "DISABLE_SURVEILLANCE", ""}) {
            assertNotNull(name, refusal(shell, command(name).put("jwt", "valid-session")));
        }
    }

    @Test public void otherUidsGetNothing() throws Exception {
        for (int uid : new int[]{PeerUid.UNKNOWN, 0, LoopbackPeerAuthTest.LAUNCHER, LoopbackPeerAuthTest.OTHER_APP}) {
            assertNotNull(refusal(uid, command("STATUS")));
            assertNotNull(refusal(uid, command("INSTALL_UPDATE").put("jwt", "valid-session")));
        }
    }

    @Test public void refusalsAreLoggedOnceAMinute() {
        long t = 1_000_000L;
        assertTrue(IpcCallerPolicy.logNow(10999, "connect", t));
        assertTrue(!IpcCallerPolicy.logNow(10999, "connect", t + 59_000L));
        assertTrue(IpcCallerPolicy.logNow(10999, "INSTALL_UPDATE", t + 1_000L));
        assertTrue(IpcCallerPolicy.logNow(10999, "connect", t + 60_000L));
    }

    @Test public void theServerChecksTheCallerBeforeItReadsAndBeforeEachCommand() throws Exception {
        String server = read("app/src/main/java/com/overdrive/app/server/SurveillanceIpcServer.java");
        int start = server.indexOf("    private void handleClient(Socket client) {");
        String body = server.substring(start, server.indexOf("\n    }\n", start));
        int lookup = body.indexOf("int peerUid = PeerUid.of(client);");
        int refused = body.indexOf("if (caller == IpcCallerPolicy.Caller.REFUSED) {");
        int firstRead = body.indexOf("readClientLine(in)");
        int policy = body.indexOf("IpcCallerPolicy.refusal(");
        int dispatch = body.indexOf("handleCommand(request, diLink5Authenticated)");
        int capture = body.indexOf("handleDeterrentInputCapture(client, in, out, request)");
        assertTrue(lookup >= 0 && lookup < refused && refused < firstRead);
        assertTrue(policy > firstRead && policy < capture && policy < dispatch);
        assertTrue(body.contains("caller == IpcCallerPolicy.Caller.MAIN_APP\n"));
    }

    @Test public void httpRequestLinesAreToldFromCommands() {
        for (String line : new String[]{"POST / HTTP/1.1", "GET /status HTTP/1.0", "OPTIONS * HTTP/1.1",
                "PUT /x?y=1 HTTP/2"}) {
            assertTrue(line, SurveillanceIpcServer.looksLikeHttpRequest(line));
        }
        for (String line : new String[]{"{\"command\":\"STATUS\"}", "DISMISS", "GET", "post / HTTP/1.1",
                "POST /", "X-Forwarded-For: 1.2.3.4", "LONGMETHODNAME / HTTP/1.1", " GET / HTTP/1.1"}) {
            assertTrue(line, !SurveillanceIpcServer.looksLikeHttpRequest(line));
        }
    }

    @Test public void theDaemonsOwnCallersStayOnTheirPaths() throws Exception {
        // ABRP and MQTT settings from the web UI run in-process, not over TCP as the shell UID.
        String proxy = read("app/src/main/java/com/overdrive/app/server/DaemonIpcHttpProxy.java");
        assertTrue(proxy.contains("SurveillanceIpcServer.dispatchInProcess(requestFor(command, fields))"));
        assertTrue(!proxy.contains("DaemonIpcClient."));
        // The Telegram bot sends its session with every command to this port.
        String bot = read("app/src/main/java/com/overdrive/app/daemon/TelegramBotDaemon.java");
        assertTrue(bot.contains("if (port == SURVEILLANCE_IPC_PORT && !command.has(\"jwt\")) {"));
        assertTrue(bot.contains("private static final int SURVEILLANCE_IPC_PORT = 19877;"));
        assertEquals(null, SurveillanceIpcServerHolder.noServerAnswer());
    }

    /** dispatchInProcess before any server exists in this JVM answers null (the HTTP side then reports it). */
    static final class SurveillanceIpcServerHolder {
        static JSONObject noServerAnswer() throws Exception {
            java.lang.reflect.Field f = SurveillanceIpcServer.class.getDeclaredField("inProcess");
            f.setAccessible(true);
            Object was = f.get(null);
            f.set(null, null);
            try {
                return SurveillanceIpcServer.dispatchInProcess(new JSONObject().put("command", "GET_ABRP_STATUS"));
            } finally {
                f.set(null, was);
            }
        }
    }

    private static String read(String relative) throws Exception {
        Path path = Paths.get(System.getProperty("user.dir"), relative);
        if (!Files.exists(path)) path = Paths.get(System.getProperty("user.dir")).getParent().resolve(relative);
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
