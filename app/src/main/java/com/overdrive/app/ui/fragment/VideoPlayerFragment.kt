package com.overdrive.app.ui.fragment

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import com.overdrive.app.R
import com.overdrive.app.ui.util.PlayedTime
import com.overdrive.app.ui.util.PlayerCameraSwitch
import com.overdrive.app.ui.util.RecordingsApiClient
import com.overdrive.app.ui.util.WatchedClip
import com.overdrive.app.ui.view.EventTimelineView
import com.overdrive.app.ui.view.ZoomableVideoView
import com.overdrive.app.util.RecordingSizeFormatter
import com.google.android.material.button.MaterialButton
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Native video player with event timeline overlay.
 * Built on a [ZoomableVideoView] so the same MP4 (a 2x2 mosaic of the four
 * AVM cameras) can be panned/zoomed to a single quadrant for fullscreen
 * single-camera review without a re-encode.
 * Reads JSON sidecar for detection event markers on the timeline.
 *
 * Optional playlist support: callers can pass [ARG_PLAYLIST_PATHS] +
 * [ARG_PLAYLIST_TITLES] arrays plus a starting [ARG_PLAYLIST_INDEX] to enable
 * the prev/next buttons. When the playlist has 2+ entries, both buttons
 * appear in the bottom transport row and load the adjacent clip in-place
 * (no fragment recreate, no nav transition).
 */
class VideoPlayerFragment : Fragment() {

    companion object {
        private val LEGEND_PLURALS = listOf(
            "person" to R.plurals.video_player_legend_person,
            "car" to R.plurals.video_player_legend_car,
            "bike" to R.plurals.video_player_legend_bike,
            "animal" to R.plurals.video_player_legend_animal,
            "motion" to R.plurals.video_player_legend_motion,
        )
        const val ARG_VIDEO_PATH = "video_path"
        const val ARG_VIDEO_TITLE = "video_title"
        /**
         * When true, the player is hosted as a child fragment inside another
         * surface (e.g. the Recordings landscape preview pane). In inline mode:
         *   - The back button is hidden (the parent owns navigation).
         *   - No findNavController().popBackStack() / navigateUp() calls are
         *     made — those would unwind the parent's nav stack and break the
         *     host. Errors silently no-op instead of popping.
         */
        const val ARG_INLINE = "inline"
        /** Optional: parallel arrays defining a playlist for prev/next. */
        const val ARG_PLAYLIST_PATHS = "playlist_paths"
        const val ARG_PLAYLIST_TITLES = "playlist_titles"
        const val ARG_PLAYLIST_INDEX = "playlist_index"
        /** Per playlist entry: its dashcam front video ("" when none) and how much later it starts. */
        const val ARG_PLAYLIST_FRONT_PATHS = "playlist_front_paths"
        const val ARG_PLAYLIST_FRONT_OFFSETS = "playlist_front_offsets"
        /** Advanced options: the meta line names the file playing. */
        const val ARG_SHOW_FILE_NAME = "show_file_name"
        private const val FRONT_HINT_MS = 2_000L

        /** The 360° ⇄ dashcam front switch for [ordered] (the playlist, same order). */
        fun putCameraSources(args: Bundle, ordered: List<com.overdrive.app.ui.model.RecordingFile>, showFileName: Boolean) {
            args.putStringArray(ARG_PLAYLIST_FRONT_PATHS,
                ordered.map { it.partners.firstOrNull()?.playbackSource.orEmpty() }.toTypedArray())
            args.putLongArray(ARG_PLAYLIST_FRONT_OFFSETS,
                ordered.map { it.partners.firstOrNull()?.offsetMs ?: 0L }.toLongArray())
            args.putBoolean(ARG_SHOW_FILE_NAME, showFileName)
        }
        private const val ARG_WATCH_MARKS = "watch_marks"
        private val marksSent = java.util.Collections.synchronizedSet(HashSet<String>())

        /** So that [clips] (the playlist in its order, or the only clip) are marked as watched once played. */
        fun putWatchMarks(args: Bundle, clips: List<com.overdrive.app.ui.model.RecordingFile>) =
            args.putStringArray(ARG_WATCH_MARKS, clips.map(WatchedClip::toArg).toTypedArray())

        /** Clip not written by OverDrive: no event sidecar and no camera-mosaic quadrants. */
        const val ARG_EXTERNAL_SOURCE = "external_source"
        private const val SEEK_UPDATE_MS = 250L
        // SharedPreferences-backed persistence for the mute toggle.
        private const val PREFS_PLAYER = "video_player_prefs"
        private const val PREF_MUTED = "muted"
        // Persisted quadrant zoom selection. Survives clip changes so a user
        // who's been reviewing the rear camera in clip A keeps that zoom on
        // clip B without re-tapping. Value is the [ZoomableVideoView.Quadrant]
        // enum name; missing/unknown → ALL.
        private const val PREF_QUADRANT = "quadrant"
        // saved-state keys for surviving config changes (rotation, dark
        // mode toggle). Playhead + playing-state get restored so the user
        // doesn't lose their place across orientation changes.
        private const val STATE_POSITION_MS = "videoPlayer.positionMs"
        private const val STATE_WAS_PLAYING = "videoPlayer.wasPlaying"
    }

    private var inlineMode: Boolean = false
    private var externalSource: Boolean = false
    private var playlistPaths: Array<String> = emptyArray()
    private var playlistTitles: Array<String> = emptyArray()
    private var playlistIndex: Int = -1
    // Events (#1656): the dashcam front video of each entry, and the camera chosen (kept across Prev/Next).
    private var frontPaths: Array<String> = emptyArray()
    private var frontOffsets: LongArray = LongArray(0)
    private var showFileName = false
    private var wantFront = false
    private var btnCameraSource: TextView? = null
    private var tvFrontHint: TextView? = null
    private val hideFrontHint = Runnable { tvFrontHint?.visibility = View.GONE }

