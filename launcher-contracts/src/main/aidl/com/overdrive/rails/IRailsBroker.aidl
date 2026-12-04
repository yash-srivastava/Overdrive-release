package com.overdrive.rails;

import com.overdrive.rails.IRailsBrokerListener;

/**
 * The main app's broker, bound with RailsContract.PERMISSION. Core registers its ILauncherRails with the main app; the
 * broker vends it and tells listeners when core registers again or dies.
 */
interface IRailsBroker {
    /** The registered core rails (an ILauncherRails), or null while core is absent. */
    IBinder rails();

    /** Calls listener back now, then after every change, until unlisten or until the listener dies. */
    oneway void listen(IRailsBrokerListener listener);

    oneway void unlisten(IRailsBrokerListener listener);
}
