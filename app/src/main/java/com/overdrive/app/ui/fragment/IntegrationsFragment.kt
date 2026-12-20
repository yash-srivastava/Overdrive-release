package com.overdrive.app.ui.fragment

import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.google.android.material.card.MaterialCardView
import com.overdrive.app.R
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.telegram.config.UnifiedTelegramConfig
import com.overdrive.app.ui.util.navigateDrillDown
import com.overdrive.app.util.DaemonHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Integrations roll-up: Telegram / ABRP / MQTT / BYD Cloud cards. Each card
 * navigates to the existing per-integration destination so we don't duplicate
 * any of the native or web settings surfaces.
 *
 * Per-card status row reflects live state:
 *   - Telegram  → UnifiedTelegramConfig.hasBotToken (shared JSON config).
 *   - ABRP      → daemon HTTP /api/abrp/status (upload service running) — the
 *                 token and config live in the daemon, not the app.
 *   - MQTT      → daemon HTTP /api/mqtt/status (any connection currently
 *                 connected) — the connection store is owned by the daemon
 *                 under /data/local/tmp/ which is not readable by the app UID.
 *   - Muse      → daemon HTTP /api/mcp/status (agent access on, a token made);
 *                 at most every MUSE_POLL_MS, as it reads the tunnels too.
 *   - BYD Cloud → daemon HTTP /api/bydcloud/status (credentials configured) —
 *                 raw password is never stored, only derived key hashes live
 *                 in the unified config.
 *
 * Daemon calls run on a background executor and poll every 3 s while the
 * fragment is resumed so the dot/label tracks reconnects without manual
 * refresh. Card click handlers are unchanged.
 */
class IntegrationsFragment : Fragment() {

    // Create the worker only while this Fragment owns a view. The previous
    // executor was never shut down, so navigating away could leave its thread
    // alive for the remainder of the process.
    private var executor: ExecutorService? = null
    private var pollInFlight = AtomicBoolean(false)
    private val pollGeneration = AtomicInteger()
    private var pollActive = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val daemonPoll = object : Runnable {
        override fun run() {
            if (!pollActive) return
            refreshDaemonStatuses()
            // onPause can race with a running tick. Recheck before reposting so
            // a callback cannot resurrect the poll loop after it was removed.
            if (pollActive) mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private var telegramConfigured: Boolean = false
    private var abrpConnected: Boolean = false
    private var mqttConnected: Boolean = false
    private var bydCloudConfigured: Boolean = false
    private var safeKeepOn: Boolean = false
    // Read on the poll thread between Muse probes.
    @Volatile private var museOn: Boolean = false
    private val museCheckedAt = AtomicLong(0L)
    // The hero count waits for the first daemon probe so it never contradicts the cards.
    private var daemonStatusesKnown = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_integrations, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Null-safe: a layout variant without one of the cards must not crash the screen.
        view.findViewById<View>(R.id.cardTelegram)?.setOnClickListener {
            findNavController().navigateDrillDown(R.id.telegramSettingsFragment)
        }
        view.findViewById<View>(R.id.cardAbrp)?.setOnClickListener {
            findNavController().navigateDrillDown(R.id.abrpSettingsFragment)
        }
        view.findViewById<View>(R.id.cardMqtt)?.setOnClickListener {
            findNavController().navigateDrillDown(R.id.mqttFragment)
        }
        view.findViewById<View>(R.id.cardBydCloud)?.setOnClickListener {
            findNavController().navigateDrillDown(R.id.bydCloudFragment)
        }
        view.findViewById<View>(R.id.cardSafeKeep)?.setOnClickListener {
            findNavController().navigateDrillDown(R.id.safeKeepFragment)
        }
        view.findViewById<View>(R.id.cardMuse)?.setOnClickListener {
            findNavController().navigateDrillDown(R.id.museFragment)
        }
    }

    override fun onResume() {
        super.onResume()
        pollActive = true
        // Telegram is a same-process encrypted-prefs read; safe on main thread.
        refreshTelegramStatus()
        // ABRP and MQTT live in the daemon — kick off an immediate poll and
        // schedule periodic refreshes so reconnects/disconnects show up.
        // Back from the Muse page: ask about Muse in this first sweep.
        museCheckedAt.set(0L)
        mainHandler.removeCallbacks(daemonPoll)
        mainHandler.post(daemonPoll)
    }

    override fun onPause() {
        pollActive = false
        pollGeneration.incrementAndGet()
        mainHandler.removeCallbacks(daemonPoll)
        super.onPause()
    }

    override fun onDestroyView() {
        pollActive = false
        pollGeneration.incrementAndGet()
        mainHandler.removeCallbacks(daemonPoll)
        // Detach the in-flight flag from this view generation. shutdownNow()
        // can remove a queued Runnable before its finally block executes; a new
        // view must not inherit that old flag in the permanently-true state.
        pollInFlight = AtomicBoolean(false)
        executor?.shutdownNow()
        executor = null
        // The next view re-inflates the cards with their defaults, so the hero waits for a probe too.
        daemonStatusesKnown = false
        museCheckedAt.set(0L)
        super.onDestroyView()
    }

    // ============== Refresh ==============

    private fun refreshTelegramStatus() {
        val view = view ?: return
        if (context == null) return
        telegramConfigured = isTelegramConfigured()
        bindStatus(
            view,
            pillId = R.id.pillTelegram,
            dotId = R.id.dotTelegram,
            labelId = R.id.tvTelegramStatus,
            configured = telegramConfigured
        )
        bindHero(view)
    }

    private fun refreshDaemonStatuses() {
        // Each sweep makes several sequential daemon requests. A fixed-rate UI
        // tick must not enqueue another sweep while the previous one is still
        // waiting on a slow daemon; otherwise the single-thread queue can grow
        // without bound and display increasingly stale status.
        val inFlight = pollInFlight
        if (!inFlight.compareAndSet(false, true)) return
        val generation = pollGeneration.get()
        val hasAppContext = context?.applicationContext != null
        val worker = executor ?: Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "IntegrationsStatus").apply { isDaemon = true }
        }.also { executor = it }

