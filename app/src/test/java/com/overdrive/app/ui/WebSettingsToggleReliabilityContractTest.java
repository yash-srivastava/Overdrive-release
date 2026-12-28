package com.overdrive.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.json.JSONObject;
import org.junit.Test;

/** Guards first-load locking, ordered writes, and failed-toggle reconciliation. */
public class WebSettingsToggleReliabilityContractTest {

    @Test
    public void immediateSavePagesLockUntilHydratedAndSerializeWrites() throws IOException {
        assertPageLock("recording.html", "recording.js?v=codecavailability5-cdrstorage2-configread1-oemshared1-dvrfps1-reverse1-fpsnote1-fpsunit1-recsize1-engine1-listadv1-parkhold1-byddash1-carpower1-simple1-clipmeta1");
        assertPageLock("road-sense.html", "road-sense.js?v=bsux3");
        assertPageLock("trips.html", "trips.js?v=routebatch1-calendar1-ratesave2-metrics1-cdrstorage1-i18nlabels1-rangei18n1-signagei18n1-numfmt1");
        assertPageLock("abrp.html", "abrp.js?v=toggle3");
        assertPageLock("surveillance.html", "surveillance.js?v=impactdeterrent1-cdrstorage1-typeonly1-oemshared1-bydcloudi18n1-survi18n1-slw1-fpsunit1-cloudlock1-assistdrive1-byd100fsentry1-custom3-flat1-recapply1-sentryname1-sentrycap1-criticaldwell1-carpower1-sentryacc1-screenfilter2-parkedslw2-parkedassist2-plainassist1-simplepage1-di5assist2-clipmeta1");
        assertPageLock("byd-cloud.html", "surveillance.js?v=impactdeterrent1-cdrstorage1-typeonly1-oemshared1-bydcloudi18n1-survi18n1-slw1-fpsunit1-cloudlock1-assistdrive1-byd100fsentry1-custom3-flat1-recapply1-sentryname1-sentrycap1-criticaldwell1-carpower1-sentryacc1-screenfilter2-parkedslw2-parkedassist2-plainassist1-simplepage1-di5assist2-clipmeta1");
        assertTrue(read("app/src/main/assets/web/local/live-view.html").contains(
                "surveillance.js?v=impactdeterrent1-cdrstorage1-typeonly1-oemshared1-bydcloudi18n1-survi18n1-slw1-fpsunit1-cloudlock1-assistdrive1-byd100fsentry1-custom3-flat1-recapply1-sentryname1-sentrycap1-criticaldwell1-carpower1-sentryacc1-screenfilter2-parkedslw2-parkedassist2-plainassist1-simplepage1-di5assist2-clipmeta1"));
        assertTrue(read("app/src/main/assets/web/local/notifications.html").contains(
                "surveillance.js?v=impactdeterrent1-cdrstorage1-typeonly1-oemshared1-bydcloudi18n1-survi18n1-slw1-fpsunit1-cloudlock1-assistdrive1-byd100fsentry1-custom3-flat1-recapply1-sentryname1-sentrycap1-criticaldwell1-carpower1-sentryacc1-screenfilter2-parkedslw2-parkedassist2-plainassist1-simplepage1-di5assist2-clipmeta1"));

        for (String page : new String[]{"recording.html", "surveillance.html", "byd-cloud.html",
                "live-view.html", "notifications.html"}) {
            String html = read("app/src/main/assets/web/local/" + page);
            int shared = html.indexOf("oem-dashcam-settings.js?v=3");
            int controller = html.indexOf(page.equals("recording.html") ? "recording.js?v=" : "surveillance.js?v=");
            assertTrue(page, shared >= 0 && controller > shared);
        }

        String hydration = read("app/src/main/assets/web/shared/settings-hydration.js");
        assertTrue(hydration.contains("event.stopImmediatePropagation();"));
        assertTrue(hydration.contains("root.removeAttribute('inert');"));

        String recording = read("app/src/main/assets/web/shared/recording.js");
        assertOrdered(recording);
        assertTrue(recording.contains("_enqueueWrite(() => this._saveSettingsNow())"));
        assertTrue(recording.contains("_postTelemetry(body)"));
        assertTrue(recording.contains("_layoutWritePending"));
        assertTrue(recording.contains("_layoutWriteVersion"));
        assertTrue(recording.contains("_audioWriteVersion"));
        assertTrue(recording.contains("_geocodingWriteVersion"));
        assertTrue(recording.contains("toggleGeocodingEmbedLocation()"));
        assertTrue(read("app/src/main/assets/web/local/recording.html").contains(
                "id=\"geocodingEmbedLocation\" onchange=\"RecSettings.toggleGeocodingEmbedLocation()\""));
        assertTrue(recording.contains("data.success !== true"));

        String roadSense = read("app/src/main/assets/web/shared/road-sense.js");
        assertOrdered(roadSense);
        assertTrue(roadSense.contains("_writesPending"));
        assertTrue(roadSense.contains("_writing = this._writesPending > 0;"));
        assertTrue(roadSense.contains("_saveSection(section, delta)"));
        assertTrue(roadSense.contains("this.updateUI(false);"));

        String abrp = read("app/src/main/assets/web/shared/abrp.js");
        assertOrdered(abrp);
        assertTrue(abrp.contains("_postConfig(data)"));
        assertTrue(abrp.contains("toggle.disabled = true;"));
        assertTrue(abrp.contains("result.success !== true"));

        String trips = read("app/src/main/assets/web/shared/trips.js");
        assertOrdered(trips);
        assertTrue(trips.contains("_postJson(url, body)"));
        assertTrue(trips.contains("data.success !== true"));

        String surveillance = read("app/src/main/assets/web/shared/surveillance.js");
        String surveillanceHtml = read("app/src/main/assets/web/local/surveillance.html");
        assertOrdered(surveillance);
        assertTrue(surveillance.contains("_writeJson(url, body)"));
        assertTrue(surveillance.contains("_enqueueWrite(() => this._applySettingsNow())"));
        assertTrue(surveillance.contains("_nextImmediateWrite(key)"));
        assertTrue(surveillance.contains("_mergeWriteQueue: Promise.resolve()"));
        assertTrue(surveillance.contains("_mergeWriteVersion"));
        assertTrue(surveillance.contains("mergeWriteVersion === this._mergeWriteVersion"));

        String bydCloud = read("app/src/main/assets/web/local/byd-cloud.html");
        assertTrue(bydCloud.contains(
                "id=\"bydCloudMergeToggle\" disabled onchange=\"BydCloud.toggleCloudDataMerge(this.checked)\""));

        String notifications = read("app/src/main/assets/web/local/notifications.html");
        assertTrue(notifications.contains(
                "id=\"v2TelegramSendStartPing\" disabled onchange=\"SurvSettings.updateTelegramStartPing()\""));
        assertTrue(notifications.contains(
                "id=\"v2TelegramNotices\" disabled onchange=\"SurvSettings.updateTelegramTiers()\""));
        assertTrue(surveillance.contains("_geocodingWriteVersion"));
        assertTrue(surveillance.contains("toggleGeocodingEmbedLocation()"));
        assertTrue(surveillanceHtml.contains(
                "id=\"survGeocodingEmbedLocation\" onchange=\"SurvSettings.toggleGeocodingEmbedLocation()\""));
        assertTrue(surveillance.contains("_layoutWriteVersion"));
        assertTrue(surveillance.contains("_telemetryWriteVersion"));
    }

