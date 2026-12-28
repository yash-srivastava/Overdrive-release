package com.overdrive.app.telenav;

import static com.overdrive.app.config.SourceTextForTest.body;
import static com.overdrive.app.config.SourceTextForTest.count;
import static com.overdrive.app.config.SourceTextForTest.withoutComments;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * The destination card's Android-bound paths, checked in their source: the order of the checks is
 * what keeps a card off the screen while moving, cancelled, or without its Telenav.
 */
public class DeferredNavSourceTest {

    private static final String SRC = "app/src/main/java/com/overdrive/app/";

    @Test
    public void theStartOfferChecksTheCarIsStillOnBeforeItShows() throws Exception {
        String onAccOn = body(read(SRC + "telenav/DeferredNavManager.kt"), "private fun onAccOn() {");
        int settle = onAccOn.indexOf("Thread.sleep(SHOW_DELAY_MS)");
        int stillOn = onAccOn.indexOf("if (parked == true)", settle);
        int park = onAccOn.indexOf("parkState() != DeferredNavEntry.PARKED", settle);
        int send = onAccOn.indexOf("sendShowPrompt(");
        assertTrue(onAccOn, settle >= 0 && stillOn > settle && stillOn < send);
        assertTrue(onAccOn, park > settle && park < send);
    }

    @Test
    public void aCancelBeatsACardOnItsWay() throws Exception {
        String manager = read(SRC + "telenav/DeferredNavManager.kt");
        String shown = body(manager, "private fun afterShown(e: DeferredNavEntry): Boolean {");
        int noted = shown.indexOf("shownMuse = e");
        int check = shown.indexOf("wasCancelled(e.id)");
        assertTrue("noted before the check, so a cancel sees it or is seen", noted >= 0 && check > noted);
        assertTrue(shown.indexOf("sendDismiss(e.id)", check) > check);
        String cancel = body(manager, "fun cancelMuse(): DeferredNavEntry? {");
        int lock = cancel.indexOf("synchronized(queueLock)");
        int markShown = cancel.indexOf("cancelled.add(shown.id)");
        int read = cancel.indexOf("val e = current()");
        int markQueued = cancel.indexOf("cancelled.add(e.id)");
        int write = cancel.indexOf("UnifiedConfigManager.updateValues(");
        assertTrue("every mark under the queue lock, the card's before the queue is read",
                lock >= 0 && markShown > lock && read > markShown && markQueued > read && write > markQueued);
        assertTrue("a card the drive-off watch took down still counts",
                cancel.contains("synchronized(dismissLock) { takenDownId == card.id || sendDismiss(card.id) }"));
        String driveOff = body(manager, "private fun watchDriveOff(e: DeferredNavEntry) {");
        int lockedDismiss = driveOff.indexOf("synchronized(dismissLock)");
        assertTrue("the take-down and its mark under the same lock as a cancel's",
                lockedDismiss >= 0 && driveOff.indexOf("takenDownId = e.id") > lockedDismiss
                        && driveOff.indexOf("requeue(e)") > driveOff.indexOf("takenDownId = e.id"));
        String requeue = body(manager, "private fun requeue(e: DeferredNavEntry) {");
        assertTrue(requeue.contains("wasCancelled(e.id)") && requeue.contains("e.again(newId())"));
    }

    @Test
    public void aCardIsNeverShownTwiceForOneId() throws Exception {
        String manager = read(SRC + "telenav/DeferredNavManager.kt");
        String offer = body(manager, "private fun offerLatest(expectId: String?, apps: List<String>?): Int {");
        int spent = offer.indexOf("spent(e.id)");
        assertTrue(offer, spent >= 0 && spent < offer.indexOf("sendShowPrompt("));
        assertTrue(body(manager, "private fun afterShown(e: DeferredNavEntry): Boolean {")
                .contains("if (!clearIfCurrent(e.id)) shownIds.add(e.id)"));
        assertTrue(withoutComments(manager).contains("parked != true && e != null && e.isMuse && !spent(e.id)"));
        String onAccOn = body(manager, "private fun onAccOn() {");
        int unavailable = onAccOn.indexOf("ACC-on: prompt unavailable; keeping pending");
        assertTrue("a failed start card is tried again in Park this drive",
                onAccOn.indexOf("waitForPark = d.isMuse", unavailable) > unavailable);
        assertTrue(onAccOn.indexOf("spent(d.id)") < onAccOn.indexOf("sendShowPrompt("));
    }