        try {
            worker.execute {
                try {
                    // Telegram lives in the unified config (cross-process); a
                    // forceReload before reading tracks daemon-side writes while
                    // this Fragment is visible. All probes remain off the looper.
                    val telegram = if (hasAppContext) isTelegramConfigured() else telegramConfigured
                    val abrp = fetchAbrpRunning()
                    val mqtt = fetchMqttAnyConnected()
                    val bydCloud = fetchBydCloudConfigured()
                    val safeKeep = fetchSafeKeepOn()
                    val muse = fetchMuseOnThrottled()
                    mainHandler.post {
                        if (!isAdded || view == null || generation != pollGeneration.get()) {
                            return@post
                        }
                        val v = view ?: return@post
                        telegramConfigured = telegram
                        abrpConnected = abrp
                        mqttConnected = mqtt
                        bydCloudConfigured = bydCloud
                        safeKeepOn = safeKeep
                        museOn = muse
                        daemonStatusesKnown = true
                        bindStatus(v, R.id.pillTelegram, R.id.dotTelegram, R.id.tvTelegramStatus, telegramConfigured)
                        bindStatus(v, R.id.pillAbrp, R.id.dotAbrp, R.id.tvAbrpStatus, abrpConnected)
                        bindStatus(v, R.id.pillMqtt, R.id.dotMqtt, R.id.tvMqttStatus, mqttConnected)
                        bindStatus(v, R.id.pillBydCloud, R.id.dotBydCloud, R.id.tvBydCloudStatus, bydCloudConfigured)
                        bindStatus(v, R.id.pillSafeKeep, R.id.dotSafeKeep, R.id.tvSafeKeepStatus, safeKeepOn)
                        bindStatus(v, R.id.pillMuse, R.id.dotMuse, R.id.tvMuseStatus, museOn)
                        bindHero(v)
                    }
                } finally {
                    inFlight.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            inFlight.set(false)
        }
    }

    // ============== Probes ==============

    private fun isTelegramConfigured(): Boolean = try {
        // Force a re-read from disk before checking. The token is written by
        // the daemon process (web UI POST → /api/telegram/token → daemon
        // writes /data/local/tmp/overdrive_config.json), and this Fragment
        // runs in the app process with its own UnifiedConfigManager cache.
        // Without forceReload() the in-process cache can return the value
        // observed at app launch — pre-token-save — making the Integrations
        // card show "Not set up" indefinitely after a successful save.
        // Same pattern TelegramApiHandler.handleStatus uses for the same
        // reason. Cost: one re-parse of a small JSON file on each onResume.
        UnifiedConfigManager.forceReload()
        UnifiedTelegramConfig.hasBotToken()
    } catch (_: Throwable) {
        false
    }

    /**
     * ABRP is "connected" when the daemon's upload service reports running.
     * Running implies a token is configured, the user enabled it, and the
     * scheduler is alive.
     */
    private fun fetchAbrpRunning(): Boolean {
        val json = fetchDaemonJson("/api/abrp/status") ?: return false
        if (!json.optBoolean("success", false)) return false
        val status = json.optJSONObject("status") ?: return false
        return status.optBoolean("running", false)
    }

    /**
     * MQTT is "connected" when at least one configured connection in the
     * daemon's manager is currently connected to its broker.
     */
    private fun fetchMqttAnyConnected(): Boolean {
        val json = fetchDaemonJson("/api/mqtt/status") ?: return false
        if (!json.optBoolean("success", false)) return false
        val arr: JSONArray = json.optJSONArray("connections") ?: return false
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val status = entry.optJSONObject("status") ?: continue
            if (status.optBoolean("connected", false)) return true
        }
        return false
    }

