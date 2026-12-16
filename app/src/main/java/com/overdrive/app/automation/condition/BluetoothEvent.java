package com.overdrive.app.automation.condition;

import android.bluetooth.BluetoothAdapter;

import com.overdrive.app.automation.Automations;
import com.overdrive.app.automation.value.BaseValue;
import com.overdrive.app.automation.value.Value;
import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.monitor.PhoneLink;
import com.overdrive.app.monitor.PhoneLinkReader;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The daemon's own read of btState / btDeviceName, beside the app process's relay of them
 * ({@code services.BluetoothStateMonitor}, which sees broadcasts and binds the profile proxies).
 *
 * <p>The daemon is a shell-UID process: it can't receive broadcasts or bind proxies, and the app
 * process is not always running (it stops after switch-off). So, only while an enabled rule reads
 * btState or btDeviceName, this polls the head unit's client-profile states ({@link PhoneLink}):
 * plain Binder calls on its own worker, never on the telemetry path. With no such rule there is no
 * task at all. While the app relays, a read every {@link #READ_EVERY_WHILE_APP_LIVE} ticks is
 * enough to catch an edge it missed; {@link PhoneLinkArbiter} decides what to publish.
 */
public final class BluetoothEvent {
    private static final DaemonLogger logger = DaemonLogger.getInstance("Automations");
    static final long POLL_MS = 3_000L;
    static final int READ_EVERY_WHILE_APP_LIVE = 5;
    /** A gap this long between ticks means the poll was stopped and started again. */
    private static final long RESTART_GAP_MS = 3 * POLL_MS;

    private static final PhoneLinkArbiter arbiter = new PhoneLinkArbiter(nowMs());
    private static final ConditionalPoller poller = new ConditionalPoller(
            "Bluetooth", POLL_MS, BluetoothEvent::referenced, BluetoothEvent::poll, false);
    private static final Map<String, String> lastRelayed = new ConcurrentHashMap<>();
    private static volatile long lastTickAt = Long.MIN_VALUE / 2;
    private static volatile long ticks;
    private static volatile String lastRead = "";

    private BluetoothEvent() {}

    /** True while an enabled automation reads either Bluetooth signal. */
    static boolean referenced() {
        return Automations.isEventReferenced(BydEvent.BT_STATE)
                || Automations.isEventReferenced(BydEvent.BT_DEVICE_NAME);
    }

    public static void refresh() {
        poller.refresh();
    }

    static boolean isScheduledForTest() {
        return poller.isScheduledForTest();
    }

    /** An app-process relay of btState or btDeviceName was published (Automations.publishExternalEvent). */
    public static void noteAppRelay(String event, String value) {
        arbiter.onAppRelay(nowMs());
        String v = value == null ? "" : value;
        if (!v.equals(lastRelayed.put(event, v))) logger.info("Bluetooth: app relay " + event + "=" + v);
    }

    private static void poll() {
        long now = nowMs();
        if (now - lastTickAt > RESTART_GAP_MS) {
            arbiter.reset(now);
            ticks = 0;
            lastRead = "";
            logger.info("Bluetooth: daemon poll on (a rule reads btState/btDeviceName), app relay "
                    + (arbiter.appLive(now) ? "live" : "silent"));
        }
        lastTickAt = now;
        if (arbiter.appLive(now) && ticks++ % READ_EVERY_WHILE_APP_LIVE != 0) return;
        PhoneLink.Snapshot read = PhoneLinkReader.read(adapter(), null, true);
        String line = read.describe();
        if (!line.equals(lastRead)) {
            lastRead = line;
            logger.info("Bluetooth: " + line + " [daemon read]");
        }
        PhoneLinkArbiter.Action action =
                arbiter.decide(read, text(BydEvent.BT_STATE), text(BydEvent.BT_DEVICE_NAME), now);
        if (action == PhoneLinkArbiter.Action.NONE) return;
        // Name before state, delivered together: a "connects AND name is X" rule sees both.
        Runnable publish = () -> Automations.publishTogether(() -> {
            Automations.update(BydEvent.BT_DEVICE_NAME, read.publishedName(), true);
            Automations.update(BydEvent.BT_STATE, read.stateWord(), true);
        });
        boolean silent = action == PhoneLinkArbiter.Action.SEED;
        if (silent) Automations.runSilentSeed(publish);
        else publish.run();
        logger.info("Bluetooth: daemon published btState=" + read.stateWord() + " btDeviceName="
                + read.publishedName() + " (" + arbiter.reason() + (silent ? ", silent" : "") + ")");
    }

    private static BluetoothAdapter adapter() {
        try {
            return BluetoothAdapter.getDefaultAdapter();
        } catch (Throwable unavailable) {
            return null;
        }
    }

    private static String text(EventData key) {
        Value v = Automations.getStateValue(key);
        return v instanceof BaseValue ? String.valueOf(((BaseValue<?>) v).getValue()) : null;
    }

    private static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }
}
