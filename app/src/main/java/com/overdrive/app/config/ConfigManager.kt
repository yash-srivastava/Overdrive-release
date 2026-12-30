package com.overdrive.app.config

import android.content.Context
import android.content.SharedPreferences
import com.overdrive.app.logging.LogConfig
import com.overdrive.app.logging.LogLevel
import com.overdrive.app.logging.LogManager

/**
 * Persists app logging settings via SharedPreferences.
 */
class ConfigManager private constructor(private val context: Context) {
    
    companion object {
        @Volatile
        private var instance: ConfigManager? = null
        
        fun getInstance(context: Context): ConfigManager {
            return instance ?: synchronized(this) {
                instance ?: ConfigManager(context.applicationContext)
                    .also { instance = it }
            }
        }
        
        private const val PREFS_NAME = "overdrive_config"
        private const val KEY_LOG_RETENTION = "log_retention_hours"
        private const val KEY_LOG_CLEANUP_INTERVAL = "log_cleanup_interval_hours"
        private const val KEY_LOG_MAX_SIZE = "log_max_size_mb"
        private const val KEY_LOG_ROTATION_COUNT = "log_rotation_count"
        private const val KEY_LOG_MIN_LEVEL = "log_min_level"
    }
    
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val listeners = mutableListOf<ConfigChangeListener>()
    
    // In-memory cache
    @Volatile private var loggingConfigCache: LogConfig? = null
    
    /**
     * Get logging configuration.
     */
    fun getLoggingConfig(): LogConfig {
        return loggingConfigCache ?: loadLoggingConfig().also { loggingConfigCache = it }
    }
    
    /**
     * Update logging configuration.
     */
    fun updateLoggingConfig(config: LogConfig) {
        if (!config.isValid()) {
            return
        }
        
        val old = getLoggingConfig()
        
        prefs.edit().apply {
            putInt(KEY_LOG_RETENTION, config.retentionHours)
            putInt(KEY_LOG_CLEANUP_INTERVAL, config.cleanupIntervalHours)
            putInt(KEY_LOG_MAX_SIZE, config.maxFileSizeMB)
            putInt(KEY_LOG_ROTATION_COUNT, config.rotationCount)
            putString(KEY_LOG_MIN_LEVEL, config.minLevel.name)
            apply()
        }
        
        loggingConfigCache = config
        notifyListeners("loggingConfig", old, config)
    }
    
    /** Refresh the app-side mirror of the daemon-owned log level. Off the main thread. */
    @Synchronized
    fun refreshSharedLogLevel() {
        val saved = UnifiedConfigManager.getPersistedLogLevel() ?: return
        val level = LogLevel.valueOf(saved)
        val existing = getLoggingConfig()
        if (existing.minLevel != level) {
            LogManager.getInstance().warn("ConfigManager", "Log level changed: ${existing.minLevel} → $level")
            updateLoggingConfig(existing.copy(minLevel = level))
        }
    }

    /** Only mirror a native selection after the shared write succeeds. Off the main thread. */
    @Synchronized
    fun setSharedLogLevel(level: LogLevel): Boolean {
        if (!UnifiedConfigManager.setLogLevel(level.name)) return false
        refreshSharedLogLevel()
        return true
    }

    /**
     * Add configuration change listener.
     */
    fun addConfigChangeListener(listener: ConfigChangeListener) {
        synchronized(listeners) {
            listeners.add(listener)
        }
    }
    
    /**
     * Remove configuration change listener.
     */
    fun removeConfigChangeListener(listener: ConfigChangeListener) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }
    
    private fun loadLoggingConfig(): LogConfig {
        // Defaults mirror LogConfig's own defaults (5MB cap, 4h cleanup) so the
        // app-side and daemon-side rotation policy stay coherent. See
        // DaemonLauncher.LOG_MAX_BYTES / LOG_POLL_INTERVAL_SEC.
        return LogConfig(
            retentionHours = prefs.getInt(KEY_LOG_RETENTION, 24),
            cleanupIntervalHours = prefs.getInt(KEY_LOG_CLEANUP_INTERVAL, 4),
            maxFileSizeMB = prefs.getInt(KEY_LOG_MAX_SIZE, 5),
            rotationCount = prefs.getInt(KEY_LOG_ROTATION_COUNT, 3),
            minLevel = parseMinLevel(prefs.getString(KEY_LOG_MIN_LEVEL, null))
        )
    }

    /**
     * Read a persisted [LogLevel] name, falling back to INFO. Unrecognised input
     * must NOT throw — this is the one setting a user is likely to hand-edit over ADB, and
     * a typo that broke config load would take the whole app's logging with it.
     */
    private fun parseMinLevel(name: String?): LogLevel =
        name?.let { runCatching { LogLevel.valueOf(it.uppercase()) }.getOrNull() } ?: LogLevel.INFO
    
    private fun notifyListeners(key: String, oldValue: Any?, newValue: Any?) {
        synchronized(listeners) {
            listeners.forEach { listener ->
                try {
                    listener.onConfigChanged(key, oldValue, newValue)
                } catch (e: Exception) {
                    // Ignore listener errors
                }
            }
        }
    }
}

/**
 * Configuration change listener interface.
 */
interface ConfigChangeListener {
    fun onConfigChanged(key: String, oldValue: Any?, newValue: Any?)
}
