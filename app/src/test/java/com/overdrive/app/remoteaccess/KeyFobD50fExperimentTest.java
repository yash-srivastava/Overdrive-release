package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** #1860: the D50F keyfob experiment gate, frame log, settings key and lock-safety wiring. */
public class KeyFobD50fExperimentTest {
    private static JSONObject settings(Boolean experiment) throws Exception {
        JSONObject value = RemoteAccessSettings.defaults();
        if (experiment != null) value.put(RemoteAccessSettings.KEY_FOB_D50F_EXPERIMENT_KEY, experiment);
        return value;
    }

    @Test public void platformGateTruthTable() throws Exception {
        String[] models = {"D50F_LC", "d50f", "BYD100F", "DiLink3", null};
        int[] sdks = {29, 33, 34};
        for (String model : models) for (int sdk : sdks) for (boolean byd100f : new boolean[]{false, true})
            for (Boolean on : new Boolean[]{null, false, true}) {
                boolean d50f = model != null && model.toUpperCase().startsWith("D50F");
                boolean expected = sdk == 29 || byd100f || (d50f && Boolean.TRUE.equals(on));
                String label = model + " sdk=" + sdk + " byd100f=" + byd100f + " on=" + on;
                assertEquals(label, expected, KeyFobD50fExperiment.admits(sdk, byd100f, model, settings(on)));
                assertEquals(label, byd100f || d50f && Boolean.TRUE.equals(on),
                        KeyFobD50fExperiment.daemonOwned(byd100f, model, settings(on)));
            }
        // Off (the default) on D50F changes nothing: Android 13 stays unsupported.
        assertFalse(KeyFobD50fExperiment.admits(33, false, "D50F_LC", settings(null)));
        assertTrue(KeyFobD50fExperiment.admits(33, false, " d50f_lc ", settings(true)));
        assertFalse(KeyFobD50fExperiment.active("D50F_LC", null));
        assertFalse(KeyFobD50fExperiment.active("XD50F", settings(true)));
    }

    @Test public void settingIsAValidatedBooleanThatDefaultsOff() throws Exception {
        assertFalse(RemoteAccessSettings.defaults().has(RemoteAccessSettings.KEY_FOB_D50F_EXPERIMENT_KEY));
        assertFalse(RemoteAccessSettings.keyFobD50fExperiment(RemoteAccessSettings.defaults()));
        assertFalse(RemoteAccessSettings.keyFobD50fExperiment(null));
        assertFalse(RemoteAccessSettings.keyFobD50fExperiment(new JSONObject().put("keyFobD50fExperiment", "true")));
        JSONObject on = RemoteAccessSettings.merge(RemoteAccessSettings.defaults(),
                new JSONObject().put("keyFobD50fExperiment", true));
        assertTrue(RemoteAccessSettings.keyFobD50fExperiment(on));
        assertTrue(RemoteAccessSettings.keyFobD50fExperiment(RemoteAccessSettings.fromPersisted(on)));
        try {
            RemoteAccessSettings.merge(RemoteAccessSettings.defaults(), new JSONObject().put("keyFobD50fExperiment", 1));
            throw new AssertionError("a non-boolean must be rejected");
        } catch (IllegalArgumentException expected) {
            assertEquals("keyFobD50fExperiment must be a boolean", expected.getMessage());
        }
        // A malformed persisted value falls back to the whole default section, like every boolean key.
        assertFalse(RemoteAccessSettings.keyFobD50fExperiment(RemoteAccessSettings.fromPersisted(
                new JSONObject().put("keyFobD50fExperiment", "yes"))));
    }

    @Test public void offD50fTheSwitchDoesNotRestartTheWorker() throws Exception {
        // The JVM's Build.MODEL is not a D50F: the saved switch is not part of the worker's rules there.
        JSONObject consent = settings(false).put("enabled", true).put("keyFobEnabled", true);
        assertTrue(KeyFobAccessMonitor.sameFobRules(consent,
                new JSONObject(consent.toString()).put("keyFobD50fExperiment", true)));
    }

