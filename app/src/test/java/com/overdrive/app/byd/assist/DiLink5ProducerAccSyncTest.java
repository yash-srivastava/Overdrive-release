package com.overdrive.app.byd.assist;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/**
 * Contract tests for daemon-to-app authoritative ACC synchronization on DiLink 5.
 *
 * <p>On DiLink 5 firmwares that do not deliver {@code com.byd.action.ACC_ON/ACC_OFF} broadcasts to
 * the app process (and where the app UID lacks {@code DUMP} permission to probe {@code car_service}
 * directly), the app-process DiLink 5 producer stays stuck at its cold {@code accIsOn=true}
 * default unless the daemon syncs its authoritative ACC state on {@code DILINK5_HELLO} and on
 * every ACC transition.
 */
public class DiLink5ProducerAccSyncTest {

    @Test
    public void ipcServerPublishesAccInHelloAndCoalescesTransitions() throws IOException {
        String ipc = read("app/src/main/java/com/overdrive/app/server/SurveillanceIpcServer.java");
        int hello = ipc.indexOf("case \"DILINK5_HELLO\":");
        int telemetry = ipc.indexOf("case \"DILINK5_TELEMETRY\":", hello);
        assertTrue(hello > 0 && telemetry > hello);
        String helloBody = ipc.substring(hello, telemetry);
        assertTrue(helloBody.contains("AccMonitor.isAccStateAuthoritative()"));
        assertTrue(helloBody.contains("response.put(\"accAuthoritative\", accAuthoritative);"));
        assertTrue(helloBody.contains("response.put(\"accOn\", com.overdrive.app.monitor.AccMonitor.isAccOn());"));

        int notify = ipc.indexOf("public static void notifyDiLink5ProducerAccState(boolean accOn)");
        int drain = ipc.indexOf("private static void drainDiLink5AccSync()", notify);
        assertTrue(notify > 0 && drain > notify);
        String notifyBody = ipc.substring(notify, drain);
        assertTrue(notifyBody.contains("DiLink5Platform.isSelected()"));
        assertTrue(notifyBody.contains("!accOn && com.overdrive.app.config.UnifiedConfigManager"));
        assertTrue(notifyBody.contains("isParkedSentryHoldSuppressedSnapshot()"));
        assertTrue(ipc.contains("DaemonKeepaliveService\n                                    .ACTION_DI5_ACC_SYNC"));
        assertTrue(ipc.contains("DaemonKeepaliveService\n                                    .EXTRA_ACC_ON"));
    }

    @Test
    public void cameraDaemonNotifiesAppProducerOnAuthoritativeAccTransitions() throws IOException {
        String daemon = read("app/src/main/java/com/overdrive/app/daemon/CameraDaemon.java");
        int setAcc = daemon.indexOf("com.overdrive.app.monitor.AccMonitor.setAccState(!accIsOff);");
        assertTrue(setAcc > 0);
        String afterSetAcc = daemon.substring(setAcc, setAcc + 260);
        assertTrue(afterSetAcc.contains(
                "SurveillanceIpcServer\n                    .notifyDiLink5ProducerAccState(!accIsOff);"));
    }

    @Test
    public void telemetryBridgeAppliesHelloAccState() throws IOException {
        String bridge = read(
                "app/src/main/java/com/overdrive/app/byd/dilink5/Dilink5TelemetryBridge.java");
        int open = bridge.indexOf("private static void openSocket(long generation)");
        assertTrue(open > 0);
        String openBody = bridge.substring(open);
        assertTrue(openBody.contains(
                "if (response.optBoolean(\"accAuthoritative\", false) && response.has(\"accOn\"))"));
        assertTrue(openBody.contains(
                "BydDataCollector\n                    .syncDiLink5ProducerAuthoritativeAccState("
                        + "response.optBoolean(\"accOn\"));"));
    }

    @Test
    public void keepaliveServiceHandlesDi5AccSyncOffMainThreadWithoutConfigLock() throws IOException {
        String service = read(
                "app/src/main/java/com/overdrive/app/services/DaemonKeepaliveService.kt");
        assertTrue(service.contains("const val ACTION_DI5_ACC_SYNC ="));
        assertTrue(service.contains("const val EXTRA_ACC_ON = \"acc_on\""));
        int handler = service.indexOf(
                "if (intent?.action == ACTION_DI5_ACC_SYNC && intent.hasExtra(EXTRA_ACC_ON))");
        assertTrue(handler > 0);
        String handlerBody = service.substring(handler, handler + 360);
        assertTrue(handlerBody.contains("di5AccSyncExecutor.execute"));
        assertTrue(handlerBody.contains("syncDiLink5ProducerAuthoritativeAccState(accOn)"));
        assertTrue(handlerBody.contains("syncVehicleTelemetry()"));
        assertFalse(handlerBody.contains(".refreshActiveMode()"));
        assertFalse(handlerBody.contains(".isVehicleOnOnlyMode()"));
    }

    @Test
    public void collectorCachesAuthoritativeAccAndOffersIdempotentStartupRunWhenAlreadyOn()
            throws IOException {
        String collector = read("app/src/main/java/com/overdrive/app/byd/BydDataCollector.java");
        assertTrue(collector.contains(
                "if (accOn == null) {\n"
                        + "                    accOn = lastAuthoritativeDiLink5AccOn;\n"
                        + "                }"));
        int syncMethod = collector.indexOf(
                "public static void syncDiLink5ProducerAuthoritativeAccState(boolean accOn)");
        int stopMethod = collector.indexOf("public static void stopDiLink5Producer()", syncMethod);
        assertTrue(syncMethod > 0 && stopMethod > syncMethod);
        String syncBody = collector.substring(syncMethod, stopMethod);
        assertTrue(syncBody.contains("lastAuthoritativeDiLink5AccOn = accOn;"));
        assertTrue(syncBody.contains("boolean wasOn = this.accIsOn;"));
        assertTrue(syncBody.contains("setAccState(accOn);"));
        assertTrue(syncBody.contains("if (accOn && wasOn && context != null)"));
        assertTrue(syncBody.contains("DiLink5AssistOffApplier\n                    .onProducerStarted(context);"));

        String stopBody = collector.substring(stopMethod, stopMethod + 220);
        assertTrue(stopBody.contains("lastAuthoritativeDiLink5AccOn = null;"));
    }

    private static String read(String repoRelativePath) throws IOException {
        Path p = Paths.get(repoRelativePath);
        if (!Files.exists(p)) {
            p = Paths.get("..", repoRelativePath);
        }
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
