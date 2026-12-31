package com.overdrive.app.server;

import static com.overdrive.app.server.ClusterKeyboardContractTest.block;
import static com.overdrive.app.server.ClusterKeyboardContractTest.read;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import org.junit.Test;

/** The map notification access wiring: the owner decides in the app, and only the daemon changes the setting. */
public class MapNotificationAccessContractTest {

    private static final String HANDLER =
            "app/src/main/java/com/overdrive/app/server/ClusterAppToolsApiHandler.java";
    private static final String TOOLS =
            "app/src/main/java/com/overdrive/app/ui/view/ProjectionAppTools.kt";

    /** The caller check runs before the body is read, and the app's user is the one targeted. */
    @Test
    public void theHandlerChecksTheCallerBeforeTheBody() throws IOException {
        String path = block(read(HANDLER), "clean.equals(MapNotificationAccess.PATH)");
        int caller = path.indexOf("keyboardCallerAllowed(HttpServer.callerFacts())");
        int body = path.indexOf("new JSONObject(body");
        int set = path.indexOf("MapNotificationAccess.set(");
        assertTrue("caller check first", caller >= 0 && body > caller && set > body);
        assertTrue(path.contains("ShellUser.targetUserId()"));
    }

    /** The Settings screen is a single try, and a car without it asks the owner instead. */
    @Test
    public void theButtonFallsBackWhereTheScreenIsMissing() throws IOException {
        String tools = read(TOOLS);
        int first = tools.indexOf("ACTION_NOTIFICATION_LISTENER_SETTINGS");
        assertTrue(first >= 0);
        assertFalse(tools.indexOf("ACTION_NOTIFICATION_LISTENER_SETTINGS", first + 1) >= 0);
        String fallback = block(tools, "private fun notificationAccess(");
        assertTrue(fallback.contains("ActivityNotFoundException"));
    }

    /** Nothing is granted without the owner pressing the positive button. */
    @Test
    public void thePostIsInThePositiveButton() throws IOException {
        String ask = block(read(TOOLS), "private fun askNotificationAccess(");
        String positive = block(ask,
                "dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {");
        assertTrue(positive.contains("MapNotificationAccess.PATH"));
    }
}