    private lateinit var videoView: ZoomableVideoView
    private lateinit var seekBar: SeekBar
    private lateinit var tvCurrentTime: TextView
    private lateinit var tvDuration: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvMeta: TextView
    private lateinit var tvEventInfo: TextView
    private lateinit var btnPlayPause: ImageButton
    private lateinit var btnBack: ImageButton
    private var btnPrev: ImageButton? = null
    private var btnNext: ImageButton? = null
    private var btnFullscreen: ImageButton? = null
    private var btnMute: ImageButton? = null
    private var playerLoadingContainer: View? = null
    private var playerErrorContainer: View? = null
    private var tvPlayerError: TextView? = null
    private var btnPlayerRetry: MaterialButton? = null
    private var btnPlayerErrorNext: MaterialButton? = null
    private var currentPath: String = ""
    private var currentTitle: String = ""
    private var playbackInitialized: Boolean = false

    // Quadrant selector — null on layouts without the bar (none today, but
    // the host could legitimately strip it for an embedded preview surface).
    private var quadrantBar: View? = null
    private var btnQuadrantAll: ImageButton? = null
    private var btnQuadrantFront: ImageButton? = null
    private var btnQuadrantRight: ImageButton? = null
    private var btnQuadrantRear: ImageButton? = null
    private var btnQuadrantLeft: ImageButton? = null
    private var currentQuadrant: ZoomableVideoView.Quadrant = ZoomableVideoView.Quadrant.ALL
    // Tracks the desired mute state across clip changes within this
    // fragment instance. Initial value reads from SharedPreferences (default
    // = muted) so the user's choice survives navigation. The MediaPlayer's
    // own muted state is set in setOnPreparedListener once playback starts.
    private var userPrefMuted: Boolean = true
    // Held while the player is prepared; lets us flip mute on demand from
    // the button click handler without waiting for the next prepare cycle.
    private var currentMediaPlayer: MediaPlayer? = null
    private lateinit var eventTimeline: EventTimelineView

    /**
     * Host-supplied callback driving the inline maximize affordance. The
     * fragment owns nothing about layout — it just flips its own icon and
     * tells the host "user wants fullscreen = true/false". The host then
     * animates the surrounding chrome and stretches the preview pane.
     *
     * Null => hide the button entirely (e.g. when the player isn't inline,
     * or the host doesn't want to support fullscreen). Set this BEFORE the
     * fragment's view is created if possible; updating it afterwards calls
     * [refreshFullscreenButton] to push the new visibility.
     */
    var onFullscreenToggle: ((Boolean) -> Unit)? = null
        set(value) {
            field = value
            // View may not be inflated yet during host setup — guard.
            if (view != null) refreshFullscreenButton()
        }

    /**
     * Current maximize state. The host is the source of truth for the
     * actual layout; this just mirrors what was last requested so the icon
     * + content description stay in sync. Setting it externally (e.g. when
     * the host force-collapses on back press) updates the icon without
     * invoking [onFullscreenToggle] again.
     */
    var isFullscreen: Boolean = false
        set(value) {
            field = value
            refreshFullscreenButton()
        }

