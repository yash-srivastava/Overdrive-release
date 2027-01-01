package com.overdrive.app.server;

import static com.overdrive.app.server.ServiceVisitTestSupport.read;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Static contracts of Service Mode's selectable pauses and Hide OverDrive card. */
public class ServiceModePageAssetTest {
    private static final String HTML = "app/src/main/assets/web/local/service-mode.html";
    private static final String JS = "app/src/main/assets/web/shared/service-mode.js";

    @Test
    public void scriptVersionIsBumped() throws Exception {
        String html = read(HTML);
        assertTrue(html.contains("../shared/service-mode.js?v=13\""));
        for (int old = 5; old <= 12; old++) assertFalse(html.contains("service-mode.js?v=" + old + "\""));
    }

    @Test
    public void rearViewInReverseCanBePausedDuringServiceMode() throws Exception {
        String html = read(HTML);
        assertTrue(html.contains("id=\"smPauseRearView\""));
        assertTrue(html.contains("data-i18n=\"service_mode.rear_view\""));
        String js = read(JS);
        assertTrue(js.contains("rear_view: 'smPauseRearView'"));
        assertTrue(js.contains("rear_view: this.t('feature_rear_view', 'Rear view in reverse')"));

        JSONObject serviceMode = new JSONObject(read("app/src/main/assets/web/i18n/en.json"))
                .getJSONObject("service_mode");
        assertEquals("Rear view in reverse", serviceMode.getString("rear_view"));
        assertTrue(serviceMode.getString("rear_view_desc").contains("without changing its settings"));

        String manager = read("app/src/main/java/com/overdrive/app/server/ServiceModeManager.java");
        assertTrue(manager.contains("\"rear_view\""));
        assertTrue(manager.contains("platform.featurePauseChanged(\"rear_view\")"));
        String platform = read("app/src/main/java/com/overdrive/app/server/ServiceModePlatform.java");
        assertTrue(platform.contains("\"rear_view\".equals(feature)"));
        String view = read("app/src/main/java/com/overdrive/app/camera/rearview/ReverseRearView.java");
        assertTrue(view.contains("ServiceModeFeatureGate.isPaused(\"rear_view\")"));
        assertTrue(view.contains("featureEnabled = config.enabled && !paused;"));
    }

    @Test
    public void stillVisibleListNamesTheNotificationShade() throws Exception {
        String html = read(HTML);
        String list = html.substring(html.indexOf("id=\"smStillVisible\""), html.indexOf("</ul>", html.indexOf("id=\"smStillVisible\"")));
        assertTrue(list, list.contains("data-i18n=\"service_mode.hide_still_notifications\""));
        JSONObject serviceMode = new JSONObject(read("app/src/main/assets/web/i18n/en.json")).getJSONObject("service_mode");
        String line = serviceMode.getString("hide_still_notifications");
        assertTrue(line, line.contains("notifications") && line.contains("pull-down shade"));
    }

    @Test
    public void comboAsksForAnOwnerPinWhenThereIsNone() throws Exception {
        String html = read(HTML);
        int combo = html.indexOf("id=\"smExitCombo\"");
        int note = html.indexOf("id=\"smComboPinNote\"");
        assertTrue("next to the combo", combo > 0 && note > combo && note < html.indexOf("id=\"smComboEdit\""));
        assertTrue(html.contains("data-i18n=\"service_mode.hide_combo_no_pin\""));
        assertEquals("Set an owner PIN so the combo can't end the visit by accident.", new JSONObject(
                read("app/src/main/assets/web/i18n/en.json")).getJSONObject("service_mode").getString("hide_combo_no_pin"));
        String js = read(JS);
        // From the preset's answer: shown only when the car says no PIN is set.
        assertTrue(js.contains("this.ownerPin = typeof data.ownerPin === 'boolean' ? data.ownerPin : null;"));
        assertTrue(js.contains("this.byId('smComboPinNote').hidden = this.ownerPin !== false;"));
    }

    @Test
    public void statusShowsTheClusterDuringAHiddenVisit() throws Exception {
        String js = read(JS);
        String label = js.substring(js.indexOf("clusterLabel(cluster) {"), js.indexOf("renderHiddenRows(details, status) {"));
        assertTrue(label.contains("cluster === 'stock'"));
        assertTrue(label.contains("cluster === 'overdrive'"));
        for (String key : new String[] {"hide_cluster_stock", "hide_cluster_overdrive", "hide_home_unknown"}) {
            assertTrue(key, label.contains("this.t('" + key + "'"));
        }
        String rows = js.substring(js.indexOf("renderHiddenRows(details, status) {"), js.indexOf("renderStatus(status) {"));
        int back = rows.indexOf("if (back) return;");
        int cluster = rows.indexOf("this.t('hide_status_cluster', 'Cluster'), this.clusterLabel(status.cluster)");
        assertTrue("only while the visit holds: as it ends the cluster is OverDrive's again", back > 0 && cluster > back);
    }

