package com.overdrive.app.overlay;

import static com.overdrive.app.config.SourceTextForTest.body;
import static com.overdrive.app.config.SourceTextForTest.count;
import static com.overdrive.app.config.SourceTextForTest.withoutComments;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * lv2-contribaudit: the home's broadcasts on a build that carries no launcher (a contributor's, signed with another
 * key), where the official launcher can't hold the rails' signature permission. Android-bound code is checked in its
 * source: the official build keeps the permission on both ways; the other build hears the official launcher only by the
 * PendingIntent it carries, off the main thread, and sends to the launcher only through the one rule
 * (OfficialLauncher.launcherReceiverPermission, tested in OfficialLauncherTest).
 */
public class HomeFrontContributorBuildTest {
    private static final String SRC = "app/src/main/java/com/overdrive/app/";
    private static final String HOME_FRONT = SRC + "overlay/HomeFront.java";
    private static final String STATUS = SRC + "overlay/StatusOverlayService.java";

    @Test
    public void theOfficialBuildKeepsThePermissionBothWays() throws Exception {
        String ensure = body(read(HOME_FRONT), "public static synchronized void ensure(");
        assertTrue(ensure.contains("register(app, receiver, RailsContract.PERMISSION, main);"));
        // the receiver without a permission only where the build carries no launcher
        assertTrue(ensure.contains("if (!BuildConfig.CARRIES_LAUNCHER) register(app, fromOfficial, null, Sender.handler());"));
        String send = body(read(HOME_FRONT), "public static void sendToLauncher(");
        int gate = send.indexOf("if (BuildConfig.CARRIES_LAUNCHER || !BarContract.LAUNCHER_PACKAGE.equals(intent.getPackage())) {");
        assertTrue(gate >= 0);
        int withPermission = send.indexOf("context.sendBroadcast(intent, RailsContract.PERMISSION);");
        assertTrue(withPermission > gate);
        assertEquals("the official build's way is the gate's own, with the permission",
                send.indexOf("{", gate), send.lastIndexOf("{", withPermission));
        // the other build: only through the rule, and only for the launcher's own package
        assertTrue(send.contains("OfficialLauncher.launcherReceiverPermission(context.getPackageManager(), false)"));
        assertEquals(2, count(send, "sendBroadcast("));
    }

    @Test
    public void theOfficialLauncherIsHeardOnlyByWhatItsPendingIntentSays() throws Exception {
        String code = withoutComments(read(HOME_FRONT));
        String from = code.substring(code.indexOf("BroadcastReceiver fromOfficial"), code.indexOf("private static void hear("));
        assertTrue(from.contains("if (Sender.official(context, Sender.of(intent))) main.post(() -> hear(intent));"));
        assertEquals("nothing else is done with it", 1, count(from, "hear("));
        String official = body(read(HOME_FRONT), "static boolean official(");
        assertTrue(official.contains("int uid = OfficialLauncher.creatorOf(token);"));
        assertTrue(official.contains("if (uid < 0) return false;"));
        assertTrue(official.contains("if (OfficialLauncher.isCaller(pm, uid)) {"));
        // the receiver with the permission and this one hear the same word through one path
        String receiver = code.substring(code.indexOf("BroadcastReceiver receiver ="), code.indexOf("BroadcastReceiver fromOfficial"));
        assertTrue(receiver.contains("hear(intent);"));
    }

    @Test
    public void theChipsGoThroughTheSameRule() throws Exception {
        String send = body(read(STATUS), "private void sendHomeStatus(");
        assertTrue(send.contains("HomeFront.sendToLauncher(this, i);"));
        assertFalse("no other way out", send.contains("sendBroadcast("));
        String query = body(read(HOME_FRONT), "public static synchronized void ensure(");
        assertTrue(query.contains("sendToLauncher(app, new Intent(BarContract.ACTION_HOME_FRONT_QUERY)"));
        assertFalse(query.contains("sendBroadcast("));
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            current = current.getParent();
        }
        throw new AssertionError("missing " + relativePath);
    }
}
