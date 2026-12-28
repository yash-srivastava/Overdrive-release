package com.overdrive.app.genai;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

public class GenAiAssetContractTest {

    @Test
    public void assistantIsTextFirstAndSessionOnly() throws Exception {
        String html = readProjectFile(
                "src/main/assets/web/local/assistant.html");
        String javascript = readProjectFile(
                "src/main/assets/web/shared/genai.js");
        String handler = readProjectFile(
                "src/main/java/com/overdrive/app/server/GenAiApiHandler.java");
        String chatSocket = readProjectFile(
                "src/main/java/com/overdrive/app/server/GenAiChatWebSocket.java");
        String voiceSocket = readProjectFile(
                "src/main/java/com/overdrive/app/server/GenAiVoiceWebSocket.java");
        String runtime = readProjectFile(
                "src/main/java/com/overdrive/app/genai/GenAiRuntime.java");

        assertTrue(html.contains("id=\"genAiInput\""));
        assertTrue(html.contains("id=\"genAiVoiceBtn\""));
        assertTrue(html.contains("genAiVoiceBtn\" type=\"button\" disabled"));
        assertTrue(javascript.contains("messages: []"));
        assertFalse(javascript.contains("localStorage"));
        assertFalse(javascript.contains("speechSynthesis"));
        assertFalse(javascript.contains("SpeechRecognition"));
        assertTrue(javascript.contains("/api/genai/automation/draft"));
        assertTrue(javascript.contains("/api/genai/automation/commit"));
        assertTrue(javascript.contains("draft.saved"));
        assertTrue(javascript.contains("t('genai.draft_saved_manual')"));
        assertTrue(javascript.contains("t('genai.saved_manual_only')"));
        assertTrue(handler.contains(
                "saveManualAutomation("));
        assertTrue(handler.contains(
                "UUID.nameUUIDFromBytes("));
        assertTrue(handler.contains(".put(\"saved\", true)"));
        assertTrue(javascript.contains("'/ws/genai'"));
        assertTrue(javascript.contains("'/ws/genai/chat'"));
        assertTrue(javascript.contains("type: 'cancel'"));
        assertTrue(javascript.contains("scheduleStreamRender"));
        assertTrue(javascript.contains("navigator.mediaDevices"));
        assertTrue(javascript.contains("AudioWorkletNode"));
        assertTrue(javascript.contains("createScriptProcessor"));
        assertTrue(javascript.contains("usageLabel"));
        assertFalse(javascript.contains("input_audio_transcription"));
        assertTrue(html.contains("data-mode=\"trip_comparison\""));
        assertTrue(html.contains(
                "data-mode=\"automation_diagnostics\""));
        assertTrue(javascript.contains(
                "automation_diagnostics: 'genai.source_automation_diagnostics'"));
        assertTrue(html.contains("data-mode=\"vehicle_action\""));
        assertTrue(html.contains("data-mode=\"vehicle_history\""));
        assertTrue(html.contains("id=\"genAiRoutineSuggestions\""));
        assertTrue(html.contains("id=\"genAiIncidentPacks\""));
        assertTrue(html.contains(
                "id=\"genAiRoutineLearningEnabled\""));
        assertTrue(javascript.contains(
                "'/api/genai/action/execute'"));
        assertTrue(javascript.contains(
                "'/api/genai/history/query'"));
        assertTrue(javascript.contains(
                "'/api/genai/routines/decision'"));
        assertTrue(javascript.contains(
                "'/api/genai/incidents?limit=5'"));
        assertTrue(javascript.contains("t('genai.confirm_run')"));
        assertTrue(javascript.contains("action_proposal"));
        assertTrue(javascript.contains(
                "this.selectedMode = response.needsInput"));
        assertTrue(javascript.contains("context_request"));
        assertTrue(javascript.contains("confirm_context"));
        assertTrue(javascript.contains("t('genai.share_once')"));
        assertTrue(javascript.contains("t('genai.voice_request', {query: request.query})"));
        assertTrue(html.contains("class=\"assistant-page\""));
        assertTrue(html.contains("class=\"ai-composer-dock\""));
        assertTrue(javascript.contains(
                "this.renderRichText(bubble, content)"));
        assertTrue(javascript.contains(
                "document.createTextNode("));
        assertFalse(javascript.contains("bubble.innerHTML"));
        assertTrue(javascript.contains(
                "t('genai.community_found', { count: resultCount })"));
        assertTrue(html.contains(
                "<select class=\"md-input\" id=\"genAiModelPreset\""));
        assertTrue(html.contains(
                "<select class=\"md-input\" id=\"genAiRealtimeModelPreset\""));
        assertFalse(html.contains("<datalist"));
        assertFalse(html.contains("list=\"genAi"));
        assertTrue(javascript.contains("fillModelSelect"));
        assertTrue(javascript.contains("applyModelPreset"));
        assertTrue(javascript.contains("responseLanguage: function"));
        assertTrue(javascript.contains(
                "language: this.responseLanguage()"));
        assertTrue(javascript.contains(
                "language: self.responseLanguage()"));
        assertTrue(handler.contains(
                "GenAiContext.withResponseLanguage("));
        assertTrue(handler.contains(
                "GenAiVehicleHistory.execute("));
        assertTrue(handler.contains(
                "GenAiRoutineLearner.decision("));
        assertTrue(handler.contains(
                "GenAiIncidentPacks.create("));
        assertTrue(chatSocket.contains(
                "GenAiContext.withResponseLanguage("));
        assertTrue(voiceSocket.contains(
                "GenAiContext.withResponseLanguage("));
        assertTrue(html.contains("@media (max-width: 900px)"));
        assertTrue(html.contains(".ai-insight-card {"));
        assertTrue(html.contains("margin: 0 !important;"));
        assertTrue(html.contains(
                "class=\"card ai-insight-card\""));
        assertTrue(html.contains("core.js?v=34"));
        assertTrue(html.contains("placeholder=\"Ask OverDrive…\""));
        assertTrue(html.contains(
                "min-height: 180px; max-height: 720px"));
        assertFalse(html.contains(
                "bottom: calc(90px + var(--safe-bottom, 0px))"));
        assertTrue(runtime.contains(
                "OverDrive is the app name, not the user's name"));
        assertTrue(html.matches("(?s).*<script src=\"\\.\\./shared/genai\\.js"
                + "(?:\\?[^\"<>]*)?\"\\s*>\\s*</script>.*"));
        assertTrue(javascript.contains("BYD.utils.confirmDialog"));
    }

