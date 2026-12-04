package com.overdrive.rails;

/** Broker to a client, one way. */
oneway interface IRailsBrokerListener {
    /** The core rails now registered (null while core is absent), and the broker's registration count. */
    void onRails(IBinder rails, long generation);
}
