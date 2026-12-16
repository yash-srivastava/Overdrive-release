package com.overdrive.rails;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * A command's progress. Core sends {@link #PHASE_REQUESTED} once it starts, then exactly one of
 * {@link #PHASE_CONFIRMED} (the car's state read back, or the car confirmed it) or {@link #PHASE_REVERTED} (it failed,
 * was refused, or no read-back arrived in time). A UI that shows the requested state optimistically shows the
 * snapshot's state again on REVERTED. {@link #reason} is an English diagnostic, not for display.
 */
public final class CommandResult implements Parcelable {
    public static final int PHASE_REQUESTED = 0;
    public static final int PHASE_CONFIRMED = 1;
    public static final int PHASE_REVERTED = 2;

    public static final int REASON_OK = 0;
    /** The client was not connected to core; nothing was sent. */
    public static final int REASON_NOT_CONNECTED = 1;
    /** Core refused the caller. */
    public static final int REASON_REFUSED = 2;
    public static final int REASON_UNSUPPORTED = 3;
    public static final int REASON_INVALID = 4;
    /** The same command is still running (a seat-memory recall sent a moment ago, say), or too many are queued. */
    public static final int REASON_BUSY = 5;
    /** The vehicle path reported a failure. */
    public static final int REASON_FAILED = 6;
    /** Accepted, but the car's state did not change in time. */
    public static final int REASON_TIMEOUT = 7;
    /** A safety gate blocked it (for example, the car is moving). */
    public static final int REASON_BLOCKED = 8;
    /** The action needs a Face ID or fingerprint confirmation that is not possible here. */
    public static final int REASON_STEP_UP = 9;
    /** The connection to core was lost before the outcome arrived; the car's state is unknown. */
    public static final int REASON_LOST = 10;
    /** The car has to be on (ACC) for it and isn't; nothing was sent. */
    public static final int REASON_NEEDS_POWER = 11;
    /**
     * What it would move is moving now (the seat, on its way to a memory position): nothing was sent, since a second
     * request would stop it. It can go once that has stopped.
     */
    public static final int REASON_MOVING = 12;

    /** How a confirmation is known. */
    public static final int EVIDENCE_NONE = 0;
    /** Core read the car's state back. */
    public static final int EVIDENCE_READBACK = 1;
    /** The vehicle path confirmed it with the car's own read-back. */
    public static final int EVIDENCE_CAR = 2;
    /** The car accepted it and there is no state to read back (flash, find car). */
    public static final int EVIDENCE_ACCEPTED = 3;

    public long requestId;
    public int type;
    public int phase;
    public int reasonCode;
    @Nullable public String reason;
    public int evidence;
    /** Wall-clock ms. */
    public long atMs;

    public CommandResult() {}

    @NonNull
    public static CommandResult of(@NonNull VehicleCommand cmd, int phase, int reasonCode, @Nullable String reason) {
        CommandResult r = new CommandResult();
        r.requestId = cmd.requestId;
        r.type = cmd.type;
        r.phase = phase;
        r.reasonCode = reasonCode;
        r.reason = reason;
        r.atMs = System.currentTimeMillis();
        return r;
    }

    public boolean isTerminal() {
        return phase != PHASE_REQUESTED;
    }

    public boolean isConfirmed() {
        return phase == PHASE_CONFIRMED;
    }

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = ParcelGroups.begin(p);
        p.writeLong(requestId);
        p.writeInt(type);
        p.writeInt(phase);
        p.writeInt(reasonCode);
        p.writeString(reason);
        p.writeInt(evidence);
        p.writeLong(atMs);
        ParcelGroups.end(p, start);
    }

    private void readFrom(Parcel p) {
        int end = ParcelGroups.open(p);
        requestId = ParcelGroups.readLong(p, end, 0L);
        type = ParcelGroups.readInt(p, end, 0);
        phase = ParcelGroups.readInt(p, end, PHASE_REVERTED);
        reasonCode = ParcelGroups.readInt(p, end, REASON_FAILED);
        reason = ParcelGroups.readString(p, end);
        evidence = ParcelGroups.readInt(p, end, EVIDENCE_NONE);
        atMs = ParcelGroups.readLong(p, end, 0L);
        ParcelGroups.close(p, end);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<CommandResult> CREATOR = new Creator<CommandResult>() {
        @Override
        public CommandResult createFromParcel(Parcel in) {
            CommandResult r = new CommandResult();
            r.readFrom(in);
            return r;
        }

        @Override
        public CommandResult[] newArray(int size) {
            return new CommandResult[size];
        }
    };

    @NonNull
    public static String phaseName(int phase) {
        switch (phase) {
            case PHASE_REQUESTED: return "requested";
            case PHASE_CONFIRMED: return "confirmed";
            case PHASE_REVERTED: return "reverted";
            default: return "phase-" + phase;
        }
    }

    @NonNull
    @Override
    public String toString() {
        return "CommandResult{#" + requestId + " " + VehicleCommand.typeName(type) + " " + phaseName(phase)
                + " reason=" + reasonCode + (reason != null ? " (" + reason + ")" : "") + " evidence=" + evidence + "}";
    }
}