    var onPlaylistItemChanged: ((String) -> Unit)? = null
    var onDurationResolved: ((String, Long) -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private var isUserSeeking = false
    private var watchMarks: Array<String> = emptyArray()
    private val played = PlayedTime(SEEK_UPDATE_MS)
    private var timelineExecutor: ExecutorService? = null
    private var timelineGeneration: Int = 0
    /** Event markers are loaded for the current clip, so scrubber taps can snap to them. */
    private var timelineHasEvents = false

    // Auto-hide overlay controls
    private var topBar: View? = null
    private var bottomControls: View? = null
    private var overlayVisible = true
    private val OVERLAY_HIDE_DELAY = 3000L

    private val hideOverlayRunnable = Runnable {
        if (videoView.isPlaying) {
            setOverlayVisible(false)
        }
    }

    private val updateRunnable = object : Runnable {
        override fun run() {
            if (!isUserSeeking && videoView.isPlaying) {
                val pos = videoView.currentPosition
                if (played.tick(pos.toLong(), videoView.duration.toLong())) markWatched()
                seekBar.progress = pos
                tvCurrentTime.text = formatTime(pos)
                eventTimeline.setPlayhead(pos.toLong())
            }
            handler.postDelayed(this, SEEK_UPDATE_MS)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_video_player, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (timelineExecutor == null || timelineExecutor?.isShutdown == true) {
            timelineExecutor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "RecordingTimeline").apply { isDaemon = true }
            }
        }

        videoView = view.findViewById(R.id.videoView)
        seekBar = view.findViewById(R.id.seekBar)
        tvCurrentTime = view.findViewById(R.id.tvCurrentTime)
        tvDuration = view.findViewById(R.id.tvDuration)
        tvTitle = view.findViewById(R.id.tvTitle)
        tvMeta = view.findViewById(R.id.tvMeta)
        tvEventInfo = view.findViewById(R.id.tvEventInfo)
        btnPlayPause = view.findViewById(R.id.btnPlayPause)
        btnBack = view.findViewById(R.id.btnBack)
        btnPrev = view.findViewById(R.id.btnPrev)
        btnNext = view.findViewById(R.id.btnNext)
        btnFullscreen = view.findViewById(R.id.btnFullscreen)
        btnMute = view.findViewById(R.id.btnMute)
        playerLoadingContainer = view.findViewById(R.id.playerLoadingContainer)
        playerErrorContainer = view.findViewById(R.id.playerErrorContainer)
        tvPlayerError = view.findViewById(R.id.tvPlayerError)
        btnPlayerRetry = view.findViewById(R.id.btnPlayerRetry)
        btnPlayerErrorNext = view.findViewById(R.id.btnPlayerErrorNext)
        quadrantBar = view.findViewById(R.id.quadrantBar)
        btnQuadrantAll = view.findViewById(R.id.btnQuadrantAll)
        btnQuadrantFront = view.findViewById(R.id.btnQuadrantFront)
        btnQuadrantRight = view.findViewById(R.id.btnQuadrantRight)
        btnQuadrantRear = view.findViewById(R.id.btnQuadrantRear)
        btnQuadrantLeft = view.findViewById(R.id.btnQuadrantLeft)
        // Restore last-chosen mute state so the user's preference carries
        // across clips and app restarts. Order of precedence (mirrors the
        // events.html web player):
        //   1. Explicit pref written by a previous mute-button tap wins.
        //   2. No explicit choice yet AND the user has audio recording
        //      enabled in unified config → default to UNMUTED (so they can
        //      actually hear the captured audio without a second tap).
        //   3. Otherwise default to muted (safer first-run experience).
        val prefs = requireContext()
            .getSharedPreferences(PREFS_PLAYER, Context.MODE_PRIVATE)
        userPrefMuted = if (prefs.contains(PREF_MUTED)) {
            prefs.getBoolean(PREF_MUTED, true)
        } else {
            !readAudioEnabledFromConfig()
        }
        refreshMuteIcon()

        // Restore persisted quadrant. ALL is the safe default for both new
        // installs and clips that pre-date this feature. The enum's name()
        // matches the persisted value exactly so a future enum-rename will
        // surface as a missing-key fallback to ALL — never a crash.
        //
        // Pre-layout setQuadrant updates the field but skips the matrix
        // paint (width/height==0). [ZoomableVideoView.onSizeChanged]
        // picks up the stored quadrant once layout completes and paints
        // the matching matrix on the first frame, so no flash.
        externalSource = arguments?.getBoolean(ARG_EXTERNAL_SOURCE, false) ?: false
        if (externalSource) {
            quadrantBar?.visibility = View.GONE
            quadrantBar = null
        }
        currentQuadrant = if (externalSource) ZoomableVideoView.Quadrant.ALL else runCatching {
            val raw = prefs.getString(PREF_QUADRANT, ZoomableVideoView.Quadrant.ALL.name)
            ZoomableVideoView.Quadrant.valueOf(raw ?: ZoomableVideoView.Quadrant.ALL.name)
        }.getOrDefault(ZoomableVideoView.Quadrant.ALL)
        videoView.setQuadrant(currentQuadrant, animate = false)
        refreshQuadrantSelection()

        eventTimeline = view.findViewById(R.id.eventTimeline)
        topBar = view.findViewById(R.id.topBar)
        bottomControls = view.findViewById(R.id.bottomControls)

        inlineMode = arguments?.getBoolean(ARG_INLINE, false) ?: false

        // Optional playlist for prev/next.
        playlistPaths = arguments?.getStringArray(ARG_PLAYLIST_PATHS) ?: emptyArray()
        playlistTitles = arguments?.getStringArray(ARG_PLAYLIST_TITLES) ?: emptyArray()
        playlistIndex = arguments?.getInt(ARG_PLAYLIST_INDEX, -1) ?: -1
        watchMarks = arguments?.getStringArray(ARG_WATCH_MARKS) ?: emptyArray()
        frontPaths = arguments?.getStringArray(ARG_PLAYLIST_FRONT_PATHS) ?: emptyArray()
        frontOffsets = arguments?.getLongArray(ARG_PLAYLIST_FRONT_OFFSETS) ?: LongArray(0)
        showFileName = arguments?.getBoolean(ARG_SHOW_FILE_NAME, false) ?: false
        btnCameraSource = view.findViewById(R.id.btnCameraSource)
        tvFrontHint = view.findViewById(R.id.tvFrontHint)
        btnCameraSource?.setOnClickListener { toggleCamera() }

        // A landscape inline player can be restored before its portrait host
        // removes it. The portrait layout provides a zero-size container only
        // to satisfy FragmentManager restoration; never prepare or start media
        // unless the real landscape two-pane host exists.
        if (inlineMode &&
            parentFragment?.view?.findViewById<View>(R.id.twoPaneBody) == null) {
            btnBack.visibility = View.GONE
            btnPlayPause.visibility = View.GONE
            playerLoadingContainer?.visibility = View.GONE
            quadrantBar?.visibility = View.GONE
            topBar?.visibility = View.GONE
            bottomControls?.visibility = View.GONE
            return
        }

        val initialPath = arguments?.getString(ARG_VIDEO_PATH) ?: run {
            // In inline mode we must NOT pop the parent's nav stack — just
            // bail out quietly (the host can decide what to render instead).
            if (!inlineMode) findNavController().popBackStack()
            return
        }
        // If the initial path is in the playlist, sync the index.
        if (playlistIndex < 0 && playlistPaths.isNotEmpty()) {
            playlistIndex = playlistPaths.indexOf(initialPath)
        }
        val initialTitle = arguments?.getString(ARG_VIDEO_TITLE) ?: File(initialPath).name

        // In inline mode the parent screen owns navigation, so suppress our
        // own back affordance.
        if (inlineMode) {
            btnBack.visibility = View.GONE
        }

        // Read playhead + playing intent stashed across config changes
        // (rotation, dark mode, etc). Don't apply yet — loadVideo calls
        // setVideoURI which resets the resume policy. Apply right after
        // the URI is set, while the prepare is still in flight.
        val restorePositionMs = savedInstanceState?.getInt(STATE_POSITION_MS, 0) ?: 0
        val restoreWasPlaying = savedInstanceState?.getBoolean(STATE_WAS_PLAYING, true) ?: true

        loadVideo(initialPath, initialTitle)

        if (restorePositionMs > 0 || !restoreWasPlaying) {
            videoView.primeResume(restorePositionMs, restoreWasPlaying)
        }

        setupControls()
        setupOverlayAutoHide()

        updatePrevNextVisibility()
        refreshFullscreenButton()
        renderCameraSource()
    }

    private fun loadVideo(path: String, title: String) {
        currentPath = path
        currentTitle = title
        tvTitle.text = title
        // File size meta
        val file = File(path)
        val size = if (file.exists()) RecordingSizeFormatter.format(tvMeta.context, file.length()) else null
        val name = if (showFileName) Uri.parse(path).lastPathSegment ?: file.name else null
        tvMeta.text = listOfNotNull(size, name).joinToString(" · ")

        // The clip's lens tag arrives with its sidecar (loadEventTimeline).
        videoView.resetLensDewarp()
        setupVideoPlayer(path)
        loadEventTimeline(path)
    }

