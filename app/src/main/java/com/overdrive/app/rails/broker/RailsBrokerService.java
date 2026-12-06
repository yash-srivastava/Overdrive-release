package com.overdrive.app.rails.broker;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/**
 * The bound service clients (the launcher) use to reach core's rails. The manifest protects it with the signature
 * permission com.overdrive.permission.LAUNCHER_RAILS; {@link RailsBroker} holds the registered binder.
 */
public final class RailsBrokerService extends Service {
    @Override
    public void onCreate() {
        super.onCreate();
        RailsBroker.get().attach(this);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return RailsBroker.get().binder;
    }
}
