package com.overdrive.app.ui.fragment

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.core.view.doOnLayout
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.overdrive.app.ui.adapter.RecordingAdapter
import com.overdrive.app.ui.model.RecordingFile
import com.overdrive.app.ui.util.RecordingScanner
import com.overdrive.app.ui.util.RecordingSectionHeaderDecoration
import com.overdrive.app.ui.util.RecordingLibraryFilterState
import com.overdrive.app.ui.util.RecordingsApiClient
import com.overdrive.app.ui.util.SafeKeepClipClient
import com.overdrive.app.ui.widget.AppToast
import com.overdrive.app.ui.widget.Skeleton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.overdrive.app.R
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Recording list hosted by RecordingsFragment, which owns date and filter controls. */
class RecordingLibraryFragment : Fragment() {

    companion object {
        private const val TAG = "RecordingLibrary"

        /**
         * Initial delay for warming-state poll (first retry). Doubles per
         * attempt up to {@link #WARMING_POLL_CAP_MS}.
         */
        private const val WARMING_POLL_INITIAL_MS: Long = 2_000L
        /** Hard cap so we never sleep more than 10 s between probes. */
        private const val WARMING_POLL_CAP_MS: Long = 10_000L
        /**
         * Max shift exponent — at 2 s base this still saturates the cap.
         * Prevents `Long << attempt` from rolling over on extreme attempt
         * counts (only matters if the warmup never finishes).
         */
        private const val WARMING_POLL_MAX_ATTEMPTS_FOR_BACKOFF = 8
        private const val STATE_SELECT_MODE = "recording_library.select_mode"
        private const val STATE_SELECTED_PATHS = "recording_library.selected_paths"
        private const val STATE_SELECT_ALL_PENDING = "recording_library.select_all_pending"

        /** SafeKeep pill refresh cadence while a visible clip is uploading / queued / waiting. */
        private const val SAFEKEEP_POLL_MS = 4_000L
        /** Re-read shortly after Upload now / Lock so the pill reflects the action. */
        private const val SAFEKEEP_ACTION_REFRESH_MS = 800L
        /** A ⋮ menu re-reads a clip's SafeKeep state older than this (in flight / settled), waiting at most WAIT. */
        private const val SAFEKEEP_MENU_FRESH_MS = 2_000L
        private const val SAFEKEEP_MENU_SETTLED_MS = 30_000L
        private const val SAFEKEEP_MENU_WAIT_MS = 1_000L
        /** A status check that got no answer is retried while the screen is up: quickly at first, then slower. */
        private const val SAFEKEEP_RECHECK_MS = 10_000L
        private const val SAFEKEEP_RECHECK_SLOW_MS = 30_000L
        private const val SAFEKEEP_RECHECKS = 6
        /** After Upload now, a read that still says idle can't undo "queued" for this long. */
        private const val SAFEKEEP_UPLOAD_GRACE_MS = 10_000L
        /** Rows either side of the visible window whose pills are fetched ahead of a scroll. */
        private const val SAFEKEEP_WINDOW_PAD = 20
        /** Portrait list width per column before a second column is added. */
        private const val PORTRAIT_MIN_ROW_WIDTH_DP = 340
        private const val DISABLED_ACTION_ALPHA = 0.38f
        /** delete-events takes at most this many events per call. */
        private const val EVENT_SELECT_MAX = 100
    }

    // -------- List + empty state --------
    private lateinit var recyclerRecordings: RecyclerView
    private lateinit var tvEmptyState: TextView
    private var emptyStateContainer: LinearLayout? = null
    private var initialLoadingContainer: View? = null
    private var loadStatusBar: View? = null
    private var loadStatusProgress: ProgressBar? = null
    private var tvLoadStatus: TextView? = null
    private var btnLoadRetry: View? = null
    private var btnEmptyRetry: View? = null

    // -------- Multi-select (now a docked bottom action bar) --------
    private var selectToolbar: View? = null
    private var tvSelectedCount: TextView? = null
    private var btnSelectAll: View? = null
    private var btnDeleteSelected: View? = null
    private var btnCancelSelect: View? = null
    private var btnShareSelected: View? = null
    private var pendingRestoredSelectionPaths: Set<String> = emptySet()
    private var pendingSelectAll = false
    private var allMatchingSelected = false
    private var selectionLoadInProgress = false

    // -------- Empty state CTA (filter clear) --------
    private var btnEmptyClearFilters: View? = null
    private var tvEmptyStateBody: TextView? = null

    private var appToast: AppToast? = null
    private var skeleton: Skeleton? = null

    private lateinit var recordingAdapter: RecordingAdapter
    private var sectionHeaderDecoration: RecordingSectionHeaderDecoration? = null
    // Snapshot of currently displayed list — read by the decoration on every
    // draw pass. Single source of truth so the decoration doesn't have to
    // know about ListAdapter internals.
    private var currentList: List<RecordingFile> = emptyList()

    // Date state: we keep using a Calendar instance so the existing
    // loadRecordingsForSelectedDate() logic (year/month/selectedDay) is a
    // mechanical move from the old implementation.
    //
    // dateNarrowed = false means "show everything, sorted newest first".
    // Flipped to true the first time the user explicitly picks a date or
    // taps a prev/next-day arrow. Prevents the empty-list-on-first-load
    // symptom where the default "today" filter hid every clip captured on
    // any prior day.
    private val calendar = Calendar.getInstance()
    private var selectedDay = calendar.get(Calendar.DAY_OF_MONTH)
    private var dateNarrowed: Boolean = false
    private var currentFilter = RecordingFilter.ALL
    /**
     * Optional secondary type to include alongside [currentFilter]. Used so
     * the parent's "Dashcam" segment can request NORMAL + PROXIMITY in one
     * list — proximity-radar clips are recorded by the dashcam encoder, not
     * the surveillance one, so they belong to the Dashcam tab.
     */
    private var extraFilter: RecordingFilter? = null

    // v3 actor + severity filter state — unchanged semantics
    private val actorClassFilter = mutableSetOf<String>()  // lowercased class group names
    private val severityFilter = mutableSetOf<String>()    // "ALERT" / "CRITICAL"

    /**
     * v3 place filter — short labels (district / city) to keep. Parent
     * (RecordingsFragment) owns the toolbar chip UI; this set is the
     * authoritative state pushed in via [applyAll]. Empty = show all
     * places (and clips with no place tag pass through).
     *
     * Comparison is case-insensitive; entries stored lowercased.
     */
    private val placeFilter = mutableSetOf<String>()

    // Physical-volume filter: "INTERNAL" / "SD_CARD" / "USB". Empty = all
    // volumes (default; the daemon index already spans every storage
    // location). Set by the parent fragment's storage chips via applyAll.
    private val storageFilter = mutableSetOf<String>()

    // SOTA: Background executor for scanning operations
    private var scanExecutor = Executors.newSingleThreadExecutor()
    private val incidentPackInProgress = AtomicBoolean(false)

    // -------- SafeKeep pills --------
    // One status check per screen open; while SafeKeep is off nothing else runs.
    private var safeKeepExecutor: ExecutorService? = null
    private var safeKeepActive = false
    private var safeKeepResumed = false
    private var safeKeepFetchInFlight = false
    private var safeKeepFetchQueued = false
    /** Bumped on view teardown so late background results are dropped. */
    private var safeKeepGeneration = 0
    private val safeKeepStates = HashMap<String, SafeKeepClipClient.ClipState>()
    // When each clip's SafeKeep state was last read (uptime ms); absent from a reply = no state.
    private val safeKeepReadAt = HashMap<String, Long>()
    // A newer ⋮ request supersedes a pending one; pendingMenuOpen opens it once its state is in.
    private var menuRequest = 0
    private var pendingMenuOpen: Runnable? = null
    private var menuRead: java.util.concurrent.Future<*>? = null
    private var prefetchRead: java.util.concurrent.Future<*>? = null
    // Clips with a SafeKeep action in flight: a read that raced it must not mark them fresh.
    private val safeKeepActionPending = HashMap<String, Int>()
    private val safeKeepUploadGraceUntil = HashMap<String, Long>()
    private val safeKeepPoll = Runnable {
        safeKeepPollScheduled = false
        refreshSafeKeepStates()
    }
    // Set only by the single-clip read path, so it never delays the regular poll.
    private var safeKeepPollScheduled = false