    /** Either camera counts for the clip. */
    private fun markWatched() {
        val index = playlistIndex.coerceAtLeast(0)
        if (currentPath != playlistPaths.getOrElse(index) { currentPath } && currentPath != frontFor(index)) return
        val mark = watchMarks.getOrElse(index) { "" }
        val clip = WatchedClip.fromArg(mark) ?: return
        if (!marksSent.add(mark)) return
        Thread({
            // The index can be busy for a moment: same delays as the web player. Then the next viewing tries again.
            val saved = longArrayOf(0, 1_000, 2_000, 4_000).any { wait ->
                Thread.sleep(wait)
                RecordingsApiClient.markWatched(clip)
            }
            if (!saved) marksSent.remove(mark)
        }, "ClipWatched").start()
    }

    private fun frontFor(index: Int): String? = frontPaths.getOrNull(index)?.takeIf { it.isNotEmpty() }

    private val playingFront: Boolean get() = wantFront && frontFor(playlistIndex) != null

    /** The chip shows the camera on screen; the quadrant bar only means something on the 360° mosaic. */
    private fun renderCameraSource() {
        val chip = btnCameraSource ?: return
        val front = playingFront
        chip.visibility = if (frontFor(playlistIndex) != null) View.VISIBLE else View.GONE
        chip.setText(if (front) R.string.timeline_source_oem else R.string.timeline_source_mosaic)
        if (front) quadrantBar?.visibility = View.GONE
        else if (overlayVisible) quadrantBar?.visibility = View.VISIBLE
        videoView.setQuadrant(if (front) ZoomableVideoView.Quadrant.ALL else currentQuadrant, animate = false)
    }

    /** Same moment on the other camera, keeping play/pause; before the dashcam front video starts, a 2 s hint. */
    private fun toggleCamera() {
        val front = frontFor(playlistIndex) ?: return
        val toFront = !playingFront
        val target = PlayerCameraSwitch.target(toFront, videoView.currentPosition.toLong(),
            frontOffsets.getOrElse(playlistIndex) { 0L })
        val playing = videoView.isPlaying
        wantFront = toFront
        handler.removeCallbacks(updateRunnable)
        loadVideo(if (toFront) front else playlistPaths[playlistIndex], currentTitle)
        // Paused, the player paints no frame without a seek, and 0 skips it: 1 ms paints the first frame.
        videoView.primeResume(target.positionMs.toInt().coerceAtLeast(if (playing) 0 else 1), playing)
        // Paused, updateRunnable does not run: show the new position now.
        seekBar.progress = target.positionMs.toInt()
        tvCurrentTime.text = formatTime(target.positionMs.toInt())
        renderCameraSource()
        handler.removeCallbacks(hideFrontHint)
        tvFrontHint?.let { hint ->
            hint.visibility = if (target.hintSec > 0) View.VISIBLE else View.GONE
            if (target.hintSec > 0) {
                hint.text = getString(R.string.player_front_starts_later, target.hintSec)
                handler.postDelayed(hideFrontHint, FRONT_HINT_MS)
            }
        }
        scheduleOverlayHide()
    }

    /**
     * Sync the maximize button's visibility, icon, and content description
     * to the current host capability ([onFullscreenToggle]) and state
     * ([isFullscreen]). Cheap to call; safe before the view is bound (no-op).
     */
    private fun refreshFullscreenButton() {
        val btn = btnFullscreen ?: return
        // Inline, the preview header carries the title; maximised or full screen, the overlay does.
        val titleVisibility = if (!inlineMode || isFullscreen) View.VISIBLE else View.GONE
        tvTitle.visibility = titleVisibility
        tvMeta.visibility = titleVisibility
        if (onFullscreenToggle == null) {
            btn.visibility = View.GONE
            return
        }
        btn.visibility = View.VISIBLE
        if (isFullscreen) {
            btn.setImageResource(R.drawable.ic_fullscreen_exit)
            btn.contentDescription = getString(R.string.cd_player_minimize)
        } else {
            btn.setImageResource(R.drawable.ic_fullscreen)
            btn.contentDescription = getString(R.string.cd_player_maximize)
        }
    }

    private fun updatePrevNextVisibility() {
        val show = playlistPaths.size >= 2 && playlistIndex >= 0
        btnPrev?.visibility = if (show) View.VISIBLE else View.GONE
        btnNext?.visibility = if (show) View.VISIBLE else View.GONE
        btnPrev?.isEnabled = show && playlistIndex > 0
        btnPrev?.alpha = if (btnPrev?.isEnabled == true) 1f else 0.4f
        btnNext?.isEnabled = show && playlistIndex >= 0 && playlistIndex < playlistPaths.size - 1
        btnNext?.alpha = if (btnNext?.isEnabled == true) 1f else 0.4f
    }

    private fun jumpTo(newIndex: Int) {
        if (newIndex < 0 || newIndex >= playlistPaths.size) return
        playlistIndex = newIndex
        // Tear down current playback before loading the next URI to avoid
        // a brief frame of the previous clip flashing behind the new one.
        handler.removeCallbacks(updateRunnable)
        videoView.stopPlayback()
        seekBar.progress = 0
        tvCurrentTime.text = getString(R.string.player_time_zero)

        val path = playlistPaths[newIndex]
        val title = playlistTitles.getOrNull(newIndex) ?: File(path).name
        loadVideo(if (wantFront) frontFor(newIndex) ?: path else path, title)
        renderCameraSource()
        onPlaylistItemChanged?.invoke(path)
        // Keep the host's index in sync so its onPlay-from-list also tracks.
        // Update arguments so config-change (rotation) restores the right
        // entry rather than the original starting one.
        arguments?.apply {
            putString(ARG_VIDEO_PATH, path)
            putString(ARG_VIDEO_TITLE, title)
            putInt(ARG_PLAYLIST_INDEX, newIndex)
        }
        updatePrevNextVisibility()
        // Make sure the controls are visible during a transition so the user
        // can chain another prev/next quickly.
        setOverlayVisible(true)
        scheduleOverlayHide()
    }

