package com.overdrive.app.voice.daemon;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.json.JSONObject;
import org.junit.Test;

/**
 * Pins the executor's answer to a seat the car cannot control: a plain refusal with a message that
 * names the seats it can, never a guess at the driver's or passenger's seat; and the ambient
 * main-switch failure that names its cause (unsupported on this car vs a refused write).
 */
public class VoiceIntentExecutorContractTest {

    private static final String EXECUTOR =
            "src/main/java/com/overdrive/app/voice/daemon/VoiceIntentExecutor.java";

    @Test
    public void unsupportedSeatIsRefusedWithAnExplicitMessage() throws Exception {
        String body = block(readProjectFile(EXECUTOR),
                "    private static void seat(Plan plan, JSONObject slots, boolean ventilation) {");
        assertTrue(body.contains("UNSUPPORTED_SEATS.contains(seat)"));
        assertTrue(body.contains("plan.code = REFUSED;"));
        assertTrue(body.contains(
                "\"Only the driver and passenger seats can be controlled by voice.\""));
        // A bad level is still "unsupported", not a refusal.
        assertTrue(body.contains("unsupported(plan, \"Seat levels are off, low and high"));
    }

    @Test
    public void unsupportedSeatsCoverEverythingTheMatcherCanReport() throws Exception {
        String src = readProjectFile(EXECUTOR);
        int at = src.indexOf("UNSUPPORTED_SEATS = new HashSet<>(Arrays.asList(");
        assertTrue(at >= 0);
        String set = src.substring(at, src.indexOf("));", at));
        for (String seat : new String[] {"rear", "back", "left", "right", "all"}) {
            assertTrue(seat, set.contains("\"" + seat + "\""));
        }
    }

    @Test
    public void ambientFailureSaysUnsupportedOnlyWhenTheCarReportsNoAmbientState() {
        // Readback UNAVAILABLE on every source: the car does not report ambient lights at all.
        assertEquals("unsupported", VoiceIntentExecutor.ambientFailureCode(Boolean.FALSE));
        assertEquals("This car does not report ambient lights, so they cannot be switched by voice.",
                VoiceIntentExecutor.ambientFailureMessage(Boolean.FALSE));
        // The car reports a state but refused the write: a write error, named as such.
        assertEquals("failed", VoiceIntentExecutor.ambientFailureCode(Boolean.TRUE));
        assertEquals("The car refused the ambient light switch on every path.",
                VoiceIntentExecutor.ambientFailureMessage(Boolean.TRUE));
        // The readback itself threw: never upgrade to unsupported on a guess.
        assertEquals("failed", VoiceIntentExecutor.ambientFailureCode(null));
        assertEquals("The car refused the ambient light switch on every path.",
                VoiceIntentExecutor.ambientFailureMessage(null));
    }

    @Test
    public void ambientPowerRefinesOnlyARouterFailure() throws Exception {
        String body = block(readProjectFile(EXECUTOR),
                "    private static void ambientPower(Plan plan, JSONObject slots) {");
        int toggle = body.indexOf("toggle(plan, slots, \"on\", on -> new VehicleCommandRouter.AmbientPowerCommand(on, \"both\")");
        int guard = body.indexOf("if (!FAILED.equals(plan.code)) return;");
        int readback = body.indexOf("ambientStateReported()");
        assertTrue(toggle >= 0);
        assertTrue(guard > toggle);
        assertTrue(readback > guard);
        // The write is never skipped on the readback alone: a trim may accept the write yet report nothing.
        assertTrue(body.indexOf("toggle(") < body.indexOf("ambientStateReported"));
    }

    @Test
    public void outcomeLogNamesTheReasonWhenACommandDidNotComplete() throws Exception {
        assertEquals("done", VoiceIntentExecutor.outcomeLog(
                new JSONObject().put("code", "done").put("message", "Ambient lights off.")));
        assertEquals("failed: The car refused the ambient light switch on every path.",
                VoiceIntentExecutor.outcomeLog(new JSONObject().put("code", "failed")
                        .put("message", "The car refused the ambient light switch on every path.")));
        assertEquals("unsupported: Say on or off.", VoiceIntentExecutor.outcomeLog(
                new JSONObject().put("code", "unsupported").put("message", " Say on or off. ")));
        assertEquals("failed", VoiceIntentExecutor.outcomeLog(new JSONObject().put("code", "failed")));
        assertEquals("failed", VoiceIntentExecutor.outcomeLog(null));
        assertEquals("refused: line one line two", VoiceIntentExecutor.outcomeLog(
                new JSONObject().put("code", "refused").put("message", "line one\nline two")));
    }

