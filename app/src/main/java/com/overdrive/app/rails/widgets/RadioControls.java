package com.overdrive.app.rails.widgets;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.overdrive.app.byd.RadioControl;
import com.overdrive.rails.CommandResult;
import com.overdrive.rails.widgets.WidgetsContract;
import com.overdrive.rails.widgets.WidgetsState;

import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * lv2-conn: the widgets extension's radios for the OverDrive home's Connections dropdown (WidgetsContract.ACTION_RADIO,
 * WidgetsState.SECTION_CONNECTIONS). A switch goes through {@link RadioControl}, as automations and key mappings switch
 * the radios: Wi-Fi and mobile data by {@code svc} in the daemon, with their keep-alives kept in step so an "off" isn't
 * turned straight back on, and Bluetooth through the app process's adapter. It is confirmed only once the radio reads
 * back as asked. These are the head unit's radios, not the car's: they switch for real under the debug car too.
 *
 * <p>The section always says which radios this core switches; it names the joined Wi-Fi network only while a launcher
 * asks for it (WidgetsContract.INTEREST_CONNECTIONS), from a read made off the widgets worker, since the network read
 * may run bounded shell probes. {@link Core} and {@link NetReader} are the daemon's side, so the rules are tested on
 * the JVM.
 */
final class RadioControls {
    private RadioControls() {}

    /** The radios this core switches. */
    static final int RADIOS = WidgetsContract.RADIO_BIT_WIFI | WidgetsContract.RADIO_BIT_BLUETOOTH
            | WidgetsContract.RADIO_BIT_DATA;
    /** How long a switched radio has to read back as asked. */
    static final long CONFIRM_MS = 12_000L;
    /** How often it is read meanwhile. */
    static final long POLL_MS = 400L;
    /** How often the joined network is read while a dropdown is open. */
    static final long NET_MS = 2_000L;

    /** The daemon's radios. */
    interface Core {
        /** {@link RadioControl#set}: true when the command was accepted. */
        boolean set(@NonNull RadioControl.Radio radio, boolean on);

        /** WidgetsState.YES on, NO off, UNKNOWN while it turns or can't be read. */
        int state(@NonNull RadioControl.Radio radio);

        /** A monotonic clock, ms. */
        long nowMs();

        void pause(long ms) throws InterruptedException;
    }

    static boolean handles(int action) {
        return action == WidgetsContract.ACTION_RADIO;
    }

    static boolean valid(int action, int arg, @Nullable String text) {
        return action == WidgetsContract.ACTION_RADIO && (arg == 0 || arg == 1) && WidgetsContract.validRadio(text);
    }

    /** The radio named {@code name} (a WidgetsContract.RADIO_*), or null. */
    @Nullable
    static RadioControl.Radio radio(@Nullable String name) {
        if (WidgetsContract.RADIO_WIFI.equals(name)) return RadioControl.Radio.WIFI;
        if (WidgetsContract.RADIO_BLUETOOTH.equals(name)) return RadioControl.Radio.BLUETOOTH;
        if (WidgetsContract.RADIO_DATA.equals(name)) return RadioControl.Radio.DATA;
        return null;
    }