    /**
     * Switch to [target] and persist the selection so the next clip /
     * relaunch honors it. The transform animation is owned by the
     * ZoomableVideoView itself; this method just drives the icon highlight
     * + persistence + auto-hide reset.
     *
     * Tap-to-toggle: tapping the active quadrant returns to ALL. Mirrors
     * the events.html behavior so the surfaces feel identical.
     */
    private fun selectQuadrant(target: ZoomableVideoView.Quadrant) {
        val resolved = if (target == currentQuadrant && target != ZoomableVideoView.Quadrant.ALL) {
            ZoomableVideoView.Quadrant.ALL
        } else target
        if (resolved == currentQuadrant) return
        currentQuadrant = resolved
        videoView.setQuadrant(resolved, animate = true)
        refreshQuadrantSelection()
        if (!externalSource) runCatching {
            requireContext()
                .getSharedPreferences(PREFS_PLAYER, Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_QUADRANT, resolved.name)
                .apply()
        }
        if (overlayVisible && videoView.isPlaying) scheduleOverlayHide()
    }

    /**
     * Repaint the quadrant icon row so the active button is fully opaque
     * and the rest are dimmed. Cheaper than swapping background drawables
     * and avoids inconsistencies with our drawable selectors.
     */
    private fun refreshQuadrantSelection() {
        val map = listOf(
            btnQuadrantAll to ZoomableVideoView.Quadrant.ALL,
            btnQuadrantFront to ZoomableVideoView.Quadrant.FRONT,
            btnQuadrantRight to ZoomableVideoView.Quadrant.RIGHT,
            btnQuadrantRear to ZoomableVideoView.Quadrant.REAR,
            btnQuadrantLeft to ZoomableVideoView.Quadrant.LEFT
        )
        for ((btn, q) in map) {
            btn ?: continue
            btn.alpha = if (q == currentQuadrant) 1f else 0.55f
            btn.isSelected = q == currentQuadrant
        }
    }

    /**
     * Swap the quadrant-selector glyphs to match the clip's composition
     * layout. STANDARD clips use the 2x2 mosaic-map icons; DASHCAM clips use
     * the dashcam-map icons (full-width front band over three lower thirds) so
     * each button visually maps to where its camera actually sits in the
     * frame. The zoom REGIONS are already layout-aware (see
     * ZoomableVideoView.regionFor); this keeps the icons honest about which
     * camera each button selects. Called wherever videoView.setLayout() runs.
     */
    private fun applyQuadrantLayoutIcons(layout: ZoomableVideoView.Layout) {
        val dashcam = layout == ZoomableVideoView.Layout.DASHCAM
        btnQuadrantAll?.setImageResource(
            if (dashcam) R.drawable.ic_dashcam_all else R.drawable.ic_quadrant_all)
        btnQuadrantFront?.setImageResource(
            if (dashcam) R.drawable.ic_dashcam_front else R.drawable.ic_quadrant_front)
        btnQuadrantRight?.setImageResource(
            if (dashcam) R.drawable.ic_dashcam_right else R.drawable.ic_quadrant_right)
        btnQuadrantRear?.setImageResource(
            if (dashcam) R.drawable.ic_dashcam_rear else R.drawable.ic_quadrant_rear)
        btnQuadrantLeft?.setImageResource(
            if (dashcam) R.drawable.ic_dashcam_left else R.drawable.ic_quadrant_left)
    }

