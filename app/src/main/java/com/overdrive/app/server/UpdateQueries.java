package com.overdrive.app.server;

import android.content.Context;

import com.overdrive.app.updater.AppUpdater;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Shared read-only update queries; HTTP and IPC add their own response fields. */
final class UpdateQueries {
    private static final long TIMEOUT_SECONDS = 12;

    private UpdateQueries() {}

    static JSONObject check(Context context) throws InterruptedException {
        PendingResult pending = new PendingResult();
        AppUpdater updater = new AppUpdater(context);
        try {
            updater.checkForUpdate(new AppUpdater.UpdateCallback() {
                @Override public void onUpdateAvailable(String current, String remote, String notes) {
                    JSONObject result = new JSONObject();
                    try {
                        result.put("available", true);
                        result.put("currentVersion", current);
                        result.put("remoteVersion", remote);
                        result.put("releaseNotes", notes != null ? notes : "");
                    } catch (Exception ignored) {}
                    pending.complete(result);
                }

                @Override public void onNoUpdate(String current) {
                    JSONObject result = new JSONObject();
                    try {
                        result.put("available", false);
                        result.put("currentVersion", current);
                        result.put("remoteVersion", current);
                    } catch (Exception ignored) {}
                    pending.complete(result);
                }

                @Override public void onError(String error) {
                    pending.complete(errorResult(error, true));
                }
            });
            return pending.await();
        } finally {
            updater.close();
        }
    }

    static JSONObject listVersions(Context context) throws InterruptedException {
        PendingResult pending = new PendingResult();
        AppUpdater updater = new AppUpdater(context);
        try {
            updater.listVersions(new AppUpdater.VersionListCallback() {
                @Override public void onResult(List<AppUpdater.VersionEntry> versions, String current) {
                    JSONObject result = new JSONObject();
                    try {
                        result.put("currentVersion", current);
                        JSONArray entries = new JSONArray();
                        for (AppUpdater.VersionEntry version : versions) entries.put(version.toJson());
                        result.put("versions", entries);
                    } catch (Exception ignored) {}
                    pending.complete(result);
                }

                @Override public void onError(String error) {
                    pending.complete(errorResult(error, false));
                }
            });
            return pending.await();
        } finally {
            updater.close();
        }
    }

    private static JSONObject errorResult(String error, boolean check) {
        JSONObject result = new JSONObject();
        try {
            if (check) result.put("available", false);
            result.put("error", error != null ? AppUpdater.userFacingCheckError(error) : "unknown");
            result.put("currentVersion", AppUpdater.getDisplayVersionFromFile());
        } catch (Exception ignored) {}
        return result;
    }

    private static final class PendingResult {
        private final CountDownLatch done = new CountDownLatch(1);
        private JSONObject result;

        void complete(JSONObject value) {
            result = value;
            done.countDown();
        }

        JSONObject await() throws InterruptedException {
            // Leave headroom below the public tunnel's idle timeout.
            return done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS) ? result : null;
        }
    }
}
