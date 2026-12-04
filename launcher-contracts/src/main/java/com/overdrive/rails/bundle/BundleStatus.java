package com.overdrive.rails.bundle;

import android.os.Parcel;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The bundled launcher as core sees it: what the main app carries, what is installed, whether it is on and the
 * default HOME, and how the last change went. One size-prefixed parcel section whose fields are only appended, so
 * mixed versions stay compatible.
 */
public final class BundleStatus implements Parcelable {
    /** {@link BundleContract#VERSION} of the core that wrote this; 0 for a status the app made without core. */
    public int coreVersion;
    /** {@link BundleContract}{@code .PHASE_*}. */
    public int phase = BundleContract.PHASE_IDLE;

    /** Whether the main app carries a launcher. */
    public boolean bundled;
    public int bundledVersionCode;
    @Nullable public String bundledVersionName;

    public boolean installed;
    public long installedVersionCode;
    @Nullable public String installedVersionName;
    /** {@link BundleContract}{@code .SIGNER_*} of the installed launcher. */
    public int installedSigner = BundleContract.SIGNER_UNKNOWN;
    /** The launcher package is enabled (not disabled by anyone). */
    public boolean enabled;
    /** The launcher's HOME entry is enabled, so it can be a home. */
    public boolean homeEligible;

    /** The launcher is the default HOME. */
    public boolean defaultHome;
    /** The default HOME's package, null when Android would ask. */
    @Nullable public String homePackage;
    /** The home core hands HOME back to: the one it replaced, else the head unit's own. Null when there is none. */
    @Nullable public String stockHomePackage;

    /** Whether core installed the launcher itself, rather than finding it installed. */
    public boolean installedByCore;
    /** The last action ({@link BundleContract}{@code .ACTION_*}), 0 for none yet. */
    public int lastAction;
    /** Its {@link BundleContract}{@code .RESULT_*}. */
    public int lastResult = BundleContract.RESULT_OK;
    /** An English detail of the last action, for display as a diagnostic. */
    @Nullable public String lastDetail;
    /** Wall-clock time of the last action, 0 for none. */
    public long lastAtMs;
    /** Wall-clock time of the next install try, 0 for none. */
    public long nextRetryAtMs;
    /** Install failures in a row. */
    public int failures;

    // ── lv2-fixcore (VERSION 2): the HOME watch. Older cores leave them false/0/null. ─────────────────────────────
    /** The owner made the launcher the default HOME (in OverDrive or in Android) and hasn't given HOME back since. */
    public boolean homeWanted;
    /** The launcher is wanted as the home and is on, but another app (or nobody) has HOME: one tap puts it back. */
    public boolean homeTaken;
    /** The package that took HOME, null when Android asks which home to use. */
    @Nullable public String homeTakenBy;
    /** Wall-clock time core saw HOME taken, 0 when not. */
    public long homeTakenAtMs;
    /** The launcher is the default HOME but keeps stopping: the main app offers its recovery screen. */
    public boolean homeFailing;

    // ── lv2-optin: the main app's invitation to try the launcher. Older cores leave them false. ────────────────────
    /** The launcher has been on (turned on or made the home), so the main app no longer invites the owner to try it. */
    public boolean everOn;
    /** The car is in gear or moving, as far as core can tell: the invitation waits. */
    public boolean driving;

    public BundleStatus() {}

    /** Whether the installed launcher is older than the bundled one (or missing while one is bundled). */
    public boolean updateDue() {
        return bundled && (!installed || installedVersionCode < bundledVersionCode);
    }

    public void copyFrom(@NonNull BundleStatus o) {
        coreVersion = o.coreVersion;
        phase = o.phase;
        bundled = o.bundled;
        bundledVersionCode = o.bundledVersionCode;
        bundledVersionName = o.bundledVersionName;
        installed = o.installed;
        installedVersionCode = o.installedVersionCode;
        installedVersionName = o.installedVersionName;
        installedSigner = o.installedSigner;
        enabled = o.enabled;
        homeEligible = o.homeEligible;
        defaultHome = o.defaultHome;
        homePackage = o.homePackage;
        stockHomePackage = o.stockHomePackage;
        installedByCore = o.installedByCore;
        lastAction = o.lastAction;
        lastResult = o.lastResult;
        lastDetail = o.lastDetail;
        lastAtMs = o.lastAtMs;
        nextRetryAtMs = o.nextRetryAtMs;
        failures = o.failures;
        homeWanted = o.homeWanted;
        homeTaken = o.homeTaken;
        homeTakenBy = o.homeTakenBy;
        homeTakenAtMs = o.homeTakenAtMs;
        homeFailing = o.homeFailing;
        everOn = o.everOn;
        driving = o.driving;
    }

    @NonNull
    public BundleStatus copy() {
        BundleStatus s = new BundleStatus();
        s.copyFrom(this);
        return s;
    }