    /**
     * Read the recording.audioEnabled flag from UnifiedConfigManager so the
     * mute default for first-ever playback can mirror whether the user has
     * audio recording on. Best-effort: any exception or missing section
     * yields false (= keep the muted default).
     */
    private fun readAudioEnabledFromConfig(): Boolean {
        return try {
            val recCfg = com.overdrive.app.config.UnifiedConfigManager.loadConfig()
                .optJSONObject("recording")
            recCfg?.optBoolean("audioEnabled", false) ?: false
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Apply the current userPrefMuted state to a MediaPlayer. The public
     * API only exposes setVolume(left, right) — there's no setMuted — so
     * we volume-zero. Audio comes back to full when toggled off; we don't
     * preserve a partial volume because the player UI has no separate
     * volume slider, just on/off.
     */
    private fun applyMuteToPlayer(mp: MediaPlayer) {
        try {
            if (userPrefMuted) {
                mp.setVolume(0f, 0f)
            } else {
                mp.setVolume(1f, 1f)
            }
        } catch (e: IllegalStateException) {
            // MediaPlayer in an invalid state (rare race during teardown);
            // the next setup cycle will pick up the preference.
        }
    }

    /**
     * Repaint the mute button to reflect userPrefMuted. Called from
     * onViewCreated after restoring the pref and from the click handler.
     */
    private fun refreshMuteIcon() {
        val btn = btnMute ?: return
        if (userPrefMuted) {
            btn.setImageResource(R.drawable.ic_volume_off)
            btn.contentDescription = getString(R.string.cd_player_unmute)
        } else {
            btn.setImageResource(R.drawable.ic_volume_on)
            btn.contentDescription = getString(R.string.cd_player_mute_audio)
        }
    }

    /** Position in the clip while it plays, else -1 (the List hands a playing clip on to the timeline). */
    fun playingPositionMs(): Long =
        if (::videoView.isInitialized && view != null && videoView.isPlaying) videoView.currentPosition.toLong() else -1L

    private fun refreshPlayPauseButton(isPlaying: Boolean) {
        btnPlayPause.setImageResource(
            if (isPlaying) R.drawable.rec_ic_pause
            else R.drawable.rec_ic_play
        )
        btnPlayPause.contentDescription = getString(
            if (isPlaying) R.string.cd_pause else R.string.cd_play
        )
    }

    private fun setupVideoPlayer(path: String) {
        // Drop the stale MediaPlayer reference BEFORE setVideoURI tears down
        // the previous one. ZoomableVideoView releases the old player
        // internally on setVideoURI; without this clear, jumpTo() leaves
        // currentMediaPlayer pointing at a released instance until the new
        // prepare callback fires, which would route mute toggles to a dead
        // player.
        currentMediaPlayer = null
        playbackInitialized = true
        showBuffering()
        val source = Uri.parse(path)
        videoView.setVideoURI(
            if (source.scheme == null) Uri.fromFile(File(path)) else source
        )

        videoView.setOnPreparedListener { mp ->
            hidePlaybackState()
            val duration = videoView.duration
            seekBar.max = duration
            tvDuration.text = formatTime(duration)
            eventTimeline.setPlayhead(seekBar.progress.toLong()) // 0, or the position a camera switch primed
            if (duration > 0) onDurationResolved?.invoke(path, duration.toLong())

            mp.isLooping = false
            currentMediaPlayer = mp
            // Apply user's persisted mute preference. setVolume(0,0) is the
            // canonical way to mute a MediaPlayer — there's no setMuted on
            // the public API. Done before start() so the first frame's
            // audio is silent if the user wants it that way.
            applyMuteToPlayer(mp)
            // Honor the user's pre-background play state. shouldAutoResume()
            // returns true on first-clip prepare (default) and on returns
            // where the user was playing before backgrounding; false when
            // they had explicitly paused. Without this gate every resume
            // unconditionally restarted playback, silently overriding
            // intentional pauses.
            if (videoView.shouldAutoResume()) {
                videoView.start()
                refreshPlayPauseButton(true)
                played.reset()
                handler.post(updateRunnable)
                scheduleOverlayHide()
            } else {
                refreshPlayPauseButton(false)
                setOverlayVisible(true)
            }
        }

        videoView.setOnCompletionListener {
            // The end of a short clip comes between two ticks.
            val end = videoView.duration.toLong()
            if (played.tick(end, end)) markWatched()
            refreshPlayPauseButton(false)
            handler.removeCallbacks(updateRunnable)
            handler.removeCallbacks(hideOverlayRunnable)
            setOverlayVisible(true)
            // Drop the now-finished MediaPlayer so a stray mute-toggle tap
            // between completion and the next prepare doesn't reach into a
            // released instance. The new prepared listener resets it.
            currentMediaPlayer = null
            // Auto-advance to the next clip so the user can review a run of
            // clips without tapping between each. Callers build the playlist in
            // chronological order (oldest->newest), so index+1 is the NEWER
            // clip even though the library lists newest-first.
            val nextIdx = playlistIndex + 1
            if (playlistPaths.isNotEmpty() && nextIdx in playlistPaths.indices) {
                jumpTo(nextIdx)
            }
        }

        videoView.setOnErrorListener { _, what, extra ->
            android.util.Log.e("VideoPlayer", "Error: what=$what extra=$extra")
            showPlaybackError()
            true
        }
    }

    private fun setupControls() {
        btnBack.setOnClickListener {
            if (!inlineMode) findNavController().popBackStack()
        }

        btnPlayPause.setOnClickListener {
            if (videoView.isPlaying) {
                videoView.pause()
                refreshPlayPauseButton(false)
                handler.removeCallbacks(hideOverlayRunnable)
                handler.removeCallbacks(updateRunnable)
            } else {
                videoView.start()
                refreshPlayPauseButton(true)
                handler.removeCallbacks(updateRunnable)
                played.reset()
                handler.post(updateRunnable)
                scheduleOverlayHide()
            }
        }

        btnPrev?.setOnClickListener {
            if (playlistIndex > 0) jumpTo(playlistIndex - 1)
        }
        btnNext?.setOnClickListener {
            if (playlistIndex >= 0 && playlistIndex < playlistPaths.size - 1) {
                jumpTo(playlistIndex + 1)
            }
        }
        btnPlayerRetry?.setOnClickListener {
            if (currentPath.isNotEmpty()) loadVideo(currentPath, currentTitle)
        }
        btnPlayerErrorNext?.setOnClickListener {
            val next = playlistIndex + 1
            if (next in playlistPaths.indices) jumpTo(next)
        }

        btnQuadrantAll?.setOnClickListener { selectQuadrant(ZoomableVideoView.Quadrant.ALL) }
        btnQuadrantFront?.setOnClickListener { selectQuadrant(ZoomableVideoView.Quadrant.FRONT) }
        btnQuadrantRight?.setOnClickListener { selectQuadrant(ZoomableVideoView.Quadrant.RIGHT) }
        btnQuadrantRear?.setOnClickListener { selectQuadrant(ZoomableVideoView.Quadrant.REAR) }
        btnQuadrantLeft?.setOnClickListener { selectQuadrant(ZoomableVideoView.Quadrant.LEFT) }

        btnMute?.setOnClickListener {
            userPrefMuted = !userPrefMuted
            // Persist immediately so a crash / process death between now and
            // onPause doesn't lose the user's choice.
            requireContext()
                .getSharedPreferences(PREFS_PLAYER, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(PREF_MUTED, userPrefMuted)
                .apply()
            currentMediaPlayer?.let { applyMuteToPlayer(it) }
            refreshMuteIcon()
            // Reset auto-hide so the user sees the icon flip before the
            // chrome fades.
            if (overlayVisible && videoView.isPlaying) scheduleOverlayHide()
        }

        btnFullscreen?.setOnClickListener {
            // Optimistically flip the icon — the host's animated swap takes
            // ~250ms, and waiting for the round-trip would feel laggy. If the
            // host rejects (e.g. back press while transitioning), it'll
            // re-set isFullscreen which triggers refreshFullscreenButton().
            val target = !isFullscreen
            isFullscreen = target
            onFullscreenToggle?.invoke(target)
            // Reset the auto-hide timer so the user can take a second look at
            // the now-expanded view before the chrome fades.
            if (overlayVisible && videoView.isPlaying) scheduleOverlayHide()
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    tvCurrentTime.text = formatTime(progress)
                    eventTimeline.setPlayhead(progress.toLong())
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                isUserSeeking = true
                played.reset()
            }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                isUserSeeking = false
                videoView.seekTo(sb?.progress ?: 0)
            }
        })

        eventTimeline.setOnSeekRequestedListener { positionMs ->
            if (videoView.duration > 0) {
                val target = positionMs.coerceIn(0L, videoView.duration.toLong()).toInt()
                played.reset()
                videoView.seekTo(target)
                seekBar.progress = target
                tvCurrentTime.text = formatTime(target)
            }
        }
        installTimelineTapRouting()
        eventTimeline.setOnEventSelectedListener { event ->
            tvEventInfo.text = getString(
                R.string.video_timeline_selected,
                event.type,
                formatTime(event.startMs.toInt())
            )
        }
    }