    @Test
    public void adbHintCoversHiddenVisitsWithoutTheDownloadsCopy() throws Exception {
        String js = read(JS);
        String render = js.substring(js.indexOf("renderStatus(status) {"), js.indexOf("async loadStatus() {"));
        assertTrue(render.contains("hint.hidden = !(status.enabled && (packages.length || hidden));"));
        assertTrue(render.contains("this.t('manual_recovery_hidden',"));
        JSONObject serviceMode = new JSONObject(read("app/src/main/assets/web/i18n/en.json")).getJSONObject("service_mode");
        String hiddenHint = serviceMode.getString("manual_recovery_hidden");
        assertTrue(hiddenHint, hiddenHint.contains("{command}"));
        assertFalse("a hidden visit writes no Downloads copy", hiddenHint.contains("Downloads"));
    }

    @Test
    public void hideCardHasItsToggleKeepSwitchesComboAndStillVisibleList() throws Exception {
        String html = read(HTML);
        for (String id : new String[] {"smHideOverDrive", "smKeepDashcam", "smKeepCabinAudio", "smKeepAlerts",
                "smExitCombo", "smComboEdit", "smComboKey", "smComboAdd", "smComboSave", "smStillVisible"}) {
            assertTrue(id, html.contains("id=\"" + id + "\""));
        }
        assertTrue(html.contains("<input type=\"checkbox\" id=\"smHideOverDrive\">"));
        for (String id : new String[] {"smKeepDashcam", "smKeepCabinAudio", "smKeepAlerts"}) {
            assertTrue(id, html.contains("<input type=\"checkbox\" id=\"" + id + "\">"));
        }
        // The card comes first, above the end date.
        assertTrue(html.indexOf("id=\"smHideCard\"") < html.indexOf("id=\"smEndDate\""));
    }

    @Test
    public void everyPageKeyIsInTheEnglishCatalog() throws Exception {
        JSONObject english = new JSONObject(read("app/src/main/assets/web/i18n/en.json"));
        JSONObject serviceMode = english.getJSONObject("service_mode");

        Matcher html = Pattern.compile("data-i18n=\"service_mode\\.([a-z0-9_]+)\"").matcher(read(HTML));
        int fromHtml = 0;
        while (html.find()) {
            assertTrue("missing service_mode." + html.group(1), serviceMode.has(html.group(1)));
            fromHtml++;
        }
        assertTrue(fromHtml > 40);

        Matcher js = Pattern.compile("this\\.t\\('([a-z0-9_]+)'").matcher(read(JS));
        int hideKeys = 0;
        while (js.find()) {
            assertTrue("missing service_mode." + js.group(1), serviceMode.has(js.group(1)));
            if (js.group(1).startsWith("hide_")) hideKeys++;
        }
        assertTrue(hideKeys > 10);
        // Key names come from Key Mapping's own labels.
        JSONObject keymap = english.getJSONObject("keymap");
        for (String key : new String[] {"btn_next", "btn_prev", "btn_mode", "btn_voice"}) {
            assertTrue(key, keymap.has(key));
            assertTrue(key, read(JS).contains("'keymap." + key + "'"));
        }
    }

    @Test
    public void overDriveStaysOnlyWithoutHideOverDrive() throws Exception {
        JSONObject serviceMode = new JSONObject(read("app/src/main/assets/web/i18n/en.json"))
                .getJSONObject("service_mode");
        String hero = serviceMode.getString("hero_desc");
        assertFalse(hero, hero.contains("OverDrive remains available"));
        assertTrue(hero, hero.contains("Hide OverDrive"));
        String js = read(JS);
        assertFalse(js.contains("OverDrive remains available"));
        String server = new JSONObject(read("app/src/main/assets/server-i18n/en.json"))
                .getJSONObject("service_mode").getString("overdrive_dedicated_option");
        assertTrue(server, server.contains("Hide OverDrive"));
    }

    @Test
    public void featuresAreForcedOnWhileHidden() throws Exception {
        String js = read(JS);
        assertTrue("a kept dashcam isn't shown as paused",
                js.contains("box.checked = feature !== 'dashcam' || !this.byId('smKeepDashcam').checked;"));
        assertTrue(js.contains("box.disabled = true;"));
        // The owner's own picks are what a start sends and what come back.
        assertTrue(js.contains("this.ownFeatures"));
        assertTrue(js.contains("hidden: hidden"));
        assertTrue(js.contains("keep: this.keepChoice()"));
    }

