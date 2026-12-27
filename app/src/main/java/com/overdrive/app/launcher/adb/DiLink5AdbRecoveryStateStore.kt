package com.overdrive.app.launcher.adb

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.overdrive.app.camera.dilink5.DiLink5Platform
import com.overdrive.app.config.UnifiedConfigManager
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Durable recovery preferences, cooldowns, ownership, and retry verdicts. */
interface AdbRecoveryStateStore {
    fun load(): DiLink5AdbRecoveryStateStore.Snapshot
    fun setAutomaticRestore(enabled: Boolean): Boolean
    fun setDialogAutoConfirm(enabled: Boolean, networkId: String?): Boolean
    fun recordWrite(networkId: String, atMs: Long, generation: Long, priorValue: Int): Boolean
    fun recordRetry(networkId: String, verdict: String, exhausted: Boolean): Boolean
    fun clearExhaustion(): Boolean
    fun transferOwnership(fromGeneration: Long, toGeneration: Long): Boolean
    fun clearOwnership(generation: Long): Boolean
    /** The network ADB was last restored on, or null once Android asks about it again. */
    fun noteRestoredOn(networkId: String?): Boolean = true
    /**
     * How long Android remembered ADB keys before OverDrive made it for good ([DiLink5AdbRecoveryStateStore.UNSET]: its own
     * week), or null once that is back.
     */
    fun noteKeysKept(lifetimeBefore: String?): Boolean = true
}

