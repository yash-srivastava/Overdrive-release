package com.overdrive.app.byd;

import com.overdrive.app.byd.routing.DrivingSafetyGuard;
import com.overdrive.app.byd.routing.VehicleCommandRouter;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.notifications.DoorEventNotifier;
import com.overdrive.app.notifications.NotificationBus;
import com.overdrive.app.notifications.NotificationEvent;
import com.overdrive.app.server.Messages;

import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Wires {@link DoorWindowVentPolicy} to the car: door edges from the bodywork listener, window
 * moves through {@link VehicleCommandRouter}, settings from {@code vehicle.doorVent*}. Off by
 * default. Everything runs on one scheduler thread, so a slow window command never holds up the
 * HAL callback that delivered the door edge.
 */
public final class DoorWindowVent {
    private static final DaemonLogger logger = DaemonLogger.getInstance("DoorWindowVent");
    private static final DoorWindowVentPolicy POLICY = new DoorWindowVentPolicy();
    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "DoorWindowVent");
        t.setDaemon(true);
        return t;
    });
    private static final ScheduledFuture<?>[] PENDING = new ScheduledFuture<?>[5];
    private static boolean started;

    private DoorWindowVent() {}

    /** Subscribe to door edges. Idempotent; called where the door notifier starts. */
    public static synchronized void start(BydDataCollector collector) {
        if (started || collector == null) return;
        Port port = new Port(collector);
        collector.addDoorStateListener((area, state) ->
                SCHEDULER.execute(() -> POLICY.onDoor(port, area, state)));
        started = true;
        logger.info("door vent: subscribed to door edges");
    }

    /** Current settings, defaults when the config cannot be read. */
    public static DoorWindowVentPolicy.Settings settings() {
        try {
            return DoorWindowVentPolicy.Settings.from(
                    com.overdrive.app.config.UnifiedConfigManager.getVehicle());
        } catch (Throwable t) {
            return DoorWindowVentPolicy.Settings.from(null);
        }
    }

    private static final class Port implements DoorWindowVentPolicy.Port {
        private final BydDataCollector collector;

        Port(BydDataCollector collector) {
            this.collector = collector;
        }

        public DoorWindowVentPolicy.Settings settings() { return DoorWindowVent.settings(); }

        public String movementBlockReason() {
            try {
                return DrivingSafetyGuard.getMovementBlockReason();
            } catch (Throwable t) {
                return "state_unknown";
            }
        }

        public int windowPercent(int area) { return collector.readWindowPercentNow(area); }

        public boolean lower(int area, int percent) {
            return run(new VehicleCommandRouter.WindowMoveCommand(area, 0, percent));
        }

        public boolean raise(int area) {
            return run(new VehicleCommandRouter.WindowMoveCommand(area, 2, null));
        }

        private static boolean run(VehicleCommandRouter.VehicleCommand command) {
            try {
                return VehicleCommandRouter.getInstance().execute(command).outcome
                        == VehicleCommandRouter.Outcome.SUCCESS;
            } catch (Throwable t) {
                logger.warn("door vent: " + command.name() + " failed: " + t.getMessage());
                return false;
            }
        }

        public void schedule(int area, long delayMs, Runnable task) {
            cancel(area);
            PENDING[area] = SCHEDULER.schedule(task, delayMs, TimeUnit.MILLISECONDS);
        }

        public void cancel(int area) {
            ScheduledFuture<?> pending = PENDING[area];
            if (pending != null) pending.cancel(false);
            PENDING[area] = null;
        }

        public void notifyLeftOpen(int area) {
            try {
                JSONObject data = new JSONObject().put("area", area);
                NotificationBus.get().publish(new NotificationEvent(
                        "vehicle.security.window.left_open",
                        NotificationEvent.Severity.WARN,
                        Messages.get("notifications.window_left_open", DoorEventNotifier.areaLabel(area)),
                        Messages.get("notifications.window_left_open_body"),
                        "door-vent-" + area,
                        null,
                        data));
            } catch (Throwable t) {
                logger.warn("door vent: notification failed: " + t.getMessage());
            }
        }

        public void log(String message) { logger.info(message); }
    }
}