    @Test
    public void cloudVoiceSettingsAreWiredToTheCompatibleProvider() throws Exception {
        String html = readProjectFile(
                "src/main/assets/web/local/assistant.html");
        String javascript = readProjectFile(
                "src/main/assets/web/shared/genai.js");

        // The voice group is hidden by default and shown only for
        // openai_compatible.
        assertTrue(html.contains("id=\"genAiVoiceSection\" hidden"));
        assertTrue(javascript.contains(
                "voiceSection.hidden = provider !== 'openai_compatible'"));
        // The key inputs are password fields, and the keys are sent only
        // when typed.
        assertTrue(html.contains("id=\"genAiSttApiKey\" type=\"password\""));
        assertTrue(html.contains("id=\"genAiTtsApiKey\" type=\"password\""));
        assertTrue(javascript.contains("payload.sttApiKey = sttKey"));
        assertTrue(javascript.contains("payload.ttsApiKey = ttsKey"));
        // The keys are never shown; the hint says whether one is stored.
        assertTrue(javascript.contains("genai.key_protected"));
        assertTrue(javascript.contains("genai.key_encrypted"));
    }

    @Test
    public void speakingStyleAndTemperatureAreWiredToTheVoiceForm() throws Exception {
        String html = readProjectFile(
                "src/main/assets/web/local/assistant.html");
        String javascript = readProjectFile(
                "src/main/assets/web/shared/genai.js");

        // The speaking style is a 500-character textarea.
        assertTrue(html.contains("id=\"genAiTtsInstructions\""));
        assertTrue(html.contains(
                "<textarea class=\"md-input md-textarea\" id=\"genAiTtsInstructions\""
                        + " rows=\"3\" maxlength=\"500\""));
        assertTrue(html.contains("data-i18n=\"genai.voice_style\""));
        assertTrue(html.contains("data-i18n=\"genai.voice_style_hint\""));
        // The temperature is a 0..2 number input.
        assertTrue(html.contains("id=\"genAiChatTemperature\""));
        assertTrue(html.contains(
                "<input class=\"md-input\" id=\"genAiChatTemperature\" type=\"number\""
                        + " min=\"0\" max=\"2\" step=\"0.1\""));
        assertTrue(html.contains("data-i18n=\"genai.chat_temperature\""));
        assertTrue(html.contains("data-i18n=\"genai.chat_temperature_hint\""));
        // Both are loaded and sent only with the visible voice section.
        assertTrue(javascript.contains(
                "this.setValue('genAiTtsInstructions', s.ttsInstructions || '')"));
        assertTrue(javascript.contains("this.setValue('genAiChatTemperature',"));
        assertTrue(javascript.contains(
                "payload.ttsInstructions = this.value('genAiTtsInstructions')"));
        assertTrue(javascript.contains(
                "payload.chatTemperature = this.value('genAiChatTemperature').trim()"));
    }