    /**
     * Carries out ACTION_RADIO ({@link #valid}) on [core]: the radio is switched (also when it already reads as asked,
     * so the keep-alives follow the owner's choice), then read until it reads as asked, for at most {@link #CONFIRM_MS}.
     */
    @NonNull
    static RecordingControls.Outcome run(@NonNull Core core, int action, int arg, @NonNull String text)
            throws InterruptedException {
        RadioControl.Radio r = radio(text);
        if (!handles(action) || r == null) {
            return new RecordingControls.Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_INVALID, "no such radio");
        }
        boolean on = arg == 1;
        int want = on ? WidgetsState.YES : WidgetsState.NO;
        if (!core.set(r, on)) {
            return new RecordingControls.Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_FAILED,
                    "the switch was refused");
        }
        long deadline = core.nowMs() + CONFIRM_MS;
        while (true) {
            int now = core.state(r);
            if (now == want) {
                return new RecordingControls.Outcome(CommandResult.PHASE_CONFIRMED, CommandResult.REASON_OK,
                        text + (on ? " on" : " off"));
            }
            if (core.nowMs() >= deadline) {
                return new RecordingControls.Outcome(CommandResult.PHASE_REVERTED, CommandResult.REASON_TIMEOUT,
                        text + " still reads " + (now == WidgetsState.UNKNOWN ? "unknown" : now == WidgetsState.YES ? "on" : "off"));
            }
            core.pause(POLL_MS);
        }
    }

    // ── the section ──────────────────────────────────────────────────────────────────────────────────────────────

    /** One read of the joined Wi-Fi network: its name (null when hidden or not joined) and signal (UNKNOWN if not known). */
    static final class Net {
        @Nullable final String ssid;
        final int signalPct;

        Net(@Nullable String ssid, int signalPct) {
            this.ssid = ssid;
            this.signalPct = signalPct;
        }
    }

    /** Reads the joined network; may block for a few seconds (bounded shell probes). */
    interface NetReader {
        @Nullable
        Net read();
    }

    /**
     * The network as NetworkMonitor reports it ({@code type}, {@code ssid}, {@code signal}): named only on Wi-Fi, and
     * never by NetworkMonitor's placeholder for a name it couldn't read.
     */
    @NonNull
    static Net net(@Nullable String type, @Nullable String ssid, int signal) {
        if (!"wifi".equals(type)) return new Net(null, WidgetsState.UNKNOWN);
        boolean named = ssid != null && !ssid.isEmpty()
                && !com.overdrive.app.monitor.NetworkMonitor.SSID_UNKNOWN_PLACEHOLDER.equals(ssid);
        return new Net(named ? ssid : null, signal >= 0 && signal <= 100 ? signal : WidgetsState.UNKNOWN);
    }

    /** WidgetsState.SECTION_CONNECTIONS's feed. {@link #fill} runs on the widgets worker. */
    static final class Feed {
        private final NetReader reader;
        private final Executor io;
        @Nullable private final Runnable changed;
        private final AtomicBoolean reading = new AtomicBoolean();
        /** Guarded by this: the latest read, and the interest it was made for (it moves when interest goes). */
        @Nullable private Net last;
        private int epoch;
        private long readAt;

        /** [changed] runs (on the read's thread) when a read brings another name or signal: send it without a tick's wait. */
        Feed(@NonNull NetReader reader, @NonNull Executor io, @Nullable Runnable changed) {
            this.reader = reader;
            this.io = io;
            this.changed = changed;
        }

        /**
         * Fills the section: the radios always; the joined network only while [interested], from the latest read, with
         * another started (off this thread) once {@link #NET_MS} have passed since the last ([now]: a monotonic ms).
         */
        void fill(@NonNull WidgetsState out, boolean interested, long now) {
            out.connRadios = RADIOS;
            if (!interested) {
                synchronized (this) {
                    if (last != null || readAt != 0L) {
                        epoch++; // a read still running is for the dropdown that closed
                        last = null;
                        readAt = 0L;
                    }
                }
                out.wifiSsid = null;
                out.wifiSignalPct = WidgetsState.UNKNOWN;
                return;
            }
            if ((readAt == 0L || now - readAt >= NET_MS || now < readAt) && reading.compareAndSet(false, true)) {
                readAt = now;
                final int e;
                synchronized (this) {
                    e = epoch;
                }
                try {
                    io.execute(() -> {
                        try {
                            Net n = reader.read();
                            boolean moved;
                            synchronized (this) {
                                if (e != epoch) return;
                                moved = !same(last, n);
                                last = n;
                            }
                            if (changed != null && moved) changed.run();
                        } catch (Throwable ignored) {
                            // unreadable this time; the next read may do better
                        } finally {
                            reading.set(false);
                        }
                    });
                } catch (RuntimeException rejected) {
                    reading.set(false);
                }
            }
            Net n;
            synchronized (this) {
                n = last;
            }
            out.wifiSsid = n != null ? n.ssid : null;
            out.wifiSignalPct = n != null ? n.signalPct : WidgetsState.UNKNOWN;
        }
    }

    static boolean same(@Nullable Net a, @Nullable Net b) {
        if (a == null || b == null) return a == b;
        return a.signalPct == b.signalPct && java.util.Objects.equals(a.ssid, b.ssid);
    }

    // ── the daemon's side ────────────────────────────────────────────────────────────────────────────────────────

    /** NetworkMonitor's cached read (refreshed at most every 10 s, every shell probe bounded). */
    static final NetReader NETWORK = () -> {
        org.json.JSONObject j = com.overdrive.app.monitor.NetworkMonitor.getNetworkInfo();
        return net(j.optString("type", "none"), j.optString("ssid", ""), j.optInt("signal", -1));
    };

    static final Core DAEMON = new Core() {
        @Override
        public boolean set(@NonNull RadioControl.Radio radio, boolean on) {
            return RadioControl.set(radio, on);
        }

        @Override
        public int state(@NonNull RadioControl.Radio radio) {
            switch (radio) {
                case WIFI: return wifi();
                case BLUETOOTH: return bluetooth(com.overdrive.app.server.BluetoothRadioStatusReader.stateNow());
                case DATA: return data();
                default: return WidgetsState.UNKNOWN;
            }
        }

        @Override
        public long nowMs() {
            return android.os.SystemClock.elapsedRealtime();
        }

        @Override
        public void pause(long ms) throws InterruptedException {
            Thread.sleep(ms);
        }

        /** The Wi-Fi service's state, in process (one binder read); else the saved setting, by a bounded shell. */
        private int wifi() {
            try {
                android.content.Context c = com.overdrive.app.daemon.CameraDaemon.getAppContext();
                android.net.wifi.WifiManager wm = c == null ? null
                        : (android.net.wifi.WifiManager) c.getSystemService(android.content.Context.WIFI_SERVICE);
                if (wm != null) return wifiState(wm.getWifiState());
            } catch (Throwable ignored) {
                // the service is out of reach: the setting below
            }
            Boolean on = com.overdrive.app.monitor.WifiStateProbe.readWifiOn();
            return on == null ? WidgetsState.UNKNOWN : on ? WidgetsState.YES : WidgetsState.NO;
        }

        /** The user's mobile-data switch ({@code svc data} writes it), by a bounded shell read. */
        private int data() {
            com.overdrive.app.monitor.BoundedShell.Result r =
                    com.overdrive.app.monitor.BoundedShell.run("settings get global mobile_data", 1_500L);
            return r != null && r.ok() ? dataState(r.output) : WidgetsState.UNKNOWN;
        }
    };

    /** WifiManager.WIFI_STATE_*: YES enabled, NO disabled, UNKNOWN turning or unknown. */
    static int wifiState(int state) {
        if (state == 3) return WidgetsState.YES;
        if (state == 1) return WidgetsState.NO;
        return WidgetsState.UNKNOWN;
    }

    /** BluetoothAdapter.STATE_*, as the app process last read it (-1 when not fresh): YES on, NO off, else UNKNOWN. */
    static int bluetooth(int state) {
        if (state == 12) return WidgetsState.YES;
        if (state == 10) return WidgetsState.NO;
        return WidgetsState.UNKNOWN;
    }

    /** {@code settings get global mobile_data}'s output: "1" on, "0" off, anything else unknown. */
    static int dataState(@Nullable String output) {
        String v = output == null ? "" : output.trim();
        if ("1".equals(v)) return WidgetsState.YES;
        if ("0".equals(v)) return WidgetsState.NO;
        return WidgetsState.UNKNOWN;
    }
}
