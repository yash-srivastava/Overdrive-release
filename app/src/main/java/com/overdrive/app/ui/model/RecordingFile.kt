package com.overdrive.app.ui.model

import android.net.Uri
import com.overdrive.app.util.RecordingSizeFormatter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Represents a recorded video file.
 * SOTA: Supports both direct file access and MediaStore content URIs.
 */
data class RecordingFile(
    val file: File,
    val cameraId: Int,
    val timestamp: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val type: RecordingType,
    val contentUri: Uri? = null,  // SOTA: MediaStore content URI for cross-UID access
    // ---- v3 sidecar enrichment (item 7). Lazily populated; null on legacy clips. ----
    val peakSeverity: String? = null,    // "NOTICE" / "ALERT" / "CRITICAL"
    val peakProximity: String? = null,   // "VERY_CLOSE" / "CLOSE" / "MID" / "FAR"
    val personCount: Int = 0,
    val vehicleCount: Int = 0,
    val bikeCount: Int = 0,
    val animalCount: Int = 0,
    val heroThumbnailFile: File? = null,  // Sibling JPEG path or null
    val actorClasses: List<String> = emptyList(),  // ["person","vehicle",...] for filtering
    // ---- v3 sidecar geo enrichment ----
    val placeShortLabel: String? = null,    // "Cheras" / "Home" — chip text
    val placeMediumLabel: String? = null,   // "Cheras, Kuala Lumpur" — push body
    val placeDisplayName: String? = null,   // Long form, "Bandar Tun Razak, Cheras, KL, MY"
    val placeCountryCode: String? = null,   // ISO 3166-1 alpha-2, lowercased
    val placeSource: String? = null,        // "cache" / "nominatim" / "safezone" / "android-geocoder"
    val startLat: Double? = null,           // Recording-start GPS — used by "show on map"
    val startLng: Double? = null,
    // ---- Server-derived section header ----
    // Pre-formatted "Today" / "Yesterday" / "MMM d, yyyy" string emitted by
    // RecordingsIndex.bucketLabelFor(ts). Lets the section-header decoration
    // skip its own date math when results come from the API. Null when the
    // row originated from the direct-FS fallback path — decoration falls
    // back to its in-process grouping in that case.
    val bucketLabel: String? = null,
    // ---- Per-clip storage tag ----
    // "INTERNAL" / "SD_CARD" / "USB" — where the clip ACTUALLY landed. Set
    // server-side (RecordingsIndex via StorageManager.classifyStorageForPath)
    // and also derivable locally for the direct-FS fallback path. Surfaces the
    // silent SD→internal fallback (the SD card is bridged behind the USB power
    // rail, so cutting USB power unmounts it and clips fall back to internal).
    // Null = unknown/unclassified; the adapter omits the badge.
    val storageType: String? = null,
    // Stable server identity and action URLs. Null for direct-filesystem rows
    // and daemons predating the volume-aware v4 index.
    val recordingId: String? = null,
    /** Kept by the daemon with the watched mark. */
    val mp4Mtime: Long = 0L,
    val watched: Boolean = false,
    val videoUrl: String? = null,
    val thumbnailUrl: String? = null,
    val deleteUrl: String? = null,
    val eventUrl: String? = null,
    val available: Boolean = true,
    /** Events mode (#1656): the dashcam front videos this 360° video owns. */
    val partners: List<RecordingFile> = emptyList(),
    /** The 360° video and its dashcam front videos together (the file's size outside Events mode). */
    val eventSize: Long = sizeBytes,
    /** Event row or partner: it runs into the next event, which loses its first seconds of dashcam front with it. */
    val overlapsNext: Boolean = false,
    /** On a partner: how much later than its 360° video it starts (negative: earlier); null when unknown. */
    val offsetMs: Long? = null,
    /** A lone dashcam front video that joins its event within about a minute. */
    val pairPending: Boolean = false
) {
    val isEvent: Boolean get() = partners.isNotEmpty()

    /** What Share sends: the video, or an event's 360° video first, then its dashcam front videos. */
    val videosToShare: List<RecordingFile> get() = listOf(this) + partners

    /** On an event: how many whole seconds after the 360° video its dashcam front video starts; null when not later. */
    val frontStartsLaterSec: Int?
        get() = partners.firstOrNull()?.offsetMs?.let { (it / 1000.0).roundToInt() }?.takeIf { it >= 1 }

    // Secondary constructor for MediaStore results
    constructor(
        file: File,
        name: String,
        sizeBytes: Long,
        timestamp: Long,
        durationMs: Long,
        type: RecordingType,
        contentUri: Uri?
    ) : this(
        file = file,
        cameraId = extractCameraId(name),
        timestamp = timestamp,
        durationMs = durationMs,
        sizeBytes = sizeBytes,
        type = type,
        contentUri = contentUri
    )
    
    val name: String get() = file.name
    val path: String get() = file.absolutePath
    val playbackSource: String get() = videoUrl ?: path
    
    val formattedDate: String
        get() = SimpleDateFormat("MMM dd, yyyy", Locale.getDefault()).format(Date(timestamp))
    
    val formattedTime: String
        get() = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestamp))
    
    val formattedDuration: String
        get() {
            val seconds = durationMs / 1000
            val hours = seconds / 3600
            val minutes = (seconds % 3600) / 60
            val secs = seconds % 60
            return if (hours > 0) {
                String.format("%d:%02d:%02d", hours, minutes, secs)
            } else {
                String.format("%d:%02d", minutes, secs)
            }
        }
    
    val formattedSize: String
        get() = RecordingSizeFormatter.format(sizeBytes)
    
    enum class RecordingType {
        NORMAL,         // Regular recordings (cam_*.mp4)
        SENTRY,         // Sentry event recordings (event_*.mp4)
        PROXIMITY,      // Proximity guard recordings (proximity_*.mp4)
        OEM_DASHCAM,    // OEM forward-sensor dashcam recordings (dvr_*.mp4)
        REPLAY          // Manual instant-replay clips (replay_*.mp4)
    }
    
    companion object {
        // Parse filename like: cam1_20251224_132630.mp4, cam_20251224_132630.mp4,
        // or segmented continuations cam_20251224_132630_2.mp4. Mirrors the
        // server-side RecordingsApiHandler.CAM_PATTERN so both surfaces see
        // every clip on disk.
        private val CAM_FILENAME_PATTERN = Regex("""cam(\d+)?_(\d{8})_(\d{6})(?:_\d+)?\.mp4""")
        // Manual instant-replay clips use their own namespace so their .tmp
        // can never collide with a live cam_* segment rotation.
        private val REPLAY_FILENAME_PATTERN = Regex("""replay_(\d{8})_(\d{6})(?:_\d+)?\.mp4""")
        // event_20251224_132630.mp4 or event_20251224_132630_2.mp4
        private val EVENT_FILENAME_PATTERN = Regex("""event_(\d{8})_(\d{6})(?:_\d+)?\.mp4""")
        // proximity_20251224_132630.mp4 or proximity_20251224_132630_2.mp4
        private val PROXIMITY_FILENAME_PATTERN = Regex("""proximity_(\d{8})_(\d{6})(?:_\d+)?\.mp4""")
        // dvr_20251224_132630.mp4 or dvr_20251224_132630_2.mp4 — OEM forward-sensor dashcam
        // (dvr_p_…: opened by parked Surveillance)
        private val OEM_DASHCAM_FILENAME_PATTERN = Regex("""dvr_(?:p_)?(\d{8})_(\d{6})(?:_\d+)?\.mp4""")

        /**
         * Parses the writer's `yyyyMMdd_HHmmss` filename stamp.
         *
         * Pinned to [Locale.US] for two reasons:
         *  1. The writer (GpuMosaicRecorder, SurveillanceEngineGpu, etc.) all
         *     format with Locale.US. Reading with `getDefault()` parsed those
         *     digits through whatever calendar the user's locale defaults to
         *     — Thai locale e.g. interprets the year as Buddhist Era and
         *     produced timestamps ~543 years off, dropping every clip out of
         *     "today" and breaking single-day filters.
         *  2. SimpleDateFormat is NOT thread-safe. The scanner runs from
         *     multiple workers (RecordingsFragment + RecordingLibraryFragment +
         *     DashboardInsight). A static-shared instance corrupts under
         *     concurrent parse() calls, returning null (→ mtime fallback) or
         *     wrong years intermittently — that was the "1 clip per day"
         *     symptom. Allocating per parse is far cheaper than the surrounding
         *     disk I/O.
         */
        private fun newDateFormat(): SimpleDateFormat =
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        
        fun fromFile(file: File, type: RecordingType = RecordingType.NORMAL): RecordingFile? {
            val parsed = parseFileMetadata(file, type)
            // Tag the clip with where it actually lives, derived from its path.
            // Done once here (rather than in each per-type parser) so every
            // direct-FS row carries the storage badge, matching the API path's
            // server-side classification. Best-effort: a classifier/singleton
            // failure must never drop the row.
            return parsed?.copy(storageType = classifyStorage(file))
        }

        /** Parse file metadata without initializing the storage singleton. */
        internal fun parseFileMetadata(file: File, type: RecordingType): RecordingFile? =
            parseNamedRecording(file, type) ?: parseFallbackRecording(file, type)

        /** Classify a clip's storage volume from its path. Mirrors the
         *  server-side StorageManager.classifyStorageForPath so API rows and
         *  direct-FS fallback rows tag identically. Null on any failure. */
        private fun classifyStorage(file: File): String? {
            return try {
                com.overdrive.app.storage.StorageManager.getInstance()
                    .classifyStorageForPath(file.absolutePath)
            } catch (_: Throwable) {
                null
            }
        }
        
        /**
         * Fallback parser for .mp4 files that don't match expected patterns.
         * Uses file modification time as timestamp.
         *
         * <p>Reject files whose name prefix BELONGS to a different known type.
         * Without this guard, calling {@code fromFile(dvr_*.mp4, NORMAL)}
         * would land here (regex miss) and emit a NORMAL row for the file —
         * the SAME file would also be added by the OEM_DASHCAM scan pass,
         * producing a 2× double-count with corrupt metadata. The scanner
         * runs multiple type passes against {@code allRecordingsDirs}; only
         * fall back when the filename prefix doesn't claim a different type.
         */
        private fun parseFallbackRecording(file: File, type: RecordingType): RecordingFile? {
            if (!file.name.endsWith(".mp4")) return null

            // Reject mismatched prefixes. A file whose name claims a known
            // prefix is owned by THAT type — don't silently retag it as the
            // caller's type. Use prefix-only checks symmetrically across all
            // types: previously the cam branch additionally required
            // CAM_FILENAME_PATTERN.matches, which let malformed cam-prefixed
            // files (cam.mp4, camcorder.mp4) fall through and get tagged
            // under whichever type the scanner asked for, double-counting
            // them across the NORMAL+OEM_DASHCAM passes over allRecordingsDirs.
            val name = file.name
            val matchedPrefix = when {
                name.startsWith("cam_") || name.matches(Regex("""cam\d+_.*""")) -> RecordingType.NORMAL
                name.startsWith("replay_") -> RecordingType.REPLAY
                name.startsWith("event_") -> RecordingType.SENTRY
                name.startsWith("proximity_") -> RecordingType.PROXIMITY
                name.startsWith("dvr_") -> RecordingType.OEM_DASHCAM
                else -> null
            }
            if (matchedPrefix != null && matchedPrefix != type) {
                return null
            }

            return RecordingFile(
                file = file,
                cameraId = 0,
                timestamp = file.lastModified(),
                durationMs = 0,
                sizeBytes = file.length(),
                type = type
            )
        }
        
        /** Parse the writer's timestamp and optional camera id using the requested type. */
        private fun parseNamedRecording(file: File, type: RecordingType): RecordingFile? {
            val pattern = when (type) {
                RecordingType.NORMAL -> CAM_FILENAME_PATTERN
                RecordingType.SENTRY -> EVENT_FILENAME_PATTERN
                RecordingType.PROXIMITY -> PROXIMITY_FILENAME_PATTERN
                RecordingType.OEM_DASHCAM -> OEM_DASHCAM_FILENAME_PATTERN
                RecordingType.REPLAY -> REPLAY_FILENAME_PATTERN
            }
            val match = pattern.matchEntire(file.name) ?: return null
            // Only cam clips have an extra capture group for the camera id.
            val normal = type == RecordingType.NORMAL
            val dateGroup = if (normal) 2 else 1
            val cameraId = if (normal) match.groupValues[1].toIntOrNull() ?: 0 else 0
            val dateStr = "${match.groupValues[dateGroup]}_${match.groupValues[dateGroup + 1]}"
            val timestamp = try {
                newDateFormat().parse(dateStr)?.time ?: file.lastModified()
            } catch (e: Exception) {
                file.lastModified()
            }

            return RecordingFile(
                file = file,
                cameraId = cameraId,
                timestamp = timestamp,
                durationMs = 0,
                sizeBytes = file.length(),
                type = type
            )
        }

        /**
         * Extract camera ID from filename.
         */
        private fun extractCameraId(name: String): Int {
            val match = CAM_FILENAME_PATTERN.matchEntire(name)
            return match?.groupValues?.get(1)?.toIntOrNull() ?: 0
        }
    }
}