    @Test
    public void theClearButtonRemovesTheSpeechKeysToo() throws Exception {
        // DELETE /api/genai/config disables GenAI and clears the main key; it
        // must clear the speech keys as well, or they would be left behind.
        String handler = readProjectFile(
                "src/main/java/com/overdrive/app/server/GenAiApiHandler.java");
        assertTrue(handler.contains(".put(\"clearApiKey\", true)"));
        assertTrue(handler.contains(".put(\"clearSttApiKey\", true)"));
        assertTrue(handler.contains(".put(\"clearTtsApiKey\", true)"));
        assertTrue(handler.contains(".put(\"clearSearchApiKey\", true)"));
    }

    @Test
    public void webSearchIsWiredToTheVoiceForm() throws Exception {
        String html = readProjectFile(
                "src/main/assets/web/local/assistant.html");
        String javascript = readProjectFile(
                "src/main/assets/web/shared/genai.js");

        // The provider select offers off, OpenAI and Gemini; the key is a
        // password field that is sent only when typed and with a provider.
        assertTrue(html.contains("id=\"genAiSearchProvider\""));
        assertTrue(html.contains("data-i18n=\"genai.voice_search_off\""));
        assertTrue(html.contains("data-i18n=\"genai.voice_search\""));
        assertTrue(html.contains("data-i18n=\"genai.voice_search_hint\""));
        assertTrue(html.contains("data-i18n=\"genai.voice_search_key\""));
        assertTrue(html.contains("id=\"genAiSearchApiKey\" type=\"password\""));
        assertTrue(html.contains("id=\"genAiSearchKeyField\" hidden"));
        assertTrue(html.contains("id=\"genAiSearchKeyHint\""));
        assertTrue(javascript.contains(
                "this.setValue('genAiSearchProvider', s.searchProvider || '')"));
        assertTrue(javascript.contains(
                "this.applyVoiceKey('genAiSearchApiKey', 'genAiSearchKeyHint',"));
        assertTrue(javascript.contains(
                "payload.searchProvider = this.value('genAiSearchProvider')"));
        assertTrue(javascript.contains("payload.searchApiKey = searchKey"));
    }

