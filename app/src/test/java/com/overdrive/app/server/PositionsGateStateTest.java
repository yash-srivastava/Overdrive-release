package com.overdrive.app.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * #2789: a parked car whose seats cannot be read showed "Not in Park". The live-read
 * error replies must carry the gate state, the page must not invent not_park when no
 * reason arrives, moving gets its own text, and a car without seat memory must not be
 * told positions can be applied.
 */
public class PositionsGateStateTest {

    private static String read(String relative) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 6 && current != null; i++) {
            Path candidate = current.resolve(relative);
            if (Files.exists(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("not found: " + relative);
    }

    @Test
    public void liveReadErrorsCarryTheGateState() throws Exception {
        String handler = read("app/src/main/java/com/overdrive/app/server/PositionsApiHandler.java");
        int sendLiveError = handler.indexOf("private static void sendLiveError");
        assertTrue(sendLiveError >= 0);
        String body = handler.substring(sendLiveError, handler.indexOf("\n    }", sendLiveError));
        assertTrue(body.contains("putGateState(err)"));
        // All three readLive failures go through it: no context, empty read, all-sentinel.
        assertTrue(handler.split("sendLiveError\\(out,").length - 1 >= 3);
    }

    @Test
    public void pageNeverInventsNotParkAndMovingHasItsOwnText() throws Exception {
        String page = read("app/src/main/assets/web/shared/seat-positions.js");
        assertFalse(page.contains("movementBlocked ? 'not_park'"));
        assertTrue(page.contains("movementBlocked ? 'state_unknown'"));
        assertTrue(page.contains("movementBlockReason === 'moving'"));
        assertTrue(page.contains("seatpos.gate_car_moving"));
        assertTrue(page.contains("seatpos.gate_parked_powered"));
        String en = read("app/src/main/assets/web/i18n/en.json");
        assertTrue(en.contains("\"gate_car_moving\": \"The car is moving"));
        assertTrue(en.contains("\"gate_parked_powered\": \"Parked and powered.\""));
        String html = read("app/src/main/assets/web/local/seat-positions.html");
        assertTrue(html.contains("seat-positions.js?v=14"));
    }
}