    @Test
    public void pageUsesThePresetTheKeymapKeysAndThePhoneEnd() throws Exception {
        String js = read(JS);
        assertTrue(js.contains("'/api/service-mode/preset'"));
        assertTrue(js.contains("'/api/keymap/config'"));
        assertTrue(js.contains("exitKeys"));
        assertTrue(js.contains("[87, 87, 87, 88, 88, 88]"));
        // Status: hidden, the verified icon, HOME and the last problem.
        assertTrue(js.contains("status.hidden"));
        assertTrue(js.contains("status.entryHidden"));
        assertTrue(js.contains("status.home"));
        assertTrue(js.contains("status.lastError"));
    }

    @Test
    public void homeRowFollowsTheLauncherBundlesWord() throws Exception {
        String js = read(JS);
        String label = js.substring(js.indexOf("homeLabel(home, back) {"), js.indexOf("keptLabel(keep) {"));
        // Every state LauncherBundle.VisitHome names, then who has HOME for the rest.
        for (String state : new String[] {"'kept'", "'handing'", "'restoring'", "'deferred'"}) {
            assertTrue(state, label.contains("state === " + state));
        }
        assertTrue(label.contains("home.stockHome === true"));
        assertTrue(label.contains("home.stockHome === false"));
        for (String key : new String[] {"hide_home_kept", "hide_home_overdrive", "hide_home_restoring",
                "hide_home_deferred", "hide_home_byd", "hide_home_overdrive_back", "hide_home_unknown"}) {
            assertTrue(key, label.contains("this.t('" + key + "'"));
        }
        assertFalse("no package names guessed any more", label.contains("com.byd.launcher"));
        assertTrue(js.contains("this.homeLabel(status.home, back)"));
    }

    @Test
    public void presetAppsAreSelectedOnlyFromTheLoadedList() throws Exception {
        String js = read(JS);
        String preset = js.substring(js.indexOf("async loadPreset()"), js.indexOf("savePresetSoon() {"));
        assertFalse("the preset never selects apps by itself", preset.contains("selectedPackages"));
        assertTrue(preset.contains("this.presetPackages = (preset.hiddenPackages || []).slice();"));
        String apps = js.substring(js.indexOf("async loadApps()"), js.indexOf("renderApps() {"));
        int loaded = apps.indexOf("const listed = new Set(");
        int merged = apps.indexOf("if (listed.has(pkg)) this.selectedPackages.add(pkg);");
        assertTrue("merged on the success path, against the loaded list", loaded > 0 && merged > loaded
                && merged < apps.indexOf("} catch (error) {"));
        // The page is executed by node in CI: app/src/test/js/service_mode_preset_apps_harness.js.
        String ci = read(".github/workflows/ci.yml");
        assertTrue(ci.contains("run: node app/src/test/js/service_mode_preset_apps_harness.js"));
        assertTrue(ci.contains("run: node app/src/test/js/service_mode_simple_harness.js"));
    }

    @Test
    public void comboEditorOpensClearOfTheStartBar() throws Exception {
        String js = read(JS);
        String edit = js.substring(js.indexOf("editCombo(open) {"), js.indexOf("changeDraft(change) {"));
        assertTrue(edit.contains("if (open) this.revealAboveStartBar(this.byId('smComboSave'));"));
        // By hand, not scrollIntoView: Chrome 74 ignores scroll margins there.
        String reveal = edit.substring(edit.indexOf("revealAboveStartBar(element) {"));
        assertFalse(reveal.contains("scrollIntoView"));
        assertTrue(reveal.contains("scroller.scrollTop += overlap;"));
        assertTrue(reveal.contains("window.scrollBy(0, overlap);"));
    }

    @Test
    public void scriptStaysWithinTheCarWebView() throws Exception {
        // Chrome 74: no optional chaining, no nullish coalescing, no replaceAll, no class fields.
        String js = read(JS).replaceAll("'(?:[^'\\\\\\n]|\\\\.)*'", "''");
        assertFalse(js.contains("?."));
        assertFalse(js.contains("??"));
        assertFalse(js.contains(".replaceAll("));
        assertFalse(js.contains("#private"));
        // And no flex gap in the page's own styles (Chrome 84).
        String style = read(HTML);
        style = style.substring(style.indexOf("<style>"), style.indexOf("</style>"))
                .replaceAll("(?s)/\\*.*?\\*/", "");
        assertFalse(style, Pattern.compile("(^|[\\s;{])gap\\s*:").matcher(style).find());
        assertEquals(-1, style.indexOf("row-gap"));
        assertEquals(-1, style.indexOf("column-gap"));
    }
}