    @Test public void frameLogKeepsTheFirstFramesThenOnlyMaskChanges() {
        KeyFobD50fExperiment.FrameLog log = new KeyFobD50fExperiment.FrameLog(4);
        byte[] near = {0, 0, 1, (byte) 0x80, 0, 0, 0x15, 0x03, 0x37, (byte) 0xc2, 0, 0x08, 0, 0, 0, 0, 0, 0};
        String first = log.line(near, 8);
        assertEquals("KeyFob D50F experiment: raw generation=4 frame=1 length=18 layout=byd100f_18 mask=8"
                + " meaning=key_detected hex=000001800000150337c20008000000000000", first);
        for (int i = 2; i < KeyFobD50fExperiment.RAW_FRAME_LOG_LIMIT; i++) assertTrue(log.line(near, 8) != null);
        assertTrue(log.line(near, 8).endsWith("later frames are logged only when the CAN 384 mask changes)"));
        assertNull("same mask after the limit", log.line(near, 8));
        assertNull("unrelated after the limit", log.line(new byte[]{0, 0, 0, 1, 0, 0}, -2));
        String change = log.line(near, 4);
        assertTrue(change, change.startsWith("KeyFob D50F experiment: mask change generation=4 frame=15 "));
        assertTrue(change, change.contains(" mask=4 meaning=key_away "));
        assertEquals("unknown_layout", KeyFobD50fExperiment.meaning(-1));
        assertEquals("unknown_event", KeyFobD50fExperiment.meaning(12));
    }

    @Test public void stateLinesAreStableAcrossHeartbeats() throws Exception {
        KeyFobD50fExperiment.ChangeLog log = new KeyFobD50fExperiment.ChangeLog();
        JSONObject receiver = new JSONObject().put("active", true).put("registered", true)
                .put("tableRegistered", true).put("reason", "listening").put("generation", 2)
                .put("latestSequence", 9).put("events", new org.json.JSONArray());
        String line = KeyFobD50fExperiment.receiverState(true, true, receiver);
        assertEquals("receiver wanted=true allowed=true active=true registered=true tableRegistered=true"
                + " reason=listening generation=2", line);
        assertTrue(log.changed(line));
        assertFalse(log.changed(KeyFobD50fExperiment.receiverState(true, true, receiver.put("latestSequence", 10))));
        assertEquals("key search wanted=true allowed=false started=false",
                KeyFobD50fExperiment.searchState(true, false, new JSONObject().put("cleanupFailure", false)));
        JSONObject envelope = new JSONObject().put("rawMask", 8)
                .put("runtime", new JSONObject().put("reason", "listening").put("registered", true)
                        .put("d50fExperiment", new JSONObject().put("path", "daemon_owned").put("platform", "ok")))
                .put("scope", new JSONObject().put("power", 0).put("driverLock", 2));
        assertEquals("app path=daemon_owned platform=ok reason=listening registered=true tableRegistered=false"
                + " power=0 driverLock=2 rawMask=8", KeyFobD50fExperiment.appState(envelope));
        assertEquals("UnsupportedOperationException:protocol_not_canfd",
                KeyFobD50fExperiment.failureCode(new UnsupportedOperationException("protocol_not_canfd")));
        assertEquals("IllegalStateException",
                KeyFobD50fExperiment.failureCode(new IllegalStateException("has spaces")));
    }

