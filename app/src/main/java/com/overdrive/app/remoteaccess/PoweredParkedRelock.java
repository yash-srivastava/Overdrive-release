package com.overdrive.app.remoteaccess;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.function.Consumer;

/** Camera-daemon record for one outstanding lock, independent of temporary visit and radio evidence. */
public final class PoweredParkedRelock {
    private final File marker;
    private final String bootId;
    private final Consumer<String> log;
    // LOCKED supervises a possible key return. Neither it nor a restored record authorizes an unlock.
    private enum Stage { LOCKED, UNLOCK_REQUESTED, UNLOCKED }
    private Stage stage;
    private String owner, lastReset;
    private long ignition;
    private Object unlockInFlight;
    private boolean unlockBelongsToRecord;
    private long started, doorEdge, unlockWriteExpires, firstLockedRead = -1;
    private long park, seat, lastCabinRead = -1;
    private int driverArea;
    private boolean entrySeen, retrySave;
    private long obligationStarted;

    public PoweredParkedRelock(File marker, String bootId, Consumer<String> log) {
        this.marker = marker;
        this.bootId = bootId;
        this.log = log;
        if (marker == null || !marker.isFile() || marker.length() == 0) return;
        try (DataInputStream in = new DataInputStream(new FileInputStream(marker))) {
            if (!bootId.equals(in.readUTF()) || "unknown-boot".equals(bootId)) return;
            String address = in.readUTF();
            obligationStarted = in.readLong();
            unlockWriteExpires = in.readLong();
            driverArea = in.readInt();
            park = in.readLong();
            seat = in.readLong();
            if (!address.matches("([0-9A-F]{2}:){5}[0-9A-F]{2}") || park <= 0 || seat <= 0
                    || (driverArea != 1 && driverArea != 4) || obligationStarted <= 0 || unlockWriteExpires < obligationStarted) return;
            // Earlier markers only recorded an owed relock. Their ignition must predate the return.
            stage = Stage.UNLOCKED;
            if (in.available() > 0) {
                ignition = in.readLong();
                stage = Stage.valueOf(in.readUTF());
                if (ignition < 0 || ignition == 0 && stage != Stage.UNLOCKED) return;
            }
            owner = address;
            // Door activity while the daemon was down is unknown. Resume only on fresh Away proof.
            entrySeen = true;
            reset(address, "daemon_restart");
        } catch (IOException | IllegalArgumentException e) {
            log.accept("cannot read owed record: " + e);
        }
    }

    boolean ownsLock(String address) { return address.equals(owner) && stage == Stage.LOCKED; }

    boolean owed(String address) { return address.equals(owner) && stage != Stage.LOCKED; }

    boolean writingUnlock() { return unlockInFlight != null; }

    void ownedLock(String address, long now, long cabinRead, long edge, int area, long gearNs,
            long seatNs, long readyEpoch) {
        unlockBelongsToRecord = false;
        owner = address;
        stage = Stage.LOCKED;
        obligationStarted = unlockWriteExpires = now;
        lastCabinRead = cabinRead;
        doorEdge = edge;
        driverArea = area;
        park = gearNs;
        seat = seatNs;
        ignition = readyEpoch;
        entrySeen = false;
        firstLockedRead = -1;
        lastReset = null;
        retrySave = !save();
    }

    boolean beginUnlock(String address, Object command, long now, long edge, long expires) {
        if (!ownsLock(address) || writingUnlock() || command == null) return false;
        if (marker != null && "unknown-boot".equals(bootId)) {
            log.accept("cannot track an unlock across restart without a boot identity");
            return false;
        }
        stage = Stage.UNLOCK_REQUESTED;
        if (!recordReturn(now, expires)) {
            stage = Stage.LOCKED;
            return false;
        }
        doorEdge = edge;
        entrySeen = false;
        unlockInFlight = command;
        unlockBelongsToRecord = true;
        return true;
    }

    private boolean recordReturn(long now, long expires) {
        obligationStarted = started = now;
        unlockWriteExpires = expires;
        firstLockedRead = -1;
        retrySave = !save();
        return !retrySave;
    }

    void finishWrite(Object command) {
        if (command == unlockInFlight) unlockInFlight = null;
    }

    public void confirmedUnlock(Object command, long now) {
        if (command != null && command == unlockInFlight && unlockBelongsToRecord)
            sawUnlock(now);
    }

    private void sawUnlock(long now) {
        started = now;
        firstLockedRead = -1;
        if (stage == Stage.UNLOCKED) return;
        stage = Stage.UNLOCKED;
        retrySave = !save();
    }

    void retryOwnershipSave() {
        if (stage == Stage.LOCKED && retrySave) retrySave = !save();
    }

    boolean keyReturn(String address, long readAt, long now, long cabinRead, int area, long gearNs,
            long seatNs, long readyEpoch) {
        if (!ownsLock(address) || readAt <= obligationStarted || cabinRead < obligationStarted
                || readyEpoch != ignition || area != driverArea || gearNs != park || seatNs != seat) return false;
        stage = Stage.UNLOCKED;
        lastCabinRead = cabinRead;
        recordReturn(now, now);
        return true;
    }