    @Test
    public void factoryDashcamCleanupBelongsToStoragePage() throws IOException {
        String recordingHtml = read("app/src/main/assets/web/local/recording.html");
        String recording = read("app/src/main/assets/web/shared/recording.js");
        assertTrue(!recordingHtml.contains("id=\"cdrCleanupCard\""));
        assertTrue(!recording.contains("/api/storage/external"));
        assertTrue(!recording.contains("_cdrReady"));
        assertTrue(!recording.contains("loadCdrConfig"));
        assertTrue(!recordingHtml.contains("storage-budget.js"));
        assertTrue(!recordingHtml.contains("id=\"recStorageTypeBtns\""));
        assertTrue(!recording.contains("/api/settings/storage"));
        assertTrue(!recording.contains("recordingsLimitMb"));
        assertTrue(!recording.contains("activeTab === 'storage'"));
        assertTrue(recordingHtml.contains("id=\"recToday\""));
        assertTrue(recording.contains("fetch('/api/recordings/stats')"));
        assertTrue(recording.contains("['normal', 'proximity', 'replay']"));
        assertTrue(recording.contains("if (data.indexUnavailable)"));

        String surveillance = read("app/src/main/assets/web/shared/surveillance.js");
        assertTrue(!surveillance.contains("/api/storage/external"));
        assertTrue(!surveillance.contains("_cdrReady"));
        assertTrue(!surveillance.contains("loadCdrConfig"));
        assertTrue(!surveillance.contains("updateCdrCleanupVisibility"));
        assertTrue(!surveillance.contains("surveillanceLimitMb"));
        assertTrue(!surveillance.contains("survBudgetBanner"));
        assertTrue(!surveillance.contains("survStorageTypeBtns"));
        assertTrue(!surveillance.contains("survStorageFill"));
        assertTrue(surveillance.contains("async loadStorageType()"));
        assertTrue(surveillance.contains("surveillanceStorageType: 'INTERNAL'"));
        assertTrue(surveillance.contains("self.config.surveillanceStorageType = prevStorageType;"));
        assertTrue(surveillance.contains("async loadTodayCount()"));
        assertTrue(surveillance.contains("data.sentryTodayCount"));
        assertTrue(surveillance.contains("if (data.indexUnavailable)"));
        String surveillanceHtml = read("app/src/main/assets/web/local/surveillance.html");
        assertTrue(!surveillanceHtml.contains("storage-budget.js"));
        assertTrue(surveillanceHtml.contains("id=\"eventsToday\""));
        for (String page : new String[]{"surveillance.html", "byd-cloud.html",
                "live-view.html", "notifications.html"}) {
            String html = read("app/src/main/assets/web/local/" + page);
            assertTrue(!html.contains("id=\"cdrCleanupCard\""));
            assertTrue(!html.contains("SurvSettings.toggleCdrCleanup"));
            assertTrue(!html.contains("SurvSettings.triggerCdrCleanup"));
        }

        String tripsHtml = read("app/src/main/assets/web/local/trips.html");
        String trips = read("app/src/main/assets/web/shared/trips.js");
        assertTrue(tripsHtml.contains("href=\"storage.html\" data-tab=\"storage\""));
        assertTrue(!tripsHtml.contains("id=\"tripCdr"));
        assertTrue(!tripsHtml.contains("id=\"tripRecover"));
        assertTrue(!trips.contains("/api/storage/external"));
        assertTrue(!trips.contains("/api/trips/recover"));
        assertTrue(!trips.contains("loadCdrInfo"));
        assertTrue(!trips.contains("_cdrReady"));
        assertTrue(!trips.contains("recoverTrips()"));

        String storageHtml = read("app/src/main/assets/web/local/storage.html");
        String storage = read("app/src/main/assets/web/shared/storage.js");
        assertTrue(storageHtml.contains("id=\"cdrCleanupCard\""));
        assertTrue(storageHtml.contains("id=\"cdrCleanupEnabled\" disabled onchange=\"StoragePage.toggleCdrCleanup()\""));
        assertTrue(storageHtml.contains("id=\"cdrReservedSlider\" disabled"));
        assertTrue(storageHtml.contains("id=\"cdrProtectedSlider\" disabled"));
        assertTrue(storageHtml.contains("id=\"cdrMinKeepSlider\" disabled min=\"0\" max=\"100\""));
        assertTrue(storageHtml.contains("id=\"cdrCleanupNow\" disabled"));
        assertTrue(storageHtml.contains("onclick=\"StoragePage.triggerCdrCleanup()\""));
        assertOrdered(storage);
        assertTrue(storage.contains("_cdrWritesPending"));
        assertTrue(storage.contains("_cdrDirty"));
        assertTrue(storage.contains("writeVersion !== this._cdrWriteVersion"));
        assertTrue(storage.contains("writeVersion === this._cdrWriteVersion"));
        assertTrue(storage.contains("_cdrReady"));
        assertTrue(storage.contains("_cdrCleanupPending"));
        assertTrue(storage.contains("Object.keys(this._cdrDirty).length > 0"));
        assertTrue(storage.contains("if (!saved) this._cdrReady = false;"));
        assertTrue(storage.contains("if (data.cleanupEnabled != null)"));
        assertTrue(storage.contains("!this._hydrated || !this._cdrReady"));
        assertTrue(storage.contains("!this._cdrReady || !this.cdrConfig.enabled"));
        assertTrue(storage.contains("typeof data.protectedHours === 'number'"));
        assertTrue(storage.contains("typeof data.minFilesKeep === 'number'"));
        assertTrue(!storage.contains("data.protectedHours || 24"));
        assertTrue(!storage.contains("data.minFilesKeep || 10"));
        assertTrue(storage.contains("data.success !== true"));
        assertTrue(storage.contains("if (!await this._confirmCdrCleanup()) return;"));
        assertTrue(storage.contains("if (this._hydrated) return this.loadCdrConfig();"));
        assertTrue(storage.contains("data.filesDeleted"));
        assertTrue(!storage.contains("data.deletedCount"));
        assertTrue(storage.contains("info.cdrFileCount == null ? '--' : info.cdrFileCount"));
        assertTrue(storage.contains("info.totalDeleted == null ? '--' : info.totalDeleted"));
        assertTrue(storageHtml.contains("onclick=\"StoragePage.recoverTrips()\""));
        assertTrue(storage.contains("fetch('/api/trips/recover', { method: 'POST' })"));
        assertTrue(storage.contains("fetch('/api/trips/recover/status')"));
    }

