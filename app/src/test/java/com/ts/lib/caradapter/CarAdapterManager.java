package com.ts.lib.caradapter;

import android.content.Context;
import com.ts.lib.caradapter.interfaces.OnCarAdapterConnectListener;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Test-only verified CarAdapterManager API from ts-framework.jar. */
public final class CarAdapterManager {
    public static CarAdapterManager testInstance;

    public boolean bound = true;
    public int connectCalls;
    public Runnable onConnect;
    private final Map<String, Object> adapters = new HashMap<>();

    public boolean serviceBound;
    private final List<OnCarAdapterConnectListener> mServiceListeners = new ArrayList<>();

    public boolean isServiceBound() { return serviceBound; }

    public void setOnManagerConnChangedListener(OnCarAdapterConnectListener listener) {
        mServiceListeners.add(listener);
    }

    /** The service connects: listeners registered by now hear it, later ones never do. */
    public void bind() {
        serviceBound = true;
        for (OnCarAdapterConnectListener listener : mServiceListeners) listener.onBinderStateChanged(true);
    }

    public static CarAdapterManager getInstance(Context context) {
        return testInstance;
    }

    public boolean isCarServiceBound() {
        return bound;
    }

    public void connect() {
        connectCalls++;
        if (onConnect != null) onConnect.run();
    }

    public void putAdapter(String key, Object adapter) {
        adapters.put(key, adapter);
    }

    public Object getCarAdapterManager(String key) {
        return adapters.get(key);
    }
}