class DiLink5AdbRecoveryStateStore internal constructor(
    private val readSection: () -> JSONObject = {
        sectionFromDurableRoot(UnifiedConfigManager.readDurableConfigStrict())
    },
    private val writeSection: (JSONObject) -> Boolean = {
        UnifiedConfigManager.updateSection(SECTION, it)
    },
    /** Only in DiLink 5 mode is automatic restore on by default. */
    private val diLink5: () -> Boolean = { DiLink5Platform.isSelected() },
    /** Where an owner's choice is marked as one: the D50F too, for the day it changes to DiLink 5 mode. */
    private val marksChoice: () -> Boolean = { WirelessAdbHeadUnit.isCurrent() },
) : AdbRecoveryStateStore {
    /**
     * The app's store. Head units with the wireless restore ([WirelessAdbHeadUnit]) keep the section
     * in the app's own storage: while ADB is down the shell daemon is dead, and app-side
     * unified-config writes then fail. Elsewhere (BYD100F included) it stays in the unified config
     * exactly as before.
     */
    constructor(context: Context) : this(
        readSection = {
            if (WirelessAdbHeadUnit.isCurrent()) AppStorage.of(context).readSection()
            else sectionFromDurableRoot(UnifiedConfigManager.readDurableConfigStrict())
        },
        writeSection = { patch ->
            if (WirelessAdbHeadUnit.isCurrent()) AppStorage.of(context).writeSection(patch)
            else UnifiedConfigManager.updateSection(SECTION, patch)
        },
    )

    data class Snapshot(
        val automaticRestore: Boolean,
        val dialogAutoConfirm: Boolean,
        val dialogAutoConfirmNetwork: String?,
        val networkWriteTimes: Map<String, Long>,
        val exhaustedNetwork: String?,
        val retryVerdict: String?,
        val settingOwnerGeneration: Long?,
        val settingOwnerNetwork: String?,
        val priorSettingValue: Int?,
        val ownershipJournalInvalid: Boolean = false,
        /** On only because the owner never chose (DiLink 5, nothing stored on); automatic TLS writes are limited. */
        val automaticRestoreByDefault: Boolean = false,
        /** Android lets wireless debugging in here without asking: ADB was restored on it before. */
        val restoredNetwork: String? = null,
        /** See [AdbRecoveryStateStore.noteKeysKept]. */
        val keyLifetimeBefore: String? = null,
    ) {
        val hasSettingOwnershipJournal: Boolean
            get() = ownershipJournalInvalid || settingOwnerGeneration != null ||
                settingOwnerNetwork != null || priorSettingValue != null
    }

    override fun load(): Snapshot = synchronized(lock) {
        val section = readSection()
        val times = linkedMapOf<String, Long>()
        section.optJSONObject("networkWriteTimes")?.let { values ->
            val keys = values.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                times[key] = values.optLong(key, 0L)
            }
        }
        val rawGeneration = section.opt("settingOwnerGeneration")
        val rawNetwork = section.opt("settingOwnerNetwork")
        val rawPrior = section.opt("priorSettingValue")
        val parsedGeneration = integerValue(rawGeneration)
        val ownerGeneration = parsedGeneration?.takeIf { it >= 0L }
        val ownerNetwork = (rawNetwork as? String)?.takeIf { it.isNotBlank() }
        val prior = integerValue(rawPrior)?.takeIf {
            it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
        }?.toInt()
        val cleared = (absent(rawGeneration) || parsedGeneration == -1L) &&
            (absent(rawNetwork) || (rawNetwork is String && rawNetwork.isBlank())) &&
            absent(rawPrior)
        val complete = ownerGeneration != null && ownerNetwork != null && prior != null
        // A stored true is always an owner choice: no version seeded it.
        val byDefault = diLink5() && !section.optBoolean(AUTOMATIC_RESTORE_CHOSEN, false) &&
            !section.optBoolean("automaticRestore", false)
        Snapshot(
            automaticRestore = byDefault || section.optBoolean("automaticRestore", false),
            dialogAutoConfirm = section.optBoolean("dialogAutoConfirm", false),
            dialogAutoConfirmNetwork = section.optString("dialogAutoConfirmNetwork", "")
                .ifBlank { null },
            networkWriteTimes = times,
            exhaustedNetwork = section.optString("exhaustedNetwork", "").ifBlank { null },
            retryVerdict = section.optString("retryVerdict", "").ifBlank { null },
            settingOwnerGeneration = ownerGeneration,
            settingOwnerNetwork = ownerNetwork,
            priorSettingValue = prior,
            ownershipJournalInvalid = !cleared && !complete,
            automaticRestoreByDefault = byDefault,
            restoredNetwork = section.optString(RESTORED_NETWORK, "").ifBlank { null },
            keyLifetimeBefore = section.optString(KEY_LIFETIME_BEFORE, "").ifBlank { null },
        )
    }

    override fun setAutomaticRestore(enabled: Boolean): Boolean = update(JSONObject()
        .put("automaticRestore", enabled)
        .also { if (diLink5() || marksChoice()) it.put(AUTOMATIC_RESTORE_CHOSEN, true) })

    /** Boot id of the last automatic classic-mode fallback ([DiLink5ClassicAdbFallback]), or null. */
    fun classicFallbackBoot(): String? = synchronized(lock) {
        readSection().optString(CLASSIC_FALLBACK_BOOT, "").ifBlank { null }
    }

    fun setClassicFallbackBoot(bootId: String?): Boolean =
        update(JSONObject().put(CLASSIC_FALLBACK_BOOT, bootId.orEmpty()))

    override fun setDialogAutoConfirm(enabled: Boolean, networkId: String?): Boolean {
        if (enabled && networkId.isNullOrBlank()) return false
        return update(JSONObject()
            .put("dialogAutoConfirm", enabled)
            .put("dialogAutoConfirmNetwork", if (enabled) networkId else ""))
    }

    override fun recordWrite(
        networkId: String,
        atMs: Long,
        generation: Long,
        priorValue: Int,
    ): Boolean = synchronized(lock) {
        if (networkId.isBlank() || generation < 0L) return@synchronized false
        val snapshot = load()
        if (snapshot.ownershipJournalInvalid ||
            (snapshot.hasSettingOwnershipJournal &&
                (snapshot.settingOwnerGeneration != generation ||
                    snapshot.settingOwnerNetwork != networkId))
        ) return@synchronized false
        val preservedPriorValue = priorValueForWrite(snapshot, networkId, generation, priorValue)
        val times = JSONObject()
        snapshot.networkWriteTimes.forEach { (network, time) -> times.put(network, time) }
        times.put(networkId, atMs)
        update(JSONObject()
            .put("networkWriteTimes", times)
            .put("settingOwnerGeneration", generation)
            .put("settingOwnerNetwork", networkId)
            .put("priorSettingValue", preservedPriorValue))
    }

    override fun recordRetry(networkId: String, verdict: String, exhausted: Boolean): Boolean = synchronized(lock) {
        val current = load()
        update(JSONObject()
            .put("retryVerdict", verdict)
            .put(
                "exhaustedNetwork",
                if (exhausted) networkId else current.exhaustedNetwork.orEmpty(),
            ))
    }

    override fun noteRestoredOn(networkId: String?): Boolean =
        update(JSONObject().put(RESTORED_NETWORK, networkId.orEmpty()))

    override fun noteKeysKept(lifetimeBefore: String?): Boolean =
        update(JSONObject().put(KEY_LIFETIME_BEFORE, lifetimeBefore.orEmpty()))

    override fun clearExhaustion(): Boolean = update(JSONObject()
        .put("retryVerdict", "")
        .put("exhaustedNetwork", ""))

    override fun transferOwnership(fromGeneration: Long, toGeneration: Long): Boolean = synchronized(lock) {
        val current = load()
        if (toGeneration < 0L || current.ownershipJournalInvalid ||
            current.settingOwnerGeneration != fromGeneration
        ) return@synchronized false
        update(JSONObject().put("settingOwnerGeneration", toGeneration))
    }

    override fun clearOwnership(generation: Long): Boolean = synchronized(lock) {
        val current = load()
        if (current.ownershipJournalInvalid || current.settingOwnerGeneration != generation) {
            return@synchronized false
        }
        update(JSONObject()
            .put("settingOwnerGeneration", -1L)
            .put("settingOwnerNetwork", "")
            .put("priorSettingValue", JSONObject.NULL))
    }

    private fun update(values: JSONObject): Boolean = synchronized(lock) {
        // A cached/default root after an I/O failure cannot authorize a durable mutation.
        readSection()
        writeSection(values)
    }

    companion object {
        const val SECTION = "adbRecovery"
        /** Written with an owner's choice. Config defaults store automaticRestore=false, so only this marks "chose off". */
        private const val AUTOMATIC_RESTORE_CHOSEN = "automaticRestoreChosen"
        private const val CLASSIC_FALLBACK_BOOT = "classicFallbackBoot"
        private const val RESTORED_NETWORK = "restoredNetwork"
        private const val KEY_LIFETIME_BEFORE = "keyLifetimeBefore"
        internal const val UNSET = "unset"
        /** Unified-config token a DiLink 5 restore writes when the backup turns automatic restore off. */
        internal const val RESTORE_TURN_OFF = "restoreTurnOff"
        internal const val RESTORE_TURN_OFF_HANDLED = "restoreTurnOffHandled"
        private val lock = Any()

        /**
         * A backup's explicit Off: chosen off, or (a backup from before the marker) off with the
         * history only an opt-in or a manual recovery writes. The same rule as the migration.
         */
        internal fun backupTurnsOff(section: JSONObject?): Boolean {
            if (section == null || section.optBoolean("automaticRestore", false)) return false
            return if (section.has(AUTOMATIC_RESTORE_CHOSEN)) section.optBoolean(AUTOMATIC_RESTORE_CHOSEN, false)
            else section.has("retryVerdict") || section.has("exhaustedNetwork")
        }

        /** A UI-thread hint: the app store's last committed value without the store lock, else [configSection]'s. */
        internal fun peekDialogAutoConfirm(context: Context, configSection: JSONObject?): Boolean {
            val committed = if (WirelessAdbHeadUnit.isCurrent()) {
                try { AppStorage.peek(context) } catch (_: Throwable) { null }
            } else null
            return (committed ?: configSection)?.optBoolean("dialogAutoConfirm", false) == true
        }

        internal fun sectionFromDurableRoot(root: JSONObject): JSONObject {
            if (!root.has(SECTION)) return JSONObject()
            return root.get(SECTION) as? JSONObject
                ?: throw IllegalStateException("Durable ADB recovery section is not an object")
        }

        private fun absent(value: Any?): Boolean = value == null || value === JSONObject.NULL

        private fun integerValue(value: Any?): Long? = when (value) {
            is Byte -> value.toLong()
            is Short -> value.toLong()
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }

        internal fun priorValueForWrite(
            snapshot: Snapshot,
            networkId: String,
            generation: Long,
            proposedPriorValue: Int,
        ): Int = if (snapshot.settingOwnerGeneration == generation &&
            snapshot.settingOwnerNetwork == networkId
        ) {
            snapshot.priorSettingValue ?: proposedPriorValue
        } else {
            proposedPriorValue
        }
    }

    /**
     * The section as one JSON string in device-protected preferences, committed on each change.
     * Callers hold the store lock. The daemon never reads it: web and API readers see the unified
     * config, which [ConfigMirror] keeps up to date whenever the daemon can write it.
     */
    private class AppStorage(private val context: Context, private val prefs: SharedPreferences) {
        fun readSection(): JSONObject {
            if (!prefs.getBoolean(KEY_MIGRATED, false)) migrate()
            if (!firstReadDone) {
                firstReadDone = true
                // The retry is in memory and DiLink 5 ends the app at every switch-off: a choice
                // saved while the daemon was down reaches the unified config from a later process.
                ConfigMirror.request(this)
                // Synchronous on a worker, so the first read in a process already sees a restored Off.
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) scheduleRestoreCheck()
                else adoptRestoredOff()
            } else {
                ConfigMirror.retryIfDue(this)
                scheduleRestoreCheck()
            }
            return currentSection()
        }

        fun currentSection(): JSONObject = JSONObject(prefs.getString(KEY_SECTION, null) ?: "{}")

        /**
         * A DiLink 5 backup restore keeps this state device-local and hands over only an explicit
         * Off, as a token in the unified config ([RESTORE_TURN_OFF]). Adopting it is the store's
         * setAutomaticRestore(false), recorded with the token so it happens once. Caller holds the
         * store lock; true when the setting changed.
         */
        fun adoptRestoredOff(): Boolean = adoptRestoredOff(restoreToken())

        /** The main process's pending restore token, if any. */
        private fun restoreToken(): String? = try {
            if (android.app.Application.getProcessName() != context.packageName) null
            else UnifiedConfigManager.loadConfig().optJSONObject(SECTION)?.optString(RESTORE_TURN_OFF, "")
        } catch (_: Throwable) {
            null
        }

        fun adoptRestoredOff(token: String?): Boolean {
            if (token.isNullOrEmpty()) return false
            val section = currentSection()
            if (section.optString(RESTORE_TURN_OFF_HANDLED, "") == token) return false
            section.put("automaticRestore", false).put(AUTOMATIC_RESTORE_CHOSEN, true)
                .put(RESTORE_TURN_OFF_HANDLED, token)
            if (!prefs.edit().putString(KEY_SECTION, section.toString()).commit()) return false
            ConfigMirror.request(this)
            android.util.Log.i("AdbRecovery", "Automatic ADB restore turned off by a backup restore")
            return true
        }

        /** Later reads look again at most every [RESTORE_CHECK_MS], off this thread and the lock. */
        private fun scheduleRestoreCheck() {
            val now = SystemClock.elapsedRealtime()
            if (now < nextRestoreCheckMs) return
            nextRestoreCheckMs = now + RESTORE_CHECK_MS
            try {
                restoreCheckExecutor.execute {
                    try {
                        val changed = synchronized(lock) { adoptRestoredOff() }
                        // Cancels running automatic work the same way the Settings switch does.
                        if (changed) AdbRecoveryManager.get(context).trigger(AdbRecoveryManager.Trigger.CONFIGURATION)
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            }
        }

        fun writeSection(patch: JSONObject): Boolean {
            val next = readSection()
            val keys = patch.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                next.put(key, patch.get(key))
            }
            if (!prefs.edit().putString(KEY_SECTION, next.toString()).commit()) return false
            ConfigMirror.request(this)
            return true
        }

        /**
         * Once per install: copy the unified config's section, deciding a missing owner choice.
         * One-way: an older build reads only the unified config again, which the mirror keeps
         * close to this state (an accepted trade-off on rollback).
         */
        private fun migrate() {
            val section = if (prefs.contains(KEY_SECTION)) currentSection()
            else JSONObject(sectionFromDurableRoot(UnifiedConfigManager.readDurableConfigStrict()).toString())
            if (!section.has(AUTOMATIC_RESTORE_CHOSEN)) {
                // Only an earlier opt-in or a manual recovery writes the history keys: an owner who
                // turned the switch off keeps it off wherever that shows.
                section.put(AUTOMATIC_RESTORE_CHOSEN, backupTurnsOff(section))
            }
            // A pending token stays only in the unified config: a copy here would be mirrored back
            // over a later one. The handled marker stays, so an adopted token isn't adopted again.
            section.remove(RESTORE_TURN_OFF)
            if (!prefs.edit().putString(KEY_SECTION, section.toString()).putBoolean(KEY_MIGRATED, true).commit()) {
                throw IllegalStateException("ADB recovery state could not be saved")
            }
            ConfigMirror.request(this)
        }

        companion object {
            private const val PREFS = "adb_recovery_state"
            private const val KEY_SECTION = "section"
            private const val KEY_MIGRATED = "migratedFromUnifiedConfig"
            private const val RESTORE_CHECK_MS = 10_000L
            @Volatile private var firstReadDone = false
            @Volatile private var nextRestoreCheckMs = 0L
            private val restoreCheckExecutor by lazy {
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "AdbRecoveryRestoreCheck").apply { isDaemon = true }
                }
            }

            private fun prefs(context: Context) = context.createDeviceProtectedStorageContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

            fun of(context: Context): AppStorage {
                val app = context.applicationContext ?: context
                return AppStorage(app, prefs(app))
            }

            /** The last committed section, without the store lock or a migration; null before one. */
            fun peek(context: Context): JSONObject? =
                prefs(context).getString(KEY_SECTION, null)?.let { JSONObject(it) }
        }
    }

    /** Best-effort copy of the app's section into the unified config. A failure never fails the store. */
    private object ConfigMirror {
        private const val RETRY_MS = 60_000L
        private val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "AdbRecoveryMirror").apply { isDaemon = true }
        }
        private val running = AtomicBoolean(false)
        @Volatile private var dirty = false
        /** When the last copy failed (the daemon is down), or 0 when nothing waits. */
        @Volatile private var failedAtMs = 0L

        fun request(storage: AppStorage) {
            dirty = true
            schedule(storage)
        }

        /** After a failed copy, a later read tries again, at most once a minute. */
        fun retryIfDue(storage: AppStorage) {
            val failed = failedAtMs
            if (failed != 0L && SystemClock.elapsedRealtime() - failed >= RETRY_MS) request(storage)
        }

        private fun schedule(storage: AppStorage) {
            if (!running.compareAndSet(false, true)) return
            try {
                executor.execute {
                    try {
                        while (dirty) {
                            dirty = false
                            val copied = try {
                                UnifiedConfigManager.updateSection(SECTION, storage.currentSection())
                            } catch (_: Throwable) {
                                false
                            }
                            if (!copied) {
                                failedAtMs = SystemClock.elapsedRealtime().coerceAtLeast(1L)
                                break
                            }
                            failedAtMs = 0L
                        }
                    } finally {
                        running.set(false)
                        // A change made during a successful copy goes out now; after a failure it waits.
                        if (dirty && failedAtMs == 0L) schedule(storage)
                    }
                }
            } catch (_: Throwable) {
                running.set(false)
            }
        }
    }
}