    private fun cancelSafeKeepPoll() {
        mainHandler.removeCallbacks(safeKeepPoll)
        safeKeepPollScheduled = false
    }
    private val safeKeepRecheck = Runnable { checkSafeKeep() }
    private var safeKeepRechecksLeft = 0
    private val safeKeepScrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) refreshSafeKeepStates()
        }
    }

    // -----------------------------------------------------------------
    // Paging — replaces the legacy "load every row at once" path with
    // 30-row fetches against the daemon's H2-backed /api/recordings.
    // -----------------------------------------------------------------

    /**
     * Per-mount paging state. Recreated on every [resetPaging] (filter
     * change, post-delete refresh, fragment view recreate). Lives in the
     * fragment so each onCreateView starts a fresh pager — rotation drops
     * the loaded rows and re-fetches page 1 (acceptable for v1; if
     * scrollback restoration becomes a complaint we can move state into
     * onSaveInstanceState).
     */
    private inner class RecordingPagingState {
        var currentFilter: RecordingsApiClient.Filter = RecordingsApiClient.Filter()
        var page: Int = 1
        val pageSize: Int = 30
        var hasMore: Boolean = true
        var loading: Boolean = false
        var totalCount: Int = 0
        val accumulated: MutableList<RecordingFile> = mutableListOf()

        /** True once we've decided this load is fallback-mode (direct-FS). */
        var fallbackActive: Boolean = false

        /** Generation counter — bumped by resetPaging so any in-flight
         *  background result whose gen doesn't match is silently dropped. */
        var generation: Int = 0
    }

    private var pagingState: RecordingPagingState = RecordingPagingState()

    private enum class RetryTarget { FIRST_PAGE, NEXT_PAGE }
    private var retryTarget: RetryTarget? = null

    /** True after we've installed [pagingScrollListener] on the recycler. */
    private var pagingScrollListenerAttached: Boolean = false

    /** Scroll listener that drives next-page fetches. Held in a field so
     *  fallback mode can [RecyclerView.removeOnScrollListener] cleanly. */
    private val pagingScrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
            if (dy <= 0) return  // only react to forward scrolls
            val lm = rv.layoutManager as? GridLayoutManager ?: return
            val total = lm.itemCount
            val lastVisible = lm.findLastVisibleItemPosition()
            if (lastVisible == RecyclerView.NO_POSITION) return
            if (lastVisible >= total - 5
                && !pagingState.loading
                && pagingState.hasMore
                && !pagingState.fallbackActive) {
                loadNextPage()
            }
        }
    }

    /** Main-thread handler for warming retries. Never holds the fragment
     *  past onDestroyView — every posted runnable rechecks isAdded/view. */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Pending warmup-poll runnable so onDestroyView can cancel it. */
    private var warmupPollRunnable: Runnable? = null

    /**
     * Exponential-backoff counter for the warming-state poll. Resets to
     * zero whenever loadFirstPage runs to a non-warming response. Each
     * successive warming response doubles the next poll delay up to the
     * cap below — protects the daemon from a 60+ s warmup hammering the
     * HTTP server with one request every 1.5 s on every connected client.
     */
    private var warmupRetryAttempt: Int = 0

    /**
     * True while the shared warmup backoff counter has been advanced by the
     * index-down poller rather than a real warmup. Lets the next successful
     * response reset the counter so a later warmup starts at the 2 s base
     * instead of inheriting the index-down poller's 10 s cap.
     */
    private var indexDownBackoffUsed: Boolean = false

    enum class RecordingFilter {
        ALL, NORMAL, SENTRY, PROXIMITY, REPLAY
    }

    /**
     * Optional override for tap-to-play behavior. When non-null,
     * [playRecording] invokes this callback INSTEAD of launching the
     * global full-screen [VideoPlayerFragment] via nav action.
     */
    var onPlayRecording: ((RecordingFile) -> Unit)? = null

    /** Host action behind the row menu's "Show in timeline"; null hides the item. */
    var onShowInTimeline: ((RecordingFile) -> Unit)? = null
        set(value) {
            field = value
            if (::recordingAdapter.isInitialized) recordingAdapter.onShowInTimeline = value
        }

    /**
     * Fires every time the visible recording list changes (after filters /
     * date apply). Used by [RecordingsFragment] to keep the inline player's
     * prev/next playlist in sync with what the user actually sees.
     */
    var onListChanged: ((List<RecordingFile>) -> Unit)? = null

    /**
     * Fires only when the underlying file set CHANGES (delete / batch
     * delete / external rescan). Distinct from
     * [onListChanged] which fires on every filter pass / re-render — the
     * parent fragment uses this to refresh its chip-derivation scan
     * (which walks every directory) WITHOUT re-walking on every chip
     * click.
     */
    var onContentChanged: (() -> Unit)? = null

    /** Events mode asked by the host ([applyAll]); in effect only when the reply echoes group=event. */
    private var groupEvents = false
    private var eventList = false
    /** Videos <-> Events swaps every row: the other list starts at its top. */
    private var scrollTopOnRender = false

    /** Page 1's answer to an Events request: the echoed group and whether the car has dashcam clips. */
    var onGroupReply: ((group: String?, hasDashcamClips: Boolean?) -> Unit)? = null

    /** Draws the selection bar outside this fragment; [selectToolbar] stays hidden while one is set. */
    fun interface SelectionHost {
        fun onSelectionChromeChanged(active: Boolean, count: Int, actionsEnabled: Boolean)
    }

    var selectionHost: SelectionHost? = null
        set(value) {
            field = value
            renderSelectionChrome()
        }

    fun selectAllFromHost() = selectAllRecordings()

    fun shareSelectionFromHost() = shareSelectedRecordings()

    fun deleteSelectionFromHost() = confirmBatchDelete()

    fun exitSelectionFromHost() = exitSelectMode()

    /** Selection mode is on, whichever selection chrome (landscape bar or portrait) shows it. */
    fun isSelectingFromHost(): Boolean = runCatching { recordingAdapter.selectMode }.getOrDefault(false)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_recording_library, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Single source of executor lifecycle: created here when needed,
        // shut down in onDestroyView. The previous version also rebuilt it
        // in onCreate which created a race when onCreate / onViewCreated
        // ran out-of-expected-order on configuration change.
        if (scanExecutor.isShutdown || scanExecutor.isTerminated) {
            scanExecutor = Executors.newSingleThreadExecutor()
        }
        safeKeepExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "RecordingsSafeKeep").apply { isDaemon = true }
        }

        initViews(view)
        appToast = AppToast(view)
        skeleton = Skeleton(view)
        setupRecordingsList()
        restoreSelectionState(savedInstanceState)

        setupStorageDirectories()

        // The host applies all filters and starts the initial load.
    }

    private fun restoreSelectionState(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) return
        val selectMode = savedInstanceState.getBoolean(STATE_SELECT_MODE, false)
        pendingSelectAll = selectMode &&
            savedInstanceState.getBoolean(STATE_SELECT_ALL_PENDING, false)
        allMatchingSelected = false
        pendingRestoredSelectionPaths = if (selectMode) {
            savedInstanceState.getStringArrayList(STATE_SELECTED_PATHS)
                .orEmpty()
                .filter(String::isNotEmpty)
                .toSet()
        } else {
            emptySet()
        }
        recordingAdapter.restoreSelection(
            selectMode = selectMode,
            selectedPaths = emptySet()
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::recordingAdapter.isInitialized) {
            outState.putBoolean(STATE_SELECT_MODE, recordingAdapter.selectMode)
            val restoreAll = pendingSelectAll || allMatchingSelected
            outState.putBoolean(STATE_SELECT_ALL_PENDING, restoreAll)
            val selectedPaths = when {
                restoreAll -> emptySet()
                pendingRestoredSelectionPaths.isNotEmpty() ->
                    pendingRestoredSelectionPaths
                else -> recordingAdapter.getSelectedPaths()
            }
            outState.putStringArrayList(
                STATE_SELECTED_PATHS,
                ArrayList(selectedPaths)
            )
        }
        super.onSaveInstanceState(outState)
    }

    private fun setupStorageDirectories() {
        try {
            val recordingsDir = RecordingScanner.getRecordingsDir(requireContext())
            val surveillanceDir = RecordingScanner.getSentryEventsDir(requireContext())
            val proximityDir = RecordingScanner.getProximityEventsDir(requireContext())

            Log.d(TAG, "Configured directories:")
            Log.d(TAG, "  Recordings: ${recordingsDir.absolutePath}")
            Log.d(TAG, "  Surveillance: ${surveillanceDir.absolutePath}")
            Log.d(TAG, "  Proximity: ${proximityDir.absolutePath}")

            val baseDir = recordingsDir.parentFile
            if (baseDir != null && !baseDir.exists()) {
                val created = baseDir.mkdirs()
                Log.d(TAG, "Created base directory: ${baseDir.absolutePath} (success=$created)")
            }

            listOf(recordingsDir, surveillanceDir, proximityDir).forEach { dir ->
                if (!dir.exists()) {
                    val created = dir.mkdirs()
                    Log.d(TAG, "Created subdirectory: ${dir.absolutePath} (success=$created)")
                }
            }

            val files = recordingsDir.listFiles()
            Log.d(TAG, "After setup - recordings dir listFiles: ${files?.size ?: "null"}")

        } catch (e: Exception) {
            Log.e(TAG, "Failed to setup storage directories: ${e.message}")
        }
    }

    private fun initViews(view: View) {
        // List
        recyclerRecordings = view.findViewById(R.id.recyclerRecordings)
        tvEmptyState = view.findViewById(R.id.tvEmptyState)
        tvEmptyStateBody = view.findViewById(R.id.tvEmptyStateBody)
        emptyStateContainer = view.findViewById(R.id.emptyStateContainer)
        btnEmptyClearFilters = view.findViewById(R.id.btnEmptyClearFilters)
        initialLoadingContainer = view.findViewById(R.id.initialLoadingContainer)
        loadStatusBar = view.findViewById(R.id.loadStatusBar)
        loadStatusProgress = view.findViewById(R.id.loadStatusProgress)
        tvLoadStatus = view.findViewById(R.id.tvLoadStatus)
        btnLoadRetry = view.findViewById(R.id.btnLoadRetry)
        btnEmptyRetry = view.findViewById(R.id.btnEmptyRetry)

        // Multi-select bottom action bar
        selectToolbar = view.findViewById(R.id.selectToolbar)
        tvSelectedCount = view.findViewById(R.id.tvSelectedCount)
        btnSelectAll = view.findViewById(R.id.btnSelectAll)
        btnDeleteSelected = view.findViewById(R.id.btnDeleteSelected)
        btnCancelSelect = view.findViewById(R.id.btnCancelSelect)
        btnShareSelected = view.findViewById(R.id.btnShareSelected)

        btnSelectAll?.setOnClickListener { selectAllRecordings() }
        btnDeleteSelected?.setOnClickListener { confirmBatchDelete() }
        btnCancelSelect?.setOnClickListener { exitSelectMode() }
        btnShareSelected?.setOnClickListener { shareSelectedRecordings() }

        // The host owns the filter controls.
        btnEmptyClearFilters?.setOnClickListener { handleClearFiltersRequested() }
        btnLoadRetry?.setOnClickListener { retryFailedLoad() }
        btnEmptyRetry?.setOnClickListener { retryFailedLoad() }
    }

    /**
     * Optional: when the user taps the empty-state "Clear filters" CTA,
     * the host fragment is notified so it can drop its own filters
     * (segment/date/place chips) — this fragment's local actor/severity
     * are cleared either way.
     */
    var onClearAllFiltersRequested: (() -> Unit)? = null

    private fun handleClearFiltersRequested() {
        // Clear the local snapshot before the host reapplies its filters.
        actorClassFilter.clear()
        severityFilter.clear()
        placeFilter.clear()
        storageFilter.clear()
        placeContainsQuery = ""
        parkingSessionIdFilter = ""
        // Drop date narrowing too — the user's intent is "show me anything".
        dateNarrowed = false
        onClearAllFiltersRequested?.invoke()
    }

    /**
     * Atomically apply every filter dimension AND trigger one reload.
     *
     * This is the single API the parent ([RecordingsFragment]) uses for
     * segment / date / chip changes. Before this consolidation we had four
     * separate setters; calling them in sequence after a segment switch
     * triggered three or four overlapping reloads on the single-thread
     * scan executor and races between them produced stale lists. One
     * atomic call = one reload, with all state already in place.
     *
     * Safe to call before [onViewCreated] (e.g. immediately after a child
     * fragment commit). State is captured into fields synchronously; the
     * host reapplies the filters when it resumes.
     */
    /**
     * v3 free-text place search. Passed through from the parent's
     * search-box debounce; merged into the API filter as `placeContains`.
     * Stacks with `placeFilter`: both must match server-side.
     */
    private var placeContainsQuery: String = ""

    /**
     * Parking Intelligence: narrow to the clips stamped with one parking
     * session (arrived from a park's "Open events"). Server-side only — the
     * direct-filesystem fallback has no sidecar index and ignores it.
     */
    private var parkingSessionIdFilter: String = ""

    fun applyAll(
        source: RecordingFilter,
        actorClasses: Set<String>,
        severity: Set<String>,
        year: Int,
        month: Int,
        day: Int,
        extraSource: RecordingFilter? = null,
        narrowToDate: Boolean = false,
        places: Set<String> = emptySet(),
        placeContains: String? = null,
        storages: Set<String> = emptySet(),
        parkingSessionId: String? = null,
        groupEvents: Boolean = false
    ) {
        if (groupEvents != this.groupEvents) scrollTopOnRender = true
        this.groupEvents = groupEvents
        currentFilter = source
        extraFilter = extraSource
        actorClassFilter.clear()
        actorClassFilter.addAll(actorClasses.map { it.lowercase() })
        severityFilter.clear()
        severityFilter.addAll(severity.map { it.uppercase() })
        placeFilter.clear()
        places.asSequence()
            .map { it.trim().lowercase() }
            .firstOrNull { it.isNotEmpty() }
            ?.let(placeFilter::add)
        storageFilter.clear()
        storageFilter.addAll(storages.map { it.uppercase() })
        placeContainsQuery = placeContains?.trim()?.lowercase() ?: ""
        parkingSessionIdFilter = parkingSessionId?.trim() ?: ""
        calendar.set(year, month, 1)
        selectedDay = day
        // Caller decides whether to narrow. The parent flips this true only
        // when the user explicitly picks a date or taps prev/next-day; the
        // initial mount call passes false so the user sees ALL recordings,
        // not just clips that happen to share today's date.
        dateNarrowed = narrowToDate

        if (view != null && ::recordingAdapter.isInitialized) {
            loadRecordingsForSelectedDate()
        }
    }

    // -----------------------------------------------------------------
    // List
    // -----------------------------------------------------------------

    private fun setupRecordingsList() {
        val landscape =
            resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        recordingAdapter = RecordingAdapter(
            onPlay = { recording -> playRecording(recording) },
            onDelete = { recording -> confirmDelete(recording) },
            onSelectionChanged = { count -> onSelectionChanged(count) },
            onShare = { recording -> shareSingleRecording(recording) },
            onEvidencePack = { recording -> confirmCreateIncidentPack(recording) },
            landscapeRows = landscape,
            onSafeKeepAction = { recording, action -> onSafeKeepAction(recording, action) }
        )
        recordingAdapter.actionsMenuGate = { anchor, recording, show ->
            openActionsMenu(anchor, recording, { true }, show)
        }
        recordingAdapter.onShowInTimeline = onShowInTimeline
        recordingAdapter.advancedOptions = advancedOptions
        recordingAdapter.onVideoAction = ::onVideoAction

        val gridLayoutManager = GridLayoutManager(context, 1)
        recyclerRecordings.apply {
            layoutManager = gridLayoutManager
            adapter = recordingAdapter
            setHasFixedSize(true)
        }
        if (!landscape) {
            // Portrait rows match landscape: one column below ~2 row widths.
            recyclerRecordings.doOnLayout { list ->
                val minRowWidth = (PORTRAIT_MIN_ROW_WIDTH_DP * resources.displayMetrics.density).toInt()
                val available = list.width - list.paddingStart - list.paddingEnd
                gridLayoutManager.spanCount = (available / minRowWidth).coerceIn(1, 2)
            }
        }

        // Sticky time-of-day section headers. Decoration reads `currentList`
        // every frame so it stays in sync without us re-attaching it on every
        // submitList().
        sectionHeaderDecoration?.let { recyclerRecordings.removeItemDecoration(it) }
        val deco = RecordingSectionHeaderDecoration(requireContext()) { currentList }
        recyclerRecordings.addItemDecoration(deco)
        sectionHeaderDecoration = deco

        // Attach the paging scroll listener once. Removed in onDestroyView /
        // when fallback mode kicks in (direct-FS path is non-paged so the
        // listener would just no-op).
        if (!pagingScrollListenerAttached) {
            recyclerRecordings.addOnScrollListener(pagingScrollListener)
            pagingScrollListenerAttached = true
        }
        recyclerRecordings.removeOnScrollListener(safeKeepScrollListener)
        recyclerRecordings.addOnScrollListener(safeKeepScrollListener)
    }

    private fun onSelectionChanged(count: Int) {
        // Every way in (tap, Select all, a restored selection) passes here: keep the first picked.
        if (eventList && count > EVENT_SELECT_MAX) {
            appToast?.show(getString(R.string.rec_select_limit, EVENT_SELECT_MAX), AppToast.Kind.INFO)
            recordingAdapter.restoreSelection(true, recordingAdapter.getSelectedPaths().take(EVENT_SELECT_MAX))
            return
        }
        if (!selectionLoadInProgress) {
            allMatchingSelected = count > 0 &&
                !pagingState.hasMore &&
                count == currentList.size
        }
        tvSelectedCount?.text = getString(R.string.recording_lib_selected_count, count)
        renderSelectionChrome()
    }

    /** Shows the selection bar while in select mode: [selectionHost] when set, else [selectToolbar]. */
    private fun renderSelectionChrome() {
        if (view == null || !::recordingAdapter.isInitialized) return
        val active = recordingAdapter.selectMode
        val host = selectionHost
        if (host != null) {
            selectToolbar?.visibility = View.GONE
            host.onSelectionChromeChanged(active, recordingAdapter.selectedCount, !selectionLoadInProgress)
        } else {
            selectToolbar?.visibility = if (active) View.VISIBLE else View.GONE
        }
    }

    /**
     * Full actions menu for [recording] (share, evidence pack, SafeKeep, delete), from the preview pane.
     * [stillCurrent] is checked again before a menu that waited for SafeKeep state opens.
     */
    fun showRecordingActions(anchor: View, recording: RecordingFile, stillCurrent: () -> Boolean = { true }) {
        if (!::recordingAdapter.isInitialized) return
        openActionsMenu(anchor, recording, stillCurrent) { recordingAdapter.showActionsMenu(anchor, recording) }
    }

    /**
     * Opens a ⋮ menu with fresh SafeKeep items: a state that is not fresh (isSafeKeepStateFresh) is re-read
     * first, waiting at most SAFEKEEP_MENU_WAIT_MS before opening with what is cached.
     */
    private fun openActionsMenu(
        anchor: View,
        recording: RecordingFile,
        stillCurrent: () -> Boolean,
        show: () -> Unit,
    ) {
        cancelPendingMenu()
        val request = menuRequest
        val name = recording.file.name
        val names = listOf(name) + recording.partners.map { it.file.name }
        val executor = safeKeepExecutor?.takeUnless { it.isShutdown }
        if (!safeKeepActive || isSafeKeepStateFresh(name) || executor == null) {
            show()
            return
        }
        val gen = safeKeepGeneration
        val open = Runnable {
            if (request != menuRequest) return@Runnable
            menuRequest++
            pendingMenuOpen = null
            if (gen == safeKeepGeneration && view != null && isResumed &&
                anchor.isAttachedToWindow && stillCurrent()
            ) {
                show()
            }
        }
        pendingMenuOpen = open
        mainHandler.postDelayed(open, SAFEKEEP_MENU_WAIT_MS)
        menuRead = executor.submit {
            val result = SafeKeepClipClient.clipStates(names)
            mainHandler.post {
                if (gen != safeKeepGeneration || view == null) return@post
                applyClipState(names, result)
                if (request == menuRequest) {
                    mainHandler.removeCallbacks(open)
                    open.run()
                }
            }
        }
    }

    /** A newer request, a pause or teardown drops a waiting menu and its queued state read. */
    private fun cancelPendingMenu() {
        menuRequest++
        pendingMenuOpen?.let { mainHandler.removeCallbacks(it) }
        pendingMenuOpen = null
        menuRead?.cancel(false)
        menuRead = null
    }

    /** An in-flight state is fresh for SAFEKEEP_MENU_FRESH_MS, a settled one for SAFEKEEP_MENU_SETTLED_MS. */
    private fun isSafeKeepStateFresh(name: String): Boolean {
        val readAt = safeKeepReadAt[name] ?: return false
        val limit = if (safeKeepStates[name]?.inFlight == true) SAFEKEEP_MENU_FRESH_MS else SAFEKEEP_MENU_SETTLED_MS
        return SystemClock.uptimeMillis() - readAt < limit
    }

    private fun applyClipState(names: List<String>, result: SafeKeepClipClient.StatesResult?) {
        when {
            result?.disabled == true -> {
                safeKeepActive = false
                clearSafeKeep()
            }
            result != null && safeKeepActive -> {
                mergeClipStates(names, result.states)
                recordingAdapter.setSafeKeepStates(true, HashMap(safeKeepStates))
                // An upload found by this read keeps the pills polling like one found by a batch,
                // without pushing back a poll that is already due.
                if (names.any { safeKeepStates[it]?.inFlight == true } && safeKeepResumed && !safeKeepPollScheduled) {
                    mainHandler.postDelayed(safeKeepPoll, SAFEKEEP_POLL_MS)
                    safeKeepPollScheduled = true
                }
            }
        }
    }

    /** Folds a reply for [names] into the cache; a clip inside its upload grace keeps its "queued". */
    private fun mergeClipStates(names: Collection<String>, states: Map<String, SafeKeepClipClient.ClipState>) {
        val now = SystemClock.uptimeMillis()
        for (name in names) {
            // A reply sent before a pending action reached the daemon must not undo its optimistic state.
            if (safeKeepActionPending.containsKey(name)) continue
            val server = states[name]
            val settledByServer = server != null && (server.inFlight || server.state == "saved")
            val graceUntil = safeKeepUploadGraceUntil[name]
            if (graceUntil != null) {
                if (now < graceUntil && !settledByServer) continue
                safeKeepUploadGraceUntil.remove(name)
            }
            if (server == null) safeKeepStates.remove(name) else safeKeepStates[name] = server
            safeKeepReadAt[name] = now
        }
    }

    /** Reads [recording]'s SafeKeep state ahead of its ⋮ (the previewed clip can be outside the fetched window). */
    fun prefetchSafeKeepState(recording: RecordingFile) {
        if (!::recordingAdapter.isInitialized || !safeKeepActive || !safeKeepResumed) return
        val name = recording.file.name
        if (isSafeKeepStateFresh(name)) return
        val executor = safeKeepExecutor?.takeUnless { it.isShutdown } ?: return
        val gen = safeKeepGeneration
        // Only the latest previewed clip matters: drop a prefetch still waiting in the queue.
        prefetchRead?.cancel(false)
        val names = listOf(name) + recording.partners.map { it.file.name }
        prefetchRead = executor.submit {
            val result = SafeKeepClipClient.clipStates(names)
            mainHandler.post {
                if (gen == safeKeepGeneration && view != null) applyClipState(names, result)
            }
        }
    }

    private fun selectAllRecordings() {
        if (!::recordingAdapter.isInitialized ||
            !recordingAdapter.selectMode ||
            recordingAdapter.itemCount == 0 ||
            selectionLoadInProgress ||
            pagingState.loading
        ) {
            return
        }
        val allRowsLoaded = pagingState.fallbackActive ||
            !pagingState.hasMore ||
            pagingState.accumulated.size >= pagingState.totalCount
        if (allRowsLoaded) {
            pendingSelectAll = false
            recordingAdapter.selectAllLoaded()
            return
        }
        loadAllForSelection(restoredPaths = null)
    }

    private fun resolveRestoredSelectionIfNeeded() {
        val requested = pendingRestoredSelectionPaths
        if (requested.isEmpty() || !recordingAdapter.selectMode) {
            pendingRestoredSelectionPaths = emptySet()
            return
        }

        val loadedPaths = currentList.mapTo(mutableSetOf()) { it.path }
        if (loadedPaths.containsAll(requested)) {
            pendingRestoredSelectionPaths = emptySet()
            recordingAdapter.restoreSelection(true, requested)
            return
        }

        if (pagingState.fallbackActive || !pagingState.hasMore) {
            pendingRestoredSelectionPaths = emptySet()
            recordingAdapter.restoreSelection(true, requested.intersect(loadedPaths))
            return
        }
        loadAllForSelection(restoredPaths = requested)
    }

    /**
     * Selection is the only workflow that needs a complete result set.
     * Normal browsing remains paged; "All" and restored off-page selections
     * resolve every matching row before batch actions are enabled.
     */
    private fun loadAllForSelection(restoredPaths: Set<String>?) {
        if (selectionLoadInProgress || scanExecutor.isShutdown) return

        pendingSelectAll = restoredPaths == null
        selectionLoadInProgress = true
        setSelectionActionsEnabled(false)
        showLoadStatus(
            message = getString(R.string.recording_library_loading_more),
            showProgress = true,
            retry = null
        )
        val generation = pagingState.generation
        val filter = pagingState.currentFilter

        scanExecutor.submit {
            val all = try {
                RecordingsApiClient.fetchAllRecordings(filter)
            } catch (t: Throwable) {
                Log.w(TAG, "Selection expansion failed: ${t.message}")
                null
            }

            activity?.runOnUiThread {
                if (!isAdded || view == null) return@runOnUiThread
                if (generation != pagingState.generation) return@runOnUiThread
                if (!recordingAdapter.selectMode) {
                    pendingRestoredSelectionPaths = emptySet()
                    pendingSelectAll = false
                    allMatchingSelected = false
                    finishSelectionLoad(showError = false)
                    return@runOnUiThread
                }

                if (all == null ||
                    (all.isEmpty() && pagingState.totalCount > 0)
                ) {
                    if (restoredPaths != null) {
                        val loadedPaths = currentList.mapTo(mutableSetOf()) { it.path }
                        pendingRestoredSelectionPaths = emptySet()
                        recordingAdapter.restoreSelection(
                            true,
                            restoredPaths.intersect(loadedPaths)
                        )
                    }
                    pendingSelectAll = false
                    allMatchingSelected = false
                    finishSelectionLoad(showError = true)
                    return@runOnUiThread
                }

                pagingState.accumulated.clear()
                pagingState.accumulated.addAll(all)
                pagingState.totalCount = all.size
                pagingState.hasMore = false
                val availablePaths = all.mapTo(linkedSetOf()) { it.path }
                val selectedPaths = restoredPaths?.intersect(availablePaths)
                    ?: availablePaths
                pendingRestoredSelectionPaths = emptySet()
                pendingSelectAll = false

                renderRecordings(all) selectionCommit@{
                    if (!isAdded ||
                        view == null
                    ) {
                        return@selectionCommit
                    }
                    if (generation != pagingState.generation) return@selectionCommit
                    if (!recordingAdapter.selectMode) {
                        finishSelectionLoad(showError = false)
                        return@selectionCommit
                    }
                    recordingAdapter.restoreSelection(true, selectedPaths)
                    // Not "all" when the Events cap cut it, so a reload doesn't select everything again.
                    allMatchingSelected = restoredPaths == null && recordingAdapter.selectedCount == selectedPaths.size
                    finishSelectionLoad(showError = false)
                }
            }
        }
    }

    private fun setSelectionActionsEnabled(enabled: Boolean) {
        // The bar's flat on-container colours carry no disabled state, so dim explicitly.
        listOfNotNull(btnSelectAll, btnDeleteSelected, btnShareSelected).forEach {
            it.isEnabled = enabled
            it.alpha = if (enabled) 1f else DISABLED_ACTION_ALPHA
        }
        renderSelectionChrome()
    }

    private fun finishSelectionLoad(showError: Boolean) {
        selectionLoadInProgress = false
        setSelectionActionsEnabled(true)
        hideLoadStatus()
        if (showError) {
            appToast?.show(
                getString(R.string.recording_library_page_error), AppToast.Kind.ERROR)
        }
    }

    fun enterSelectionMode() {
        if (!::recordingAdapter.isInitialized || recordingAdapter.itemCount == 0) return
        recordingAdapter.enterSelectMode()
        onSelectionChanged(0)
    }

    fun setActiveRecording(path: String?) {
        if (::recordingAdapter.isInitialized) recordingAdapter.setActiveRecording(path)
    }

    /**
     * Full reload entry point for delete, filter apply, date change and
     * post-resume. Routes through [resetPaging] so the paged path is the only
     * one that ever loads a list.
     */
    private fun loadRecordingsForSelectedDate() {
        resetPaging()
        loadFirstPage()
    }

    /**
     * Drop accumulated rows + bump generation so any in-flight page result
     * is silently discarded. Cancels pending warmup polls. Called whenever
     * filters / date / segment change so the user starts paging from page 1
     * with the new criteria.
     */
    private fun resetPaging() {
        if (::recordingAdapter.isInitialized && recordingAdapter.selectMode) {
            if (allMatchingSelected) {
                pendingSelectAll = true
            } else if (pendingRestoredSelectionPaths.isEmpty()) {
                pendingRestoredSelectionPaths = recordingAdapter.getSelectedPaths()
            }
        }
        pagingState.generation += 1
        if (selectionLoadInProgress) {
            selectionLoadInProgress = false
            setSelectionActionsEnabled(true)
        }
        allMatchingSelected = false
        pagingState.page = 1
        pagingState.hasMore = true
        pagingState.loading = false
        pagingState.totalCount = 0
        pagingState.accumulated.clear()
        pagingState.fallbackActive = false
        retryTarget = null
        hideLoadStatus()
        warmupPollRunnable?.let { mainHandler.removeCallbacks(it) }
        warmupPollRunnable = null
    }

    /**
     * Translate the fragment's filter state ([currentFilter] / [extraFilter] /
     * [actorClassFilter] / [severityFilter] / [placeFilter] / date narrowing)
     * into the daemon's wire-level [RecordingsApiClient.Filter].
     *
     * Multi-type folding:
     *  - When the parent's Dashcam segment requests NORMAL + PROXIMITY +
     *    OEM_DASHCAM (extraFilter set), we send `types={normal, oemDashcam,
     *    proximity}` so all three appear together. The server-side
     *    `RecordingsApiHandler.buildFilter` honors the CSV list and uses
     *    `type IN (...)`.
     *  - Single-type queries (web events.html via `?type=normal`) still
     *    auto-fold oemDashcam under "normal" on the server for back-compat.
     *  - All other narrowing (severity / actor / place / date) maps directly.
     */
    private fun buildFilter(): RecordingsApiClient.Filter {
        // Build the type set first — extraFilter is the second-type signal
        // from the parent (Dashcam segment passes NORMAL + PROXIMITY).
        val typeSet = mutableSetOf<String>()
        fun addType(rf: RecordingFilter?) {
            when (rf) {
                RecordingFilter.NORMAL -> {
                    typeSet.add("normal")
                    typeSet.add("oemDashcam")
                }
                RecordingFilter.SENTRY -> typeSet.add("sentry")
                RecordingFilter.PROXIMITY -> typeSet.add("proximity")
                RecordingFilter.REPLAY -> typeSet.add("replay")
                RecordingFilter.ALL, null -> { /* leave empty = no narrowing */ }
            }
        }
        addType(currentFilter)
        addType(extraFilter)
        val typeStr: String?
        val typesParam: Set<String>
        if (typeSet.isEmpty()) {
            typeStr = null
            typesParam = emptySet()
        } else if (typeSet.size == 1) {
            // Single canonical type — use the legacy `type` field so the
            // server's auto-fold kicks in (matches web behavior).
            typeStr = typeSet.first()
            typesParam = emptySet()
        } else {
            // Multi-type: use the CSV path. Server emits `type=a,b,c`.
            typeStr = null
            typesParam = typeSet.toSet()
        }
        val dateStr = if (dateNarrowed) {
            String.format(
                Locale.US,
                "%04d-%02d-%02d",
                calendar.get(Calendar.YEAR),
                calendar.get(Calendar.MONTH) + 1,
                selectedDay
            )
        } else null
        val filterState = currentNarrowingState()
        return RecordingsApiClient.Filter(
            type = typeStr,
            types = typesParam,
            date = dateStr,
            classes = filterState.normalizedActorClasses,
            severities = filterState.normalizedSeverities,
            place = filterState.exactPlace,
            placeContains = filterState.normalizedPlaceContains.takeIf { it.isNotEmpty() },
            storages = filterState.normalizedStorages,
            parkingSessionId = filterState.normalizedParkingSessionId,
            group = if (groupEvents) "event" else null
        )
    }

    private fun currentNarrowingState() = RecordingLibraryFilterState(
        actorClasses = actorClassFilter,
        severities = severityFilter,
        places = placeFilter,
        placeContains = placeContainsQuery,
        storages = storageFilter,
        dateNarrowed = dateNarrowed,
        parkingSessionId = parkingSessionIdFilter
    )

    /**
     * Fetch page 1 with the current filter and render. Routes to fallback
     * scanner only if the daemon is unreachable; warming responses spin up
     * a poll loop that retries every 1.5s.
     */
    private fun loadFirstPage() {
        if (scanExecutor.isShutdown) return
        if (pagingState.loading) return

        val filter = buildFilter()
        pagingState.currentFilter = filter
        pagingState.page = 1
        pagingState.loading = true
        showFirstPageLoading()
        val gen = pagingState.generation
        val pageNum = 1
        val pageSize = pagingState.pageSize

        Log.d(TAG, "loadFirstPage filter=$filter")

        scanExecutor.submit {
            val page = try {
                RecordingsApiClient.fetchRecordings(filter, pageNum, pageSize)
            } catch (t: Throwable) {
                Log.w(TAG, "fetchRecordings page=1 threw: ${t.message}")
                null
            }

            activity?.runOnUiThread {
                if (!isAdded || view == null) return@runOnUiThread
                if (gen != pagingState.generation) return@runOnUiThread  // stale
                pagingState.loading = false

                if (page == null) {
                    // Daemon unreachable → fallback to direct-FS scan.
                    loadFallback()
                    return@runOnUiThread
                }

                // Daemon is up but its recordings index is down. The clips are
                // on disk and the daemon is the only reader that can see
                // SD/USB volumes, so do NOT latch into the direct-FS fallback
                // (it would kill pagination and return nothing on external
                // storage). Keep whatever is on screen and poll with the same
                // cancel-and-backoff logic as the warmup path.
                if (page.indexUnavailable) {
                    // Render an explicit state. Without this the panel is
                    // completely blank on a fresh mount (recycler empty,
                    // emptyStateContainer starts GONE) while it silently
                    // re-polls — worse than the misleading "No recordings" it
                    // replaced.
                    showIndexDownState()
                    scheduleWarmupRetry(gen)
                    indexDownBackoffUsed = true
                    return@runOnUiThread
                }
                // The index answered, so any backoff accumulated by the
                // index-down poller above is stale. Reset it here (and NOT in
                // the warming branch's own reset below, which this path
                // early-returns past) so a subsequent warmup starts from the
                // 2s base instead of inheriting the 10s cap.
                if (indexDownBackoffUsed) {
                    indexDownBackoffUsed = false
                    warmupRetryAttempt = 0
                }

                if (page.warming) {
                    // Show building-index skeleton; schedule a retry.
                    showWarmingState(page.warmingDone, page.warmingTotal)
                    scheduleWarmupRetry(gen)
                    return@runOnUiThread
                }
                // Warmup is done — reset the exponential-backoff counter
                // so a future warmup window (storage hot-plug rebuild)
                // starts from the 2 s base again instead of continuing
                // at the 10 s cap from the prior cycle.
                warmupRetryAttempt = 0

                pagingState.totalCount = page.totalCount
                pagingState.accumulated.clear()
                pagingState.accumulated.addAll(page.recordings)
                // Server tells us totalPages directly — no need to guess.
                pagingState.hasMore = pageNum < page.totalPages
                eventList = page.group == "event"
                renderRecordings(pagingState.accumulated.toList()) {
                    if (scrollTopOnRender && view != null) recyclerRecordings.scrollToPosition(0)
                    scrollTopOnRender = false
                }
                hideLoadStatus()
                // A reconciling reply carries no group: the last mode stands.
                if (filter.group != null && !page.reconciling) onGroupReply?.invoke(page.group, page.hasDashcamClips)

                // Server says it's reconciling (storage hot-plug, type-
                // switch, etc.). Empty list now, but reconcile is in flight
                // and the populated rows land in ~1.5s. Schedule a one-shot
                // retry so the user doesn't have to manually pull-to-refresh.
                // Capped by the same generation guard above so a filter
                // change between fetch and retry properly cancels.
                if (page.reconciling && page.recordings.isEmpty()) {
                    mainHandler.postDelayed({
                        if (gen == pagingState.generation && isAdded && view != null) {
                            loadFirstPage()
                        }
                    }, page.retryAfterMs)
                }
            }
        }
    }

    /**
     * Fetch page N+1 and append. Guards against re-entry — the scroll
     * listener may fire multiple times before the previous request lands.
     */
    private fun loadNextPage() {
        if (scanExecutor.isShutdown) return
        if (pagingState.loading || !pagingState.hasMore || pagingState.fallbackActive) return

        pagingState.loading = true
        showLoadStatus(
            message = getString(R.string.recording_library_loading_more),
            showProgress = true,
            retry = null
        )
        val gen = pagingState.generation
        val pageNum = pagingState.page + 1
        val pageSize = pagingState.pageSize
        val filter = pagingState.currentFilter

        scanExecutor.submit {
            val page = try {
                RecordingsApiClient.fetchRecordings(filter, pageNum, pageSize)
            } catch (t: Throwable) {
                Log.w(TAG, "fetchRecordings page=$pageNum threw: ${t.message}")
                null
            }

            activity?.runOnUiThread {
                if (!isAdded || view == null) return@runOnUiThread
                if (gen != pagingState.generation) return@runOnUiThread
                pagingState.loading = false

                if (page == null) {
                    // Keep loaded clips and leave paging retryable.
                    pagingState.hasMore = true
                    showLoadStatus(
                        message = getString(R.string.recording_library_page_error),
                        showProgress = false,
                        retry = RetryTarget.NEXT_PAGE
                    )
                    return@runOnUiThread
                }
                // Mid-paging warmup is rare but possible (index rebuild
                // triggered while user was browsing), and the index can also
                // go down mid-scroll. Either way: stop appending, keep the
                // rows already on screen rather than clearing them.
                if (page.warming || page.indexUnavailable) {
                    pagingState.hasMore = true
                    showLoadStatus(
                        message = getString(R.string.recording_library_page_unavailable),
                        showProgress = false,
                        retry = RetryTarget.NEXT_PAGE
                    )
                    return@runOnUiThread
                }
                // The server fell back to the other mode mid-list: start again from page 1 rather than mix rows.
                if (filter.group != null && (page.group == "event") != eventList) {
                    loadRecordingsForSelectedDate()
                    return@runOnUiThread
                }

                pagingState.page = pageNum
                pagingState.totalCount = page.totalCount
                pagingState.accumulated.addAll(page.recordings)
                pagingState.hasMore = pageNum < page.totalPages
                renderRecordings(pagingState.accumulated.toList())
                hideLoadStatus()
            }
        }
    }

    /**
     * Schedule a warming-state retry. Cancels any prior pending retry so
     * we don't stack runnables on the main looper. Uses exponential backoff
     * (2 s → 4 s → 8 s → 10 s cap) so a long warmup (60+ s on a 2 k clip
     * library) doesn't hammer the daemon HTTP server with one request
     * per 1.5 s per connected client.
     */
    private fun scheduleWarmupRetry(gen: Int) {
        warmupPollRunnable?.let { mainHandler.removeCallbacks(it) }
        val attempt = warmupRetryAttempt.coerceAtMost(WARMING_POLL_MAX_ATTEMPTS_FOR_BACKOFF)
        val delay = (WARMING_POLL_INITIAL_MS shl attempt).coerceAtMost(WARMING_POLL_CAP_MS)
        warmupRetryAttempt++
        val r = Runnable {
            if (!isAdded || view == null) return@Runnable
            if (gen != pagingState.generation) return@Runnable
            warmupPollRunnable = null
            // Re-enter loadFirstPage; if still warming it'll re-schedule.
            loadFirstPage()
        }
        warmupPollRunnable = r
        mainHandler.postDelayed(r, delay)
    }

    /**
     * "Recordings index unavailable" state. Mirrors [showWarmingState]'s view
     * wiring so the panel is never left blank; the copy deliberately says the
     * clips are safe, because this is an index failure and NOT an empty
     * library. [scheduleWarmupRetry] polls us out of it on recovery.
     */
    private fun showIndexDownState() {
        if (currentList.isNotEmpty()) {
            showLoadStatus(
                message = getString(R.string.recording_lib_index_down_title),
                showProgress = false,
                retry = RetryTarget.FIRST_PAGE
            )
            return
        }
        currentList = emptyList()
        recordingAdapter.submitList(emptyList())
        recyclerRecordings.visibility = View.GONE
        setInitialLoadingVisible(false)
        emptyStateContainer?.visibility = View.VISIBLE
        tvEmptyState.visibility = View.VISIBLE
        tvEmptyState.text = getString(R.string.recording_lib_index_down_title)
        tvEmptyStateBody?.visibility = View.VISIBLE
        tvEmptyStateBody?.text = getString(R.string.recording_lib_index_down_body)
        // Filters aren't the reason the list is empty — hide the clear-filters
        // affordance so the user isn't sent down a dead end.
        btnEmptyClearFilters?.visibility = View.GONE
        btnEmptyRetry?.visibility = View.VISIBLE
        retryTarget = RetryTarget.FIRST_PAGE
    }

    /**
     * Render the "Building library index" skeleton. Reuses the empty-state
     * container so we don't add a separate widget — message + progress
     * counter only. Hides the recycler.
     */
    private fun showWarmingState(done: Int, total: Int) {
        if (currentList.isNotEmpty()) {
            showLoadStatus(
                message = if (total > 0) {
                    getString(R.string.recording_lib_building_index_progress, done, total)
                } else {
                    getString(R.string.recording_lib_building_index_title)
                },
                showProgress = true,
                retry = null
            )
            return
        }
        currentList = emptyList()
        recordingAdapter.submitList(emptyList())
        recyclerRecordings.visibility = View.GONE
        setInitialLoadingVisible(false)
        emptyStateContainer?.visibility = View.VISIBLE
        tvEmptyState.visibility = View.VISIBLE
        tvEmptyState.text = getString(R.string.recording_lib_building_index_title)
        tvEmptyStateBody?.visibility = View.VISIBLE
        tvEmptyStateBody?.text = if (total > 0) {
            getString(R.string.recording_lib_building_index_progress, done, total)
        } else {
            getString(R.string.recording_lib_building_index_body)
        }
        btnEmptyClearFilters?.visibility = View.GONE
        btnEmptyRetry?.visibility = View.GONE
    }

    /**
     * Direct-FS fallback. Mirrors the legacy behavior: scan everything,
     * apply the same client-side filtering the API would have done, render
     * a single non-paged list. Disables the scroll listener so spurious
     * "near end" triggers don't try to fetch.
     */
    private fun loadFallback() {
        if (scanExecutor.isShutdown) return
        pagingState.fallbackActive = true
        pagingState.hasMore = false

        val year = calendar.get(Calendar.YEAR)
        val month = calendar.get(Calendar.MONTH)
        val gen = pagingState.generation

        Log.d(TAG, "loadFallback (direct-FS) for $year-${month+1}-$selectedDay")

        scanExecutor.submit {
            try {
                val allRecordings = if (dateNarrowed) {
                    RecordingScanner.getRecordingsForDate(requireContext(), year, month, selectedDay)
                } else {
                    RecordingScanner.scanRecordings(requireContext())
                }

                val acceptedTypes = mutableSetOf<RecordingFile.RecordingType>()
                fun include(f: RecordingFilter) {
                    when (f) {
                        RecordingFilter.ALL -> {
                            acceptedTypes += RecordingFile.RecordingType.NORMAL
                            acceptedTypes += RecordingFile.RecordingType.SENTRY
                            acceptedTypes += RecordingFile.RecordingType.PROXIMITY
                            acceptedTypes += RecordingFile.RecordingType.OEM_DASHCAM
                            acceptedTypes += RecordingFile.RecordingType.REPLAY
                        }
                        RecordingFilter.NORMAL -> {
                            // NORMAL filter (parent: Dashcam segment) folds in OEM
                            // Dashcam clips so dvr_*.mp4 surfaces alongside cam_*.
                            acceptedTypes += RecordingFile.RecordingType.NORMAL
                            acceptedTypes += RecordingFile.RecordingType.OEM_DASHCAM
                        }
                        RecordingFilter.SENTRY ->     acceptedTypes += RecordingFile.RecordingType.SENTRY
                        RecordingFilter.PROXIMITY ->  acceptedTypes += RecordingFile.RecordingType.PROXIMITY
                        RecordingFilter.REPLAY ->     acceptedTypes += RecordingFile.RecordingType.REPLAY
                    }
                }
                include(currentFilter)
                extraFilter?.let { include(it) }
                val typeFiltered = allRecordings.filter { it.type in acceptedTypes }

                val filterState = currentNarrowingState()
                val recordings = typeFiltered.filter { rec ->
                    filterState.matchesFallback(
                        storageType = rec.storageType,
                        placeShortLabel = rec.placeShortLabel,
                        placeMediumLabel = rec.placeMediumLabel,
                        placeDisplayName = rec.placeDisplayName,
                        actorClasses = rec.actorClasses,
                        peakSeverity = rec.peakSeverity,
                        hasSidecar = rec.peakSeverity != null || rec.actorClasses.isNotEmpty()
                    )
                }

                activity?.runOnUiThread {
                    if (!isAdded || view == null) return@runOnUiThread
                    if (gen != pagingState.generation) return@runOnUiThread
                    pagingState.accumulated.clear()
                    pagingState.accumulated.addAll(recordings)
                    pagingState.totalCount = recordings.size
                    renderRecordings(recordings)
                    hideLoadStatus()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Fallback scan error", e)
                activity?.runOnUiThread {
                    if (!isAdded || view == null || gen != pagingState.generation) {
                        return@runOnUiThread
                    }
                    showFatalLoadState()
                }
            }
        }
    }

    private fun renderRecordings(
        recordings: List<RecordingFile>,
        onCommitted: (() -> Unit)? = null
    ) {
        currentList = recordings

        onListChanged?.invoke(recordings)

        // Decoration mode: time-of-day buckets only when the user has narrowed
        // to a single day. When the list spans every day, group by date instead
        // — otherwise a clip from Tuesday morning and one from Friday morning
        // both fall under "MORNING" together, which reads as a bug.
        sectionHeaderDecoration?.singleDayMode = dateNarrowed

        if (recordings.isEmpty()) {
            recyclerRecordings.visibility = View.GONE
            setInitialLoadingVisible(false)
            emptyStateContainer?.visibility = View.VISIBLE
            tvEmptyState.visibility = View.VISIBLE

            // Distinguish "filters too narrow" from "nothing on disk" so the
            // empty-state body and CTA make sense.
            //
            // hasFilters = anything that could be narrowing the visible set.
            // The segment selector itself (currentFilter) doesn't count —
            // dropping that just sends the user to the other tab and the
            // disk could still be empty there too.
            val hasFilters = currentNarrowingState().hasActiveNarrowing
            btnEmptyRetry?.visibility = View.GONE
            if (hasFilters) {
                tvEmptyState.text = getString(R.string.recording_lib_empty_title)
                tvEmptyStateBody?.visibility = View.VISIBLE
                tvEmptyStateBody?.text = getString(R.string.recording_lib_empty_body)
                btnEmptyClearFilters?.visibility = View.VISIBLE
            } else {
                tvEmptyState.text = getString(R.string.recording_lib_empty_disk_title)
                tvEmptyStateBody?.visibility = View.VISIBLE
                tvEmptyStateBody?.text = getString(R.string.recording_lib_empty_disk_body)
                btnEmptyClearFilters?.visibility = View.GONE
            }
            recordingAdapter.submitList(emptyList()) {
                onRenderedListCommitted()
                onCommitted?.invoke()
            }
        } else {
            recyclerRecordings.visibility = View.VISIBLE
            setInitialLoadingVisible(false)
            emptyStateContainer?.visibility = View.GONE
            tvEmptyState.visibility = View.GONE
            recordingAdapter.submitList(recordings) {
                // After the diff applies, the decoration reads `currentList`
                // and re-paints sections.
                recyclerRecordings.invalidateItemDecorations()
                onRenderedListCommitted()
                onCommitted?.invoke()
            }
        }
    }

    private fun onRenderedListCommitted() {
        if (!::recordingAdapter.isInitialized) return
        if (pendingSelectAll && recordingAdapter.selectMode) {
            selectAllRecordings()
        } else if (pendingRestoredSelectionPaths.isNotEmpty()) {
            resolveRestoredSelectionIfNeeded()
        } else if (!selectionLoadInProgress && recordingAdapter.selectMode) {
            recordingAdapter.retainSelection(
                currentList.mapTo(mutableSetOf()) { it.path }
            )
        }
        // After layout, so the visible window is known.
        if (safeKeepActive) recyclerRecordings.post { refreshSafeKeepStates() }
    }

    private fun setInitialLoadingVisible(visible: Boolean) {
        val block = initialLoadingContainer ?: return
        val visibility = if (visible) View.VISIBLE else View.GONE
        if (block.visibility == visibility) return
        block.visibility = visibility
        if (visible) {
            skeleton?.follow(R.id.initialLoadingContainer)
        } else {
            skeleton?.cancel()
        }
    }

    private fun showFirstPageLoading() {
        retryTarget = null
        btnEmptyRetry?.visibility = View.GONE
        if (currentList.isEmpty()) {
            recyclerRecordings.visibility = View.GONE
            emptyStateContainer?.visibility = View.GONE
            setInitialLoadingVisible(true)
            hideLoadStatus()
        } else {
            showLoadStatus(
                message = getString(R.string.recording_library_refreshing),
                showProgress = true,
                retry = null
            )
        }
    }

    private fun showFatalLoadState() {
        retryTarget = RetryTarget.FIRST_PAGE
        if (currentList.isNotEmpty()) {
            showLoadStatus(
                message = getString(R.string.recording_library_refresh_error),
                showProgress = false,
                retry = RetryTarget.FIRST_PAGE
            )
            return
        }
        setInitialLoadingVisible(false)
        recyclerRecordings.visibility = View.GONE
        emptyStateContainer?.visibility = View.VISIBLE
        tvEmptyState.text = getString(R.string.recording_library_fatal_title)
        tvEmptyStateBody?.text = getString(R.string.recording_library_fatal_body)
        tvEmptyStateBody?.visibility = View.VISIBLE
        btnEmptyClearFilters?.visibility = View.GONE
        btnEmptyRetry?.visibility = View.VISIBLE
    }

    private fun showLoadStatus(
        message: String,
        showProgress: Boolean,
        retry: RetryTarget?
    ) {
        retryTarget = retry
        loadStatusBar?.visibility = View.VISIBLE
        loadStatusProgress?.visibility = if (showProgress) View.VISIBLE else View.GONE
        tvLoadStatus?.text = message
        btnLoadRetry?.visibility = if (retry != null) View.VISIBLE else View.GONE
    }

    private fun hideLoadStatus() {
        retryTarget = null
        loadStatusBar?.visibility = View.GONE
        btnLoadRetry?.visibility = View.GONE
    }

    private fun retryFailedLoad() {
        when (retryTarget) {
            RetryTarget.NEXT_PAGE -> loadNextPage()
            RetryTarget.FIRST_PAGE, null -> loadFirstPage()
        }
    }

    // -----------------------------------------------------------------
    // Playback / delete
    // -----------------------------------------------------------------

    private fun playRecording(recording: RecordingFile) {
        onPlayRecording?.let {
            it(recording)
            return
        }
        try {
            // Build a playlist from the currently visible list so the player
            // can offer prev/next that respects the user's filters & date.
            // The visible list is newest-first (ts_ms DESC); the player treats
            // index+1 as "next", so feed it in chronological order (oldest->
            // newest) and "next" / auto-advance lands on the NEWER clip while
            // the on-screen library stays descending.
            val ordered = currentList.asReversed()
            val paths = ordered.map { it.playbackSource }.toTypedArray()
            val titles = ordered.map { it.name }.toTypedArray()
            val idx = ordered.indexOfFirst { it.path == recording.path }
            val bundle = Bundle().apply {
                putString(VideoPlayerFragment.ARG_VIDEO_PATH, recording.playbackSource)
                putString(VideoPlayerFragment.ARG_VIDEO_TITLE, recording.name)
                if (paths.isNotEmpty()) {
                    putStringArray(VideoPlayerFragment.ARG_PLAYLIST_PATHS, paths)
                    putStringArray(VideoPlayerFragment.ARG_PLAYLIST_TITLES, titles)
                    putInt(VideoPlayerFragment.ARG_PLAYLIST_INDEX, idx.coerceAtLeast(0))
                    VideoPlayerFragment.putCameraSources(this, ordered, advancedOptions)
                    VideoPlayerFragment.putWatchMarks(this, ordered)
                }
            }
            androidx.navigation.fragment.NavHostFragment.findNavController(this)
                .navigate(
                    R.id.action_global_videoPlayer,
                    bundle,
                    com.overdrive.app.ui.util.NavOptionsExt.m3SharedAxisZ()
                )
        } catch (e: Exception) {
            try {
                val uri = recording.contentUri ?: FileProvider.getUriForFile(
                    requireContext(),
                    "${requireContext().packageName}.fileprovider",
                    recording.file
                )
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "video/mp4")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, getString(R.string.play_with_chooser)))
            } catch (e2: Exception) {
                appToast?.show(
                    getString(R.string.toast_cannot_play_video, e2.message ?: ""),
                    AppToast.Kind.ERROR)
            }
        }
    }

    /**
     * Per-tile share — invokes the system chooser with a single video URI
     * vended through FileProvider so external apps (Telegram, Mail,
     * messenger, etc.) can read the clip without a runtime grant.
     */
    private fun shareSingleRecording(recording: RecordingFile) {
        val ctx = context ?: return
        if (recording.isEvent) {
            // The row is the event: both videos go, the 360° one first.
            shareFiles(ctx, recording.videosToShare)
            return
        }
        try {
            val uri = recording.contentUri ?: FileProvider.getUriForFile(
                ctx,
                "${ctx.packageName}.fileprovider",
                recording.file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.action_share)))
        } catch (e: Exception) {
            Log.e(TAG, "Share failed", e)
            appToast?.show(e.message ?: getString(R.string.toast_share_failed), AppToast.Kind.ERROR)
        }
    }

    private fun confirmCreateIncidentPack(recording: RecordingFile) {
        if (recording.recordingId.isNullOrEmpty()) {
            appToast?.show(
                getString(R.string.toast_evidence_pack_unavailable), AppToast.Kind.WARNING)
            return
        }
        MaterialAlertDialogBuilder(requireContext(), R.style.Theme_Overdrive_M3_Dialog)
            .setIcon(R.drawable.ic_smart_toy)
            .setTitle(getString(R.string.dialog_create_evidence_pack_title))
            .setMessage(getString(R.string.dialog_create_evidence_pack_message))
            .setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.action_create_evidence_pack)) { _, _ ->
                createIncidentPack(recording.recordingId)
            }
            .show()
    }

    private fun createIncidentPack(recordingId: String) {
        if (scanExecutor.isShutdown ||
            !incidentPackInProgress.compareAndSet(false, true)
        ) {
            return
        }
        val cache = File(requireContext().cacheDir, "incident-packs")
        appToast?.show(
            getString(R.string.toast_evidence_pack_creating), AppToast.Kind.INFO)
        scanExecutor.submit {
            val result = try {
                RecordingsApiClient.createIncidentPack(recordingId, cache)
            } finally {
                incidentPackInProgress.set(false)
            }
            activity?.runOnUiThread {
                if (!isAdded || view == null) return@runOnUiThread
                val file = result.file
                if (file == null) {
                    appToast?.show(
                        getString(
                            R.string.toast_evidence_pack_failed,
                            result.error ?: getString(result.errorRes ?: R.string.error_unknown)
                        ),
                        AppToast.Kind.ERROR
                    )
                    return@runOnUiThread
                }
                shareIncidentPack(file)
            }
        }
    }

    private fun shareIncidentPack(file: File) {
        val ctx = context ?: return
        try {
            val uri = FileProvider.getUriForFile(
                ctx,
                "${ctx.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            appToast?.show(
                getString(R.string.toast_evidence_pack_ready), AppToast.Kind.SUCCESS)
            startActivity(
                Intent.createChooser(
                    intent,
                    getString(R.string.action_share_evidence_pack)
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Evidence-pack share failed", e)
            appToast?.show(
                getString(
                    R.string.toast_evidence_pack_failed,
                    e.message ?: getString(R.string.error_unknown)
                ),
                AppToast.Kind.ERROR
            )
        }
    }

    /**
     * Multi-select share — bulk dispatches the selected clips through
     * ACTION_SEND_MULTIPLE so any chooser target can ingest the whole
     * batch in one tap. Falls back gracefully if no app handles it.
     */
    private fun shareSelectedRecordings() {
        val ctx = context ?: return
        val selected = recordingAdapter.getSelectedRecordings()
        if (selected.isEmpty()) return
        // Every video of the selected events.
        val files = selected.flatMap { it.videosToShare }
        if (shareFiles(ctx, files)) {
            appToast?.show(getString(R.string.toast_share_recordings, selected.size), AppToast.Kind.INFO)
            exitSelectMode()
        }
    }

    private fun shareFiles(ctx: android.content.Context, files: List<RecordingFile>): Boolean {
        try {
            val uris = ArrayList<android.net.Uri>(files.size)
            for (rec in files) {
                val u = rec.contentUri ?: FileProvider.getUriForFile(
                    ctx,
                    "${ctx.packageName}.fileprovider",
                    rec.file
                )
                uris.add(u)
            }
            val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "video/mp4"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.action_share)))
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Bulk share failed", e)
            appToast?.show(e.message ?: getString(R.string.toast_share_failed), AppToast.Kind.ERROR)
            return false
        }
    }

    private fun confirmDelete(recording: RecordingFile) {
        if (recording.isEvent && !recording.recordingId.isNullOrEmpty()) {
            confirmDeleteEvents(listOf(recording))
            return
        }
        MaterialAlertDialogBuilder(requireContext(), R.style.Theme_Overdrive_M3_Dialog)
            .setIcon(R.drawable.ic_delete)
            .setTitle(getString(R.string.dialog_delete_recording_title))
            .setMessage(getString(R.string.dialog_delete_recording_message, recording.name))
            .setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.dialog_delete)) { _, _ ->
                deleteRecording(recording)
            }
            .show()
    }

    /** Advanced options, from the host: each video of an event on its own. */
    var advancedOptions = false
        set(value) {
            field = value
            if (::recordingAdapter.isInitialized) recordingAdapter.advancedOptions = value
        }

    /** One video of an event: shared alone, or deleted alone through the per-recording delete. */
    private fun onVideoAction(event: RecordingFile, action: RecordingAdapter.VideoAction) {
        val video360 = event.copy(partners = emptyList())
        val front = event.partners
        when (action) {
            RecordingAdapter.VideoAction.SHARE_360 -> shareSingleRecording(video360)
            RecordingAdapter.VideoAction.SHARE_FRONT ->
                if (front.size == 1) shareSingleRecording(front[0]) else context?.let { shareFiles(it, front) }
            RecordingAdapter.VideoAction.DELETE_360 -> confirmDeleteVideo(
                R.string.dialog_delete_360_only_title, R.string.dialog_delete_360_only_body) { deleteRecording(video360) }
            RecordingAdapter.VideoAction.DELETE_FRONT -> {
                // A front video that runs into the next event takes that event's first seconds with it.
                val overlap = event.overlapsNext || front.any { it.overlapsNext }
                val done = getString(R.string.toast_front_video_deleted)
                confirmDeleteVideo(R.string.dialog_delete_front_only_title,
                    if (overlap) R.string.dialog_delete_front_only_body_overlap else R.string.dialog_delete_front_only_body) {
                    if (front.size == 1) deleteRecording(front[0], done) else batchDeleteRecordings(front, done)
                }
            }
        }
    }

    private fun confirmDeleteVideo(title: Int, body: Int, delete: () -> Unit) {
        MaterialAlertDialogBuilder(requireContext(), R.style.Theme_Overdrive_M3_Dialog)
            .setIcon(R.drawable.ic_delete)
            .setTitle(getString(title))
            .setMessage(getString(body))
            .setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.dialog_delete_video_confirm)) { _, _ -> delete() }
            .show()
    }

    private fun deleteRecording(recording: RecordingFile, doneToast: String? = null) {
        if (scanExecutor.isShutdown) return
        scanExecutor.submit {
            val deleted = RecordingScanner.deleteRecording(recording)
            activity?.runOnUiThread {
                if (!isAdded || view == null) return@runOnUiThread
                if (deleted) {
                    appToast?.show(
                        doneToast ?: getString(R.string.toast_recording_deleted), AppToast.Kind.SUCCESS)
                    loadRecordingsForSelectedDate()
                    onContentChanged?.invoke()
                } else {
                    appToast?.show(
                        getString(R.string.toast_recording_delete_failed), AppToast.Kind.ERROR)
                }
            }
        }
    }

    private fun confirmBatchDelete() {
        val selected = recordingAdapter.getSelectedRecordings()
        if (selected.isEmpty()) return
        if (eventList && selected.any { it.isEvent } && selected.all { !it.recordingId.isNullOrEmpty() }) {
            confirmDeleteEvents(selected)
            return
        }

        MaterialAlertDialogBuilder(requireContext(), R.style.Theme_Overdrive_M3_Dialog)
            .setIcon(R.drawable.ic_delete)
            .setTitle(resources.getQuantityString(R.plurals.delete_recordings_title, selected.size, selected.size))
            .setMessage(resources.getQuantityString(R.plurals.delete_recordings_message, selected.size, selected.size))
            .setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.dialog_delete)) { _, _ ->
                batchDeleteRecordings(selected)
            }
            .show()
    }

    private fun batchDeleteRecordings(recordings: List<RecordingFile>, doneToast: String? = null) {
        if (scanExecutor.isShutdown) return

        scanExecutor.submit {
            var deleted = 0
            var failed = 0

            for (recording in recordings) {
                if (RecordingScanner.deleteRecording(recording)) {
                    deleted++
                } else {
                    failed++
                }
            }

            activity?.runOnUiThread {
                if (isAdded) {
                    if (failed > 0) {
                        appToast?.show(
                            getString(R.string.toast_batch_delete_partial, deleted, failed),
                            AppToast.Kind.WARNING)
                    } else {
                        appToast?.show(
                            doneToast ?: resources.getQuantityString(
                                R.plurals.recordings_deleted_count, deleted, deleted),
                            AppToast.Kind.SUCCESS)
                    }
                    exitSelectMode()
                    loadRecordingsForSelectedDate()
                    // Same notification as single-delete — keeps the
                    // parent's chip set in sync after a multi-clip purge.
                    onContentChanged?.invoke()
                }
            }
        }
    }

    /** Events mode: each 360° video goes with the dashcam front videos it owns, in one call. */
    private fun confirmDeleteEvents(events: List<RecordingFile>) {
        val one = events.size == 1
        val overlap = events.any { it.overlapsNext }
        val body = when {
            one && overlap -> R.string.dialog_delete_event_body_overlap
            one -> R.string.dialog_delete_event_body
            overlap -> R.string.delete_events_body
            else -> R.string.delete_events_body_plain
        }
        MaterialAlertDialogBuilder(requireContext(), R.style.Theme_Overdrive_M3_Dialog)
            .setIcon(R.drawable.ic_delete)
            .setTitle(
                if (one) getString(R.string.dialog_delete_event_title)
                else resources.getQuantityString(R.plurals.delete_events_title, events.size, events.size)
            )
            .setMessage(getString(body))
            .setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(if (one) R.string.dialog_delete_event_confirm else R.string.dialog_delete)) { _, _ ->
                deleteEvents(events)
            }
            .show()
    }

    private fun deleteEvents(events: List<RecordingFile>) {
        if (scanExecutor.isShutdown) return
        val ids = events.mapNotNull { it.recordingId }
        // The dashcam front videos on screen: one that joined after the list was drawn stays.
        val partnerIds = events.flatMap { e -> e.partners.mapNotNull { it.recordingId } }
        scanExecutor.submit {
            val result = RecordingsApiClient.deleteEvents(ids, partnerIds)
            activity?.runOnUiThread {
                if (!isAdded || view == null) return@runOnUiThread
                when {
                    result == null && events.size > 1 -> appToast?.show(
                        getString(R.string.toast_batch_delete_partial, 0, events.size), AppToast.Kind.ERROR)
                    result == null || (events.size == 1 && result.firstStatus == "failed") ->
                        appToast?.show(getString(R.string.toast_event_delete_failed), AppToast.Kind.ERROR)
                    events.size == 1 && result.firstStatus == "partial" ->
                        appToast?.show(getString(R.string.toast_event_front_left), AppToast.Kind.WARNING)
                    events.size == 1 ->
                        appToast?.show(getString(R.string.toast_event_deleted), AppToast.Kind.SUCCESS)
                    result.failed > 0 -> appToast?.show(
                        getString(R.string.toast_batch_delete_partial, result.deleted, result.failed),
                        AppToast.Kind.WARNING)
                    else -> appToast?.show(
                        resources.getQuantityString(R.plurals.toast_events_deleted, result.deleted, result.deleted),
                        AppToast.Kind.SUCCESS)
                }
                if (events.size > 1 && result != null && result.partial > 0) {
                    appToast?.show(getString(R.string.toast_event_front_left), AppToast.Kind.WARNING)
                }
                if (recordingAdapter.selectMode) exitSelectMode()
                loadRecordingsForSelectedDate()
                onContentChanged?.invoke()
            }
        }
    }

    private fun exitSelectMode() {
        pendingRestoredSelectionPaths = emptySet()
        pendingSelectAll = false
        allMatchingSelected = false
        selectionLoadInProgress = false
        setSelectionActionsEnabled(true)
        hideLoadStatus()
        recordingAdapter.exitSelectMode()
        renderSelectionChrome()
    }

    override fun onResume() {
        super.onResume()
        safeKeepResumed = true
        safeKeepRechecksLeft = SAFEKEEP_RECHECKS
        checkSafeKeep()
    }

    override fun onPause() {
        safeKeepResumed = false
        cancelSafeKeepPoll()
        mainHandler.removeCallbacks(safeKeepRecheck)
        cancelPendingMenu()
        prefetchRead?.cancel(false)
        prefetchRead = null
        super.onPause()
    }

    // -----------------------------------------------------------------
    // SafeKeep pills + actions
    // -----------------------------------------------------------------

    private fun checkSafeKeep() {
        val executor = safeKeepExecutor?.takeUnless { it.isShutdown } ?: return
        val gen = safeKeepGeneration
        executor.execute {
            val active = SafeKeepClipClient.isActive()
            mainHandler.post {
                if (gen != safeKeepGeneration || view == null || !::recordingAdapter.isInitialized) {
                    return@post
                }
                if (active == null) {
                    // No answer (daemon busy or restarting) is not "off": keep what is shown and ask again.
                    if (safeKeepResumed) {
                        val delay = if (safeKeepRechecksLeft-- > 0) SAFEKEEP_RECHECK_MS else SAFEKEEP_RECHECK_SLOW_MS
                        mainHandler.removeCallbacks(safeKeepRecheck)
                        mainHandler.postDelayed(safeKeepRecheck, delay)
                    }
                    if (safeKeepActive) refreshSafeKeepStates()
                    return@post
                }
                safeKeepActive = active
                if (active) {
                    // Menus offer SafeKeep from now on, even before the first clip states arrive.
                    recordingAdapter.setSafeKeepStates(true, HashMap(safeKeepStates))
                    refreshSafeKeepStates()
                } else {
                    clearSafeKeep()
                }
            }
        }
    }

    private fun clearSafeKeep() {
        cancelSafeKeepPoll()
        safeKeepStates.clear()
        safeKeepReadAt.clear()
        safeKeepUploadGraceUntil.clear()
        if (::recordingAdapter.isInitialized) recordingAdapter.setSafeKeepStates(false, emptyMap())
    }

    /** Coalesced: at most one request in flight, one queued behind it. */
    private fun refreshSafeKeepStates() {
        cancelSafeKeepPoll()
        if (!safeKeepActive || !safeKeepResumed || view == null || !::recordingAdapter.isInitialized) return
        if (safeKeepFetchInFlight) {
            safeKeepFetchQueued = true
            return
        }
        val names = safeKeepWindowNames()
        if (names.isEmpty()) return
        val executor = safeKeepExecutor?.takeUnless { it.isShutdown } ?: return
        val gen = safeKeepGeneration
        safeKeepFetchInFlight = true
        executor.execute {
            val result = SafeKeepClipClient.clipStates(names)
            mainHandler.post {
                if (gen != safeKeepGeneration) return@post
                onSafeKeepStates(names, result)
            }
        }
    }

    private fun onSafeKeepStates(asked: List<String>, result: SafeKeepClipClient.StatesResult?) {
        safeKeepFetchInFlight = false
        if (view == null || !::recordingAdapter.isInitialized) return
        if (result?.disabled == true) {
            safeKeepActive = false
            clearSafeKeep()
            return
        }
        if (result != null && safeKeepActive) {
            mergeClipStates(asked, result.states)
            recordingAdapter.setSafeKeepStates(true, HashMap(safeKeepStates))
        }
        if (safeKeepFetchQueued) {
            safeKeepFetchQueued = false
            refreshSafeKeepStates()
            return
        }
        val busy = asked.any { safeKeepStates[it]?.inFlight == true }
        if (safeKeepActive && safeKeepResumed && (busy || result == null)) {
            // No answer is retried more slowly than an upload in progress is polled.
            mainHandler.postDelayed(safeKeepPoll, if (result == null) SAFEKEEP_RECHECK_MS else SAFEKEEP_POLL_MS)
        }
    }

    /** File names around the visible rows, capped at the endpoint's per-call limit. */
    private fun safeKeepWindowNames(): List<String> {
        val list = recordingAdapter.currentList
        if (list.isEmpty()) return emptyList()
        val lm = recyclerRecordings.layoutManager as? GridLayoutManager
        var first = lm?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        var last = lm?.findLastVisibleItemPosition() ?: RecyclerView.NO_POSITION
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) {
            first = 0
            last = 0
        }
        val from = (first - SAFEKEEP_WINDOW_PAD).coerceAtLeast(0)
        val to = (last + SAFEKEEP_WINDOW_PAD).coerceAtMost(list.size - 1)
        val out = LinkedHashSet<String>()
        for (i in from..to) {
            out.add(list[i].file.name)
            list[i].partners.forEach { out.add(it.file.name) }
            if (out.size >= SafeKeepClipClient.MAX_FILES_PER_CALL) break
        }
        return out.toList()
    }

    private fun onSafeKeepAction(recording: RecordingFile, action: RecordingAdapter.SafeKeepAction) {
        val name = recording.file.name
        if (action == RecordingAdapter.SafeKeepAction.OPEN_CLOUD) {
            val link = recordingAdapter.safeKeepState(name)?.link
            if (link == null) {
                appToast?.show(getString(R.string.toast_safekeep_open_failed), AppToast.Kind.ERROR)
                return
            }
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
            } catch (e: Exception) {
                appToast?.show(getString(R.string.toast_safekeep_open_failed), AppToast.Kind.ERROR)
            }
            return
        }
        if (recording.isEvent) {
            onEventSafeKeepAction(recording, action)
            return
        }
        val executor = safeKeepExecutor?.takeUnless { it.isShutdown } ?: return
        val gen = safeKeepGeneration
        // Stale from the tap on: a ⋮ reopened while this runs, or after it, re-reads the clip.
        safeKeepReadAt.remove(name)
        // Counted: a second tap on the same clip stays protected until its own call returns.
        val firstPending = !safeKeepActionPending.containsKey(name)
        safeKeepActionPending[name] = (safeKeepActionPending[name] ?: 0) + 1
        // Optimistic: the menu and pill show the outcome from the tap; a failure reverts it below.
        val prior = safeKeepStates[name]
        val optimistic = when (action) {
            RecordingAdapter.SafeKeepAction.UPLOAD_NOW ->
                (prior ?: SafeKeepClipClient.ClipState("queued", 0, null, null, false))
                    .let { if (it.inFlight || it.state == "saved") it else it.copy(state = "queued") }
            RecordingAdapter.SafeKeepAction.LOCK ->
                prior?.copy(locked = true) ?: SafeKeepClipClient.ClipState("none", 0, null, null, true)
            else -> prior?.copy(locked = false)
        }
        if (optimistic != null && safeKeepActive) {
            safeKeepStates[name] = optimistic
            recordingAdapter.setSafeKeepStates(true, HashMap(safeKeepStates))
        }
        executor.execute {
            val result = when (action) {
                RecordingAdapter.SafeKeepAction.UPLOAD_NOW -> SafeKeepClipClient.uploadNow(name)
                RecordingAdapter.SafeKeepAction.LOCK -> SafeKeepClipClient.setLocked(name, true)
                else -> SafeKeepClipClient.setLocked(name, false)
            }
            mainHandler.post {
                if (gen != safeKeepGeneration || view == null) return@post
                val left = (safeKeepActionPending[name] ?: 1) - 1
                if (left <= 0) safeKeepActionPending.remove(name) else safeKeepActionPending[name] = left
                safeKeepReadAt.remove(name)
                if (result.error == "disabled") {
                    // The daemon's 409 "disabled": SafeKeep was switched off elsewhere; drop its pills and items.
                    safeKeepActive = false
                    clearSafeKeep()
                }
                // Revert only a lone action; with several in flight [prior] may be another optimistic
                // state, so the follow-up read restores the truth instead.
                if (!result.ok && firstPending && left <= 0 && optimistic != null &&
                    safeKeepStates[name] == optimistic
                ) {
                    if (prior == null) safeKeepStates.remove(name) else safeKeepStates[name] = prior
                    if (safeKeepActive) recordingAdapter.setSafeKeepStates(true, HashMap(safeKeepStates))
                }
                if (result.ok && action == RecordingAdapter.SafeKeepAction.UPLOAD_NOW) {
                    // The daemon queues it on its own thread; give a read that still says idle a moment.
                    safeKeepUploadGraceUntil[name] = SystemClock.uptimeMillis() + SAFEKEEP_UPLOAD_GRACE_MS
                }
                if (result.ok) {
                    val msg = when (action) {
                        RecordingAdapter.SafeKeepAction.UPLOAD_NOW -> R.string.toast_safekeep_upload_queued
                        RecordingAdapter.SafeKeepAction.LOCK -> R.string.toast_safekeep_locked
                        else -> R.string.toast_safekeep_unlocked
                    }
                    appToast?.show(getString(msg), AppToast.Kind.SUCCESS)
                } else {
                    val msg = when (result.error) {
                        "no_destination" -> getString(R.string.toast_safekeep_no_storage)
                        "lock_quota", "lock_full" -> getString(R.string.toast_safekeep_lock_full)
                        else -> getString(R.string.toast_safekeep_action_failed, safeKeepFailureText(result))
                    }
                    appToast?.show(msg, AppToast.Kind.ERROR)
                }
                cancelSafeKeepPoll()
                mainHandler.postDelayed(safeKeepPoll, SAFEKEEP_ACTION_REFRESH_MS)
            }
        }
    }

    /**
     * The row acts on the event: lock and unlock take every video together (lock-clips: all or none),
     * Upload now sends each video not saved yet. Lock-rest locks the video a partly locked event lacks.
     */
    private fun onEventSafeKeepAction(recording: RecordingFile, action: RecordingAdapter.SafeKeepAction) {
        val executor = safeKeepExecutor?.takeUnless { it.isShutdown } ?: return
        val gen = safeKeepGeneration
        val names = listOf(recording.file.name) + recording.partners.map { it.file.name }
        names.forEach { safeKeepReadAt.remove(it) }
        // Read on the main thread, where the cache lives.
        val unlocked = names.filter { safeKeepStates[it]?.locked != true }.ifEmpty { names }
        val notSaved = names.filter { safeKeepStates[it]?.state != "saved" && safeKeepStates[it]?.inFlight != true }
        executor.execute {
            val result = when (action) {
                RecordingAdapter.SafeKeepAction.LOCK -> SafeKeepClipClient.lockClips(names, true)
                RecordingAdapter.SafeKeepAction.UNLOCK -> SafeKeepClipClient.lockClips(names, false)
                RecordingAdapter.SafeKeepAction.LOCK_REST -> SafeKeepClipClient.lockClips(unlocked, true)
                else -> notSaved.map { SafeKeepClipClient.uploadNow(it) }
                    .firstOrNull { !it.ok } ?: SafeKeepClipClient.ActionResult(true, null, null)
            }
            mainHandler.post {
                if (gen != safeKeepGeneration || view == null) return@post
                if (result.error == "disabled") {
                    safeKeepActive = false
                    clearSafeKeep()
                }
                when {
                    result.ok -> appToast?.show(getString(when (action) {
                        RecordingAdapter.SafeKeepAction.UNLOCK -> R.string.toast_safekeep_unlocked
                        RecordingAdapter.SafeKeepAction.UPLOAD_NOW -> R.string.toast_safekeep_upload_queued
                        else -> R.string.toast_safekeep_event_locked
                    }), AppToast.Kind.SUCCESS)
                    // Some room, not enough for the event: nothing was locked.
                    result.error == "lock_quota" && result.fits.isNotEmpty() && result.fits.size < result.needed ->
                        MaterialAlertDialogBuilder(requireContext(), R.style.Theme_Overdrive_M3_Dialog)
                            .setIcon(R.drawable.ic_security_lock)
                            .setTitle(getString(R.string.safekeep_event_no_room_title))
                            .setMessage(getString(R.string.safekeep_event_no_room_body, result.needed, result.fits.size))
                            .setPositiveButton(getString(R.string.dialog_ok), null)
                            .apply {
                                // Advanced options: keep the 360° video alone when it is the one that fits.
                                if (advancedOptions && recording.file.name in result.fits) {
                                    setNeutralButton(getString(R.string.safekeep_lock_360_only)) { _, _ ->
                                        onSafeKeepAction(recording.copy(partners = emptyList()), RecordingAdapter.SafeKeepAction.LOCK)
                                    }
                                }
                            }
                            .show()
                    result.error == "lock_quota" || result.error == "lock_full" ->
                        appToast?.show(getString(R.string.toast_safekeep_lock_full), AppToast.Kind.ERROR)
                    result.error == "no_destination" ->
                        appToast?.show(getString(R.string.toast_safekeep_no_storage), AppToast.Kind.ERROR)
                    else -> appToast?.show(
                        getString(R.string.toast_safekeep_action_failed, safeKeepFailureText(result)), AppToast.Kind.ERROR)
                }
                cancelSafeKeepPoll()
                mainHandler.postDelayed(safeKeepPoll, SAFEKEEP_ACTION_REFRESH_MS)
            }
        }
    }

    /** Clip codes come back with the code as message, and app-side codes have none: never show a raw code. */
    private fun safeKeepFailureText(result: SafeKeepClipClient.ActionResult): String = when (result.error) {
        "unreachable" -> getString(R.string.safekeep_error_unreachable)
        "not_found" -> getString(R.string.safekeep_error_clip_not_found)
        "unsupported" -> getString(R.string.safekeep_error_unsupported)
        "save_failed" -> getString(R.string.safekeep_error_save_failed)
        else -> result.message?.takeIf { it != result.error } ?: getString(R.string.error_unknown)
    }

    override fun onDestroyView() {
        sectionHeaderDecoration?.let { recyclerRecordings.removeItemDecoration(it) }
        sectionHeaderDecoration = null
        if (pagingScrollListenerAttached) {
            recyclerRecordings.removeOnScrollListener(pagingScrollListener)
            pagingScrollListenerAttached = false
        }
        warmupPollRunnable?.let { mainHandler.removeCallbacks(it) }
        warmupPollRunnable = null
        cancelSafeKeepPoll()
        recyclerRecordings.removeOnScrollListener(safeKeepScrollListener)
        safeKeepGeneration += 1
        // shutdown, not shutdownNow: a tapped Lock/Upload still queued must reach the daemon.
        safeKeepExecutor?.shutdown()
        safeKeepExecutor = null
        safeKeepActive = false
        safeKeepFetchInFlight = false
        safeKeepFetchQueued = false
        safeKeepStates.clear()
        safeKeepReadAt.clear()
        safeKeepActionPending.clear()
        safeKeepUploadGraceUntil.clear()
        cancelPendingMenu()
        prefetchRead?.cancel(false)
        prefetchRead = null
        mainHandler.removeCallbacks(safeKeepRecheck)
        appToast?.cancel()
        appToast = null
        skeleton?.cancel()
        skeleton = null
        initialLoadingContainer = null
        pendingRestoredSelectionPaths = emptySet()
        pendingSelectAll = false
        allMatchingSelected = false
        selectionLoadInProgress = false
        // Bump generation so any in-flight background result lands as stale.
        pagingState.generation += 1
        // shutdownNow so a stuck disk walk doesn't hold the fragment alive.
        scanExecutor.shutdownNow()
        if (::recordingAdapter.isInitialized) {
            recyclerRecordings.adapter = null
            recordingAdapter.dispose()
        }
        currentList = emptyList()
        super.onDestroyView()
    }
}
