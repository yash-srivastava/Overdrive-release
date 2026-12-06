package com.overdrive.app.rails.models;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.RemoteCallbackList;
import android.os.RemoteException;

import com.overdrive.app.logging.DaemonLogger;
import com.overdrive.app.rails.host.RailsExtensions;
import com.overdrive.app.server.ModelsApiHandler;
import com.overdrive.rails.models.IRailsModels;
import com.overdrive.rails.models.IRailsModelsListener;
import com.overdrive.rails.models.RailsModels;

import java.io.File;

/**
 * The rails "models" extension: hands the launcher, which has no network access, read-only descriptors of the model
 * manifest and of the GLBs core downloaded, starts downloads for it, and tells it when one lands. Files are opened
 * here (shell UID) and passed as descriptors, so the launcher never needs a path into core's scratch directory.
 *
 * <p>Binder threads only check the caller and read files; listener calls go out one way from a small thread.
 */
public final class ModelsExtension extends IRailsModels.Stub {
    private static final String TAG = "RailsModels";
    private static final DaemonLogger logger = DaemonLogger.getInstance(TAG);

    private static ModelsExtension instance;

    private final RemoteCallbackList<IRailsModelsListener> listeners = new RemoteCallbackList<>();
    private final HandlerThread thread = com.overdrive.app.daemon.DaemonThreads.handlerThread("RailsModels",
            com.overdrive.app.daemon.DaemonThreads.Work.CLOUD);
    private final Handler handler;

    private ModelsExtension() {
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    /** Offers the extension; call after {@code RailsHost.start()}. Never throws. */
    public static synchronized void start() {
        if (instance != null) return;
        try {
            ModelsExtension ext = new ModelsExtension();
            ModelsApiHandler.setDownloadListener(ext::announce);
            RailsExtensions.register(RailsModels.EXTENSION, ext);
            instance = ext;
            logger.info("models extension up");
        } catch (Throwable t) {
            logger.warn("models extension unavailable: " + t);
        }
    }

    /** Withdraws the extension (daemon shutdown). */
    public static synchronized void stop() {
        ModelsExtension ext = instance;
        instance = null;
        if (ext == null) return;
        ModelsApiHandler.setDownloadListener(null);
        RailsExtensions.unregister(RailsModels.EXTENSION, ext);
        ext.listeners.kill();
        ext.thread.quitSafely();
    }

    @Override
    public int version() {
        if (!RailsExtensions.callerAllowed("models.version")) return 0;
        return RailsModels.VERSION;
    }

    @Override
    public ParcelFileDescriptor manifest() {
        if (!RailsExtensions.callerAllowed("models.manifest")) return null;
        return openReadOnly(ModelsApiHandler.effectiveManifestFile());
    }

    @Override
    public ParcelFileDescriptor open(String id) {
        if (!RailsExtensions.callerAllowed("models.open")) return null;
        if (!RailsModels.validId(id)) return null;
        return openReadOnly(ModelsApiHandler.downloadedModelFile(id));
    }

    @Override
    public int requestDownload(String id) {
        if (!RailsExtensions.callerAllowed("models.download")) return RailsModels.STATUS_REFUSED;
        if (!RailsModels.validId(id)) return RailsModels.STATUS_UNKNOWN;
        String r = ModelsApiHandler.startDownload(id);
        logger.info("download " + id + ": " + r);
        switch (r) {
            case "ready": return RailsModels.STATUS_READY;
            case "started":
            case "inFlight": return RailsModels.STATUS_STARTED;
            case "unknown": return RailsModels.STATUS_UNKNOWN;
            default: return RailsModels.STATUS_UNAVAILABLE;
        }
    }

    @Override
    public void addListener(IRailsModelsListener listener) {
        if (listener == null || !RailsExtensions.callerAllowed("models.listen")) return;
        listeners.register(listener);
    }

    @Override
    public void removeListener(IRailsModelsListener listener) {
        if (listener == null || !RailsExtensions.callerAllowed("models.listen")) return;
        listeners.unregister(listener);
    }

    /** A download thread: model {@code id} landed. */
    private void announce(String id) {
        // lv2-optin: nothing to do (or log) while no launcher listens, the main app's own downloads included.
        if (listeners.getRegisteredCallbackCount() == 0) return;
        handler.post(() -> {
            int n = listeners.beginBroadcast();
            try {
                for (int i = 0; i < n; i++) {
                    try {
                        listeners.getBroadcastItem(i).onModelReady(id);
                    } catch (RemoteException ignored) {
                        // A dead listener drops out of the list by itself.
                    }
                }
            } finally {
                listeners.finishBroadcast();
            }
            logger.info("announced " + id + " to " + n + " listener(s)");
        });
    }

    private static ParcelFileDescriptor openReadOnly(File f) {
        if (f == null || !f.isFile()) return null;
        try {
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (Throwable t) {
            logger.warn("open " + f.getName() + " failed: " + t.getMessage());
            return null;
        }
    }
}
