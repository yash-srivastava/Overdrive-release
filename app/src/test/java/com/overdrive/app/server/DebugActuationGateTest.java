package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.byd.HazardLightProbe;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** Debug write routes answer 409 unless the car is confirmed parked. */
public class DebugActuationGateTest {
    private static final String[] WRITES = {
            "/api/debug/light/fire?candidate=L&confirm=YES",
            "/api/debug/light/fire-all?confirm=YES",
            "/api/debug/light/cabin?api=lamps&value=2&confirm=YES",
            "/api/debug/light/cabin?api=next&confirm=YES",
            "/api/debug/car-property/set?key=0x1&value=1&confirm=YES",
            "/api/debug/seat/write?axis=horizontal&value=52&confirm=YES",
    };

    private final Supplier<String> liveMovement = DebugActuationGate.movementBlockReason;

    @After public void restoreMovement() {
        DebugActuationGate.movementBlockReason = liveMovement;
    }

    @Test public void writesRefuseWhileMovingOrWhenParkedIsUnconfirmed() throws Exception {
        String[][] cases = {
                {"moving", "vehicle_control.blocked_driving"},
                {"not_park", "vehicle_control.blocked_driving"},
                {"gear_unknown", "vehicle_control.blocked_unconfirmed"},
                {"speed_unknown", "vehicle_control.blocked_unconfirmed"},
                {"state_unknown", "vehicle_control.blocked_unconfirmed"},
        };
        for (String[] c : cases) {
            DebugActuationGate.movementBlockReason = () -> c[0];
            for (String path : WRITES) {
                String response = invoke(path);
                assertTrue(path + " " + c[0], response.startsWith("HTTP/1.1 409"));
                JSONObject body = body(response);
                assertFalse(body.getBoolean("success"));
                assertEquals("blocked_driving", body.getString("outcome"));
                assertEquals(Messages.get(c[1]), body.getString("message"));
            }
        }
    }

    @Test public void writesReachTheirOwnChecksWhenParked() throws Exception {
        DebugActuationGate.movementBlockReason = () -> null;
        // Without confirm (or key) each route stops at its own check, past the gate, before any write.
        String[][] cases = {
                {"/api/debug/light/fire?candidate=L", "without confirm=YES"},
                {"/api/debug/light/fire-all", "without confirm=YES"},
                {"/api/debug/light/cabin?api=lamps&value=2", "without confirm=YES"},
                {"/api/debug/car-property/set", "Missing 'key'"},
                {"/api/debug/seat/write?axis=horizontal&value=52", "without confirm=YES"},
        };
        for (String[] c : cases) {
            String response = invoke(c[0]);
            assertTrue(c[0], response.startsWith("HTTP/1.1 200"));
            assertTrue(c[0], body(response).getString("error").contains(c[1]));
        }
    }

    @Test public void fireAllStopsWhenTheCarLeavesParkMidRun() throws Exception {
        List<String> fired = new ArrayList<>();
        DebugActuationGate.movementBlockReason = () -> fired.isEmpty() ? null : "moving";
        JSONArray results = LightDebugApiHandler.fireEach(c -> {
            fired.add(c.id);
            return new JSONObject();
        });
        assertEquals(1, fired.size());
        assertEquals(2, results.length());
        JSONObject skipped = results.getJSONObject(1);
        assertEquals(HazardLightProbe.candidates()[1].id, skipped.getString("id"));
        assertTrue(skipped.getBoolean("skipped"));
        assertEquals("moving", skipped.getString("reason"));
    }

    @Test public void everyWriteHandlerChecksTheGateFirst() throws Exception {
        String[][] handlers = {
                {"LightDebugApiHandler", "handleFire("},
                {"LightDebugApiHandler", "handleFireAll("},
                {"LightDebugApiHandler", "handleCabin("},
                {"CarPropertyDebugApiHandler", "handleSet("},
                {"SeatDebugApiHandler", "handleWrite("},
                {"AutoServiceDebugApiHandler", "handleRemoteControl("},
                {"AutoServiceDebugApiHandler", "handleSdkRemoteControl("},
        };
        for (String[] h : handlers) {
            String src = read("app/src/main/java/com/overdrive/app/server/" + h[0] + ".java");
            int start = src.indexOf("private static boolean " + h[1]);
            assertTrue(h[0] + "." + h[1], start > 0);
            String body = src.substring(src.indexOf('{', start) + 1).trim();
            assertTrue(h[0] + "." + h[1], body.startsWith("if (!DebugActuationGate.allow(out)) return true;"));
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

    private static String invoke(String path) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (path.startsWith("/api/debug/light/")) {
            LightDebugApiHandler.handle("GET", path, null, out);
        } else if (path.startsWith("/api/debug/car-property")) {
            CarPropertyDebugApiHandler.handle("GET", path, null, out);
        } else {
            SeatDebugApiHandler.handle("GET", path, null, out);
        }
        return out.toString(StandardCharsets.UTF_8.name());
    }

    private static JSONObject body(String response) throws Exception {
        return new JSONObject(response.substring(response.indexOf("\r\n\r\n") + 4));
    }
}