    /**
     * The scrubber sits over the event band. Drags scrub; taps go to the band, which snaps to a
     * nearby event or else seeks to the tapped point, as a scrubber tap would.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun installTimelineTapRouting() {
        val touchSlop = ViewConfiguration.get(requireContext()).scaledTouchSlop
        var downX = 0f
        var dragging = false
        var routed = false
        seekBar.setOnTouchListener { bar, event ->
            // Routing is fixed per gesture so a timeline load mid-touch cannot split it.
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                routed = timelineHasEvents
                downX = event.x
                dragging = false
            }
            if (!routed) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> Unit
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && kotlin.math.abs(event.x - downX) > touchSlop) {
                        dragging = true
                        val down = MotionEvent.obtain(event)
                        down.action = MotionEvent.ACTION_DOWN
                        down.setLocation(downX, event.y)
                        bar.onTouchEvent(down)
                        down.recycle()
                    }
                    if (dragging) bar.onTouchEvent(event)
                }
                MotionEvent.ACTION_UP -> {
                    when {
                        dragging -> bar.onTouchEvent(event)
                        eventTimeline.hasEventNear(event.x + bar.left - eventTimeline.left) ->
                            forwardTapToTimeline(bar, event)
                        // No event nearby: the scrubber seeks on the media's own time scale.
                        else -> tapSeekBar(bar, event)
                    }
                    dragging = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) bar.onTouchEvent(event)
                    dragging = false
                }
                else -> {
                    if (dragging) bar.onTouchEvent(event)
                }
            }
            true
        }
    }

    private fun tapSeekBar(bar: View, up: MotionEvent) {
        val down = MotionEvent.obtain(up.downTime, up.downTime, MotionEvent.ACTION_DOWN, up.x, up.y, 0)
        bar.onTouchEvent(down)
        bar.onTouchEvent(up)
        down.recycle()
    }

    private fun forwardTapToTimeline(bar: View, up: MotionEvent) {
        val x = up.x + bar.left - eventTimeline.left
        val y = eventTimeline.height / 2f
        val down = MotionEvent.obtain(up.downTime, up.downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        val release = MotionEvent.obtain(up.downTime, up.eventTime, MotionEvent.ACTION_UP, x, y, 0)
        eventTimeline.onTouchEvent(down)
        eventTimeline.onTouchEvent(release)
        down.recycle()
        release.recycle()
    }

    private fun setupOverlayAutoHide() {
        // Single tap on the video = toggle the chrome (overlay auto-hide).
        // The TextureView's GestureDetector dispatches single-tap-confirmed
        // -> performClick(), so a double-tap doesn't accidentally also
        // toggle the chrome between the two taps.
        videoView.setOnClickListener {
            if (overlayVisible) {
                setOverlayVisible(false)
            } else {
                setOverlayVisible(true)
                scheduleOverlayHide()
            }
        }
        // Double-tap = zoom into the tapped quadrant (or reset to ALL when
        // already zoomed). Mirrors the events.html web player behavior.
        videoView.setOnDoubleTapListener { target ->
            selectQuadrant(target)
        }
    }

    private fun setOverlayVisible(visible: Boolean) {
        if (!visible && isTouchExplorationEnabled()) return
        overlayVisible = visible
        val duration = 250L
        // Every chrome surface fades together — top bar, quadrant selector,
        // bottom controls. quadrantBar joining this group is intentional:
        // the user shouldn't see "switch camera" handles floating over a
        // playing-but-controls-hidden video.
        val chrome = listOfNotNull(
            topBar,
            quadrantBar.takeIf { !playingFront },
            bottomControls,
            btnPlayPause.takeIf { !visible || playButtonAllowed() }
        )
        if (visible) {
            for (v in chrome) {
                v.animate().cancel()
                v.visibility = View.VISIBLE
                v.alpha = 0f
                v.animate().alpha(1f).setDuration(duration).start()
            }
        } else {
            for (v in chrome) {
                v.animate().cancel()
                v.animate().alpha(0f).setDuration(duration)
                    .withEndAction { v.visibility = View.GONE }
                    .start()
            }
        }
    }

    private fun scheduleOverlayHide() {
        handler.removeCallbacks(hideOverlayRunnable)
        if (isTouchExplorationEnabled()) {
            setOverlayVisible(true)
            return
        }
        handler.postDelayed(hideOverlayRunnable, OVERLAY_HIDE_DELAY)
    }

    private fun isTouchExplorationEnabled(): Boolean {
        val manager = context?.getSystemService(Context.ACCESSIBILITY_SERVICE)
            as? AccessibilityManager
        return manager?.isTouchExplorationEnabled == true
    }

    private fun showBuffering() {
        playerLoadingContainer?.visibility = View.VISIBLE
        playerErrorContainer?.visibility = View.GONE
        syncPlayButton()
    }

    private fun hidePlaybackState() {
        playerLoadingContainer?.visibility = View.GONE
        playerErrorContainer?.visibility = View.GONE
        syncPlayButton()
    }

    /** The centred play button gives way to the buffering spinner and the error card. */
    private fun playButtonAllowed(): Boolean =
        playerLoadingContainer?.visibility != View.VISIBLE &&
            playerErrorContainer?.visibility != View.VISIBLE

    private fun syncPlayButton() {
        btnPlayPause.animate().cancel()
        btnPlayPause.alpha = 1f
        btnPlayPause.visibility =
            if (overlayVisible && playButtonAllowed()) View.VISIBLE else View.GONE
    }

    private fun showPlaybackError() {
        handler.removeCallbacks(updateRunnable)
        handler.removeCallbacks(hideOverlayRunnable)
        currentMediaPlayer = null
        playerLoadingContainer?.visibility = View.GONE
        playerErrorContainer?.visibility = View.VISIBLE
        syncPlayButton()
        // #1780: this player can only use the hardware decoder, which recording may be holding.
        tvPlayerError?.text = getString(R.string.video_player_error_title) + "\n" +
            getString(R.string.video_player_error_decoder_hint)
        val canAdvance = playlistIndex >= 0 && playlistIndex < playlistPaths.lastIndex
        btnPlayerErrorNext?.visibility = if (canAdvance) View.VISIBLE else View.GONE
        refreshPlayPauseButton(false)
        setOverlayVisible(true)
    }