    @Test
    public void seatIntentsStayTiered() throws Exception {
        String body = block(readProjectFile(EXECUTOR), "    static int tierOf(String intent) {");
        assertTrue(body.contains("\"seat.heat\""));
        assertTrue(body.contains("\"seat.vent\""));
    }

    @Test
    public void appOpenIsATierOneExtendedIntent() {
        assertTrue(VoiceIntentExecutor.EXTENDED.contains("app.open"));
        assertTrue(!VoiceIntentExecutor.RISKY.contains("app.open"));
        assertEquals(1, VoiceIntentExecutor.tierOf("app.open"));
    }

    @Test
    public void mediaSearchCarriesTheNamedAppAndItsReasons() throws Exception {
        String body = block(readProjectFile(EXECUTOR),
                "    private static void mediaSearch(Plan plan, JSONObject slots) {");
        assertTrue(body.contains(".with(\"app\","));
        assertTrue(body.contains("\"rejected\""));
        assertTrue(body.contains("\"app_not_found\""));
    }

    @Test
    public void navGoIsHandledInRunWithTheSessionAndConfirmToken() throws Exception {
        // nav.go needs the session and confirm token, which only run() has, so it is handled
        // there and removed from runExtended.
        String run = block(readProjectFile(EXECUTOR),
                "    private static JSONObject run(String intent, JSONObject slots, String session, String confirmToken) {");
        assertTrue(run.contains("case \"nav.go\":"));
        assertTrue(run.contains("VoiceNavigator.navigate(slots.optString(\"query\", \"\"),"));
        // The other name of the place is passed for the second search.
        assertTrue(run.contains("slots.optString(\"query_alt\", \"\")"));
        assertTrue(run.contains("session, confirmToken"));
        // The response carries the token the way missing is carried.
        assertTrue(run.contains("out.put(\"confirmToken\", plan.confirmToken);"));
        // Nothing else still routes nav.go through runExtended.
        String extended = block(readProjectFile(EXECUTOR),
                "    private static boolean runExtended(Plan plan, String intent, JSONObject slots) {");
        assertTrue(!extended.contains("case \"nav.go\":"));
    }

    @Test
    public void mediaPlayPassesTheNamedAppOnAndTheOthersDoNot() throws Exception {
        String body = block(readProjectFile(EXECUTOR),
                "    private static boolean runExtended(Plan plan, String intent, JSONObject slots) {");
        assertTrue(body.contains("case \"media.play\": media(plan, \"play\", slots.optString(\"app\", \"\"));"));
        assertTrue(body.contains("case \"media.pause\": media(plan, \"pause\", \"\");"));
        assertTrue(body.contains("case \"media.next\": media(plan, \"next\", \"\");"));
        assertTrue(body.contains("case \"media.previous\": media(plan, \"previous\", \"\");"));
    }

    @Test
    public void aCarThatCannotSwitchOffIsNotAskedFirst() throws Exception {
        String run = block(readProjectFile(EXECUTOR),
                "    private static JSONObject run(String intent, JSONObject slots, String session, String confirmToken) {");
        int check = run.indexOf("powerOffRouteOf()");
        assertTrue(check >= 0);
        // After the step-up refusal and before the confirmation is consumed.
        assertTrue(check > run.indexOf("stepUpRefusalText()"));
        assertTrue(check < run.indexOf("VoiceConfirmations.consume("));
    }

    @Test
    public void powerOffKeepsItsConfirmationAndPicksTheRailBeforeAsking() {
        assertTrue(VoiceIntentExecutor.RISKY.contains("vehicle.power_off"));
        // Local rail first, else the verified cloud, else no.
        assertEquals(VoiceIntentExecutor.PowerOffRoute.LOCAL,
                VoiceIntentExecutor.powerOffRoute(true, false,
                        VoiceIntentExecutor.CloudPowerOff.UNSUPPORTED));
        assertEquals(VoiceIntentExecutor.PowerOffRoute.LOCAL,
                VoiceIntentExecutor.powerOffRoute(true, true,
                        VoiceIntentExecutor.CloudPowerOff.UNSUPPORTED));
        assertEquals(VoiceIntentExecutor.PowerOffRoute.UNAVAILABLE,
                VoiceIntentExecutor.powerOffRoute(false, false,
                        VoiceIntentExecutor.CloudPowerOff.SUPPORTED));
        assertEquals(VoiceIntentExecutor.PowerOffRoute.UNAVAILABLE,
                VoiceIntentExecutor.powerOffRoute(false, true,
                        VoiceIntentExecutor.CloudPowerOff.UNSUPPORTED));
        assertEquals(VoiceIntentExecutor.PowerOffRoute.CLOUD,
                VoiceIntentExecutor.powerOffRoute(false, true,
                        VoiceIntentExecutor.CloudPowerOff.SUPPORTED));
        // An unread list is not a "no": ask, and let the router check it.
        assertEquals(VoiceIntentExecutor.PowerOffRoute.CLOUD,
                VoiceIntentExecutor.powerOffRoute(false, true,
                        VoiceIntentExecutor.CloudPowerOff.UNKNOWN));
        // A missing cached list is unknown, never unsupported.
        assertEquals(VoiceIntentExecutor.CloudPowerOff.UNKNOWN,
                VoiceIntentExecutor.cloudPowerOff(null));
    }