    /**
     * BYD Cloud is "configured" when the daemon reports stored credentials in
     * the unified config. The raw password is never persisted — only derived
     * key hashes — so a configured state means the user has completed setup.
     */
    private fun fetchBydCloudConfigured(): Boolean {
        val json = fetchDaemonJson("/api/bydcloud/status") ?: return false
        if (!json.optBoolean("success", false)) return false
        val status = json.optJSONObject("status") ?: return false
        return status.optBoolean("configured", false)
    }

    /** Muse is "configured" when agent access is on and at least one agent token exists. */
    private fun fetchMuseOn(): Boolean {
        val json = fetchDaemonJson("/api/mcp/status") ?: return false
        if (!json.optBoolean("success", false) || !json.optBoolean("enabled", false)) return false
        val tokens = json.optJSONArray("tokens") ?: return false
        return tokens.length() > 0
    }

    /** The last answer between probes; a new view or a resume asks again at once. */
    private fun fetchMuseOnThrottled(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val last = museCheckedAt.get()
        if (last != 0L && now - last < MUSE_POLL_MS) return museOn
        museCheckedAt.set(now)
        return fetchMuseOn()
    }

    /** SafeKeep is "configured" when its master toggle is on and at least one storage is linked. */
    private fun fetchSafeKeepOn(): Boolean {
        val json = fetchDaemonJson("/api/safekeep/status") ?: return false
        if (!json.optBoolean("enabled", false)) return false
        val dests = json.optJSONArray("destinations") ?: return false
        return dests.length() > 0
    }

    private fun fetchDaemonJson(path: String): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = DaemonHttpClient.open(path, "GET", 1500, 2500)
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            if (body.isEmpty()) null else JSONObject(body)
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    // ============== Binding helpers ==============

    private fun bindStatus(
        root: View,
        pillId: Int,
        dotId: Int,
        labelId: Int,
        configured: Boolean
    ) {
        val dot = root.findViewById<View>(dotId) ?: return
        val label = root.findViewById<TextView>(labelId) ?: return
        val tone = statusTone(label.context, configured)

        label.setText(
            if (configured) R.string.integrations_status_configured
            else R.string.integrations_status_not_set_up
        )
        label.setTextColor(tone.text)
        dot.backgroundTintList = ColorStateList.valueOf(tone.dot)
        root.findViewById<View>(pillId)?.backgroundTintList = ColorStateList.valueOf(tone.fill)
    }

    private fun bindHero(root: View) {
        val pill = root.findViewById<MaterialCardView>(R.id.heroStatusPill) ?: return
        val label = root.findViewById<TextView>(R.id.tvHeroStatus) ?: return

        if (!daemonStatusesKnown) {
            val tone = statusTone(label.context, false)
            pill.setCardBackgroundColor(tone.fill)
            label.setText(R.string.dashboard_metric_value_pending)
            label.setTextColor(tone.text)
            root.findViewById<View>(R.id.heroStatusDot)?.backgroundTintList =
                ColorStateList.valueOf(tone.dot)
            return
        }
        val connected = listOf(
            telegramConfigured, abrpConnected, mqttConnected, bydCloudConfigured, safeKeepOn, museOn
        ).count { it }
        // Colour and count describe the same set: "on" only when every card is connected.
        val tone = statusTone(label.context, connected == INTEGRATION_COUNT)
        pill.setCardBackgroundColor(tone.fill)
        label.text = label.context.getString(
            R.string.integrations_hero_connected_count, connected, INTEGRATION_COUNT
        )
        label.setTextColor(tone.text)
        root.findViewById<View>(R.id.heroStatusDot)?.backgroundTintList =
            ColorStateList.valueOf(tone.dot)
    }

    private class StatusTone(@ColorInt val fill: Int, @ColorInt val text: Int, @ColorInt val dot: Int)

    // On: primary-tinted fill, colorOnPrimaryContainer text (primary text on the tint is under 4.5:1 in light).
    private fun statusTone(ctx: Context, on: Boolean): StatusTone {
        val primary = resolveAttrColor(ctx, androidx.appcompat.R.attr.colorPrimary)
        return if (on) {
            StatusTone(
                fill = ColorUtils.setAlphaComponent(primary, PILL_ON_FILL_ALPHA),
                text = resolveAttrColor(ctx, com.google.android.material.R.attr.colorOnPrimaryContainer),
                dot = primary,
            )
        } else {
            StatusTone(
                fill = resolveAttrColor(ctx, com.google.android.material.R.attr.colorSurfaceContainerHigh),
                text = resolveAttrColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant),
                dot = ContextCompat.getColor(ctx, R.color.status_stopped),
            )
        }
    }

    private fun resolveAttrColor(ctx: Context, @AttrRes attr: Int): Int {
        val tv = TypedValue()
        ctx.theme.resolveAttribute(attr, tv, true)
        return tv.data
    }

    companion object {
        private const val POLL_INTERVAL_MS = 3000L
        private const val INTEGRATION_COUNT = 6
        private const val MUSE_POLL_MS = 15_000L
        private const val PILL_ON_FILL_ALPHA = 41 // 16 %
    }
}
