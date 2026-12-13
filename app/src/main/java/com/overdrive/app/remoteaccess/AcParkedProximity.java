package com.overdrive.app.remoteaccess;

import android.os.SystemClock;

import com.overdrive.app.byd.BydDataCollector;
import com.overdrive.app.byd.routing.DrivingSafetyGuard;
import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.util.DaemonHttpClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;

/**
 * Proximity unlock during a router-confirmed remote preconditioning session.
 *
 * <p>Remote preconditioning turns the car on, which normally revokes every
 * proximity action. A trusted phone arriving during the session may still
 * unlock the car, but only when every one of these holds at the same time:
 *
 * <ul>
 * <li>a remote climate session is active: {@link
 * VehicleCommandRouter#isRemoteClimateActive()} is set only by a
 * cloud-confirmed OPENAIR and cleared by any successful ClimateOff, so a
 * local climate start or an occupant turning the AC on never arms it;</li>
 * <li>the AC is on ({@link BydDataCollector#readAcPowerNow()} == 1);</li>
 * <li>the car is parked: {@link DrivingSafetyGuard#isMovementBlocked()} is
 * false, i.e. gear P and speed at most 2 km/h, with unknown gear or speed
 * counting as blocked;</li>
 * <li>no driver is present: {@link BydDataCollector#readDriverOccupancyNow()}
 * is 1 only on positive belt/reminder evidence, and that denies the
 * exception. Anything else is neutral, never proof the car is empty;</li>
 * <li>every door is closed right now, and no door has opened since this
 * remote session was first seen (latched per process, see below).</li>
 * </ul>
 *
 * <p>This is unlock-only: nothing here ever authorises a lock, and every live
 * read fails closed (unknown AC, movement, occupancy or door state denies the
 * exception). The door latch is best-effort: it is updated on every live
 * evaluation in this process (relay ticks, dispatch checks, the watchdog's
 * 5 s tick), so a door that opens and closes between two evaluations can be
 * missed; the live doors-closed read and the occupancy read are what catch
 * that case at dispatch time, and dispatch additionally requires the doors
 * locked.
 *
 * <p>Limits, stated plainly. The remote session flag is per-process memory in
 * the daemon, set only when the climate start goes through Overdrive's
 * router (web UI, voice, automation, MQTT). Preconditioning started from
 * the BYD phone app bypasses the router, so the flag is never set and the
 * exception does not apply to it. An explicitly selected Sealion 7 has its own
 * opt-in OEM session check for remote starts. A daemon restart also clears the flag, so the
 * exception needs a fresh OPENAIR afterwards. The app-process collector
 * cannot see the daemon's flag directly, so it asks the daemon for it over
 * the existing authenticated loopback channel (GET /api/vehicle/state,
 * climate.remoteClimateActive), cached for 10 s and fail-closed.
 */
public final class AcParkedProximity {

    private AcParkedProximity() {}

    /** Pure predicate, unit-testable without vehicle reads. */
    public static boolean allowsUnlock(int power, boolean remoteClimateActive, boolean acOn,
            boolean movementBlocked, boolean driverPresent, boolean doorsClosed,
            boolean doorOpenedDuringSession) {
        return power > 0 && remoteClimateActive && acOn && !movementBlocked
                && !driverPresent && doorsClosed && !doorOpenedDuringSession;
    }