    @Test
    public void thePowerOffRouteChecksTheLocalServiceNotTheOwnerSwitch() throws Exception {
        // The route must use hasLocalService: a car with the service stays on it even when the
        // owner switched the local key off, and then fails as before instead of going to the cloud.
        String body = block(readProjectFile(EXECUTOR),
                "    private static PowerOffRoute powerOffRouteOf() {");
        assertTrue(body.contains("hasLocalService("));
        assertTrue(!body.contains("isAvailable("));
    }

    @Test
    public void aCloudPowerOffLookupThatFailsIsATryableFailureNotUnsupported() throws Exception {
        // finishFrom already maps NOT_SUPPORTED to UNSUPPORTED, so the failed-lookup branch must
        // overwrite the code with FAILED and say the car is still on, not that it cannot do it.
        String body = block(readProjectFile(EXECUTOR), "    private static void powerOff(Plan plan) {");
        assertTrue(body.contains("plan.code = FAILED;"));
        assertTrue(body.contains("POWER_OFF_NOT_REACHED"));
    }

    @Test
    public void theNamedPlaySuccessMessageNamesThePlayingApp() throws Exception {
        assertEquals("Playing.", VoiceIntentExecutor.playSuccessMessage(
                new JSONObject().put("app", "")));
        assertEquals("Playing.", VoiceIntentExecutor.playSuccessMessage(null));
        assertEquals("Playing in Spotify.", VoiceIntentExecutor.playSuccessMessage(
                new JSONObject().put("app", "Spotify")));
    }

    @Test
    public void theNamedPlayFailureMessagesNameTheAppAndTheReason() {
        assertEquals("That music app is not on the car or did not open.",
                VoiceIntentExecutor.appNotFoundMessage());
        assertEquals("Spotify is open, but it did not start playing. Ask what to play.",
                VoiceIntentExecutor.namedPlayDidNotStartMessage("Spotify"));
        assertEquals("YouTube Music is open, but it did not start playing. Ask what to play.",
                VoiceIntentExecutor.namedPlayDidNotStartMessage("YouTube Music"));
    }

    @Test
    public void theSearchSuccessMessageUsesOnlyTheKnownParts() {
        assertEquals("Playing.", VoiceIntentExecutor.searchSuccessMessage("", "", ""));
        assertEquals("Playing in Spotify.", VoiceIntentExecutor.searchSuccessMessage("", "", "Spotify"));
        assertEquals("Playing Tum Hi Ho.", VoiceIntentExecutor.searchSuccessMessage("Tum Hi Ho", "", ""));
        assertEquals("Playing Tum Hi Ho by Arijit Singh.",
                VoiceIntentExecutor.searchSuccessMessage("Tum Hi Ho", "Arijit Singh", ""));
        assertEquals("Playing Tum Hi Ho by Arijit Singh in Spotify.",
                VoiceIntentExecutor.searchSuccessMessage("Tum Hi Ho", "Arijit Singh", "Spotify"));
    }

    /** Returns the text between a method's opening line and its closing brace at the same indent. */
    private static String block(String src, String openingLine) {
        int start = src.indexOf(openingLine);
        assertTrue("missing " + openingLine.trim(), start >= 0);
        int bodyStart = start + openingLine.length();
        int end = src.indexOf("\n    }\n", bodyStart);
        assertTrue(end > bodyStart);
        return src.substring(bodyStart, end);
    }

    private static String readProjectFile(String relativePath) throws Exception {
        Path current = Paths.get("").toAbsolutePath();
        Path direct = current.resolve(relativePath);
        Path file = Files.exists(direct)
                ? direct : current.resolve("app").resolve(relativePath);
        if (!Files.exists(file)) {
            throw new AssertionError("Could not locate project file: " + relativePath);
        }
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