    @Test public void lockSafetyAndDaemonOwnershipAreWired() throws Exception {
        String monitor = read("app/src/main/java/com/overdrive/app/remoteaccess/KeyFobAccessMonitor.java");
        assertTrue(monitor.contains("return Build.VERSION.SDK_INT == 29 || com.overdrive.app.camera.DiLink100Platform.isByd100f()\n"
                + "                || KeyFobD50fExperiment.active();"));
        assertTrue(monitor.contains("daemonReceiver = com.overdrive.app.camera.DiLink100Platform.isByd100f() || d50fExperiment;"));
        String receiver = read("app/src/main/java/com/overdrive/app/remoteaccess/KeyFobDaemonReceiver.java");
        assertTrue(receiver.contains("int mask = d50fFrames != null ? KeyFobCanDecoder.decodeExactLayout(bytes)\n"
                + "                                        : KeyFobCanDecoder.decodeTimeCountedMask(bytes);"));
        String handler = read("app/src/main/java/com/overdrive/app/server/RemoteAccessApiHandler.java");
        // Key absence never reaches performKeyFobPresence on a D50F head unit.
        assertTrue(handler.contains("if (presence.lockCandidate && com.overdrive.app.remoteaccess.KeyFobD50fExperiment.isD50f()\n"
                + "                && !com.overdrive.app.remoteaccess.RemoteAccessSettings.keyFobD50fLock(settings)) {\n"
                + "            // #1860: on D50F the key search is diagnostics only unless the owner opted in to its lock.\n"
                + "            if (presence.event == ProximityEvaluator.Event.DEPARTURE)\n"
                + "                recordAction(\"lock\", \"blocked\", FOB_LOCK_D50F_EXPERIMENT_TEXT);\n"
                + "        } else if (presence.lockCandidate) {"));
        assertEquals(2, count(handler, "&& (com.overdrive.app.camera.DiLink100Platform.isByd100f() "
                + "|| com.overdrive.app.remoteaccess.KeyFobD50fExperiment.active());"));
    }

    @Test public void sdkClassesAttachTheSdkOnAMissAndRetryAtMostEveryThirtySeconds() throws Exception {
        int[] attaches = {0};
        boolean[] attached = {false};
        KeyFobD50fExperiment.SdkClasses sdk = new KeyFobD50fExperiment.SdkClasses(() -> {
            attaches[0]++;
            return attached[0];
        });
        KeyFobD50fExperiment.ClassLookup lookup = name -> {
            if (!attached[0]) throw new ClassNotFoundException(name);
            return String.class;
        };
        // Not attached yet and the attach finds nothing: the miss is reported, and retried only later.
        assertMissing(sdk, lookup, 1_000L);
        assertEquals(1, attaches[0]);
        assertMissing(sdk, lookup, 1_000L + KeyFobD50fExperiment.SdkClasses.RETRY_MS - 1);
        assertEquals("no rescan inside the retry window", 1, attaches[0]);
        // The next status poll after the window attaches the SDK and resolves the class.
        attached[0] = true;
        assertEquals(String.class, sdk.resolve("x", name -> {
            if (attaches[0] < 2) throw new ClassNotFoundException(name);
            return String.class;
        }, 1_000L + KeyFobD50fExperiment.SdkClasses.RETRY_MS));
        assertEquals(2, attaches[0]);
        // A class already visible never triggers an attach.
        assertEquals(String.class, sdk.resolve("x", lookup, 2_000_000L));
        assertEquals(2, attaches[0]);
    }

    private static void assertMissing(KeyFobD50fExperiment.SdkClasses sdk,
                                      KeyFobD50fExperiment.ClassLookup lookup, long now) {
        try {
            sdk.resolve("android.hardware.bydauto.BYDAutoFeatureIds", lookup, now);
            throw new AssertionError("expected a miss");
        } catch (ClassNotFoundException expected) {
            assertEquals("android.hardware.bydauto.BYDAutoFeatureIds", expected.getMessage());
        }
    }