    @Test
    public void theAppTrustsOnlyItsOwnSecretAndASilentCallerGoesQuickly() throws Exception {
        String server = withoutComments(read(SRC + "telenav/TelenavIpcServer.java"));
        assertTrue(server.contains("AuthManager.validateThumbTokenOwnSecret(subject, token)"));
        assertEquals(0, count(server, "AuthManager.getState()"));
        assertEquals(0, count(server, "validateThumbToken("));
        // No up-to-date own copy yet: fetched once (off the main thread, on the worker), then checked once more.
        int first = server.indexOf("if (ownSecretValid(subject, token)) return true;");
        int fetch = server.indexOf("AuthManager.ensureOwnSecretCopy(OWN_COPY_WAIT_MS)");
        int again = server.indexOf("boolean ok = ownSecretValid(subject, token);");
        assertTrue(first >= 0 && fetch > first && again > fetch);
        assertEquals(1, count(server, "AuthManager.ensureOwnSecretCopy("));
        assertTrue(server.contains("OWN_COPY_WAIT_MS = 2_000L"));
        String handle = body(server, "private static void handle(Socket socket, NavIpcGate.Caller caller, int uid) {");
        int timeout = handle.indexOf("socket.setSoTimeout(REQUEST_READ_MS)");
        assertTrue(handle, timeout >= 0 && timeout < handle.indexOf("readLine("));
        assertTrue(server.contains("REQUEST_READ_MS = 3_000"));
    }

    @Test
    public void speedCountsAsMovingForTheCard() throws Exception {
        String manager = read(SRC + "telenav/DeferredNavManager.kt");
        assertTrue(body(manager, "private fun watchDriveOff(e: DeferredNavEntry) {")
                .contains("parkState() != DeferredNavEntry.MOVING"));
        assertTrue(withoutComments(manager).contains(
                "private fun parkState(): Int = DeferredNavEntry.withSpeed(gearState(), speedKmh())"));
    }

    @Test
    public void everyDaemonRequestGoesThroughTheSignedClient() throws Exception {
        String manager = withoutComments(read(SRC + "telenav/DeferredNavManager.kt"));
        assertTrue(manager.contains("NavIpcClient.exchange(req.toString(), readTimeoutMs)"));
        assertEquals(0, count(manager, "Socket("));
        assertTrue(body(read(SRC + "server/TelenavDebugApiHandler.java"),
                "private static String forwardToApp(String requestLine, int readTimeoutMs) {")
                .contains("NavIpcClient.exchange("));
        String server = read(SRC + "telenav/TelenavIpcServer.java");
        assertTrue(body(server, "private static void admit(Socket client) {").contains("NavIpcGate.callerOf("));
        assertTrue(body(server, "private static void handle(Socket socket, NavIpcGate.Caller caller, int uid) {")
                .contains("NavIpcGate.requestOf(caller, line, TOKENS)"));
        assertTrue(body(server, "private static void serve() {").contains("logUidLookup();"));
    }

    @Test
    public void aPhoneCardNeedsTelenav() throws Exception {
        String show = body(read(SRC + "telenav/TelenavIpcServer.java"),
                "private static JSONObject showNavPrompt(JSONObject req) throws Exception {");
        int telenav = show.indexOf("!fromMuse && !TelenavActions.isAvailable(appCtx)");
        assertTrue(show, telenav >= 0 && telenav < show.indexOf("onMain("));
    }

    @Test
    public void tapsRightAfterACardAppearsAreIgnored() throws Exception {
        String overlay = read(SRC + "telenav/NavPromptOverlay.kt");
        String present = body(overlay, "private fun present(");
        assertEquals(2, count(present, "if (tooSoon()) return@setOnClickListener"));
        assertTrue(present.indexOf("addedAtMs = SystemClock.uptimeMillis()") > present.indexOf("wm?.addView(card, lp)"));
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
