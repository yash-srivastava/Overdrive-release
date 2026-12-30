package com.overdrive.app.camera;

import androidx.annotation.Nullable;

import com.overdrive.app.monitor.GearMonitor;

/**
 * When {@link AvcHalWarmup} may start, force-stop or bring forward BYD's camera app ({@code com.byd.avc}) itself:
 * parked only, and never over BYD's camera view.
 *
 * <p>The start is {@code am start -a MAIN -c LAUNCHER -p com.byd.avc}, which opens BYD's camera view
 * (AutoVideoActivity). Opened that way out of R, BYD's camera app treats the view as opened by hand: it stays up at any
 * speed and in P until the steering-wheel camera key (reverse-camera-exit report, M2). A force-stop under BYD's view
 * would take the camera picture away. So:
 * <ul>
 *   <li>a start (cold open, keep-alive) or a force-stop and restart: only with ACC off or the car in P, and BYD's view
 *   not up;</li>
 *   <li>bringing a running one to the front (the frame-dead recovery): only with ACC off;</li>
 *   <li>in R, N, D, M, S, or with the gear unknown while ACC is on: none, whatever the process probe said (an
 *   inconclusive probe skips too); the caller logs it and tries again on its next tick, once parked.</li>
 * </ul>
 * In P the cold open stays fail-open as before: a probe that can't tell still starts it.
 *
 * <p>The decisions are pure ({@link Car} passed in); {@link Car#now()} reads the car.
 */
final class AvcLaunchGate {
    enum Kind {
        /** The warmup before OverDrive opens its camera, com.byd.avc not running (or the probe can't tell). */
        COLD_OPEN,
        /** The keep-alive's relaunch of a com.byd.avc confirmed absent. */
        KEEP_ALIVE,
        /** am force-stop and a relaunch, after repeated failed launches. */
        FORCE_RESTART,
        /** The frame-dead recovery: a running com.byd.avc started again, which brings its view to the front. */
        BRING_TO_FRONT,
    }

    /** What the gate looks at. */
    static final class Car {
        /** ACC is off by an authoritative reading. */
        final boolean accKnownOff;
        /** P to S as GearMonitor numbers them, or -1 when unknown. */
        final int gear;
        /** BYD's camera view on top of the main display: TRUE, FALSE, or null when unknown. */
        @Nullable final Boolean viewUp;
        /** BYD100F parked A/B (#1911, {@link Byd100fParkedAb}): com.byd.avc is never touched. */
        final boolean byd100fParkedAb;

        Car(boolean accKnownOff, int gear, @Nullable Boolean viewUp) {
            this(accKnownOff, gear, viewUp, false);
        }

        Car(boolean accKnownOff, int gear, @Nullable Boolean viewUp, boolean byd100fParkedAb) {
            this.accKnownOff = accKnownOff;
            this.gear = gear;
            this.viewUp = viewUp;
            this.byd100fParkedAb = byd100fParkedAb;
        }

        /**
         * The car now: ACC from AccMonitor; the gear from GearMonitor's fresh reading, else read from the gearbox now;
         * BYD's view from the activity on top of the main display. A few calls; only at a launch decision.
         */
        static Car now() {
            boolean accOff = accKnownOff();
            Boolean view;
            try {
                view = FactoryCameraView.isTop();
            } catch (Throwable unknown) {
                view = null;
            }
            boolean ab;
            try {
                ab = Byd100fParkedAb.skipsAvcNow();
            } catch (Throwable unknown) {
                ab = false;
            }
            return new Car(accOff, gearNow(), view, ab);
        }

        private static int gearNow() {
            try {
                GearMonitor gm = GearMonitor.getInstance();
                int fresh = gm.getCurrentGearIfFresh();
                if (isGear(fresh)) return fresh;
                GearMonitor.GearReading live = gm.readNow();
                if (live != null && isGear(live.gear)) return live.gear;
            } catch (Throwable unknown) {
                // Next: the collector's own gearbox read.
            }
            try {
                int g = com.overdrive.app.byd.BydDataCollector.getInstance().readGearNow();
                if (isGear(g)) return g;
            } catch (Throwable unknown) {
                // Unknown.
            }
            return -1;
        }
    }

    /** Refusal for every kind while the BYD100F parked A/B applies. */
    static final String BYD100F_PARKED_AB_REFUSAL = "BYD100F parked A/B (#1911)";

    private AvcLaunchGate() {}

    /** ACC is off by an authoritative reading (AccMonitor); false when unknown. */
    static boolean accKnownOff() {
        try {
            return com.overdrive.app.monitor.AccMonitor.isAccStateAuthoritative()
                    && !com.overdrive.app.monitor.AccMonitor.isAccOn();
        } catch (Throwable unknown) {
            return false;
        }
    }

    /** Null when OverDrive may do {@code kind} now; else why not, for the log. */
    @Nullable
    static String refusal(Kind kind, Car car) {
        if (car.byd100fParkedAb) return BYD100F_PARKED_AB_REFUSAL;
        if (Boolean.TRUE.equals(car.viewUp)) return "BYD's camera view is up";
        if (kind == Kind.BRING_TO_FRONT) return car.accKnownOff ? null : "ACC is on";
        if (car.accKnownOff || car.gear == GearMonitor.GEAR_P) return null;
        if (isGear(car.gear)) return "the car is in " + gearName(car.gear);
        return "the gear is unknown and ACC is on";
    }

    /** What the cold open does with com.byd.avc. */
    static final class ColdOpen {
        /** Run {@code am start}. */
        final boolean start;
        /** ... as the frame-dead recovery (com.byd.avc running: its view comes to the front). */
        final boolean bringToFront;
        /** Why a start that was wanted, or the recovery's bring-to-front, may not happen now; null when none was refused. */
        @Nullable final String refusal;
        /** {@link #refusal} is the recovery's. */
        final boolean recoveryRefused;

        ColdOpen(boolean start, boolean bringToFront, @Nullable String refusal, boolean recoveryRefused) {
            this.start = start;
            this.bringToFront = bringToFront;
            this.refusal = refusal;
            this.recoveryRefused = recoveryRefused;
        }
    }

    /**
     * The cold open's decision. {@code notRunning}: the process probe found com.byd.avc absent or couldn't tell;
     * {@code recoveryRequested}: the camera was frame-dead and a recovery launch is due.
     */
    static ColdOpen coldOpen(boolean notRunning, boolean recoveryRequested, Car car) {
        String recovery = recoveryRequested ? refusal(Kind.BRING_TO_FRONT, car) : null;
        if (recoveryRequested && recovery == null) return new ColdOpen(true, true, null, false);
        if (!notRunning) return new ColdOpen(false, false, recovery, recovery != null);
        String start = refusal(Kind.COLD_OPEN, car);
        return start == null ? new ColdOpen(true, false, null, false) : new ColdOpen(false, false, start, false);
    }

    static boolean isGear(int g) {
        return g >= GearMonitor.GEAR_P && g <= GearMonitor.GEAR_S;
    }

    static String gearName(int g) {
        switch (g) {
            case GearMonitor.GEAR_P: return "P";
            case GearMonitor.GEAR_R: return "R";
            case GearMonitor.GEAR_N: return "N";
            case GearMonitor.GEAR_D: return "D";
            case GearMonitor.GEAR_M: return "M";
            case GearMonitor.GEAR_S: return "S";
            default: return Integer.toString(g);
        }
    }
}