    @Test public void keyFobLockSavesWithTheOptInInOneRequestOnEveryModel() throws Exception {
        JSONObject patch = new JSONObject().put("keyFobD50fExperiment", true).put("enabled", true)
                .put("keyFobEnabled", true).put("keyFobLockEnabled", true);
        for (boolean optIn : new boolean[]{false, true}) {
            JSONObject saved = RemoteAccessSettings.fromPersisted(RemoteAccessSettings.merge(
                    RemoteAccessSettings.defaults(), new JSONObject(patch.toString()).put("keyFobD50fExperiment", optIn)));
            assertTrue("optIn=" + optIn, saved.getBoolean("keyFobLockEnabled"));
            assertTrue(saved.getBoolean("keyFobEnabled"));
            assertEquals(optIn, KeyFobD50fExperiment.active("D50F_LC", saved));
            assertFalse(KeyFobD50fExperiment.active("DiLink3", saved));
            assertFalse(KeyFobD50fExperiment.active("BYD100F", saved));
        }
        // A lock rule without detection is still refused, opt-in or not.
        try {
            RemoteAccessSettings.merge(RemoteAccessSettings.defaults(), new JSONObject()
                    .put("keyFobD50fExperiment", true).put("keyFobLockEnabled", true));
            throw new AssertionError("lock without detection must be rejected");
        } catch (IllegalArgumentException expected) {
            assertEquals("Enable key fob detection before key fob locking", expected.getMessage());
        }
    }

    @Test public void capabilityIsOneFreshProbeAndTheD50fProbeAttachesTheSdk() throws Exception {
        String monitor = read("app/src/main/java/com/overdrive/app/remoteaccess/KeyFobAccessMonitor.java");
        // Only the D50F experiment attaches the SDK; every other platform resolves the ids as before.
        assertTrue(monitor.contains("Class<?> ids = d50f\n"
                + "                ? D50F_SDK.resolve(FEATURE_IDS_CLASS, name -> Class.forName(name, true, loader),\n"
                + "                        SystemClock.elapsedRealtime())\n"
                + "                : Class.forName(FEATURE_IDS_CLASS);"));
        assertTrue(monitor.contains("() -> com.overdrive.app.byd.dilink5.Dilink5SdkInjector.ensure(null)"));
        assertTrue(monitor.contains("if (KeyFobD50fExperiment.active()) platformFailure();"));
        assertTrue(monitor.contains("return platformFailure() == null;"));
        String handler = read("app/src/main/java/com/overdrive/app/server/RemoteAccessApiHandler.java");
        int status = handler.indexOf("private static JSONObject status() throws Exception {\n        refreshSettings();");
        int probe = handler.indexOf("String keyFobPlatformFailure = KeyFobAccessMonitor.platformFailure();");
        assertTrue("the probe follows the settings refresh in status()", status >= 0 && probe > status);
        assertEquals(1, count(handler, "KeyFobAccessMonitor.platformFailure()"));
        assertTrue(handler.contains("boolean keyFobLockPlatform = KeyFobAccessMonitor.lockPlatformSupported(keyFobPlatform);"));
        assertTrue(handler.contains(".put(\"keyFob\", keyFobPlatform)\n"
                + "                        .put(\"keyFobLock\", keyFobLockPlatform)"));
        // The SDK attach runs before the state lock: on a status read and before the save response.
        assertTrue(handler.contains("KeyFobAccessMonitor.prepareD50fProbe();\n"
                + "            long after = queryLong(path, \"after\", -1);\n"
                + "            synchronized (STATE) {"));
        assertTrue(handler.contains("KeyFobAccessMonitor.prepareD50fProbe();\n"
                + "            synchronized (STATE) { HttpResponse.sendJson(out, status().toString()); }"));
        assertTrue(handler.contains("String line = \"capability keyFob=\" + keyFobPlatform"));
    }

    private static int count(String haystack, String needle) {
        int count = 0;
        for (int at = haystack.indexOf(needle); at >= 0; at = haystack.indexOf(needle, at + 1)) count++;
        return count;
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            for (Path candidate : new Path[]{current.resolve(relativePath),
                    current.resolve(relativePath.replaceFirst("^app/", ""))})
                if (Files.isRegularFile(candidate))
                    return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            current = current.getParent();
        }
        throw new AssertionError("missing " + relativePath);
    }
}