    @Test
    public void searxngIsAThirdSearchProviderWithAnAddress() throws Exception {
        String html = readProjectFile(
                "src/main/assets/web/local/assistant.html");
        String javascript = readProjectFile(
                "src/main/assets/web/shared/genai.js");
        String english = readProjectFile("src/main/assets/web/i18n/en.json");

        // The select offers SearXNG, and the address field stands where its key would be.
        assertTrue(html.contains("<option value=\"searxng\">SearXNG</option>"));
        assertTrue(html.contains("id=\"genAiSearchUrlField\" hidden"));
        assertTrue(html.contains("id=\"genAiSearchBaseUrl\" type=\"url\" maxlength=\"2048\""));
        assertTrue(html.contains("data-i18n=\"genai.voice_search_url\""));
        assertTrue(html.contains("data-i18n=\"genai.voice_search_url_hint\""));
        assertTrue(html.contains("genai.js?v=29"));
        assertTrue(english.contains("\"voice_search_url\": \"SearXNG address\""));
        assertTrue(english.contains("\"voice_search_url_hint\":"));
        assertTrue(english.contains(
                "Without a key, or an address for SearXNG, web search stays off."));

        assertTrue(javascript.contains(
                "this.setValue('genAiSearchBaseUrl', s.searchBaseUrl || '')"));
        assertTrue(javascript.contains(
                "payload.searchBaseUrl = this.value('genAiSearchBaseUrl')"));
        assertTrue(javascript.contains("provider === 'openai' || provider === 'gemini'"));
        assertTrue(javascript.contains("urlField.hidden = provider !== 'searxng'"));
    }

    @Test
    public void daemonKillSwitchDestroysTransport() throws Exception {
        String runtime = readProjectFile(
                "src/main/java/com/overdrive/app/genai/GenAiRuntime.java");

        assertTrue(runtime.contains("call.cancel()"));
        assertFalse(runtime.contains("stopTransportAsync"));
        assertTrue(runtime.contains(
                "synchronized (clientLock)"));
        assertTrue(runtime.contains(
                "ensureGenerationMatches(requestGeneration)"));
        assertTrue(runtime.contains("old.dispatcher().cancelAll()"));
        assertTrue(runtime.contains("old.connectionPool().evictAll()"));
        assertTrue(runtime.contains(
                "old.dispatcher().executorService().shutdownNow()"));
        assertTrue(runtime.contains("ProxyHelper.routeFor("));
        assertTrue(runtime.contains("\"proxy_required_unavailable\""));
    }

    @Test
    public void groundingStripsSensitiveVehicleAndMediaFields() throws Exception {
        String context = readProjectFile(
                "src/main/java/com/overdrive/app/genai/GenAiContext.java");

        assertTrue(context.contains("Exact trip coordinates"));
        assertTrue(context.contains("Recording paths, filenames"));
        assertFalse(context.contains("\"startLat\", \"startLon\""));
        assertFalse(context.contains("\"telemetryFilePath\""));
        assertFalse(context.contains("\"vin\""));
    }

