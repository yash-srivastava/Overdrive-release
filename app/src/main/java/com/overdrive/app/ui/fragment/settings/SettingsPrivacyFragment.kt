package com.overdrive.app.ui.fragment.settings

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.overdrive.app.R
import com.overdrive.app.config.ConfigManager
import com.overdrive.app.config.UnifiedConfigManager
import com.overdrive.app.logging.LogLevel
import com.overdrive.app.logging.LogManager
import com.overdrive.app.ui.MainActivity
import com.overdrive.app.ui.util.RecordingScanner
import com.overdrive.app.ui.util.RecordingsApiClient
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Settings → Privacy & data pane.
 *
 * Hosts the on-device privacy stance, a live local-storage summary
 * (clip count + total size), the log-verbosity picker, and the
 * destructive reset action.
 *
 * The reset button delegates to [MainActivity.invokeResetDataDialog],
 * preserving the exact behaviour of the legacy portrait "Reset data"
 * card.
 *
 * Storage values are populated by querying [RecordingScanner] (which is
 * already cached for ~5 seconds and dedupes across SD/internal). On any
 * exception the labels gracefully fall back to "Unavailable" so a
 * scanner regression never blanks the page.
 */
class SettingsPrivacyFragment : Fragment() {
    private val debugPanel = com.overdrive.app.diagnostics.DebugPanel(this, com.overdrive.app.diagnostics.DebugSessions)

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        debugPanel.save(outState)
    }


    /**
     * Single-thread executor for the storage scan. Off-main is mandatory:
     * StorageManager's first-init in the UI process forks shell processes
     * (`sm list-volumes`, /proc/mounts probes, sleep loops to await SD-card
     * mount). On the main thread that's an ANR — which the user perceives
     * as a crash when they tap the Privacy & data row.
     */
    private var scanExecutor: ExecutorService? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var logLevelRefresh: (() -> Unit)? = null
    private var screenshotRefresh: (() -> Unit)? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_settings_privacy, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<MaterialButton>(R.id.btnResetData).setOnClickListener {
            (activity as? MainActivity)?.invokeResetDataDialog()
        }
        debugPanel.bind(view, savedInstanceState)
        setupLogLevel(view)
        setupScreenshotPrivacyMode(view)
        populateStorage(view)
    }

    override fun onResume() {
        super.onResume()
        // Re-populate on resume: the user may have deleted clips on the
        // recordings page and come back here expecting the totals to
        // reflect that.
        view?.let { populateStorage(it) }
        logLevelRefresh?.invoke()
        screenshotRefresh?.invoke()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        logLevelRefresh = null
        screenshotRefresh = null
        scanExecutor?.shutdownNow()
        scanExecutor = null
    }

    /**
     * Wire the log-verbosity picker to the shared config and the app-side mirror.
     * ConfigManager's listener applies the saved level to the running LogManager.
     *
     * NOTE: release builds strip all LogManager calls via proguard-rules-strip-logs.pro,
     * so this control only has an observable effect on the braveheart channel.
     */
    private fun setupLogLevel(root: View) {
        val group = root.findViewById<MaterialButtonToggleGroup>(R.id.toggleLogLevel) ?: return
        val desc = root.findViewById<TextView>(R.id.tvLogLevelDesc) ?: return
        val note = root.findViewById<TextView>(R.id.tvLogLevelNote) ?: return
        val ctx = context?.applicationContext ?: return

        fun applyCopy(level: LogLevel) {
            desc.setText(
                when (level) {
                    LogLevel.DEBUG -> R.string.settings_privacy_log_level_debug_desc
                    LogLevel.INFO -> R.string.settings_privacy_log_level_info_desc
                    LogLevel.WARN -> R.string.settings_privacy_log_level_warn_desc
                    LogLevel.ERROR -> R.string.settings_privacy_log_level_error_desc
                }
            )
            // Advisory at both ends: verbose costs retained history, near-silent costs the
            // ability to diagnose anything later. INFO is the only quiet-and-safe choice.
            when (level) {
                LogLevel.DEBUG -> {
                    note.setText(R.string.settings_privacy_log_level_note_verbose)
                    note.visibility = View.VISIBLE
                }
                LogLevel.WARN, LogLevel.ERROR -> {
                    note.setText(R.string.settings_privacy_log_level_note_quiet)
                    note.visibility = View.VISIBLE
                }
                LogLevel.INFO -> note.visibility = View.GONE
            }
        }

        val cfg = ConfigManager.getInstance(ctx)
        var binding = false
        var busy = false

        fun render() {
            val current = cfg.getLoggingConfig().minLevel
            binding = true
            if (group.checkedButtonId != buttonIdFor(current)) group.check(buttonIdFor(current))
            applyCopy(current)
            binding = false
        }

        fun enableControls(enabled: Boolean) {
            for (index in 0 until group.childCount) {
                group.getChildAt(index).isEnabled = enabled
            }
        }

        render()
        logLevelRefresh = {
            if (!busy) {
                busy = true
                enableControls(false)
                LOG_LEVEL_WORKER.execute {
                    try {
                        cfg.refreshSharedLogLevel()
                    } catch (e: Exception) {
                        Log.w(TAG, "Shared log level unavailable: ${e.message}")
                    }
                    mainHandler.post {
                        if (view !== root) return@post
                        busy = false
                        render()
                        enableControls(true)
                    }
                }
            }
        }

        group.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || binding || busy) return@addOnButtonCheckedListener
            val chosen = levelForButtonId(checkedId) ?: return@addOnButtonCheckedListener
            // Even if the local mirror already has this value, persist through the
            // same shared config used by the daemon's HTTP API.
            busy = true
            enableControls(false)
            LOG_LEVEL_WORKER.execute {
                val ok = runCatching { cfg.setSharedLogLevel(chosen) }.getOrDefault(false)
                mainHandler.post {
                    if (view !== root) return@post
                    busy = false
                    render()
                    enableControls(true)
                    if (!ok) {
                        android.widget.Toast.makeText(ctx, R.string.toast_failed_to_save_short,
                            android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun buttonIdFor(level: LogLevel): Int = when (level) {
        LogLevel.DEBUG -> R.id.btnLogLevelDebug
        LogLevel.INFO -> R.id.btnLogLevelInfo
        LogLevel.WARN -> R.id.btnLogLevelWarn
        LogLevel.ERROR -> R.id.btnLogLevelError
    }

    private fun levelForButtonId(id: Int): LogLevel? = when (id) {
        R.id.btnLogLevelDebug -> LogLevel.DEBUG
        R.id.btnLogLevelInfo -> LogLevel.INFO
        R.id.btnLogLevelWarn -> LogLevel.WARN
        R.id.btnLogLevelError -> LogLevel.ERROR
        else -> null
    }

    private fun setupScreenshotPrivacyMode(root: View) {
        val toggle = root.findViewById<MaterialSwitch>(R.id.switchScreenshotPrivacy) ?: return
        toggle.isEnabled = false
        var binding = false
        var busy = false

        fun render(enabled: Boolean) {
            binding = true
            toggle.isChecked = enabled
            binding = false
        }

        screenshotRefresh = {
            if (!busy) {
                busy = true
                toggle.isEnabled = false
                LOG_LEVEL_WORKER.execute {
                    val enabled = runCatching {
                        UnifiedConfigManager.isScreenshotPrivacyModeEnabled()
                    }.getOrNull()
                    mainHandler.post {
                        if (view !== root) return@post
                        busy = false
                        if (enabled != null) render(enabled)
                        toggle.isEnabled = enabled != null
                    }
                }
            }
        }
        toggle.setOnCheckedChangeListener { _, enabled ->
            if (binding || busy) return@setOnCheckedChangeListener
            busy = true
            toggle.isEnabled = false
            LOG_LEVEL_WORKER.execute {
                val saved = runCatching {
                    UnifiedConfigManager.setScreenshotPrivacyModeEnabled(enabled)
                }.getOrDefault(false)
                mainHandler.post {
                    if (view !== root) return@post
                    busy = false
                    if (saved) {
                        (activity as? MainActivity)?.applyScreenshotPrivacyMode(enabled)
                        LogManager.getInstance().info(
                            TAG, "Screenshot privacy mode ${if (enabled) "enabled" else "disabled"}"
                        )
                        render(enabled)
                        toggle.isEnabled = true
                    } else {
                        render(!enabled)
                        android.widget.Toast.makeText(
                            requireContext(),
                            R.string.settings_screenshot_privacy_save_failed,
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        screenshotRefresh?.invoke()
                    }
                }
            }
        }
    }

    private fun populateStorage(root: View) {
        val tvClips = root.findViewById<TextView>(R.id.tvPrivacyClipsValue) ?: return
        val tvSize = root.findViewById<TextView>(R.id.tvPrivacySizeValue) ?: return
        val ctx = context?.applicationContext ?: return

        val executor = scanExecutor
            ?: Executors.newSingleThreadExecutor { r ->
                Thread(r, "PrivacyStorageScan").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }.also { scanExecutor = it }

        executor.execute {
            val result: Pair<Int, Long>? = try {
                // Ask the daemon first so we can tell "index down" (counts
                // unknown) apart from "genuinely no clips". scanRecordings()
                // returns an empty list in BOTH cases, which would render an
                // authoritative "0 clips · 0 B" while recordings sit on disk.
                if (RecordingsApiClient.fetchStats()?.indexUnavailable == true) {
                    null
                } else {
                    val all = RecordingScanner.scanRecordings(ctx)
                    all.size to all.sumOf { it.sizeBytes }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Storage scan failed: ${t.message}")
                null
            }
            mainHandler.post {
                if (!isAdded || view == null) return@post
                if (result == null) {
                    tvClips.setText(R.string.settings_privacy_storage_unavailable)
                    tvSize.setText(R.string.settings_privacy_storage_unavailable)
                } else {
                    val (count, totalBytes) = result
                    tvClips.text = formatClipCount(count)
                    tvSize.text = formatSize(totalBytes)
                }
            }
        }
    }

    private fun formatClipCount(count: Int): String {
        val res = if (count == 1) {
            R.string.settings_privacy_storage_count_format
        } else {
            R.string.settings_privacy_storage_count_format_plural
        }
        return getString(res, count)
    }

    /**
     * Compact "B / KB / MB / GB / TB" formatter (base 1024). The number and the
     * unit symbol follow the app language (e.g. "1,23 Go").
     */
    private fun formatSize(bytes: Long): String {
        if (bytes < 0L) return getString(R.string.settings_privacy_storage_unavailable)
        val locale = resources.configuration.locales[0] ?: Locale.getDefault()
        if (bytes < 1024L) return getString(R.string.recording_size_b, String.format(locale, "%d", bytes))
        val kb = bytes / 1024.0
        if (kb < 1024.0) return getString(R.string.recording_size_kb, String.format(locale, "%.1f", kb))
        val mb = kb / 1024.0
        if (mb < 1024.0) return getString(R.string.recording_size_mb, String.format(locale, "%.1f", mb))
        val gb = mb / 1024.0
        if (gb < 1024.0) return getString(R.string.recording_size_gb, String.format(locale, "%.2f", gb))
        val tb = gb / 1024.0
        return getString(R.string.recording_size_tb, String.format(locale, "%.2f", tb))
    }

    private companion object {
        const val TAG = "SettingsPrivacy"
        val LOG_LEVEL_WORKER: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "LogLevelSettings").apply { isDaemon = true }
        }
    }
}