    /**
     * Load the JSON sidecar (event_YYYYMMDD_HHMMSS.json) for timeline markers.
     */
    private fun loadEventTimeline(videoPath: String) {
        val generation = ++timelineGeneration
        timelineHasEvents = false
        val executor = timelineExecutor ?: return
        executor.execute {
            val result = try {
                // The sidecar lookup below would read a non-.mp4 external clip itself as JSON.
                val jsonText = if (externalSource) {
                    null
                } else if (videoPath.startsWith("http://") ||
                    videoPath.startsWith("https://")
                ) {
                    com.overdrive.app.ui.util.RecordingsApiClient
                        .fetchTimelineForVideo(videoPath)
                } else {
                    val jsonFile = File(videoPath.replace(".mp4", ".json"))
                    jsonFile.takeIf(File::exists)?.readText()
                }
                parseTimeline(jsonText)
            } catch (e: Exception) {
                android.util.Log.e("VideoPlayer", "Timeline load failed: ${e.message}")
                TimelineResult.empty()
            }

            handler.post {
                if (!isAdded ||
                    view == null ||
                    generation != timelineGeneration ||
                    currentPath != videoPath
                ) {
                    return@post
                }
                videoView.setLayout(result.layout)
                videoView.setLensDewarp(result.lens)
                applyQuadrantLayoutIcons(result.layout)
                eventTimeline.setEvents(result.events, result.durationMs)
                timelineHasEvents = result.events.isNotEmpty() && result.durationMs > 0
                tvEventInfo.text = if (result.legend.isNotEmpty()) {
                    result.legend
                } else {
                    getString(R.string.video_player_no_events)
                }
            }
        }
    }

    private fun parseTimeline(jsonText: String?): TimelineResult {
        if (jsonText.isNullOrBlank()) return TimelineResult.empty()
        val json = JSONObject(jsonText)
        val layout = if ("dashcam" == json.optString("layout", "standard")) {
            ZoomableVideoView.Layout.DASHCAM
        } else {
            ZoomableVideoView.Layout.STANDARD
        }
        val durationMs = json.optLong("durationMs", 0)
        val eventsArray = json.optJSONArray("events")
        val events = mutableListOf<EventTimelineView.TimelineEvent>()
        if (eventsArray != null) {
            for (i in 0 until eventsArray.length()) {
                val event = eventsArray.getJSONObject(i)
                events.add(
                    EventTimelineView.TimelineEvent(
                        startMs = event.getLong("start"),
                        endMs = event.getLong("end"),
                        type = event.optString("type", "motion"),
                        confidence = event.optDouble("maxConf", 0.0).toFloat(),
                    )
                )
            }
        }
        val lens = com.overdrive.app.ui.view.PlaybackDewarp.specFor(json)
        val stats = json.optJSONObject("stats")
        val legend = buildString {
            val res = context?.resources
            if (stats != null && res != null) {
                val parts = mutableListOf<String>()
                for ((key, id) in LEGEND_PLURALS) {
                    stats.optInt(key, 0).takeIf { it > 0 }?.let { parts.add(res.getQuantityString(id, it, it)) }
                }
                append(parts.joinToString(" · "))
            }
        }
        return TimelineResult(layout, events, durationMs, legend, lens)
    }

    private data class TimelineResult(
        val layout: ZoomableVideoView.Layout,
        val events: List<EventTimelineView.TimelineEvent>,
        val durationMs: Long,
        val legend: String,
        val lens: com.overdrive.app.ui.view.PlaybackDewarp.Spec? = null,
    ) {
        companion object {
            fun empty() = TimelineResult(
                ZoomableVideoView.Layout.STANDARD,
                emptyList(),
                0L,
                "",
            )
        }
    }

    private fun formatTime(ms: Int): String {
        val totalSec = ms / 1000
        val min = totalSec / 60
        val sec = totalSec % 60
        return "$min:${sec.toString().padStart(2, '0')}"
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(updateRunnable)
        if (!playbackInitialized) return
        // Snapshot playing-state BEFORE pausing so the resume-after-
        // background path knows whether to auto-start on re-prepare. Order
        // matters: pause() flips isPlaying to false, so a snapshot taken
        // after would always read false.
        videoView.snapshotPlayingState()
        if (videoView.isPlaying) videoView.pause()
    }

    override fun onResume() {
        super.onResume()
        if (!playbackInitialized ||
            !::videoView.isInitialized ||
            videoView.duration <= 0 ||
            !videoView.shouldAutoResume() ||
            videoView.isPlaying
        ) {
            return
        }
        videoView.start()
        refreshPlayPauseButton(true)
        played.reset()
        handler.post(updateRunnable)
        scheduleOverlayHide()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Persist playhead + playing intent across config changes.
        //
        // Read BEFORE any teardown — by the time onDestroyView runs, the
        // MediaPlayer has been released and currentPosition reads 0.
        //
        // The Android lifecycle invokes onPause() BEFORE onSaveInstanceState,
        // and our onPause unconditionally pauses the player. So a literal
        // `videoView.isPlaying` check here always reads false — the
        // user's pre-rotation playing intent would be silently dropped.
        // [shouldAutoResume] returns the value snapshotPlayingState()
        // captured in onPause BEFORE the pause() call, which is the
        // truthful pre-pause state.
        if (playbackInitialized && videoView.duration > 0) {
            outState.putInt(STATE_POSITION_MS, videoView.currentPosition)
            outState.putBoolean(STATE_WAS_PLAYING, videoView.shouldAutoResume())
        }
    }

    override fun onDestroyView() {
        timelineGeneration += 1
        timelineExecutor?.shutdownNow()
        timelineExecutor = null
        handler.removeCallbacks(updateRunnable)
        handler.removeCallbacks(hideOverlayRunnable)
        if (playbackInitialized) videoView.stopPlayback()
        playbackInitialized = false
        super.onDestroyView()
    }
}