    @Test
    public void insightsAreOptInCardsInsideExistingDashboards() throws Exception {
        String assistant = readProjectFile(
                "src/main/assets/web/local/assistant.html");
        String webDashboard = readProjectFile(
                "src/main/assets/web/local/index.html");
        String javascript = readProjectFile(
                "src/main/assets/web/shared/genai.js");
        String statusServer = readProjectFile(
                "src/main/java/com/overdrive/app/server/HttpServer.java");
        String nativeProvider = readProjectFile(
                "src/main/java/com/overdrive/app/ui/dashboard/DashboardInsight.kt");
        String nativeDashboard = readProjectFile(
                "src/main/java/com/overdrive/app/ui/fragment/DashboardFragment.kt");
        String insights = readProjectFile(
                "src/main/java/com/overdrive/app/genai/GenAiInsights.java");
        String api = readProjectFile(
                "src/main/java/com/overdrive/app/server/GenAiApiHandler.java");

        assertTrue(assistant.contains("id=\"genAiInsightDashboard\""));
        assertFalse(assistant.contains("id: 'insights'"));
        assertFalse(assistant.contains("data-tab=\"insights\""));
        assertTrue(webDashboard.contains("id=\"dashAiInsight\""));
        assertTrue(webDashboard.contains(
                "<button class=\"dash-ai-insight\""));
        assertTrue(webDashboard.contains("aria-live=\"polite\""));
        assertTrue(webDashboard.contains(".dash-ai-insight::before"));
        assertFalse(webDashboard.contains(
                "id=\"dashAiInsight\" href=\"/assistant\""));
        assertTrue(webDashboard.contains("toggleAiInsight"));
        assertTrue(webDashboard.contains("is-expanded"));
        assertTrue(webDashboard.contains("/api/genai/insights/dashboard"));
        assertTrue(webDashboard.contains(
                "encodeURIComponent(language)"));
        assertTrue(webDashboard.contains(
                "document.getElementById('dashAiInsightText').textContent = text"));
        assertTrue(webDashboard.contains(
                "status.genAiDashboardEnabled === true"));
        assertTrue(webDashboard.contains(
                "if (document.hidden || !this.aiInsightEnabled) return"));
        assertTrue(statusServer.contains(
                "\"genAiDashboardEnabled\""));
        assertTrue(nativeProvider.contains(
                "if (!GenAiConfig.isDashboardPresentationEnabled()) return null"));
        assertTrue(nativeProvider.contains(
                "\"/api/genai/insights/dashboard?lang=${LocaleManager.get()}\""));
        assertTrue(nativeDashboard.contains(
                "aiInsightExpanded = !aiInsightExpanded"));
        assertFalse(nativeDashboard.contains(
                "aiInsightCard.setOnClickListener {\n"
                        + "            findNavController().navigate(R.id.genAiFragment"));
        assertTrue(javascript.contains(
                "language: window.BYD && BYD.i18n"));
        assertTrue(javascript.contains(
                "message.mode === 'community_search'"));
        assertTrue(javascript.contains(
                "t('genai.no_community')"));
        assertTrue(insights.contains(
                "\"overdrive_dashboard_insight\""));
        assertTrue(insights.contains(
                ".put(\"language\", language)"));
        assertTrue(insights.contains(
                "latestJson(String requestedLanguage)"));
        assertTrue(api.contains(
                "input.optString(\"language\", \"\")"));
    }

    @Test
    public void assistantIsDefaultVisibleAndUsesExistingNavigationToggle()
            throws Exception {
        String catalog = readProjectFile(
                "src/main/java/com/overdrive/app/ui/navigation/NavigationRailCatalog.kt");
        String preferences = readProjectFile(
                "src/main/java/com/overdrive/app/ui/util/PreferencesManager.kt");
        String appearance = readProjectFile(
                "src/main/java/com/overdrive/app/ui/fragment/settings/SettingsAppearanceFragment.kt");
        String activity = readProjectFile(
                "src/main/java/com/overdrive/app/ui/MainActivity.kt");

        assertTrue(catalog.contains("const val ASSISTANT = \"assistant\""));
        assertTrue(catalog.contains("NavigationRailOption(ASSISTANT"));
        assertTrue(preferences.contains(
                "resolveWithNewDefaults(stored, knownKeys, seen)"));
        assertTrue(appearance.contains(
                "NavigationRailCatalog.customizableOptions.forEach"));
        assertTrue(activity.contains(
                "RailItem(NavigationRailCatalog.ASSISTANT"));
    }

    @Test
    public void historyCardDetailsLinksReachTheirPages() throws Exception {
        String javascript = readProjectFile(
                "src/main/assets/web/shared/genai.js");
        String server = readProjectFile(
                "src/main/java/com/overdrive/app/server/HttpServer.java");

        // "Open details" sends ?id=, so these page routes must ignore the query.
        assertTrue(javascript.contains("url = '/trips?id=' + encodeURIComponent(id);"));
        assertTrue(javascript.contains("url = '/charging?id=' + encodeURIComponent(id);"));
        assertTrue(server.contains(
                "pathOnly.equals(\"/trips.html\") || pathOnly.equals(\"/trips\")"));
        assertTrue(server.contains(
                "pathOnly.equals(\"/charging.html\") || pathOnly.equals(\"/charging\")"));
    }

    private static String readProjectFile(String relativePath) throws Exception {
        Path current = Paths.get("").toAbsolutePath();
        Path direct = current.resolve(relativePath);
        Path file = Files.exists(direct)
                ? direct : current.resolve("app").resolve(relativePath);
        if (!Files.exists(file)) {
            throw new AssertionError("Could not locate project file: " + relativePath);
        }
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