    /** The caller supplies the start of the power read so delayed observations cannot close a new record. */
    public String ignitionEndReason(int power, Boolean ready, long oldestReadyNs, long readAt) {
        if (owner == null || observationPredatesReturn(readAt)) return null;
        if (power == 0) return "power_off";
        // Mixed READY values or a single refreshed constituent do not establish another ignition cycle.
        if (power == 1 && Boolean.TRUE.equals(ready) && oldestReadyNs / 1_000_000L > obligationStarted)
            return "ignition_changed";
        return null;
    }

    /** Across a gap, unchanged on-change vehicle timestamps must prove the same parked, vacant cabin. */
    boolean cabin(long time, long stale, int area, long gearNs, long seatNs, long readyEpoch) {
        if (readyEpoch <= 0 || (ignition > 0 && readyEpoch != ignition)
                || (ignition == 0 && readyEpoch / 1_000_000L > obligationStarted)) return false;
        if (area != driverArea || time < lastCabinRead) return false;
        if (gearNs != park || seatNs != seat || ignition == 0 || retrySave) {
            if ((gearNs != park || seatNs != seat) && (lastCabinRead < 0 || time - lastCabinRead > stale
                    || gearNs < park || seatNs < seat)) return false;
            park = gearNs;
            seat = seatNs;
            ignition = readyEpoch;
            retrySave = !save();
        }
        lastCabinRead = time;
        return true;
    }

    private boolean save() {
        if (marker == null) return true;
        File temporary = null;
        try {
            // NIO temp files on the daemon's POSIX scratch filesystem are owner-readable/writable only.
            temporary = Files.createTempFile(marker.getParentFile().toPath(), "od_relock_", null).toFile();
            try (FileOutputStream stream = new FileOutputStream(temporary);
                 DataOutputStream out = new DataOutputStream(stream)) {
                out.writeUTF(bootId);
                out.writeUTF(owner);
                out.writeLong(obligationStarted);
                out.writeLong(unlockWriteExpires);
                out.writeInt(driverArea);
                out.writeLong(park);
                out.writeLong(seat);
                out.writeLong(ignition);
                out.writeUTF(stage.name());
                out.flush();
                stream.getFD().sync();
            }
            Files.move(temporary.toPath(), marker.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            log.accept("cannot record owed lock: " + e);
            return false;
        } finally {
            if (temporary != null) temporary.delete();
        }
    }

    /** A concurrent vehicle read completed before the unlock cannot cancel the new obligation. */
    public boolean observationPredatesReturn(long observed) {
        return owner != null && observed < obligationStarted;
    }

    public void clear(String reason) {
        if (owner == null) return;
        log.accept("cleared=" + reason);
        owner = null;
        unlockBelongsToRecord = false;
        if (marker == null) return;
        try {
            Files.deleteIfExists(marker.toPath());
        } catch (IOException deleteFailed) {
            // A durable empty record also revokes the obligation when unlinking is unavailable.
            try (FileOutputStream out = new FileOutputStream(marker)) {
                out.getFD().sync();
            } catch (IOException e) {
                log.accept("could not revoke owed record on disk: " + e + " (unlink: " + deleteFailed + ")");
            }
        }
    }

    void reset(String address, String reason) {
        if (address.equals(owner) && !reason.equals(lastReset)) {
            lastReset = reason;
            log.accept("reset=" + reason);
        }
    }

    /** Any open, unreadable or concurrent door observation disqualifies the no-entry shortcut. */
    public void observeDoors(long edge, int[] doors) {
        if (owner == null || entrySeen) return;
        if (doors == null || doors.length < 6 || edge != doorEdge) entrySeen = true;
        else for (int i = 0; i < 6; i++) if (doors[i] != 0) entrySeen = true;
    }

    void doors(long edge, boolean closed) {
        if (!closed || edge != doorEdge) entrySeen = true;
    }

    boolean noEntryDue(long now, long grace) {
        return stage == Stage.UNLOCKED && !entrySeen && now - started >= grace;
    }

    /** Ignore the original locked state while the approved unlock could still reach the SDK. */
    boolean observeReturnState(boolean locked, boolean unlocked, long readAt) {
        if (unlocked && readAt > obligationStarted && stage == Stage.UNLOCK_REQUESTED) sawUnlock(readAt);
        if (!locked || writingUnlock() || readAt <= Math.max(started, unlockWriteExpires)) {
            firstLockedRead = -1;
            return false;
        }
        if (firstLockedRead < 0 || readAt <= firstLockedRead) {
            firstLockedRead = Math.max(readAt, firstLockedRead);
            return false;
        }
        if (stage == Stage.UNLOCK_REQUESTED) {
            // The original lock is still ours. Keep watching for either the delayed write or a key return.
            stage = Stage.LOCKED;
            obligationStarted = unlockWriteExpires = readAt;
            retrySave = !save();
            log.accept("return_unlock_not_observed");
        } else {
            clear("confirmed_lock");
        }
        return true;
    }
}
