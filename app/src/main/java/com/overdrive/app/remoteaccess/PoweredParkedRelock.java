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
    private String owner;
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
            owner = address;
            // Door activity while the daemon was down is unknown. Resume only on fresh Away proof.
            entrySeen = true;
            log.accept("reset=daemon_restart");
        } catch (IOException e) {
            log.accept("cannot read owed record: " + e);
        }
    }

    boolean owed(String address) { return address.equals(owner); }

    boolean start(String address, long now, long cabinRead, long edge, long expires, int area, long gearNs,
            long seatNs, boolean ownerUnlock) {
        if (owner != null) return false;
        if (marker != null && "unknown-boot".equals(bootId) && !ownerUnlock) {
            log.accept("cannot track an unlock across restart without a boot identity");
            return false;
        }
        obligationStarted = now;
        retrySave = !save(address, expires, area, gearNs, seatNs);
        if (retrySave && !ownerUnlock) return false;
        owner = address;
        started = now;
        lastCabinRead = cabinRead;
        doorEdge = edge;
        unlockWriteExpires = expires;
        firstLockedRead = -1;
        driverArea = area;
        park = gearNs;
        seat = seatNs;
        entrySeen = false;
        return true;
    }

    /** Across a gap, unchanged on-change vehicle timestamps must prove the same parked, vacant cabin. */
    boolean cabin(long time, long stale, int area, long gearNs, long seatNs) {
        if (area != driverArea || time < lastCabinRead) return false;
        if (gearNs != park || seatNs != seat || retrySave) {
            if ((gearNs != park || seatNs != seat) && (lastCabinRead < 0 || time - lastCabinRead > stale
                    || gearNs < park || seatNs < seat)) return false;
            retrySave = !save(owner, unlockWriteExpires, area, gearNs, seatNs);
            park = gearNs;
            seat = seatNs;
        }
        lastCabinRead = time;
        return true;
    }

    private boolean save(String address, long expires, int area, long gearNs, long seatNs) {
        if (marker == null) return true;
        File temporary = null;
        try {
            // NIO temp files on the daemon's POSIX scratch filesystem are owner-readable/writable only.
            temporary = Files.createTempFile(marker.getParentFile().toPath(), "od_relock_", null).toFile();
            try (FileOutputStream stream = new FileOutputStream(temporary);
                 DataOutputStream out = new DataOutputStream(stream)) {
                out.writeUTF(bootId);
                out.writeUTF(address);
                out.writeLong(obligationStarted);
                out.writeLong(expires);
                out.writeInt(area);
                out.writeLong(gearNs);
                out.writeLong(seatNs);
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
        if (owed(address)) log.accept("reset=" + reason);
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

    void unlocked(long now) {
        started = now;
        firstLockedRead = -1;
    }

    boolean noEntryDue(long now, long grace) {
        return !entrySeen && now - started >= grace;
    }

    /** Ignore the original locked state while the approved unlock could still reach the SDK. */
    boolean confirmedLocked(boolean locked, long readAt) {
        if (!locked || readAt <= unlockWriteExpires) {
            firstLockedRead = -1;
            return false;
        }
        if (firstLockedRead >= 0 && readAt > firstLockedRead) return true;
        firstLockedRead = readAt;
        return false;
    }
}
