package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * The visit's third-party apps are read in the user they are disabled in. Core runs in user 0; on a head unit whose
 * system user runs headless the visit acts in the driver's user, and below Android 11 core has no package manager for
 * that user, so the state comes from the shell, as {@code dumpsys package} prints it for that user. An answer it can't
 * read is never taken for enabled: it throws, and Service Mode counts the app as unreadable and tries again.
 */
public class ServiceModePackageUserTest {
    private static final String APP = "com.byd.avc";
    /** What Android 10 prints (lv2-qa, a second user made for the end-to-end test): enabled in 0, disabled in 10. */
    private static final String DUMP = "Activity Resolver Table:\n"
            + "  Non-Data Actions:\n"
            + "      android.intent.action.MAIN:\n"
            + "        5d2e8f1 com.byd.avc/.AutoVideoActivity filter 9c0a2b3\n"
            + "\n"
            + "Packages:\n"
            + "  Package [com.byd.avc] (3f8e2a1):\n"
            + "    userId=10086\n"
            + "    pkg=Package{8b1c4d2 com.byd.avc}\n"
            + "    versionCode=1 minSdk=23 targetSdk=28\n"
            + "    User 0: ceDataInode=131125 installed=true hidden=false suspended=false stopped=false"
            + " notLaunched=false enabled=0 instant=false virtual=false\n"
            + "    User 10: ceDataInode=270578 installed=true hidden=false suspended=false stopped=false"
            + " notLaunched=false enabled=3 instant=false virtual=false\n"
            + "      lastDisabledCaller: shell\n"
            + "      gids=[3003]\n";

    private final List<String> commands = new ArrayList<>();

    /** The head unit with no package manager for another user: the shell answers [reply]. */
    private ServiceModePlatform.Device device(ServiceModePlatform.Shell reply) {
        return new ServiceModePlatform.Device((command, timeoutMs) -> {
            commands.add(command);
            return reply;
        }, name -> null);
    }

    @Test
    public void stateIsReadInTheTargetUser() throws Exception {
        ServiceModePlatform.Device device = device(new ServiceModePlatform.Shell(true, DUMP));
        assertEquals("the driver's user's state, not core's own", 3, device.packageState(APP, 10));
        assertTrue(device.packageInstalled(APP, 10));
        assertEquals("dumpsys package 'com.byd.avc'", commands.get(0));
        assertEquals(0, device.packageState(APP, 0));
    }

    @Test
    public void notInstalledForThatUser() throws Exception {
        String elsewhere = DUMP.replace("ceDataInode=270578 installed=true", "ceDataInode=0 installed=false");
        ServiceModePlatform.Device device = device(new ServiceModePlatform.Shell(true, elsewhere));
        try {
            device.packageState(APP, 10);
            fail("an app only another user has is not this user's");
        } catch (IllegalArgumentException expected) {
            // As PackageManager's NameNotFound: Service Mode then asks whether it is installed at all.
        }
        assertFalse(device.packageInstalled(APP, 10));

        ServiceModePlatform.Device gone = device(new ServiceModePlatform.Shell(true,
                "Dexopt state:\n  Unable to find package: " + APP + "\n"));
        try {
            gone.packageState(APP, 10);
            fail("uninstalled");
        } catch (IllegalArgumentException expected) {
            // Not installed.
        }
        assertFalse(gone.packageInstalled(APP, 10));
    }

    @Test
    public void anUnreadableAnswerIsNeverEnabled() throws Exception {
        for (ServiceModePlatform.Shell reply : new ServiceModePlatform.Shell[] {
                new ServiceModePlatform.Shell(false, "Can't find service: package"),
                // The package, but no line for that user.
                new ServiceModePlatform.Shell(true, DUMP.replace("    User 10: ", "    Person 10: ")),
                // The user's line without a state.
                new ServiceModePlatform.Shell(true, DUMP.replace(" enabled=3 ", " ")),
                new ServiceModePlatform.Shell(true, "")}) {
            ServiceModePlatform.Device device = device(reply);
            try {
                device.packageState(APP, 10);
                fail("read as a state: " + reply.out);
            } catch (IllegalStateException expected) {
                // Service Mode counts it as unreadable, keeps it in its error and tries again at the next tick.
            }
            assertTrue("unknown: still counted as installed, so the step keeps trying", device.packageInstalled(APP, 10));
        }
    }

    @Test
    public void userTenIsNotUserOne() throws Exception {
        // "User 1" must never match "User 10:", nor the other way round.
        ServiceModePlatform.Device device = device(new ServiceModePlatform.Shell(true, DUMP));
        try {
            device.packageState(APP, 1);
            fail("user 1 has no line here");
        } catch (IllegalStateException expected) {
            // No such user's line.
        }
    }
}