    @Test
    public void slowCdrStatusDoesNotHoldStorageHydration() throws IOException {
        String storage = read("app/src/main/assets/web/shared/storage.js");
        int start = storage.indexOf("async init() {");
        int end = storage.indexOf("_startPolling() {", start);
        assertTrue(start >= 0 && end > start);
        String init = storage.substring(start, end);
        int hydrated = init.indexOf("this._hydrated = true;");
        int cdrLoad = init.indexOf("if (this._cdrVisible()) this.loadCdrConfig();");
        assertTrue(hydrated >= 0 && cdrLoad > hydrated);
        assertTrue(!init.contains("await this.loadCdrConfig("));
    }

    @Test
    public void safeLocationsStayDisabledUntilLoadedAndBlockDuplicateWrites() throws IOException {
        String html = read("app/src/main/assets/web/local/surveillance.html");
        String script = read("app/src/main/assets/web/shared/safe-locations.js");

        assertTrue(html.contains(
                "id=\"safeLocEnabled\" disabled onchange=\"SafeLocations.toggleFeature()\""));
        assertTrue(html.contains("safe-locations.js?v=10"));
        assertOrdered(script);
        assertTrue(script.contains("this.ready = await this.loadData();"));
        assertTrue(script.contains("if (!this.ready) {"));
        assertTrue(script.contains("toggle.disabled = !this.ready || this.togglePending;"));
        assertTrue(script.contains("zoneTogglePending"));
    }