    @Override
    public void writeToParcel(@NonNull Parcel p, int flags) {
        int start = p.dataPosition();
        p.writeInt(0);
        p.writeInt(coreVersion);
        p.writeInt(phase);
        p.writeInt(bundled ? 1 : 0);
        p.writeInt(bundledVersionCode);
        p.writeString(bundledVersionName);
        p.writeInt(installed ? 1 : 0);
        p.writeLong(installedVersionCode);
        p.writeString(installedVersionName);
        p.writeInt(installedSigner);
        p.writeInt(enabled ? 1 : 0);
        p.writeInt(homeEligible ? 1 : 0);
        p.writeInt(defaultHome ? 1 : 0);
        p.writeString(homePackage);
        p.writeString(stockHomePackage);
        p.writeInt(installedByCore ? 1 : 0);
        p.writeInt(lastAction);
        p.writeInt(lastResult);
        p.writeString(lastDetail);
        p.writeLong(lastAtMs);
        p.writeLong(nextRetryAtMs);
        p.writeInt(failures);
        p.writeInt(homeWanted ? 1 : 0);
        p.writeInt(homeTaken ? 1 : 0);
        p.writeString(homeTakenBy);
        p.writeLong(homeTakenAtMs);
        p.writeInt(homeFailing ? 1 : 0);
        p.writeInt(everOn ? 1 : 0);
        p.writeInt(driving ? 1 : 0);
        int now = p.dataPosition();
        p.setDataPosition(start);
        p.writeInt(now - start - 4);
        p.setDataPosition(now);
    }

    private void readFrom(Parcel p) {
        int size = p.readInt();
        int start = p.dataPosition();
        int avail = p.dataSize() - start;
        if (size < 0 || size > avail) size = Math.max(0, avail);
        int end = start + size;
        coreVersion = readInt(p, end, 0);
        phase = readInt(p, end, BundleContract.PHASE_IDLE);
        bundled = readInt(p, end, 0) != 0;
        bundledVersionCode = readInt(p, end, 0);
        bundledVersionName = readString(p, end);
        installed = readInt(p, end, 0) != 0;
        installedVersionCode = readLong(p, end, 0);
        installedVersionName = readString(p, end);
        installedSigner = readInt(p, end, BundleContract.SIGNER_UNKNOWN);
        enabled = readInt(p, end, 0) != 0;
        homeEligible = readInt(p, end, 0) != 0;
        defaultHome = readInt(p, end, 0) != 0;
        homePackage = readString(p, end);
        stockHomePackage = readString(p, end);
        installedByCore = readInt(p, end, 0) != 0;
        lastAction = readInt(p, end, 0);
        lastResult = readInt(p, end, BundleContract.RESULT_OK);
        lastDetail = readString(p, end);
        lastAtMs = readLong(p, end, 0);
        nextRetryAtMs = readLong(p, end, 0);
        failures = readInt(p, end, 0);
        homeWanted = readInt(p, end, 0) != 0;
        homeTaken = readInt(p, end, 0) != 0;
        homeTakenBy = readString(p, end);
        homeTakenAtMs = readLong(p, end, 0);
        homeFailing = readInt(p, end, 0) != 0;
        everOn = readInt(p, end, 0) != 0;
        driving = readInt(p, end, 0) != 0;
        p.setDataPosition(end);
    }

    private static int readInt(Parcel p, int end, int fallback) {
        return p.dataPosition() + 4 <= end ? p.readInt() : fallback;
    }

    private static long readLong(Parcel p, int end, long fallback) {
        return p.dataPosition() + 8 <= end ? p.readLong() : fallback;
    }

    @Nullable
    private static String readString(Parcel p, int end) {
        return p.dataPosition() + 4 <= end ? p.readString() : null;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<BundleStatus> CREATOR = new Creator<BundleStatus>() {
        @Override
        public BundleStatus createFromParcel(Parcel in) {
            BundleStatus s = new BundleStatus();
            s.readFrom(in);
            return s;
        }

        @Override
        public BundleStatus[] newArray(int size) {
            return new BundleStatus[size];
        }
    };

    @NonNull
    @Override
    public String toString() {
        return "BundleStatus{" + BundleContract.phaseName(phase)
                + " bundled=" + (bundled ? bundledVersionCode + "(" + bundledVersionName + ")" : "no")
                + " installed=" + (installed ? installedVersionCode + "(" + installedVersionName + ")" : "no")
                + " signer=" + installedSigner + " enabled=" + enabled + " homeEligible=" + homeEligible
                + " defaultHome=" + defaultHome + " home=" + homePackage + " stock=" + stockHomePackage
                + " byCore=" + installedByCore + " last=" + BundleContract.actionName(lastAction) + ":"
                + BundleContract.resultName(lastResult) + (lastDetail == null ? "" : " (" + lastDetail + ")")
                + (failures > 0 ? " failures=" + failures : "") + (homeWanted ? " homeWanted" : "")
                + (homeTaken ? " homeTaken=" + homeTakenBy : "") + (homeFailing ? " homeFailing" : "")
                + (everOn ? " everOn" : "") + (driving ? " driving" : "") + "}";
    }
}