    /**
     * Live version for the daemon gates (relay, dispatch, legacy resend):
     * {@code power} is the caller's own power read, the remote session is
     * read from this process's router.
     */
    public static boolean allowsUnlock(int power) {
        try {
            if (Sealion7Preheat.selected()) return false;
            return evaluate(power, isRemoteClimateActive());
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /**
     * Live version for the app-process collector (BluetoothAccessMonitor):
     * the remote session lives in the daemon process, so it is asked for
     * over the authenticated loopback channel, cached for 10 s.
     */
    public static boolean allowsUnlockFromAppProcess(int power) {
        try {
            if (Sealion7Preheat.selected()) return false;
            return evaluate(power, isRemoteClimateActiveFromDaemon());
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** Recheck a latched session during confirmed-off phone reconnects. */
    static void observePoweredOffFromAppProcess() {
        if (doorOpenedDuringSession) allowsUnlockFromAppProcess(0);
    }

    /** Live version for the daemon-side collector watchdog. */
    public static boolean isPreconditioningParked() {
        try {
            int power = BydDataCollector.getInstance().readPowerLevelNow();
            return allowsUnlock(power);
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** Shared live evaluation: latch first, then the pure predicate. */
    private static boolean evaluate(int power, Boolean remoteClimateActive) {
        if (remoteClimateActive == null) return false;
        // A confirmed inactive session clears the latch even after the car powers off.
        if (!remoteClimateActive) {
            updateDoorLatch(false, true);
            return false;
        }
        if (power <= 0) return false;
        boolean doorsClosed = isDoorsClosed();
        updateDoorLatch(remoteClimateActive, doorsClosed);
        Boolean driverPresent = readDriverPresent();
        if (driverPresent == null) return false;
        return allowsUnlock(power, remoteClimateActive, isAcOn(), isMovementBlocked(),
                driverPresent, doorsClosed, doorOpenedDuringSession);
    }

    // Latched per process: a door opening observed while a remote session is
    // active denies the exception until that session ends.
    private static volatile long sessionStartElapsedMs = -1L;
    private static volatile boolean doorOpenedDuringSession;

    private static void updateDoorLatch(boolean remoteClimateActive, boolean doorsClosed) {
        if (!remoteClimateActive) {
            sessionStartElapsedMs = -1L;
            doorOpenedDuringSession = false;
            return;
        }
        if (sessionStartElapsedMs < 0L) sessionStartElapsedMs = SystemClock.elapsedRealtime();
        if (!doorsClosed) doorOpenedDuringSession = true;
    }

    private static boolean isRemoteClimateActive() {
        return VehicleCommandRouter.getInstance().isRemoteClimateActive();
    }

    private static final long DAEMON_QUERY_CACHE_MS = 10_000L;
    private static volatile long lastDaemonQueryElapsedMs = -1L;
    private static volatile Boolean cachedRemoteClimateActive;

    private static Boolean isRemoteClimateActiveFromDaemon() {
        long now = SystemClock.elapsedRealtime();
        if (lastDaemonQueryElapsedMs >= 0L && now - lastDaemonQueryElapsedMs < DAEMON_QUERY_CACHE_MS) {
            return cachedRemoteClimateActive;
        }
        Boolean active = null;
        try {
            HttpURLConnection connection =
                    DaemonHttpClient.open("/api/vehicle/state", "GET", 1500, 3000);
            try {
                if (connection.getResponseCode() == HttpURLConnection.HTTP_OK) {
                    InputStream input = connection.getInputStream();
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    byte[] buffer = new byte[4096];
                    int count;
                    while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
                    JSONObject state = new JSONObject(bytes.toString("UTF-8"));
                    JSONObject climate = state.optJSONObject("climate");
                    Object flag = climate == null ? null : climate.opt("remoteClimateActive");
                    if (flag instanceof Boolean) active = (Boolean) flag;
                }
            } finally {
                connection.disconnect();
            }
        } catch (Throwable unavailable) {
            active = null;
        }
        cachedRemoteClimateActive = active;
        lastDaemonQueryElapsedMs = now;
        return active;
    }

    private static boolean isAcOn() {
        try {
            return BydDataCollector.getInstance().readAcPowerNow() == 1;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private static boolean isMovementBlocked() {
        try {
            return DrivingSafetyGuard.isMovementBlocked();
        } catch (Throwable unavailable) {
            return true;
        }
    }

    /**
     * Driver presence, positive-only: true when the belt/reminder read says 1,
     * false when it answers anything else, null when it cannot be read at all
     * (null denies, because an unreadable occupancy read must not allow).
     */
    private static Boolean readDriverPresent() {
        try {
            return BydDataCollector.getInstance().readDriverOccupancyNow() == 1;
        } catch (Throwable unavailable) {
            return null;
        }
    }

    private static boolean isDoorsClosed() {
        try {
            int[] doors = BydDataCollector.getInstance().readAllDoorOpenStates();
            return doors != null && doors.length >= 6
                    && DiLink5GateActuationPolicy.doorBlockReason(doors) == null;
        } catch (Throwable unavailable) {
            return false;
        }
    }
}