    @Test
    public void parkedBluetoothAudioWarningIsVisibleOnBothSharedSettingPages() throws Exception {
        String key = "parked_bluetooth_audio_warning";
        String warning = "When enabled, Bluetooth calls and media may stay connected, and wireless "
                + "phone projection may remain active while parked. Phone proximity requires a live "
                + "Bluetooth connection; audio and projection are not suspended separately.";
        JSONObject en = new JSONObject(read("app/src/main/assets/web/i18n/en.json"));
        assertEquals(warning, en.getJSONObject("remote_access").getString(key));
        String markup = "data-i18n=\"remote_access." + key + "\">" + warning;
        String proximity = read("app/src/main/assets/web/local/remote-access.html");
        int rule = proximity.indexOf("<label class=\"ra-rule ra-radio-rule\">");
        int toggle = proximity.indexOf("id=\"raKeepBluetoothOn\"", rule);
        assertTrue(rule >= 0 && toggle > rule);
        assertTrue(proximity.substring(rule, toggle).contains(markup));
        String surveillance = read("app/src/main/assets/web/local/surveillance.html");
        int setting = surveillance.indexOf("data-i18n=\"surveillance.bluetooth_keepalive\"");
        int sharedToggle = surveillance.indexOf("id=\"survBluetoothKeepAlive\"", setting);
        assertTrue(setting >= 0 && sharedToggle > setting);
        assertTrue(surveillance.substring(setting, sharedToggle).contains(markup));
    }

    private static void assertPageLock(String page, String scriptVersion) throws IOException {
        String html = read("app/src/main/assets/web/local/" + page);
        assertTrue(page, html.contains(
                "<main class=\"main-content\" aria-busy=\"true\" inert style=\"pointer-events:none\">"));
        assertTrue(page, html.contains("settings-hydration.js?v=1"));
        assertTrue(page, html.contains(scriptVersion));
    }

    private static void assertOrdered(String script) {
        assertTrue(script.contains("_writeQueue: Promise.resolve()"));
        assertTrue(script.contains("_enqueueWrite(task)"));
        assertTrue(script.contains("this._writeQueue.then(run, run)"));
    }

    private static String read(String relativePath) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir"))
                .toAbsolutePath().normalize();
        while (current != null) {
            Path direct = current.resolve(relativePath);
            if (Files.isRegularFile(direct)) {
                return new String(Files.readAllBytes(direct), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate " + relativePath);
    }
}
