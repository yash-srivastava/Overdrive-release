/**
 * BYD Champ - Events Module
 * Calendar-based recording browser with video playback, pagination & thumbnails
 */

window.BYD = window.BYD || {};

BYD.events = {
    currentDate: new Date(),
    selectedDate: null,
    currentFilter: 'all',
    recordings: [],
    _thumbnailBatch: null,
    // The car makes missing thumbnails one by one and queues 17; a card gives up after about 30 s.
    _THUMBS_AT_ONCE: 24,
    totalCount: 0,
    datesWithRecordings: new Map(),
    currentPage: 1,
    // Per-page choices; 200 is the server cap (RecordingsApiHandler.pageSize).
    _PAGE_SIZES: [12, 24, 48, 96, 200],
    _PAGE_SIZE_LS: 'byd.events.pageSize',
    pageSize: (() => {
        try {
            const saved = parseInt(localStorage.getItem('byd.events.pageSize'), 10);
            return [12, 24, 48, 96, 200].indexOf(saved) >= 0 ? saved : 12;
        } catch (_) { return 12; }
    })(),
    totalPages: 1,
    
    // Watched state is stored on the daemon, not in per-browser localStorage.
    // Mark after 2.5 seconds of playback, or completion of a shorter clip.
    // The server fingerprints the file so replacements stay unwatched.
    _WATCHED_AFTER_MS: 2500,
    _watchActiveKey: null,
    _watchTimer: null,
    _watchShortPlayback: false,
    _watchWrites: new Set(),
    _watchListenersReady: false,
    _watchRevision: 0,
    _markAllWatchedBusy: false,

    // Multi-select state
    selectMode: false,
    selectedFiles: new Set(),
    // Selected rows by key, so an Events delete reaches picks made on other pages.
    _selRows: new Map(),
    _EVENT_SELECT_MAX: 100,

    // Videos | Events: saved = recordings.listGroupBy, dash = the car has dashcam clips (null: not known yet),
    // effective = the last list reply grouped (null: one is on its way). Local copies serve the first paint.
    _group: { saved: 'video', dash: null, loaded: false, writing: false, effective: null },
    _GROUP_LS: 'byd.events.groupBy',
    _DASH_LS: 'byd.events.hasDashcam',
    _EVENTS_TOLD_LS: 'byd.events.eventsTold',
    listAdvanced: false,

    // In-flight recording state. Populated only when the user is deep-linked
    // (?file=…) from a fresh notification AND the referenced file isn't yet
    // in the recordings list (it's still <name>.mp4.tmp on disk). The
    // recordings page renders a pinned placeholder card while this is set,
    // and polls /api/recordings/inflight/<file> every 2s to detect when the
    // post-record window finishes and the rename completes.
    inflightFilename: null,
    inflightPollHandle: null,

    // v3 actor/severity/proximity filter state (item 6). Empty values = no filter.
    actorFilter: { class: '', severity: '', proximity: '' },

    // Storage-volume filter. '' = all volumes (default — the index already
    // spans internal + SD + USB). Otherwise 'INTERNAL' / 'SD_CARD' / 'USB',
    // sent as the `storage` param to /api/recordings + /api/recordings/places.
    // Surfaces clips across every storage location and lets the user narrow to
    // one (e.g. "only what's on the SD card").
    storageFilter: '',

    // Free-text place substring filter — separate from actorFilter.place
    // (which is the exact-match chip selection). Routed through
    // /api/recordings + /api/recordings/places as `placeContains=` and
    // resolved server-side via RecordingsIndex.Filter.placeContains
    // (substring across short / medium / displayName labels, lowercase).
    // Stacks with the chip filter: if both are set, the SQL AND-chains
    // them so the chip wins (it's stricter), but the UI keeps both lit.
    // Lives outside actorFilter because it has its own input affordance,
    // its own debounce + state machine, and gets URL-persisted (q=…)
    // independently of the chip.
    placeContainsQuery: '',
    _placeSearchDebounceMs: 250,
    _placeSearchTimer: null,
    _placeSearchWired: false,

    // A clip owns its pending settings lookup and initial play attempt.
    _clipAudioStart: null,

    // Quadrant zoom state. Recordings are written as a single 2x2 mosaic
    // (Front=TL, Right=TR, Rear=BL, Left=BR by GpuMosaicRecorder convention);
    // this lets the user zoom to one camera at native resolution without a
    // re-encode. Persisted across clip changes via localStorage so a user
    // reviewing a sequence stays on the same camera until they switch back.
    // Valid values: 'all' | 'front' | 'right' | 'rear' | 'left'.
    //
    // Casing note: lowercase here for CSS class compatibility (.zoom-front
    // etc.). The native counterpart (ZoomableVideoView.Quadrant) uses
    // UPPERCASE for Kotlin idiom + SharedPreferences storage. The two
    // surfaces don't share storage, so this is a local convention only.
    _quadrant: 'all',
    // Composition layout of the currently-open clip ('standard' | 'dashcam'),
    // read from the sidecar in loadTimeline. Drives the double-tap hit-test
    // (_quadrantAtFit) and the `dashcam` CSS class on the wrap (which selects
    // the dashcam zoom rects). Mirrors ZoomableVideoView.Layout on native.
    _layout: 'standard',
    _quadrantWired: false,
    _playerLifecycleWired: false,
    _externalRecordingKey: null,
    _QUADRANT_LS_KEY: 'byd.events.quadrant',
    _QUADRANT_VALID: ['all', 'front', 'right', 'rear', 'left'],

    // Auto-hide state for the floating quadrant pill. Idle → fade out
    // after this many ms; any pointer movement / tap on the video resets
    // the timer. Mirrors VideoPlayerFragment.OVERLAY_HIDE_DELAY (3 s).
    _QUADRANT_HIDE_MS: 3000,
    _quadrantHideTimer: null,
    _activeRecordingKey: null,
    _activeRecording: null,
    // Events: the dashcam front video is on screen; kept across Prev/Next, reset on close.
    _srcFront: false,
    _recordingNavBusy: false,
    _recordingNavSerial: 0,
    _recordingNavBoundary: { '-1': false, '1': false },
    _timelineSeq: 0,
    // Off by default: continuing to the next clip is an opt-in (it streams over tunnels too).
    _playlist: { direction: 0, skipDvr: false, skipDvrOn: false, skipEvent: false, skipCam: false, unwatchedOnly: false, markedOnly: false, markAllWatchedOnEnd: false },
    _playlistRequest: null,
    _PLAYLIST_LS_KEY: 'byd.events.playlist',

    initPlaylist(player) {
        const settings = document.getElementById('eventsPlaylistSettings');
        if (!settings) return; // The shared Parking player has no playlist.
        try {
            const saved = JSON.parse(localStorage.getItem(this._PLAYLIST_LS_KEY));
            if (saved) {
                if ([-1, 0, 1].includes(saved.direction)) this._playlist.direction = saved.direction;
                for (const key of ['skipDvr', 'skipDvrOn', 'skipEvent', 'skipCam', 'unwatchedOnly', 'markedOnly', 'markAllWatchedOnEnd']) {
                    if (typeof saved[key] === 'boolean') this._playlist[key] = saved[key];
                }
            }
        } catch (error) { /* private mode or invalid stored settings */ }
        const modalSettings = settings.cloneNode(true);
        modalSettings.id = 'videoPlaylistSettings';
        modalSettings.open = false;
        const shortcuts = document.getElementById('videoShortcuts');
        shortcuts.parentNode.insertBefore(modalSettings, shortcuts);
        const controls = document.querySelectorAll('[data-playlist-option]');
        const sync = () => controls.forEach(control => {
            const value = this._playlist[control.dataset.playlistOption];
            if (control.type === 'checkbox') control.checked = value;
            else control.value = String(value);
        });
        controls.forEach(control => control.addEventListener('change', () => {
            const key = control.dataset.playlistOption;
            this._playlist[key] = control.type === 'checkbox' ? control.checked : Number(control.value);
            this._cancelPlaylistRequest();
            if (key === 'markedOnly' && this._markedPlayback) {
                this._markedPlayback.finished = false;
                this._markedPlayback.skip = false;
                this._updateMarkedPlayback(player);
            }
            sync();
            try { localStorage.setItem(this._PLAYLIST_LS_KEY, JSON.stringify(this._playlist)); }
            catch (error) { /* private mode */ }
        }));
        sync();
        document.getElementById('eventsPlaylistResume').addEventListener('click', () => this.seekPlaylist(true));
        player.addEventListener('ended', () => {
            if (!player.ended) return;
            this._markedWatched();
            this.seekPlaylist(false);
        });
        ['loadedmetadata', 'durationchange', 'playing', 'timeupdate', 'seeked'].forEach(type => {
            player.addEventListener(type, () => this._updateMarkedPlayback(player));
        });
        player.addEventListener('seeking', () => {
            if (this._markedPlayback) this._markedPlayback.finished = false;
        });
        player.addEventListener('play', () => {
            const state = this._markedPlayback;
            if (state && state.finished) {
                state.finished = false;
                player.currentTime = state.ranges[0][0];
            }
            this._updateMarkedPlayback(player);
        });
    },

    // Use the same duration ratio as the colored timeline. Point markers get
    // one second of context on either side; alone they never enable skipping.
    _markedRanges(data, duration) {
        if (!data || !Array.isArray(data.events) || !Number.isFinite(duration) || duration <= 0) return [];
        const total = data.durationMs > 0 && Number.isFinite(data.durationMs) ? data.durationMs : duration * 1000;
        const scale = duration / total;
        const ranges = [];
        const add = (start, end) => {
            start = Math.max(0, start);
            end = Math.min(duration, end);
            if (end > start) ranges.push([start, end]);
        };
        for (const event of data.events) {
            if (!event || !['motion', 'person', 'car', 'bike', 'animal'].includes(String(event.type).toLowerCase())
                    || !Number.isFinite(event.start) || !Number.isFinite(event.end) || event.end < event.start
                    || event.start < 0 || event.start >= total) continue;
            // A single-frame detection may have identical start/end timestamps.
            const at = event.start * scale;
            if (event.end === event.start) add(at - 1, at + 1);
            else add(at, event.end * scale);
        }
        if (!ranges.length) return [];
        const point = ms => {
            if (Number.isFinite(ms) && ms >= 0 && ms <= total) {
                const at = ms * scale;
                add(at - 1, at + 1);
            }
        };
        if (data.requestedPreRecordMs > 0) point(data.preRecordMs);
        if (Array.isArray(data.deterrents)) {
            for (const mark of data.deterrents) {
                if (mark && ['cloud', 'screen'].includes(mark.type)) point(mark.tMs);
            }
        }
        ranges.sort((a, b) => a[0] - b[0]);
        const merged = [];
        for (const range of ranges) {
            const last = merged[merged.length - 1];
            if (last && range[0] <= last[1]) last[1] = Math.max(last[1], range[1]);
            else merged.push(range);
        }
        return merged;
    },

    _updateMarkedPlayback(player, beforePlay = false) {
        const state = this._markedPlayback;
        if (!this._playlist.markedOnly || !state || !state.data || state.skip || state.finished
                || this._scrubbing || player.seeking || player.ended || (!beforePlay && player.paused)
                || !Number.isFinite(player.duration) || player.duration <= 0) return;
        if (state.duration !== player.duration) {
            state.duration = player.duration;
            state.ranges = this._markedRanges(state.data, player.duration);
        }
        if (!state.ranges.length) return;
        const now = player.currentTime;
        const next = state.ranges.find(range => now < range[1]);
        if (next) {
            // After a jump the browser can report a time just before the one asked for: don't jump again.
            if (now < next[0] - 0.1) player.currentTime = next[0];
            else state.shown = true;
        } else if (!beforePlay) {
            // Finish without seeking to the unmarked last frame. Use the
            // same playlist completion path as a natural media end.
            state.finished = true;
            player.pause();
            this._markedWatched();
            this.seekPlaylist(false);
        }
    },

    // Marked moments can all be shorter than the watched threshold, so playing them through counts.
    _markedWatched() {
        const state = this._markedPlayback;
        const rec = this._activeRecording;
        if (state && state.shown && rec && rec.id && !document.hidden) this._persistWatched(rec, this.recordingKey(rec));
    },

    _playlistClipEnded(player) {
        return player.ended || !!(this._markedPlayback && this._markedPlayback.finished);
    },

    _startAfterTimeline(player, loading, start) {
        const state = this._markedPlayback;
        if (!this._playlist.markedOnly || !state) {
            start();
            return;
        }
        // Do not play an unmarked intro while the sidecar is loading. A slow
        // or missing sidecar must not prevent ordinary clip playback.
        const pending = this._clipAudioStart = {};
        let timer;
        Promise.race([loading, new Promise(resolve => { timer = setTimeout(resolve, 2000); })]).then(() => {
            clearTimeout(timer);
            if (this._clipAudioStart !== pending || this._markedPlayback !== state) return;
            this._clipAudioStart = null;
            if (!state.data) state.skip = true;
            this._updateMarkedPlayback(player, true);
            start();
        });
    },

    _cancelPlaylistRequest() {
        if (!this._playlistRequest) return;
        this._playlistRequest = null;
        this._refreshPlaylistControls();
        this._refreshRecordingNav();
    },

    _refreshPlaylistControls() {
        const resume = document.getElementById('eventsPlaylistResume');
        if (resume) resume.disabled = !!this._playlistRequest;
    },

    _playlistSkips() {
        const p = this._playlist;
        return [p.skipDvr && 'skip_dvr_p=1', p.skipDvrOn && 'skip_dvr_=1', p.skipEvent && 'skip_event_=1',
            p.skipCam && 'skip_cam_=1'].filter(Boolean);
    },

    // A playlist also ends when only the newest clip was played. So the rest is marked only once the skipped
    // kinds are all that is left unwatched, in every date and filter: a clip nobody has seen keeps its badge.
    async _markSkippedWatched(skips) {
        if (!skips.length) return;
        if (this._watchWrites.size) await Promise.all(Array.from(this._watchWrites));
        const response = await fetch('/api/recordings/adjacent?resume=1&step=-1&' + skips.join('&'), { cache: 'no-store' });
        const data = await response.json();
        if (response.ok && data.success && data.status === 'end') await this.markAllWatched(true);
    },

    // Resume always uses daemon watched fingerprints. Auto-advance uses the
    // same stable-ID ordering as manual navigation but adds playlist-only filters.
    async seekPlaylist(resume) {
        if (!document.getElementById('eventsPlaylistSettings') || this._listHidden()
                || this._externalRecordingKey || this._playlistRequest || this._recordingNavBusy) return;
        const modal = document.getElementById('videoModal');
        const player = document.getElementById('videoPlayer');
        const isOpen = () => modal.classList.contains('active');
        if (resume ? isOpen() : (!isOpen() || !this._playlistClipEnded(player) || document.hidden
                || !this._canSeekRecording() || !this._playlist.direction)) return;
        const step = this._playlist.direction || -1;
        const filters = this._recordingFilterParams().join('&');
        const params = [filters, 'step=' + step, 'pageSize=' + this.pageSize];
        if (resume) params.push('resume=1');
        else params.push('fromId=' + encodeURIComponent(this._activeRecording.id));
        const skips = this._playlistSkips();
        params.push(...skips);
        if (this._playlist.unwatchedOnly) params.push('unwatchedOnly=1');
        const request = this._playlistRequest = { filters };
        const serial = this._recordingNavSerial;
        const current = () => this._playlistRequest === request && this._recordingNavSerial === serial
            && !this._listHidden() && this._recordingFilterParams().join('&') === filters
            && (resume ? !isOpen() : isOpen() && this._playlistClipEnded(player));
        this._refreshPlaylistControls();
        this._refreshRecordingNav();
        try {
            // Resume must see any watched writes still in flight from playback.
            if (resume && this._watchWrites.size) {
                await Promise.all(Array.from(this._watchWrites));
                if (!current()) return;
            }
            const response = await fetch('/api/recordings/adjacent?' + params.filter(Boolean).join('&'), { cache: 'no-store' });
            const data = await response.json();
            if (!current()) return;
            if (!response.ok || !data.success) throw new Error(data.status || response.status);
            if (data.status === 'end') {
                BYD.core.toast(BYD.i18n.t(resume ? 'events.playlist_no_unwatched' : 'events.playlist_end'));
                if (!resume && this._playlist.markAllWatchedOnEnd) await this._markSkippedWatched(skips);
                return;
            }
            if (data.status !== 'found' || !data.recording || !Number.isInteger(data.page) || data.page < 1) {
                throw new Error('Invalid playlist response');
            }
            if (resume) this.openRecording(data.recording);
            else this._openAdjacentRecording(this.recordingKey(data.recording), data.recording);
            if (this.currentPage !== data.page || this._activeRecordingIndex() < 0) {
                this.currentPage = data.page;
                this.loadRecordings();
            }
        } catch (error) {
            if (current()) {
                console.warn('[events] Playlist seek failed:', error);
                BYD.core.toast(BYD.i18n.t('events.playlist_failed'), 'error');
            }
        } finally {
            if (this._playlistRequest === request) this._cancelPlaylistRequest();
        }
    },

    recordingKey(rec) {
        // SECURITY (run-2 fix): the filename fallback must never carry markup or
        // JS-string metacharacters into data-* attributes / onclick handlers.
        if (rec && rec.id) return rec.id;
        return rec ? String(rec.filename).replace(/[^a-zA-Z0-9_.\-]/g, '_') : '';
    },

    /** Escape a value for embedding inside a single-quoted JS string in an HTML attribute. */
    _jsStr(s) { return String(s).replace(/[\\'"\r\n<>&]/g, ''); },

    /** HTML-escape for attribute and text interpolation, quotes included. */
    _esc(s) {
        return String(s == null ? '' : s).replace(/&/g, '&amp;').replace(/</g, '&lt;')
            .replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    },

    // Clip date / time in the page language from the car's local date and time;
    // the daemon's US-English dateFormatted / timeFormatted are only the fallback.
    _recDate(rec) {
        const d = rec.date ? new Date(rec.date + 'T00:00:00') : null;
        return d && !isNaN(d.getTime())
            ? d.toLocaleDateString(BYD.i18n.getLang(), { month: 'short', day: 'numeric', year: 'numeric' })
            : rec.dateFormatted || '';
    },

    _recTime(rec) {
        const d = rec.date && rec.time ? new Date(rec.date + 'T' + rec.time) : null;
        return d && !isNaN(d.getTime())
            ? BYD.clock.time(d, BYD.i18n.getLang(), { hour: 'numeric', minute: '2-digit' })
            : rec.timeFormatted || '';
    },

    // Size from the raw bytes with the daemon's decimal steps, in the page language ("12,3 Mo");
    // the daemon's US-English text (sizeFormatted) is only the fallback when the bytes are missing.
    _sizeText(bytes, fallback) {
        if (typeof bytes !== 'number' || !isFinite(bytes) || bytes < 0) return fallback || '';
        let unit = 'B', value = bytes;
        if (bytes >= 1e9) { unit = 'GB'; value = bytes / 1e9; }
        else if (bytes >= 1e6) { unit = 'MB'; value = bytes / 1e6; }
        else if (bytes >= 1e3) { unit = 'KB'; value = bytes / 1e3; }
        const digits = unit === 'B' ? 0 : 1;
        let n;
        try {
            n = value.toLocaleString(BYD.i18n.getLang(),
                { minimumFractionDigits: digits, maximumFractionDigits: digits, useGrouping: false });
        } catch (e) {
            n = value.toFixed(digits);
        }
        const key = 'storage.unit_' + unit.toLowerCase();
        let v = null;
        try { v = BYD.i18n.t(key, { n: n }); } catch (e) { /* English below */ }
        return v && v !== key ? v : n + ' ' + unit;
    },

    findRecording(key) {
        return this.recordings.find(rec => this.recordingKey(rec) === key)
            || this.recordings.find(rec => rec.filename === key);
    },

    _activeRecordingIndex() {
        if (!this._activeRecordingKey) return -1;
        for (let i = 0; i < this.recordings.length; i++) {
            if (this.recordingKey(this.recordings[i]) === this._activeRecordingKey) return i;
        }
        return -1;
    },

    /** Prefer stable-ID seeks to OFFSET pages, which shift as new clips arrive. */
    _canSeekRecording() {
        return !!(this._activeRecording && this._activeRecording.id
            && /^[a-f0-9]{32}$/i.test(this._activeRecording.id)
            && !this._externalRecordingKey
            && document.getElementById('recordingsList'));
    },

    /** Previous / next keep the recording identity stable even across pages. */
    _refreshRecordingNav() {
        const nav = document.getElementById('videoNav');
        if (!nav) return;
        const index = this._activeRecordingIndex();
        const total = Math.max(this.totalCount || 0, this.recordings.length);
        const anchored = this._canSeekRecording();
        const shown = !!this._activeRecordingKey && total > 1 && (anchored || index >= 0);
        nav.hidden = !shown;
        const header = nav.parentNode;
        if (header && header.classList) header.classList.toggle('has-nav', shown);
        const prev = document.getElementById('videoPrevBtn');
        const next = document.getElementById('videoNextBtn');
        const busy = this._recordingNavBusy || !!this._playlistRequest;
        if (anchored) {
            // Page one already contains the newest row: Previous has no work.
            // For a clip outside the loaded page, defer to an indexed seek.
            if (prev) prev.disabled = busy || this._recordingNavBoundary['-1']
                || (index === 0 && this.currentPage === 1);
            if (next) next.disabled = busy || this._recordingNavBoundary['1'];
        } else {
            // Parking's external player retains its existing local-list behavior.
            if (prev) prev.disabled = busy || index < 0 || (index === 0 && this.currentPage <= 1);
            if (next) next.disabled = busy || index < 0
                || (index === this.recordings.length - 1 && this.currentPage >= this.totalPages);
        }
    },

    /** A loaded page always navigates locally, even while the daemon warms. */
    _navigateLoadedRecording(step) {
        const index = this._activeRecordingIndex();
        const target = index + step;
        if (index < 0 || target < 0 || target >= this.recordings.length) return false;
        this._openAdjacentRecording(this.recordingKey(this.recordings[target]));
        return true;
    },

    async navigateRecording(step) {
        if ((step !== -1 && step !== 1) || this._recordingNavBusy || this._playlistRequest) return;
        // No HTTP request for either direction inside the already loaded page.
        if (this._navigateLoadedRecording(step)) return;
        if (this._canSeekRecording()) {
            const fromId = this._activeRecording.id;
            const openedKey = this._activeRecordingKey;
            const serial = this._recordingNavSerial;
            let pageFallback = false;
            this._recordingNavBusy = true;
            this._refreshRecordingNav();
            try {
                const params = this._recordingFilterParams();
                params.push('fromId=' + encodeURIComponent(fromId));
                params.push('step=' + step);
                params.push('pageSize=' + this.pageSize);
                const response = await fetch('/api/recordings/adjacent?' + params.join('&'));
                const data = await response.json();
                const modal = document.getElementById('videoModal');
                if (!modal || !modal.classList.contains('active')
                        || this._recordingNavSerial !== serial
                        || this._activeRecordingKey !== openedKey) return;
                if (!response.ok || !data.success) {
                    // Deleted/offline anchor, cold boot and failed SQL are NOT ends:
                    // step inside the loaded page, else take the page-based step below.
                    pageFallback = !this._navigateLoadedRecording(step);
                    if (pageFallback) {
                        console.warn('[events] Adjacent recording unavailable:', data.status || data.error || response.status);
                    }
                } else if (data.status === 'found' && data.recording) {
                    this._openAdjacentRecording(this.recordingKey(data.recording), data.recording);
                    if (Number.isInteger(data.page) && data.page > 0
                            && (this.currentPage !== data.page
                                || this._activeRecordingIndex() < 0)) {
                        this.currentPage = data.page;
                        // Keep playback responsive; refresh the list and watched
                        // badge independently of the already opened new clip.
                        this.loadRecordings();
                    }
                } else if (data.status === 'end') {
                    this._recordingNavBoundary[String(step)] = true;
                }
            } catch (error) {
                // Failed transport is not the end either; never latch a boundary.
                if (this._recordingNavSerial === serial) pageFallback = !this._navigateLoadedRecording(step);
                console.warn('[events] Unable to navigate recording:', error);
            } finally {
                this._recordingNavBusy = false;
                this._refreshRecordingNav();
            }
            if (!pageFallback) return;
        }

        // Legacy/parking clips, and indexed clips whose seek failed: page-based
        // step on the loaded list.
        const index = this._activeRecordingIndex();
        if (index < 0) return;
        const page = this.currentPage + step;
        if (page < 1 || page > this.totalPages) return;
        const openedKey = this._activeRecordingKey;
        const previousPage = this.currentPage;
        const previousRecordings = this.recordings;
        this._recordingNavBusy = true;
        this._refreshRecordingNav();
        try {
            this.currentPage = page;
            await this.loadRecordings();
        } finally {
            this._recordingNavBusy = false;
        }
        if (this.recordings === previousRecordings) {
            this.currentPage = previousPage;
            this.renderRecordings();
            this.updatePagination();
        }
        const open = document.getElementById('videoModal').classList.contains('active');
        if (!open || this._activeRecordingKey !== openedKey
                || this.recordings === previousRecordings || !this.recordings.length) {
            this._refreshRecordingNav();
            return;
        }
        const rec = step < 0 ? this.recordings[this.recordings.length - 1] : this.recordings[0];
        this._openAdjacentRecording(this.recordingKey(rec));
    },

    /** Switches the open player to another clip, keeping fullscreen and the chosen speed. */
    _openAdjacentRecording(key, recording) {
        const player = document.getElementById('videoPlayer');
        const box = document.querySelector('.video-container');
        const rate = player.playbackRate || 1;
        const keep = box ? ['is-fullscreen', 'is-video-only'].filter(c => box.classList.contains(c)) : [];
        player.pause();
        if (recording) this.openRecording(recording);
        else this.playVideo(key);
        if (box) keep.forEach(c => box.classList.add(c));
        const t = this._transport;
        if (t) {
            t.handlers.onFullscreenChange();
            if (rate !== 1) t.handlers.setRate(rate);
        }
    },

    /**
     * Read the recording.audioEnabled setting from the backend on every
     * call. Used by playVideo() to decide whether to default the mute
     * state to unmuted on first-ever clip review when the user has audio
     * recording enabled (so they can actually hear the captured audio
     * without a second tap).
     *
     * Deliberately uncached: the setting is toggled from recording.html,
     * and a stale init-time cache would leave the events page defaulting
     * future clips to unmuted after the user disabled audio (and vice
     * versa). The fetch is a cheap loopback (~5ms) and only fires once
     * per clip the user opens, so always-fresh is the simpler and safer
     * default.
     */
    async getAudioRecordingEnabled() {
        try {
            const resp = await fetch('/api/settings/audio-recording');
            const data = await resp.json();
            return data && data.success ? !!data.enabled : false;
        } catch (e) {
            return false;
        }
    },

    /**
     * Mount the shared player lifecycle on any page that includes video-player.js.
     * Events and Parking use the same modal, controls, quadrant handling and cleanup.
     */
    initPlayer() {
        if (this._playerLifecycleWired) return;
        const modal = document.getElementById('videoModal');
        const player = document.getElementById('videoPlayer');
        if (!modal || !player) return;

        this.wireQuadrantBar();
        this.initPlaylist(player);
        if (window.DashcamExport) window.DashcamExport.bindExcerpt(player);
        document.addEventListener('keydown', (e) => {
            if (!modal.classList.contains('active') || document.getElementById('excerptDialog')) return;
            if (e.key === 'Escape') {
                this.closeVideo();
                return;
            }
            const tag = (e.target && e.target.tagName) || '';
            const isFormTarget = /^(input|textarea|select)$/i.test(tag) ||
                (e.target && e.target.isContentEditable);
            if (isFormTarget || e.altKey || e.ctrlKey || e.metaKey) return;
            if (this.handlePlayerKey(e)) { e.preventDefault(); return; }
            if (e.key === '0') this.setQuadrant('all');
            else if (e.key === '1') this.setQuadrant('front');
            else if (e.key === '2') this.setQuadrant('right');
            else if (e.key === '3') this.setQuadrant('rear');
            else if (e.key === '4') this.setQuadrant('left');
        });
        modal.addEventListener('click', (e) => {
            if (e.target === modal) this.closeVideo();
        });

        const calendar = document.getElementById('calendarPopup');
        const updateOverflow = () => {
            const calendarOpen = calendar && calendar.classList.contains('active');
            document.body.style.overflow = modal.classList.contains('active') || calendarOpen ? 'hidden' : '';
        };
        const observer = new MutationObserver(updateOverflow);
        observer.observe(modal, { attributes: true, attributeFilter: ['class'] });
        if (calendar) observer.observe(calendar, { attributes: true, attributeFilter: ['class'] });
        this._playerLifecycleWired = true;
    },

    /**
     * One-time install of the quadrant-bar click handlers. Each button
     * exposes its identity via data-quadrant; we read it back and route
     * through setQuadrant so persistence + active-state highlight + DOM
     * class swap all happen in one place.
     */
    wireQuadrantBar() {
        if (this._quadrantWired) return;
        const bar = document.getElementById('quadrantBar');
        if (!bar) return;
        const self = this;
        bar.querySelectorAll('button[data-quadrant]').forEach(function(btn) {
            btn.addEventListener('click', function(e) {
                e.stopPropagation();
                const target = btn.getAttribute('data-quadrant') || 'all';
                // Tap-to-toggle: tapping the active quadrant returns to ALL.
                // Mirrors the native player's behavior so the surfaces feel
                // identical. The All button never toggles itself off.
                if (target === self._quadrant && target !== 'all') {
                    self.setQuadrant('all');
                } else {
                    self.setQuadrant(target);
                }
                // Reset the auto-hide timer so the user sees the active-
                // state flip before the bar fades.
                self.showQuadrantBar();
            });
        });

        // Auto-hide wiring. Re-show on any interaction with the player
        // surface — tap, pointer movement (desktop hover), focus on a
        // bar button. Hover on the bar itself keeps it visible until
        // the cursor leaves.
        bar.addEventListener('pointerenter', function() { self.showQuadrantBar(true); });
        bar.addEventListener('pointerleave', function() { self.showQuadrantBar(); });
        bar.addEventListener('focusin', function() { self.showQuadrantBar(true); });
        bar.addEventListener('focusout', function() { self.showQuadrantBar(); });
        // Restore persisted choice. localStorage may be denied in some
        // contexts (private mode, etc) — falls back to 'all' silently.
        try {
            const stored = localStorage.getItem(this._QUADRANT_LS_KEY);
            if (stored && this._QUADRANT_VALID.indexOf(stored) >= 0) {
                this._quadrant = stored;
            }
        } catch (e) { /* ignore */ }
        this._applyQuadrantClass();

        // Double-tap on the video = zoom into the tapped quadrant (or
        // reset to ALL when already zoomed). We DON'T use the browser's
        // `dblclick` event:
        //   - On touch devices Chrome/Safari often suppress dblclick
        //     when touch-action: manipulation is active (it absorbs the
        //     gesture for fast-tap and never synthesizes the second
        //     mousedown→click→dblclick chain).
        //   - On head-unit WebViews dblclick latency varies wildly.
        //
        // Instead we synthesize from pointerup events: two pointerups
        // within 320 ms whose down-up points are each <12 px from the
        // first one's point count as a double-tap. This works the same
        // on mouse, touch, and pen with one path.
        const player = document.getElementById('videoPlayer');
        if (player) {
            let lastTapTime = 0;
            let lastTapX = 0;
            let lastTapY = 0;
            let downTime = 0;
            let downX = 0;
            let downY = 0;
            let preTapPaused = null;
            const TAP_GAP_MS = 320;        // max gap between the two taps
            const TAP_MOVE_PX = 12;         // each tap must stay this still
            const TAP_DRIFT_PX = 30;        // 2nd tap point must be near 1st
            const LONG_TAP_MS = 500;        // anything longer isn't a tap

            const dist = (x1, y1, x2, y2) => Math.hypot(x1 - x2, y1 - y2);

            const onPointerDown = (e) => {
                // Mouse path: only left button counts as a tap.
                if (e.pointerType === 'mouse' && e.button !== 0) return;
                downTime = e.timeStamp;
                downX = e.clientX;
                downY = e.clientY;
                preTapPaused = player.paused;
                // Wake the auto-hidden quadrant bar so the user can see
                // and aim at it. Subsequent inactivity → fades again.
                self.showQuadrantBar();
            };

            // Desktop hover keeps the bar visible while the cursor is
            // on the player; touch devices skip this branch (no hover).
            const onPointerMove = () => self.showQuadrantBar();

            const onPointerUp = (e) => {
                if (e.pointerType === 'mouse' && e.button !== 0) return;
                const upX = e.clientX;
                const upY = e.clientY;
                const heldMs = e.timeStamp - downTime;
                if (heldMs > LONG_TAP_MS) return;            // long-press, not a tap
                if (dist(downX, downY, upX, upY) > TAP_MOVE_PX) return; // dragged

                const now = e.timeStamp;
                const gap = now - lastTapTime;
                if (lastTapTime > 0 && gap < TAP_GAP_MS &&
                    dist(lastTapX, lastTapY, upX, upY) < TAP_DRIFT_PX) {
                    // Confirmed double-tap. Single-tap toggled play/pause
                    // already (via the onSurfaceClick handler in
                    // bindTransport); revert that side-effect so the user
                    // sees "video keeps playing, view zooms".
                    if (preTapPaused !== null && player.paused !== preTapPaused) {
                        if (preTapPaused) {
                            player.pause();
                        } else {
                            const p = player.play();
                            if (p && typeof p.catch === 'function') p.catch(function() {});
                        }
                    }
                    preTapPaused = null;

                    // Already zoomed → reset to ALL. Same convention as
                    // the native player.
                    if (self._quadrant !== 'all') {
                        self.setQuadrant('all');
                    } else {
                        // Map the tap point to a quadrant. The wrapper's
                        // aspect-ratio is set inline to the source so the
                        // letterbox math reduces to a clean halves split,
                        // but we keep the fit-rect calc so a pre-metadata
                        // tap (no aspect-ratio yet) still works.
                        const rect = player.getBoundingClientRect();
                        if (rect.width > 0 && rect.height > 0) {
                            const vw = player.videoWidth || rect.width;
                            const vh = player.videoHeight || rect.height;
                            const fit = Math.min(rect.width / vw, rect.height / vh);
                            const dw = vw * fit;
                            const dh = vh * fit;
                            const dx = (rect.width - dw) / 2;
                            const dy = (rect.height - dh) / 2;
                            const lx = upX - rect.left;
                            const ly = upY - rect.top;
                            if (!(lx < dx || lx > dx + dw || ly < dy || ly > dy + dh)) {
                                self.setQuadrant(self._quadrantAtFit(lx - dx, ly - dy, dw, dh));
                            }
                        }
                    }
                    // Consume — don't let this tap also start a new pair.
                    lastTapTime = 0;
                    return;
                }

                // First tap (or stale gap) — remember and let the click
                // path do its play/pause toggle naturally.
                lastTapTime = now;
                lastTapX = upX;
                lastTapY = upY;
            };

            if (typeof window.PointerEvent !== 'undefined') {
                player.addEventListener('pointerdown', onPointerDown);
                player.addEventListener('pointerup', onPointerUp);
                player.addEventListener('pointermove', onPointerMove);
            } else {
                // touchend wrapper — synthesize a Pointer-shaped event.
                player.addEventListener('mousedown', onPointerDown);
                player.addEventListener('mouseup', onPointerUp);
                player.addEventListener('touchstart', (e) => {
                    const t = e.touches[0];
                    if (t) onPointerDown({ pointerType: 'touch', button: 0, timeStamp: e.timeStamp, clientX: t.clientX, clientY: t.clientY });
                }, { passive: true });
                player.addEventListener('touchend', (e) => {
                    const t = e.changedTouches[0];
                    if (t) onPointerUp({ pointerType: 'touch', button: 0, timeStamp: e.timeStamp, clientX: t.clientX, clientY: t.clientY });
                }, { passive: true });
            }
        }

        this._quadrantWired = true;
    },

    /**
     * Map a point inside the fitted video rect [0..dw, 0..dh] to a camera,
     * honouring the active composition [_layout]. STANDARD = a 2x2 halves
     * split; DASHCAM = the top 70% band → front, the bottom band split into
     * left/middle/right thirds → left/rear/right. Mirrors
     * ZoomableVideoView.quadrantAtPoint on the native side.
     */
    _quadrantAtFit(fx, fy, dw, dh) {
        // A saved one-camera video has no quadrants: keep the current choice.
        if (this._layout === 'camera') return this._quadrant;
        if (this._layout === 'dashcam') {
            if (fy < 0.70 * dh) return 'front';
            const t = dw > 0 ? fx / dw : 0;
            if (t < 1 / 3) return 'left';
            if (t < 2 / 3) return 'rear';
            return 'right';
        }
        const left = fx < dw / 2;
        const top = fy < dh / 2;
        return top ? (left ? 'front' : 'right') : (left ? 'rear' : 'left');
    },

    /**
     * Authoritative setter for the active quadrant. Validates input,
     * persists to localStorage, repaints the active-button highlight, and
     * applies the CSS class on the video wrapper. The actual zoom is
     * driven by transform/transform-origin rules in events.html.
     */
    setQuadrant(target) {
        if (this._QUADRANT_VALID.indexOf(target) < 0) return;
        if (this._quadrant === target) return;
        this._quadrant = target;
        try {
            localStorage.setItem(this._QUADRANT_LS_KEY, target);
        } catch (e) { /* ignore */ }
        this._applyQuadrantClass();
    },

    /**
     * Sync the DOM with [_quadrant]: video wrapper class drives the
     * transform, button .active class drives the highlight. Pulled into
     * its own helper so both wireQuadrantBar (initial) and setQuadrant
     * (subsequent) share the exact same paint path.
     */
    _applyQuadrantClass() {
        const wrap = document.getElementById('videoPlayerWrap');
        if (wrap) {
            // Strip every zoom-* class then add the one we want. Keeps the
            // class list deterministic instead of accumulating cruft when
            // the user switches quadrants repeatedly.
            wrap.classList.remove('zoom-all', 'zoom-front', 'zoom-right', 'zoom-rear', 'zoom-left');
            wrap.classList.add('zoom-' + this._quadrant);
        }
        const bar = document.getElementById('quadrantBar');
        if (bar) {
            bar.querySelectorAll('button[data-quadrant]').forEach(function(btn) {
                const q = btn.getAttribute('data-quadrant');
                btn.classList.toggle('active', q === window.BYD.events._quadrant);
            });
        }
    },

    /**
     * Show the quadrant pill and (re)arm the auto-hide timer. Mirrors
     * VideoPlayerFragment.scheduleOverlayHide. Cancellable by passing
     * keepVisible=true (used by the hover path so the pill stays put
     * while the cursor is parked on it).
     */
    showQuadrantBar(keepVisible) {
        const bar = document.getElementById('quadrantBar');
        if (!bar) return;
        bar.classList.remove('hidden');
        if (this._quadrantHideTimer) {
            clearTimeout(this._quadrantHideTimer);
            this._quadrantHideTimer = null;
        }
        if (keepVisible) return;
        const self = this;
        this._quadrantHideTimer = setTimeout(function() {
            const b = document.getElementById('quadrantBar');
            // Don't hide while the modal is closed (no relevance) or while
            // the user is clearly mid-interaction (a button has hover/focus).
            if (!b) return;
            const modal = document.getElementById('videoModal');
            if (!modal || !modal.classList.contains('active')) return;
            if (b.matches(':hover') || b.contains(document.activeElement)) {
                self.showQuadrantBar();
                return;
            }
            b.classList.add('hidden');
        }, this._QUADRANT_HIDE_MS);
    },

    /**
     * Force-hide the pill (used on closeVideo so the next playVideo
     * starts from a clean state).
     */
    hideQuadrantBarNow() {
        const bar = document.getElementById('quadrantBar');
        if (bar) bar.classList.add('hidden');
        if (this._quadrantHideTimer) {
            clearTimeout(this._quadrantHideTimer);
            this._quadrantHideTimer = null;
        }
    },

    /**
     * Wire the free-text place-search input. Idempotent. Routes typing
     * through a 250ms debounce into placeContainsQuery, which is sent
     * as the `placeContains` param to /api/recordings + /api/recordings/places.
     *
     * <p>Why 250ms (vs the native landscape's 300): web typing is faster,
     * and the daemon-loopback fetch is ~5-15ms — the user notices the
     * latency more than the native fragment which has to traverse a
     * binder hop. 250ms keeps the UX responsive without making every
     * keystroke a fetch.
     *
     * <p>Lifecycle: bound once in init() AFTER the first loadRecordings
     * fires. Any restored query from the URL has already been applied
     * to that initial fetch (loadRecordings reads placeContainsQuery
     * directly) — we just need to mirror it into the input here.
     *
     * <p>The wrapper's `has-query` class drives the clear-X visibility
     * + focus-ring colour shift via CSS in events.html.
     */
    wirePlaceSearch() {
        if (this._placeSearchWired) return;
        const input = document.getElementById('placeSearchInput');
        const wrap = document.getElementById('placeSearchWrap');
        const clear = document.getElementById('placeSearchClear');
        if (!input || !wrap) return;
        const self = this;

        // Mirror restored query into the input + state class.
        if (this.placeContainsQuery) {
            input.value = this.placeContainsQuery;
            wrap.classList.add('has-query');
        }

        const apply = function(rawValue) {
            const v = (rawValue || '').slice(0, 64).trim();
            if (v === self.placeContainsQuery) return;
            self.placeContainsQuery = v;
            wrap.classList.toggle('has-query', !!v);
            // URL persistence: keep ?q=… in sync without polluting
            // history. replaceState avoids a back-button entry per
            // keystroke. Drop the param entirely when empty so the
            // shared URL stays clean.
            try {
                const u = new URL(window.location.href);
                if (v) u.searchParams.set('q', v);
                else u.searchParams.delete('q');
                window.history.replaceState({}, '', u.toString());
            } catch (e) { /* older WebViews — non-fatal */ }
            // Reset to first page so the new substring's results don't
            // land on a now-out-of-range page index. Mirrors how chip
            // taps go through loadRecordings → page=1.
            self.currentPage = 1;
            // Invalidate the chip-fetch memo so the next loadPlaceChips
            // call hits the network with the new placeContains value
            // even if every other dimension is unchanged.
            self._invalidatePlaceMemo();
            self.loadRecordings();
            self.syncCompactActorFiltersUI();
        };

        input.addEventListener('input', function() {
            const value = input.value;
            if (self._placeSearchTimer) clearTimeout(self._placeSearchTimer);
            self._placeSearchTimer = setTimeout(function() {
                self._placeSearchTimer = null;
                apply(value);
            }, self._placeSearchDebounceMs);
        });

        // Pressing Enter / IME confirm short-circuits the debounce so
        // power users get an instant fetch.
        input.addEventListener('keydown', function(e) {
            if (e.key === 'Enter') {
                e.preventDefault();
                if (self._placeSearchTimer) {
                    clearTimeout(self._placeSearchTimer);
                    self._placeSearchTimer = null;
                }
                apply(input.value);
            } else if (e.key === 'Escape' && input.value) {
                e.preventDefault();
                input.value = '';
                if (self._placeSearchTimer) {
                    clearTimeout(self._placeSearchTimer);
                    self._placeSearchTimer = null;
                }
                apply('');
            }
        });

        if (clear) {
            clear.addEventListener('click', function(e) {
                e.preventDefault();
                input.value = '';
                if (self._placeSearchTimer) {
                    clearTimeout(self._placeSearchTimer);
                    self._placeSearchTimer = null;
                }
                apply('');
                // Return focus so subsequent typing keeps flowing.
                input.focus();
            });
        }

        this._placeSearchWired = true;
    },

    async init() {
        // Back from Timeline mode (html.tlv-on hides this list): the pollers it held start again.
        let listHidden = this._listHidden();
        new MutationObserver(() => {
            if (listHidden === this._listHidden()) return;
            listHidden = !listHidden;
            if (listHidden) this._cancelPlaylistRequest();
            else this._resumeHeldPolls();
            if (this._groupActive) this._paintGroup();
        }).observe(document.documentElement, { attributes: true, attributeFilter: ['class'] });
        this._initGroupMode();
        const urlParams = new URLSearchParams(window.location.search);
        const filterParam = urlParams.get('filter');
        if (filterParam && ['all', 'sentry', 'normal', 'proximity', 'replay'].includes(filterParam)) {
            this.currentFilter = filterParam;
            document.querySelectorAll('.filter-tab').forEach(tab => {
                tab.classList.toggle('active', tab.dataset.filter === filterParam);
            });
        }
        // Restore prior place-search query from URL (?q=…) so a refresh /
        // bookmark / shared deeplink keeps the user's narrowing intact.
        // Capped at 64 chars for the same reason the EditText hint is
        // short — anything longer is almost certainly paste-noise rather
        // than a place name, and the column LIKE pattern can't usefully
        // exploit it.
        const qParam = (urlParams.get('q') || '').slice(0, 64).trim();
        if (qParam) this.placeContainsQuery = qParam;
        // Parking Intelligence deep-link: narrow to the sentry clips stamped
        // with one parking session (server-side filter, v5 index column).
        const psidParam = (urlParams.get('parkingSessionId') || '').slice(0, 80).trim();
        if (psidParam && /^[A-Za-z0-9_\-]+$/.test(psidParam)) this.parkingSessionId = psidParam;
        const idParam = urlParams.get('id');
        const fileParam = urlParams.get('file');

        // iOS Web Push can't render options.image, so the SW forwards the
        // signed snapshot URL as ?hero=<encoded URL>. Render it inline at
        // the top of the page so the user sees the same picture they would
        // have seen on Android's banner.
        const heroParam = urlParams.get('hero');
        if (heroParam) this.renderHeroBanner(heroParam);

        this.renderCalendar();
        this.updateRecordingsTitle();
        this.updateCalendarButton();
        // BYD.clock can learn the head unit's 12/24-hour setting after the first list render:
        // repaint so clip times follow it without a reload.
        window.addEventListener('byd:clock-changed', () => {
            if (this._initDone) this.renderRecordings();
        });
        // Before the reads below: a page with a handler is refreshed in place, never reloaded.
        if (window.BYD && BYD.offline && typeof BYD.offline.onReconnect === 'function') {
            BYD.offline.onReconnect(() => this._refreshAfterReconnect());
        }
        await this.loadDatesWithRecordings();
        await this.loadStorageStats();
        await this.loadRecordings();
        this._initDone = true;
        // A reconnect while the reads above were on their way: read again now (a banner that shows again gets its own).
        if (this._reconnectDuringInit) {
            this._reconnectDuringInit = false;
            if (!(BYD.offline && typeof BYD.offline.isActive === 'function' && BYD.offline.isActive())) this._refreshAfterReconnect();
        }
        this.initPlayer();

        // Deep-link from a notification.
        //   - If the recording is finalized (in this.recordings): open the player.
        //   - If it's still being written (.mp4.tmp on disk): show a pinned
        //     placeholder card and poll for finalization.
        //   - If it's neither finalized nor in flight (older notification, file
        //     was deleted, etc.): silently no-op so we don't yank the user
        //     around.
        if (idParam) {
            const found = this.findRecording(idParam);
            if (found) this.playVideo(idParam);
        } else if (fileParam) {
            // In Events a dashcam front video is inside its event's row.
            const found = this.recordings.find(r => r.filename === fileParam
                || this._eventPartners(r).some(p => p.filename === fileParam));
            if (found) {
                this.playVideo(found.filename === fileParam ? fileParam : this.recordingKey(found));
            } else {
                this.checkAndPollInflight(fileParam);
            }
        }
        
        this.wirePlaceSearch();
        this.syncCompactActorFiltersUI();

        document.addEventListener('keydown', (e) => {
            if (e.key === 'Escape') this.closeCalendar();
        });
        
        document.getElementById('calendarPopup').addEventListener('click', (e) => {
            if (e.target.id === 'calendarPopup') this.closeCalendar();
        });
        
        const calendarPopup = document.getElementById('calendarPopup');
        const observer = new MutationObserver(() => {
            const videoModal = document.getElementById('videoModal');
            const videoOpen = videoModal && videoModal.classList.contains('active');
            document.body.style.overflow = calendarPopup.classList.contains('active') || videoOpen ? 'hidden' : '';
        });
        observer.observe(calendarPopup, { attributes: true, attributeFilter: ['class'] });

        // Stop inflight polling when the page is unloaded or hidden — without
        // this, setInterval keeps firing in the background after the user
        // navigates away (BFCache visit, swipe-to-back PWA gesture, etc.).
        // visibilitychange covers tab-hidden too, since the platform may not
        // run setInterval reliably while hidden anyway.
        const stopOnExit = () => this.stopInflightPolling();
        window.addEventListener('pagehide', stopOnExit);
        window.addEventListener('beforeunload', stopOnExit);
        window.addEventListener('pageshow', (event) => {
            if (event.persisted) this._refreshWatchHistory();
        });
        document.addEventListener('visibilitychange', () => {
            if (document.visibilityState === 'hidden') { stopOnExit(); return; }
            // Coming back to the foreground: the index-down retry is a ONE-SHOT
            // timer, so stopOnExit() above didn't just pause it — it destroyed
            // the only thing that would ever recover the page. (The inflight
            // poller is a setInterval that other code re-establishes; this
            // isn't.) Without re-arming, the card sits on "Retrying
            // automatically…" forever after any backgrounding.
            if (this._indexDown && !this._indexDownRetryTimer) {
                this.scheduleIndexDownRetry(0);
            }
            this._refreshWatchHistory();
        });
    },

    // LAN and tunnel URLs have separate page instances. Re-read daemon state
    // when returning to an already-open list, without blanking its cards.
    _refreshWatchHistory() {
        if (!this._initDone || document.hidden || this._listHidden()
                || this._listPending || this._indexDown) return;
        // Quiet unless a spinner or status card is showing: never blank a healthy list.
        return this.loadRecordings(!this._listShowsStatus);
    },

    /** Refresh even a successful list: another client may have watched clips
     *  during the outage. While hidden, defer until visible; during init,
     *  defer until the initial reads finish. */
    _refreshAfterReconnect() {
        if (document.hidden) {
            if (this._reconnectDeferred) return;
            this._reconnectDeferred = true;
            const shown = () => {
                if (document.hidden) return;
                document.removeEventListener('visibilitychange', shown);
                this._reconnectDeferred = false;
                this._refreshAfterReconnect();
            };
            document.addEventListener('visibilitychange', shown);
            return;
        }
        if (!this._initDone) { this._reconnectDuringInit = true; return; }
        this.loadStorageStats();
        this.loadDatesWithRecordings();
        if (this._listFailed || this._listPending) return this.loadRecordings(!this._listShowsStatus);
        return this._refreshWatchHistory();
    },

    // Timeline mode hides the list: a poll falling due there is held (no request) until the list shows again.
    _listHidden() {
        return document.documentElement.classList.contains('tlv-on');
    },

    _holdPoll(kind) {
        (this._heldPolls = this._heldPolls || {})[kind] = true;
    },

    _resumeHeldPolls() {
        const held = this._heldPolls || {};
        this._heldPolls = {};
        // Starting the inflight poll clears a pending index-down retry, so note that one first and re-arm it after.
        const indexDown = held.indexDown || !!this._indexDownRetryTimer;
        if (held.inflight && this.inflightFilename && !this.inflightPollHandle) this.startInflightPolling();
        if (indexDown && this._indexDown && !this._indexDownRetryTimer) this.scheduleIndexDownRetry(0);
        if (held.warming && !this._warmingPollTimer && this.loadStorageStats) this.loadStorageStats();
        this._refreshWatchHistory();
    },

    // ========================================================================
    // Videos | Events (#1656): in Events, a 360° video carries its dashcam front videos (rec.partners).
    // ========================================================================

    _lsGet(key) {
        try { return localStorage.getItem(key); } catch (e) { return null; }
    },

    _lsSet(key, value) {
        try { localStorage.setItem(key, value); } catch (e) { /* private mode */ }
    },

    /** plural() has no English fallback for a key a locale lacks yet; t() has. */
    _plural(key, count, vars) {
        const v = BYD.i18n.plural(key, count, vars);
        return v !== key ? v : BYD.i18n.t(key + (count === 1 ? '.one' : '.other'), Object.assign({ count: count }, vars || {}));
    },

    _eventPartners(rec) {
        return rec && Array.isArray(rec.partners) ? rec.partners : [];
    },

    /** The list shows events: the saved choice, dashcam clips on the car, and a reply that grouped. */
    _isEventList() {
        const g = this._group;
        return g.dash === true && g.saved === 'event' && g.effective === true;
    },

    /** The request's group: an Events choice applies once the car has dashcam clips (unknown counts as yes). */
    _groupParam() {
        const g = this._group;
        return g.saved === 'event' && g.dash !== false ? 'event' : 'video';
    },

    /** The local copy first (the head script painted it), then the saved value, which wins. */
    _initGroupMode() {
        const g = this._group;
        this._groupActive = true;
        g.saved = this._lsGet(this._GROUP_LS) === 'event' ? 'event' : 'video';
        const dash = this._lsGet(this._DASH_LS);
        g.dash = dash === '1' ? true : dash === '0' ? false : null;
        // After the Timeline's own handler (bound on the buttons), which has already shown the list.
        const sw = document.getElementById('tlvModeSwitch');
        if (sw) sw.addEventListener('click', (e) => {
            const b = e.target && e.target.closest ? e.target.closest('[data-tlv-mode="list"]') : null;
            if (b) this.setListGroup(b.getAttribute('data-list-group') === 'event' ? 'event' : 'video');
        });
        // Long press (touch has no tooltip): what Events means.
        const evBtn = sw ? sw.querySelector('[data-list-group="event"]') : null;
        if (evBtn) evBtn.addEventListener('contextmenu', (e) => {
            e.preventDefault();
            BYD.core.toast(this._evLabel('events.view_events_desc', 'Shows each moment once, with its windshield video'), 'info');
        });
        this._paintGroup();
        this._readGroupSetting(0);
    },

    /** Videos and Events stay locked until the saved value is read: a failed or stalled read is tried again. */
    async _readGroupSetting(attempt) {
        const g = this._group;
        let rec = null;
        try {
            const res = await Promise.race([fetch('/api/settings/unified', { cache: 'no-store' }),
                new Promise((_, reject) => setTimeout(() => reject(new Error('timeout')), 8000))]);
            const data = await res.json();
            rec = data && data.success && data.config ? data.config.recordings || {} : null;
        } catch (e) { rec = null; }
        if (!rec) {
            if (attempt < 4) setTimeout(() => this._readGroupSetting(attempt + 1), 3000 * (attempt + 1));
            return;
        }
        if (!g.writing) {
            this._setListAdvanced(rec.listAdvanced === true);
            const saved = rec.listGroupBy === 'event' ? 'event' : 'video';
            if (saved !== g.saved) {
                g.saved = saved;
                g.effective = null;
                this._lsSet(this._GROUP_LS, saved);
                if (this._listSeq) { this.currentPage = 1; this.loadRecordings(); }
            }
        }
        g.loaded = true;
        this._paintGroup();
    },

    /** Advanced options (Settings > Recording) add file names and single-video actions; never in the Simple interface. */
    _setListAdvanced(on) {
        on = on && document.documentElement.getAttribute('data-od-ui') !== 'simple';
        if (on === this.listAdvanced) return;
        this.listAdvanced = on;
        if (this._initDone && this.recordings.length) this.renderRecordings();
    },

    _setHasDashcam(on) {
        const g = this._group;
        if (g.dash === on) return;
        const before = this._groupParam();
        g.dash = on;
        this._lsSet(this._DASH_LS, on ? '1' : '0');
        this._paintGroup();
        if (this._listSeq && before !== this._groupParam()) { this.currentPage = 1; this.loadRecordings(); }
    },

    /** Videos or Events, saved for every client: one write at a time; a failed one is undone. */
    async setListGroup(group) {
        const g = this._group;
        if (g.dash !== true || !g.loaded || g.writing) return;
        if (group === g.saved) { this._paintGroup(); return; }
        const before = g.saved;
        // Page 1 of the other list (OFFSET paging), faded in over 120 ms.
        const show = (value) => {
            g.saved = value;
            g.effective = null;
            this._lsSet(this._GROUP_LS, value);
            if (this.selectMode) this.exitSelectMode();
            this.currentPage = 1;
            const list = document.getElementById('recordingsList');
            this.loadRecordings().then(() => {
                if (!list) return;
                list.classList.remove('ev-fadein');
                void list.offsetWidth;
                list.classList.add('ev-fadein');
            });
        };
        g.writing = true;
        show(group);
        this._paintGroup();
        let ok = false;
        try {
            const res = await fetch('/api/settings/unified', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ section: 'recordings', data: { listGroupBy: group } })
            });
            const data = await res.json();
            ok = res.ok && !!data && data.success === true;
        } catch (e) { ok = false; }
        g.writing = false;
        if (!ok) {
            show(before);
            BYD.core.toast(this._evLabel('events.view_save_failed', "Couldn't save this choice. Try again."), 'error');
        } else if (group === 'event' && !this._lsGet(this._EVENTS_TOLD_LS)) {
            this._lsSet(this._EVENTS_TOLD_LS, '1');
            BYD.core.toast(this._evLabel('events.view_events_first', 'Windshield videos are now inside their events'), 'info', 5000);
        }
        this._paintGroup();
    },

    /** Shows Events once the car has dashcam clips, and presses the button of the view in effect. */
    _paintGroup() {
        const g = this._group, html = document.documentElement;
        html.classList.toggle('ev-dashcam', g.dash === true);
        // While a reply is on its way the saved choice shows, so the switch doesn't flicker.
        const event = g.dash === true && g.saved === 'event' && g.effective !== false;
        if (event) html.setAttribute('data-list-group', 'event');
        else html.removeAttribute('data-list-group');
        const timeline = html.classList.contains('tlv-on');
        document.querySelectorAll('#tlvModeSwitch [data-tlv-mode]').forEach(b => {
            const mode = b.getAttribute('data-tlv-mode'), isEvents = b.getAttribute('data-list-group') === 'event';
            const on = timeline ? mode === 'timeline' : mode === 'list' && isEvents === event;
            b.setAttribute('aria-pressed', on ? 'true' : 'false');
            b.classList.toggle('tlv-on', on);
            // Back from the Timeline to the saved list needs no write, so that button never waits.
            const back = timeline && isEvents === (g.saved === 'event');
            if (mode === 'list') b.disabled = g.dash === true ? (!g.loaded || g.writing) && !back : isEvents;
        });
    },

    /**
     * Inserts a full-bleed hero banner at the top of the page using the
     * pre-signed snapshot URL forwarded from the notification. Used as the
     * iOS Web Push fallback path because Safari ignores options.image.
     * The URL already carries a single-purpose signed token, so no auth
     * header is required and the browser fetches it directly.
     */
    renderHeroBanner(heroUrl) {
        try {
            // Idempotent: replace any existing banner so re-entries don't stack.
            var existing = document.getElementById('eventsHeroBanner');
            if (existing && existing.parentNode) {
                existing.parentNode.removeChild(existing);
            }
            var img = document.createElement('img');
            img.id = 'eventsHeroBanner';
            img.src = heroUrl;
            img.alt = '';
            img.style.cssText =
                'display:block;width:100%;max-height:42vh;object-fit:cover;' +
                'border-radius:20px;margin:12px auto 16px;' +
                'box-shadow:0 8px 24px rgba(0,0,0,0.35);';
            // Fail silently if the token expired — text-only fallback is fine.
            img.onerror = function () {
                if (img.parentNode) img.parentNode.removeChild(img);
            };
            // Insert above the filter tabs so it dominates the first viewport.
            var anchor = document.querySelector('.filter-tab');
            var host = anchor && anchor.parentNode ? anchor.parentNode : document.body;
            host.parentNode.insertBefore(img, host);
        } catch (e) { /* best-effort */ }
    },

    /** Idempotent stop — safe to call multiple times. */
    stopInflightPolling() {
        // Invalidate any request already in flight; its response must not
        // mutate a newly started polling session.
        this._inflightPollGeneration = (this._inflightPollGeneration || 0) + 1;
        this._inflightPollRequestPending = false;
        if (this.inflightPollHandle) {
            clearInterval(this.inflightPollHandle);
            this.inflightPollHandle = null;
        }
        // Index-down retry is a page-scoped poll too — drop it on exit so a
        // backgrounded tab doesn't keep waking the daemon.
        if (this._indexDownRetryTimer) {
            clearTimeout(this._indexDownRetryTimer);
            this._indexDownRetryTimer = null;
        }
    },

    /**
     * Markup for the "recordings index unavailable" card. Shared by the fetch
     * handler and renderRecordings() so every path that can repaint the list
     * while the index is down shows the same honest state.
     */
    _indexDownCardHtml() {
        return '<div class="empty-state"><svg class="empty-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"><circle cx="12" cy="12" r="10"/><line x1="12" y1="8" x2="12" y2="12"/><line x1="12" y1="16" x2="12.01" y2="16"/></svg><div class="empty-title">' +
            BYD.i18n.t('events.empty_index_down_title') + '</div><div class="empty-text">' +
            BYD.i18n.t('events.empty_index_down_text') + '</div></div>';
    },

    /**
     * Schedule one retry of loadRecordings() after the daemon reported its
     * recordings index is down. Cancels any pending retry first (so callers
     * racing from pagination / filter taps can't stack timers) and backs off
     * 5s → 30s so a permanently-down index settles into a slow poll instead
     * of hammering the daemon every 5s forever.
     */
    scheduleIndexDownRetry(serverRetryMs) {
        if (this._indexDownRetryTimer) {
            clearTimeout(this._indexDownRetryTimer);
            this._indexDownRetryTimer = null;
        }
        var base = serverRetryMs || 5000;
        var attempt = Math.min(this._indexDownAttempt || 0, 3);
        var delay = Math.min(base * Math.pow(2, attempt), 30000);
        this._indexDownAttempt = (this._indexDownAttempt || 0) + 1;
        var self = this;
        this._indexDownRetryTimer = setTimeout(function () {
            self._indexDownRetryTimer = null;
            if (self._listHidden()) { self._holdPoll('indexDown'); return; }
            self.loadRecordings();
        }, delay);
    },
    
    toggleCalendar() {
        document.getElementById('calendarPopup').classList.toggle('active');
    },
    
    closeCalendar() {
        document.getElementById('calendarPopup').classList.remove('active');
    },
    
    updateCalendarButton() {
        const btn = document.getElementById('calendarToggle');
        const text = document.getElementById('calendarBtnText');
        
        if (this.selectedDate) {
            const date = new Date(this.selectedDate + 'T00:00:00');
            text.textContent = date.toLocaleDateString(BYD.i18n.getLang(), { month: 'short', day: 'numeric' });
            btn.classList.add('has-date');
        } else {
            text.textContent = BYD.i18n.t('events.select_date');
            btn.classList.remove('has-date');
        }
    },
    
    renderCalendar() {
        const grid = document.getElementById('calendarGrid');
        const title = document.getElementById('calendarTitle');
        ODRangeCalendar.render(grid, title, this.currentDate, BYD.i18n.getLang(),
            this.selectedDate, null, key => this.selectDate(key), { currentMonthHighlightsOnly: true });

        // Keep recording and Sentry dots page-specific, including adjacent-month days.
        for (let i = 0; i < grid.children.length; i++) {
            const el = grid.children[i];
            if (!el.dataset.date || el.classList.contains('disabled')) continue;
            const dateInfo = this.datesWithRecordings.get(el.dataset.date);
            if (dateInfo) {
                el.classList.add('has-recordings');
                if (dateInfo.hasSentry) el.classList.add('has-sentry');
            }
        }
    },

    formatDateKey(date) {
        return ODRangeCalendar.dateKey(date);
    },

    prevMonth() {
        this.currentDate.setMonth(this.currentDate.getMonth() - 1, 1);
        this.renderCalendar();
    },
    
    nextMonth() {
        this.currentDate.setMonth(this.currentDate.getMonth() + 1, 1);
        this.renderCalendar();
    },
    
    selectDate(dateKey) {
        this.selectedDate = this.selectedDate === dateKey ? null : dateKey;
        document.querySelectorAll('.calendar-day').forEach(el => {
            const selected = el.dataset.date === this.selectedDate;
            el.classList.toggle('selected', selected);
            el.setAttribute('aria-pressed', selected ? 'true' : 'false');
        });
        this.updateRecordingsTitle();
        this.updateCalendarButton();
        this.currentPage = 1;
        this.loadRecordings();
        this.closeCalendar();
    },
    
    setFilter(filter) {
        this.currentFilter = filter;
        document.querySelectorAll('.filter-tab').forEach(tab => {
            tab.classList.toggle('active', tab.dataset.filter === filter);
        });
        this.updateRecordingsTitle();
        this.currentPage = 1;
        this.loadRecordings();
    },

    /**
     * Set v3 actor / severity / proximity / place filter (item 6 + place).
     * Empty value clears the row. Updates chip active states.
     *
     * Place IS server-side — sent as the {@code place} query param to
     * /api/recordings so pagination + totalCount stay honest under the
     * filter. The previous client-side approach hid matching clips on
     * later pages because the server returned only one page at a time.
     */
    setActorFilter(kind, value) {
        if (!this.actorFilter) {
            this.actorFilter = { class: '', severity: '', proximity: '', place: '' };
        }
        this.actorFilter[kind] = value || '';
        const rowSel = '.filter-tabs[data-filter-row="' + kind + '"] .filter-chip';
        document.querySelectorAll(rowSel).forEach(chip => {
            chip.classList.toggle('active', (chip.dataset[kind] || '') === (value || ''));
        });
        this.currentPage = 1;
        // All four filters round-trip to the server now. The chip-row
        // re-render piggybacks on the loadRecordings completion — see
        // loadRecordings() which calls loadPlaceChips() after the fetch.
        this.loadRecordings();
        this.syncCompactActorFiltersUI();
    },

    /**
     * Set the storage-volume filter ('' = all, 'INTERNAL' / 'SD_CARD' / 'USB')
     * and reload. Server-side like the other filters so pagination +
     * totalCount stay honest. Clips already span every volume in the index;
     * this just narrows the view to one physical location.
     */
    setStorageFilter(value) {
        this.storageFilter = value || '';
        document.querySelectorAll('.filter-tabs[data-filter-row="storage"] .filter-chip').forEach(chip => {
            chip.classList.toggle('active', (chip.dataset.storage || '') === (value || ''));
        });
        this.currentPage = 1;
        this.loadRecordings();
        this.syncCompactActorFiltersUI();
    },

    _evLabel(key, fallback) {
        try {
            var v = BYD.i18n && BYD.i18n.t ? BYD.i18n.t(key) : null;
            if (v && v !== key) return v;
        } catch (e) { /* ignore */ }
        return fallback;
    },

    _activeChipText(rowKind, dataKey) {
        const row = document.querySelector('.filter-tabs[data-filter-row="' + rowKind + '"]');
        if (!row) return '';
        const val = this._rowFilterValue(rowKind, dataKey);
        if (!val) return '';
        const chips = row.querySelectorAll('.filter-chip');
        for (let i = 0; i < chips.length; i++) {
            const chip = chips[i];
            if ((chip.dataset[dataKey] || '') === val) {
                return (chip.textContent || '').trim();
            }
        }
        return val;
    },

    _rowFilterValue(rowKind, dataKey) {
        if (rowKind === 'storage') return this.storageFilter || '';
        if (!this.actorFilter) return '';
        return this.actorFilter[rowKind] || '';
    },

    _countActorFilterSelections() {
        let n = 0;
        const af = this.actorFilter || {};
        if (af.class) n++;
        if (af.severity) n++;
        if (af.proximity) n++;
        if (af.place) n++;
        if (this.storageFilter) n++;
        if (this.placeContainsQuery) n++;
        return n;
    },

    toggleActorFilterPanel() {
        const panel = document.getElementById('actorFilterPanel');
        const btn = document.getElementById('eventsActorFiltersToggle');
        if (!panel) return;
        const open = !panel.classList.contains('is-open');
        panel.classList.toggle('is-open', open);
        if (btn) btn.setAttribute('aria-expanded', open ? 'true' : 'false');
    },

    _clearActorFilterRow(kind) {
        if (kind === 'storage') this.setStorageFilter('');
        else if (kind === 'placeContains') {
            const input = document.getElementById('placeSearchInput');
            const wrap = document.getElementById('placeSearchWrap');
            if (input) input.value = '';
            if (wrap) wrap.classList.remove('has-query');
            this.placeContainsQuery = '';
            if (this._placeSearchTimer) {
                clearTimeout(this._placeSearchTimer);
                this._placeSearchTimer = null;
            }
            this.currentPage = 1;
            this.loadRecordings();
            this.syncCompactActorFiltersUI();
        } else this.setActorFilter(kind, '');
    },

    _renderActiveActorFilterChips() {
        const host = document.getElementById('eventsActiveFilterChips');
        if (!host) return;
        const self = this;
        const rows = [
            { kind: 'class', key: 'class', labelKey: 'events.filter_what' },
            { kind: 'severity', key: 'severity', labelKey: 'events.filter_severity' },
            { kind: 'proximity', key: 'proximity', labelKey: 'events.filter_distance' },
            { kind: 'storage', key: 'storage', labelKey: 'events.filter_storage' },
            { kind: 'place', key: 'place', labelKey: 'events.filter_place' }
        ];
        let html = '';
        rows.forEach(function (row) {
            const val = self._rowFilterValue(row.kind, row.key);
            if (!val) return;
            const prefix = self._evLabel(row.labelKey, row.kind);
            const valueText = self._activeChipText(row.kind, row.key);
            const label = prefix + ' ' + valueText;
            html += '<span class="events-active-filter-chip" data-filter-kind="' + self._esc(row.kind) + '">'
                + '<span>' + self._esc(label) + '</span>'
                + '<button type="button" class="events-active-filter-chip-remove"'
                + ' onclick="BYD.events._clearActorFilterRow(\'' + self._jsStr(row.kind) + '\')"'
                + ' data-i18n-attr="aria-label:events.filter_remove" aria-label="' + self._esc(self._evLabel('events.filter_remove', 'Remove filter')) + '">'
                + '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">'
                + '<line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></svg>'
                + '</button></span>';
        });
        if (this.placeContainsQuery) {
            const qLabel = this._evLabel('events.filter_place_search', 'Place search');
            const qText = BYD.i18n && BYD.i18n.t ? BYD.i18n.t('common.label_value', { label: qLabel, value: this.placeContainsQuery }) : null;
            const label = qText && qText !== 'common.label_value' ? qText : qLabel + ': ' + this.placeContainsQuery;
            html += '<span class="events-active-filter-chip" data-filter-kind="placeContains">'
                + '<span>' + this._esc(label) + '</span>'
                + '<button type="button" class="events-active-filter-chip-remove"'
                + ' onclick="BYD.events._clearActorFilterRow(\'placeContains\')"'
                + ' data-i18n-attr="aria-label:events.filter_remove" aria-label="' + self._esc(self._evLabel('events.filter_remove', 'Remove filter')) + '">'
                + '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">'
                + '<line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></svg>'
                + '</button></span>';
        }
        host.innerHTML = html;
        host.hidden = !html;
        if (window.BYD && BYD.i18n && typeof BYD.i18n.applyAll === 'function') {
            try { BYD.i18n.applyAll(host); } catch (e) { /* ignore */ }
        }
    },

    syncCompactActorFiltersUI() {
        const n = this._countActorFilterSelections();
        const badge = document.getElementById('eventsActorFiltersBadge');
        if (badge) {
            badge.textContent = String(n);
            badge.hidden = n === 0;
        }
        this._renderActiveActorFilterChips();
    },

    /**
     * Rebuild the dynamic Place chip row from the currently loaded
     * recordings. Called from loadRecordings() after each successful
     * fetch. Hidden when no clip in the loaded set carries a
     * place.short — legacy/feature-disabled users never see this row.
     *
     * Chip identity is the lowercase short label; the chip TEXT is the
     * canonical mixed-case form picked from the most recently captured
     * clip in each bucket. Top 8 by count, alpha-tiebreak.
     */
    /**
     * Fetch the chip set from /api/recordings/places, scoped by the
     * SAME filter context as the recordings list (type, date, class,
     * severity, proximity — minus the place filter itself, since
     * narrowing the chips by the active place would always return only
     * the active chip).
     *
     * <p>This replaces the previous client-side derivation from
     * `this.recordings` which was page-bounded — places that existed
     * only on later pages would never show up as chips. The server
     * now does the full scan + bucket + top-N once per filter change.
     */
    async loadPlaceChips() {
        const row = document.getElementById('placeFilterRow');
        if (!row) return;
        // In-flight token: a rapid succession of filter taps can dispatch
        // two parallel loadPlaceChips. Without this guard the later
        // request's response could lose the race to the earlier one and
        // memoize a stale result, producing a momentary chip-row
        // inconsistency. We keep a monotonic seq and only honour the
        // most recent response — older fetches finish but their state
        // updates are dropped.
        const seq = (this._placeChipsSeq = (this._placeChipsSeq || 0) + 1);
        try {
            const params = [];
            if (this.currentFilter !== 'all') params.push('type=' + this.currentFilter);
            if (this.selectedDate) params.push('date=' + this.selectedDate);
            if (this.actorFilter && this.actorFilter.class)     params.push('class=' + encodeURIComponent(this.actorFilter.class));
            if (this.actorFilter && this.actorFilter.severity)  params.push('severity=' + encodeURIComponent(this.actorFilter.severity));
            if (this.actorFilter && this.actorFilter.proximity) params.push('proximity=' + encodeURIComponent(this.actorFilter.proximity));
            if (this.placeContainsQuery)                        params.push('placeContains=' + encodeURIComponent(this.placeContainsQuery));
            if (this.storageFilter)                             params.push('storage=' + encodeURIComponent(this.storageFilter));
            if (this.parkingSessionId)                          params.push('parkingSessionId=' + encodeURIComponent(this.parkingSessionId));
            const queryStr = params.join('&');
            // Fetch memo: paging through the same filter set (prev/next
            // page) reissues loadRecordings → loadPlaceChips with the
            // same query string. The chip set is identical because place
            // is excluded from the chip endpoint's params; replay the
            // last response instead of round-tripping. Invalidated by:
            //   - any class/severity/proximity/type/date filter change
            //     (changes queryStr)
            //   - delete/batch-delete (clears memo via _placeFetchMemo
            //     reset in the delete handlers below).
            // We deliberately memo the FETCH only — _renderPlaceChipsFromServer
            // still runs because the active place filter may differ
            // (its memo via _placeChipsSignature handles DOM-skip when
            // both filter + chip set are unchanged).
            if (this._placeFetchMemoQuery === queryStr && this._placeFetchMemoData) {
                // Memo replay is synchronous, so the seq guard is not
                // strictly required here, but check anyway for symmetry
                // with the fetch path.
                if (seq !== this._placeChipsSeq) return;
                this._renderPlaceChipsFromServer(row, this._placeFetchMemoData.places || []);
                return;
            }
            const url = '/api/recordings/places' + (queryStr ? '?' + queryStr : '');
            const res = await fetch(url);
            const data = await res.json();
            // Stale-response guard — drop everything if a newer fetch was
            // dispatched while we were awaiting. Do this BEFORE writing
            // the memo so a stale result can't shadow the fresh one.
            if (seq !== this._placeChipsSeq) return;
            if (!data || !data.success) {
                // Row stays mounted (it hosts the search input). Render
                // the empty path so we strip stale chips + reset hits.
                this._renderPlaceChipsFromServer(row, []);
                return;
            }
            this._placeFetchMemoQuery = queryStr;
            this._placeFetchMemoData = data;
            this._renderPlaceChipsFromServer(row, data.places || []);
        } catch (e) {
            console.warn('loadPlaceChips failed:', e);
            // Same stale-response guard for the failure path.
            if (seq !== this._placeChipsSeq) return;
            // Keep the row + search input mounted on network failure too;
            // the user can still type a substring even if /places 500's.
            this._renderPlaceChipsFromServer(row, []);
        }
    },

    /**
     * Render the trailing "n places match" pill at the end of the place
     * row. Only shown while a substring search is active — otherwise the
     * unmodified chip set is self-explanatory. Uses BYD.i18n.plural for
     * proper plural rules across the supported langs.
     */
    _renderPlaceSearchHits(count) {
        const pill = document.getElementById('placeSearchHits');
        if (!pill) return;
        if (!this.placeContainsQuery) {
            pill.classList.remove('visible');
            pill.textContent = '';
            return;
        }
        // Reuse a generic count phrasing — the i18n side defines a
        // dedicated `events.place_search_hits` plural. Falls back to a
        // bare number if the i18n table doesn't have the key yet.
        let label;
        if (BYD.i18n && typeof BYD.i18n.plural === 'function') {
            label = BYD.i18n.plural('events.place_search_hits', count, { count: count });
        } else {
            label = count + (count === 1 ? ' match' : ' matches');
        }
        pill.textContent = label;
        pill.classList.add('visible');
    },

    /**
     * Drop the cached chip-set fetch. Called from the delete/batch-delete
     * handlers so the chip row reflects "places where clips still exist"
     * after a destructive action. Without this, a user deleting the last
     * Cheras clip would still see a "Cheras" chip until they changed
     * another filter.
     */
    _invalidatePlaceMemo() {
        this._placeFetchMemoQuery = null;
        this._placeFetchMemoData = null;
        this._placeChipsSignature = '';
    },

    /**
     * Render the chip row from a {@code [{key, label, count}]} array
     * fetched from the server. Memoizes via a signature that includes
     * the active filter key so paginations within the same chip set
     * skip the DOM mutation entirely.
     */
    _renderPlaceChipsFromServer(row, places) {
        // Row is unconditionally mounted now — it hosts the search input,
        // so hiding on empty-chips would yank the search affordance the
        // moment a query narrows to zero. Visibility is controlled only
        // by the inline display style which we always reset here.
        row.style.display = '';
        // Refresh the trailing "n matches" hint pill independent of
        // chip-set emptiness — the user needs feedback even when the
        // input narrows the chip list to nothing.
        this._renderPlaceSearchHits(places ? places.length : 0);
        if (!places || places.length === 0) {
            // If the active filter is no longer in the server set,
            // clear it. This can happen if the user deletes every
            // matching clip while the filter is on.
            if (this.actorFilter && this.actorFilter.place) {
                this.actorFilter.place = '';
                // The current /api/recordings response WAS fetched
                // with a place filter that's now invalid; trigger a
                // refetch so the visible list stops showing nothing.
                this.loadRecordings();
            }
            // Clear data chips but leave Any + the search input intact
            // so the user keeps a usable surface during empty searches.
            const anyChip = row.querySelector('.filter-chip[data-place=""]');
            Array.from(row.querySelectorAll('.filter-chip')).forEach(function(c) {
                if (c !== anyChip) c.remove();
            });
            this._placeChipsSignature = '';
            return;
        }

        const activePlaceLower = (this.actorFilter && this.actorFilter.place || '').toLowerCase();

        // Memo signature: order-stable join of chip keys + active key.
        // Pure paginations don't refetch chips (loadRecordings does, but
        // the same query params produce the same server output, so this
        // memo skips the DOM rebuild).
        const signature = activePlaceLower + '|' + places.map(p => p.key || '').join(',');
        if (this._placeChipsSignature === signature) return;
        this._placeChipsSignature = signature;

        // Replace data chips while keeping the static "Any" chip at index 0.
        const anyChip = row.querySelector('.filter-chip[data-place=""]');
        Array.from(row.querySelectorAll('.filter-chip')).forEach(c => {
            if (c !== anyChip) c.remove();
        });
        if (anyChip) anyChip.classList.toggle('active', !activePlaceLower);

        // Drop a place filter that's no longer in the server set.
        if (activePlaceLower && !places.some(p => (p.key || '') === activePlaceLower)) {
            this.actorFilter.place = '';
            // Re-fetch the recordings list — the place arg we sent on
            // loadRecordings is now a no-match. Without this, the user
            // sees an empty list with no UI clue what's blocking it.
            this.loadRecordings();
            return;
        }

        // Insert data chips BEFORE the trailing hits pill so the row
        // reads: [search] [Any] [data chips…] [hits pill]. appendChild
        // would put new chips after the pill which breaks the visual
        // grammar.
        const hitsPill = row.querySelector('.place-search-hits');
        places.forEach(place => {
            const btn = document.createElement('button');
            const key = place.key || '';
            btn.className = 'filter-chip' + (key === activePlaceLower ? ' active' : '');
            btn.setAttribute('data-place', key);
            // textContent escapes everything — the label flows through
            // untrusted (Nominatim / user-edited SafeLocation strings).
            btn.textContent = place.label || key;
            btn.addEventListener('click', () => {
                BYD.events.setActorFilter('place', key === activePlaceLower ? '' : key);
            });
            if (hitsPill) row.insertBefore(btn, hitsPill);
            else row.appendChild(btn);
        });
    },
    
    updateRecordingsTitle() {
        const title = document.getElementById('recordingsTitle');
        if (!this.selectedDate) {
            // Whole titles: a translated "All" can't be put in front of the noun in every language.
            const f = this.currentFilter;
            title.textContent = BYD.i18n.t(f === 'sentry' ? 'events.all_sentry'
                : f === 'proximity' ? 'events.all_proximity'
                : f === 'replay' ? 'events.all_replay' : 'events.all_recordings');
            return;
        }
        let prefix = new Date(this.selectedDate + 'T00:00:00').toLocaleDateString(BYD.i18n.getLang(), { month: 'short', day: 'numeric', year: 'numeric' });

        var suffixKey;
        if (this.currentFilter === 'sentry') suffixKey = 'events.title_sentry';
        else if (this.currentFilter === 'proximity') suffixKey = 'events.title_proximity';
        else if (this.currentFilter === 'replay') suffixKey = 'events.title_replay';
        else suffixKey = 'events.title_recordings';
        title.textContent = BYD.i18n.t(suffixKey, {prefix: prefix});
    },
    
    updatePagination() {
        const pagination = document.getElementById('pagination');
        const prevBtn = document.getElementById('prevPageBtn');
        const nextBtn = document.getElementById('nextPageBtn');
        const info = document.getElementById('paginationInfo');

        // Keep the bar (and its per-page picker) reachable whenever a smaller
        // page size would paginate, so 200/page is not a one-way door.
        if (this.totalPages <= 1 && this.totalCount <= this._PAGE_SIZES[0]) {
            pagination.style.display = 'none';
            return;
        }

        pagination.style.display = 'flex';
        const picker = document.getElementById('pageSizeSelect');
        if (picker) picker.value = String(this.pageSize);
        prevBtn.disabled = this.currentPage <= 1;
        nextBtn.disabled = this.currentPage >= this.totalPages;
        info.textContent = BYD.i18n.t('events.page_of', {page: this.currentPage, total: this.totalPages});
    },
    
    setPageSize(value) {
        const size = parseInt(value, 10);
        if (this._PAGE_SIZES.indexOf(size) < 0 || size === this.pageSize) return;
        this.pageSize = size;
        try { localStorage.setItem(this._PAGE_SIZE_LS, String(size)); } catch (_) {}
        this.currentPage = 1;
        this.loadRecordings();
    },

    prevPage() {
        if (this.currentPage > 1) {
            this.currentPage--;
            this.loadRecordings();
            document.getElementById('recordingsList').scrollTop = 0;
        }
    },
    
    nextPage() {
        if (this.currentPage < this.totalPages) {
            this.currentPage++;
            this.loadRecordings();
            document.getElementById('recordingsList').scrollTop = 0;
        }
    },

    async loadDatesWithRecordings() {
        try {
            const res = await fetch('/api/recordings/dates');
            const data = await res.json();
            // Index down: drop the stale day map instead of keeping dots for
            // days we can no longer verify (including days whose clips were
            // just deleted). A stale dot is also clickable and would just walk
            // the user into another failed query.
            if (data.indexUnavailable) {
                this.datesWithRecordings.clear();
                this.renderCalendar();
                return;
            }
            if (data.success && data.dates) {
                this.datesWithRecordings.clear();
                data.dates.forEach(d => {
                    this.datesWithRecordings.set(d.date, { count: d.count, hasSentry: d.hasSentry });
                });
                this.renderCalendar();
            }
        } catch (e) {
            console.error('Failed to load dates:', e);
        }
    },
    
    async loadStorageStats() {
        try {
            const res = await fetch('/api/recordings/stats');
            const data = await res.json();
            // Index down: the counters in this payload are all zero and are
            // NOT authoritative. Leaving the card at its hardcoded "0 / 0 / 0"
            // defaults made the page contradict itself — an honest "index
            // unavailable" list card sitting under a storage card asserting
            // zero clips of every type. Blank the numbers instead, and tear
            // down the warming banner: if the store died mid-warmup its
            // spinner would otherwise stay frozen on screen forever, because
            // the only _hideWarmingBanner() call lives in the success branch.
            if (data.indexUnavailable) {
                if (this._warmingPollTimer) {
                    clearTimeout(this._warmingPollTimer);
                    this._warmingPollTimer = null;
                }
                this._hideWarmingBanner();
                var unknownIds = ['normalCount', 'sentryCount', 'proximityCount', 'replayCount'];
                for (var ui = 0; ui < unknownIds.length; ui++) {
                    var uel = document.getElementById(unknownIds[ui]);
                    if (uel) uel.textContent = '--';
                }
                var usedEl = document.getElementById('storageUsed');
                if (usedEl) usedEl.textContent = '--';
                var fillEl = document.getElementById('storageFill');
                if (fillEl) fillEl.style.width = '0%';
                return;
            }
            if (data.success) {
                // Absent while the index warms: the last known value stands.
                if (this._groupActive && typeof data.hasDashcamClips === 'boolean') this._setHasDashcam(data.hasDashcamClips);
                document.getElementById('storageUsed').textContent = this._sizeText(data.totalSize, data.totalSizeFormatted);
                const usedPercent = data.totalSpace > 0 ? (data.totalSize / data.totalSpace) * 100 : 0;
                document.getElementById('storageFill').style.width = Math.min(usedPercent, 100) + '%';
                // Prefer the structured byType block; fall back to legacy
                // flat fields so a daemon that hasn't shipped the new shape
                // still renders correctly.
                const counts = data.byType ? {
                    normal: data.byType.normal || {},
                    sentry: data.byType.sentry || {},
                    proximity: data.byType.proximity || {},
                    replay: data.byType.replay || {}
                } : {
                    normal: { count: data.normalCount, bytes: data.normalSize, todayCount: data.normalTodayCount },
                    sentry: { count: data.sentryCount, bytes: data.sentrySize, todayCount: data.sentryTodayCount },
                    proximity: { count: data.proximityCount, bytes: data.proximitySize, todayCount: data.proximityTodayCount },
                    replay: { count: data.replayCount, bytes: data.replaySize, todayCount: data.replayTodayCount }
                };
                document.getElementById('normalCount').textContent = counts.normal.count || 0;
                document.getElementById('sentryCount').textContent = counts.sentry.count || 0;
                document.getElementById('proximityCount').textContent = counts.proximity.count || 0;
                const replayCountEl = document.getElementById('replayCount');
                if (replayCountEl) replayCountEl.textContent = counts.replay.count || 0;

                // Daemon's recording index is still warming — surface a tiny
                // inline notice and self-refresh until it finishes. The notice
                // is removed as soon as indexState disappears from the payload.
                // Exponential backoff (2s → 4s → 8s → 10s cap) so a long
                // warmup (60+s on a 2k-clip library) doesn't pile redundant
                // requests on the daemon.
                //
                // Single in-flight timer: we cancel any prior pending
                // refresh before scheduling a new one. Without this, page
                // revisits / segment switches stack independent polling
                // chains that all increment _warmingPollAttempt and re-fire,
                // multiplying daemon HTTP load.
                if (this._warmingPollTimer) {
                    clearTimeout(this._warmingPollTimer);
                    this._warmingPollTimer = null;
                }
                if (data.indexState && data.indexState.warming) {
                    const done = data.indexState.done || 0;
                    const total = data.indexState.total || 0;
                    const pct = total > 0 ? Math.round(done * 100 / total) : 0;
                    const tmpl = (BYD.i18n && BYD.i18n.t) ? BYD.i18n.t('events.index_warming', {done: done, total: total, pct: pct}) : '';
                    const fallback = 'Building library index — ' + done + ' / ' + total + ' (' + pct + '%)';
                    // If translation key is missing, BYD.i18n.t typically
                    // returns the key itself; treat that as no translation.
                    const text = (tmpl && tmpl !== 'events.index_warming') ? tmpl : fallback;
                    this._showWarmingBanner(text);
                    const self = this;
                    var attempt = Math.min(this._warmingPollAttempt || 0, 8);
                    var delay = Math.min(2000 * Math.pow(2, attempt), 10000);
                    this._warmingPollAttempt = (this._warmingPollAttempt || 0) + 1;
                    this._warmingPollTimer = setTimeout(function () {
                        self._warmingPollTimer = null;
                        if (self._listHidden()) { self._holdPoll('warming'); return; }
                        if (self.loadStorageStats) self.loadStorageStats();
                    }, delay);
                } else {
                    this._hideWarmingBanner();
                    // Reset backoff so a future warmup window (storage
                    // hot-plug rebuild) starts at 2s base again.
                    this._warmingPollAttempt = 0;
                }
            }
        } catch (e) {
            console.error('Failed to load storage stats:', e);
        }
    },

    /**
     * Inline "Building library index..." banner inserted directly above
     * #recordingsList. Reuses the existing .loading visual idiom (spinner
     * + muted text) plus a small .warming-banner positioning class. Idempotent —
     * safe to call repeatedly; just refreshes the text.
     */
    _showWarmingBanner(text) {
        let banner = document.getElementById('recordingIndexWarming');
        if (!banner) {
            const list = document.getElementById('recordingsList');
            if (!list || !list.parentNode) return;
            banner = document.createElement('div');
            banner.id = 'recordingIndexWarming';
            banner.className = 'loading warming-banner';
            banner.innerHTML = '<div class="spinner"></div><span class="warming-banner-text"></span>';
            list.parentNode.insertBefore(banner, list);
        }
        const textEl = banner.querySelector('.warming-banner-text');
        if (textEl) textEl.textContent = text;
    },

    _hideWarmingBanner() {
        const banner = document.getElementById('recordingIndexWarming');
        if (banner && banner.parentNode) banner.parentNode.removeChild(banner);
    },
    
    /**
     * Single source of truth for filename → thumbnail DOM id. Both the inflight
     * placeholder and the recordings-list renderer use this so the
     * "highlight just-finalized card" lookup can't drift from the id used
     * when the card was rendered.
     */
    _thumbDomId(filename) {
        return 'thumb-' + filename.replace(/[^a-zA-Z0-9]/g, '_');
    },

    /**
     * Probe the backend for an in-flight .mp4.tmp matching the deep-linked
     * filename. If it's there, set state and start polling so the placeholder
     * card upgrades to a normal entry the moment the post-record window ends.
     */
    async checkAndPollInflight(filename) {
        try {
            const res = await fetch('/api/recordings/inflight/' + encodeURIComponent(filename));
            const data = await res.json();
            if (!data || !data.inflight) {
                // File isn't in flight — no placeholder, no polling. The
                // recording either finished and was paginated past the first
                // page, or it never existed.
                return;
            }
            this.inflightFilename = filename;
            this.renderRecordings();
            this.startInflightPolling();
        } catch (e) {
            console.warn('[events] inflight probe failed:', e);
        }
    },

    startInflightPolling() {
        this.stopInflightPolling();
        // setInterval does not wait for an async callback. If the local
        // recording-status request takes longer than the polling interval,
        // overlapping requests can accumulate on a slow head unit.
        this._inflightPollRequestPending = false;
        const pollGeneration = (this._inflightPollGeneration || 0) + 1;
        this._inflightPollGeneration = pollGeneration;
        this.inflightPollHandle = setInterval(async () => {
            if (pollGeneration !== this._inflightPollGeneration) return;
            if (!this.inflightFilename) {
                this.stopInflightPolling();
                return;
            }
            if (this._listHidden()) {
                // Only this interval stops (stopInflightPolling would drop the index-down retry too).
                this._holdPoll('inflight');
                clearInterval(this.inflightPollHandle);
                this.inflightPollHandle = null;
                return;
            }
            if (this._inflightPollRequestPending) return;

            this._inflightPollRequestPending = true;
            let inflightTimer = null;
            try {
                const filename = this.inflightFilename;
                // fetch() has no timeout: a hung request must not stop the polling.
                const res = await Promise.race([
                    fetch('/api/recordings/inflight/' + encodeURIComponent(filename)),
                    new Promise((_, reject) => {
                        inflightTimer = setTimeout(() => reject(new Error('Inflight status timeout')), 8000);
                    })
                ]);
                if (!res.ok) throw new Error('Inflight status HTTP ' + res.status);
                const data = await res.json();
                // Ignore a late response if the tracked recording changed while
                // this request was in flight.
                if (filename !== this.inflightFilename) return;
                if (!data || typeof data.inflight !== 'boolean') {
                    throw new Error('Invalid inflight status response');
                }
                if (!data.inflight) {
                    // Rename finished. Clear the placeholder, reload the list
                    // so the freshly-renamed file appears in its proper slot,
                    // and stop polling. We deliberately do NOT auto-open the
                    // video — the user came here from a notification a few
                    // seconds ago; surfacing the entry visibly is enough.
                    const finishedFile = this.inflightFilename;
                    this.inflightFilename = null;
                    this.stopInflightPolling();
                    await this.loadRecordings();
                    // If the file landed on this page, briefly highlight it.
                    const finishedRecording = this.findRecording(finishedFile);
                    const node = document.getElementById(this._thumbDomId(
                        finishedRecording ? this.recordingKey(finishedRecording) : finishedFile));
                    const card = node ? node.closest('.recording-card') : null;
                    if (card) {
                        card.classList.add('recording-card-just-finalized');
                        setTimeout(() => {
                            card.classList.remove('recording-card-just-finalized');
                        }, 2000);
                    }
                }
            } catch (e) {
                // Network blip — keep polling, don't bail.
            } finally {
                clearTimeout(inflightTimer);
                if (pollGeneration === this._inflightPollGeneration) {
                    this._inflightPollRequestPending = false;
                }
            }
        }, 2000);
    },

    /**
     * Build the pinned "Recording in progress" card markup. Reuses the
     * existing recording-card / recording-thumbnail / recording-info CSS so
     * it slots in visually with the rest of the list. Distinguished by the
     * .recording-card-inflight modifier (subtle pulse) and a Recording badge
     * sitting where the duration badge would normally be.
     *
     * Thumbnail loads from the same /thumb/ endpoint, which now serves a sync
     * frame from the .mp4.tmp file before post-record finalises (see
     * RecordingsApiHandler.findVideoFile, allowInFlightTmp).
     */
    renderInflightCard(filename) {
        const thumbId = this._thumbDomId(filename);
        const fname = filename.length > 28 ? filename.substring(0, 25) + '...' : filename;
        const thumbUrl = '/thumb/' + encodeURIComponent(filename);
        return '' +
            '<div class="recording-card recording-card-inflight" data-filename="' + this._esc(filename) + '">' +
                '<div class="recording-thumbnail" id="' + thumbId + '" data-thumb="' + thumbUrl + '">' +
                    '<div class="thumb-placeholder"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"><path d="m22 8-6 4 6 4V8Z"/><rect width="14" height="12" x="2" y="6" rx="2"/></svg></div>' +
                    '<span class="inflight-badge"><span class="inflight-dot"></span>' + BYD.i18n.t('events.recording_badge') + '</span>' +
                '</div>' +
                '<div class="recording-info">' +
                    '<div class="clip-line"><span class="recording-badge live">' + BYD.i18n.t('events.live_badge') + '</span><span class="clip-time">' + this._esc(fname) + '</span></div>' +
                    '<div class="recording-meta"><span>' + BYD.i18n.t('events.available_in_seconds') + '</span></div>' +
                '</div>' +
            '</div>';
    },

    /** Shared by the list and stable-ID navigation; filters must match exactly. */
    _recordingFilterParams() {
        const params = [];
        if (this.currentFilter !== 'all') params.push('type=' + this.currentFilter);
        if (this.selectedDate) params.push('date=' + this.selectedDate);
        // v3 actor filters (item 6) + place filter (item 7) — all
        // server-side now so pagination + totalCount stay honest
        // under any combination of narrowing chips.
        if (this.actorFilter && this.actorFilter.class)     params.push('class=' + encodeURIComponent(this.actorFilter.class));
        if (this.actorFilter && this.actorFilter.severity)  params.push('severity=' + encodeURIComponent(this.actorFilter.severity));
        if (this.actorFilter && this.actorFilter.proximity) params.push('proximity=' + encodeURIComponent(this.actorFilter.proximity));
        if (this.actorFilter && this.actorFilter.place)     params.push('place=' + encodeURIComponent(this.actorFilter.place));
        // Substring narrowing — stacks with the chip filter; SQL
        // AND-chains them so the user sees clips matching BOTH the
        // exact chip AND the typed substring. Indexed via place_short
        // / place_medium / place_display LIKE in RecordingsIndex.
        if (this.placeContainsQuery)                        params.push('placeContains=' + encodeURIComponent(this.placeContainsQuery));
        // Storage-volume narrowing — '' = all volumes.
        if (this.storageFilter)                             params.push('storage=' + encodeURIComponent(this.storageFilter));
        // Parking Intelligence deep-link (?parkingSessionId=…): only the
        // sentry clips stamped with that session.
        if (this.parkingSessionId)                          params.push('parkingSessionId=' + encodeURIComponent(this.parkingSessionId));
        // Always sent on the Recordings page: replies then echo it and say whether the car has dashcam clips.
        if (this._groupActive)                              params.push('group=' + this._groupParam());
        return params;
    },

    async loadRecordings(quiet = false) {
        if (this._playlistRequest && this._playlistRequest.filters !== this._recordingFilterParams().join('&')) {
            this._cancelPlaylistRequest();
        }
        const list = document.getElementById('recordingsList');
        if (!quiet) {
            this._replaceRecordingList(list, '<div class="loading"><div class="spinner"></div></div>');
            this._listShowsStatus = true;
        }
        // Overlapping reads: a reply for other filters never paints; a success paints unless a newer
        // success did, a failure only if nothing newer painted. Failed/pending feed the reconnect handler.
        const seq = this._listSeq = (this._listSeq || 0) + 1;
        const watchRevision = this._watchRevision;
        this._listPending = true;
        let reqUrl = null;

        try {
            let url = '/api/recordings';
            const params = this._recordingFilterParams();
            params.push('page=' + this.currentPage);
            params.push('pageSize=' + this.pageSize);
            url += '?' + params.join('&');
            reqUrl = this._listUrl = url;

            const res = await fetch(url, { cache: 'no-store' });
            const data = await res.json();
            const ok = !!data && (data.success === true || !!data.indexUnavailable);
            if (url !== this._listUrl || (ok ? seq < (this._listOk || 0) : seq < (this._listLast || 0))) return;
            // A list snapshot started before a successful watched POST can
            // arrive afterwards. Never repaint it over the acknowledged badge.
            if (data.success && !data.indexUnavailable && watchRevision !== this._watchRevision) {
                if (seq === this._listSeq) return this.loadRecordings(quiet);
                return;
            }
            if (ok) this._listOk = seq;
            if (seq > (this._listLast || 0)) this._listLast = seq;
            if (seq === this._listSeq) this._listPending = false;
            this._listFailed = !ok;

            // Daemon reports its recordings index is down (H2 closed the
            // store). The clips ARE on disk — this is explicitly NOT an
            // empty library, so show the error state and retry rather than
            // rendering a misleading "no recordings" empty state.
            if (data.indexUnavailable) {
                this._indexDown = true;
                this._replaceRecordingList(list, this._indexDownCardHtml());
                this._listShowsStatus = true;
                // Clear the stale pagination bar + count. Without this the
                // user is left with "Page 3 of 5" and an enabled Next button
                // sitting above the error card, and clicking Next just walks
                // currentPage into another failed request.
                this.totalCount = 0;
                this.totalPages = 1;
                this.currentPage = 1;
                this.recordings = [];
                this.updatePagination();
                // Blank the count rather than writing "0 videos" — that would
                // assert an empty library in the header directly above the
                // "index unavailable" card.
                var countEl = document.getElementById('recordingsCount');
                if (countEl) countEl.textContent = '';
                // Retry with cancel-then-rearm + exponential backoff, matching
                // the warming poller. A fixed-interval re-arm would poll the
                // daemon forever at full rate when the index is permanently
                // down (init() can fail unrecoverably for the whole daemon
                // lifetime), and storing the handle lets page-exit cancel it.
                this.scheduleIndexDownRetry(data.retryAfterMs);
                return;
            }

            if (data.success) {
                // Index answered — reset the index-down backoff so a future
                // outage starts at the 5s base instead of the 30s cap, and
                // clear the flag so renderRecordings() shows the normal empty
                // state again for a genuinely empty library.
                this._indexDownAttempt = 0;
                if (this._indexDown) {
                    this._indexDown = false;
                    // The storage card and calendar were blanked while down and
                    // this page has no periodic stats poller, so refresh them
                    // explicitly — otherwise counters stay at '--' and the
                    // calendar has no dots until a manual reload.
                    if (this.loadStorageStats) this.loadStorageStats();
                    if (this.loadDatesWithRecordings) this.loadDatesWithRecordings();
                }
                if (this._groupActive) {
                    if (typeof data.hasDashcamClips === 'boolean') this._setHasDashcam(data.hasDashcamClips);
                    // A reconciling reply carries no group: the last mode stands.
                    if (data.group) this._group.effective = data.group === 'event';
                    else if (!data.reconciling) this._group.effective = false;
                    this._paintGroup();
                }
                const recordings = data.recordings || [];
                const unchanged = quiet && JSON.stringify(this.recordings) === JSON.stringify(recordings);
                this.recordings = recordings;
                // Newly indexed clips can extend an end that was previously
                // empty while the player remains open.
                this._recordingNavBoundary = { '-1': false, '1': false };
                this.totalPages = data.totalPages || 1;
                this.totalCount = data.totalCount || this.recordings.length;
                if (!unchanged) this.renderRecordings();
                // A spinner or status card is only kept on screen until real cards replace it.
                this._listShowsStatus = false;
                this.updatePagination();
                if (this._activeRecordingKey) this._refreshRecordingNav();
                // Events count moments (a lone video is one); the storage tiles keep counting files.
                document.getElementById('recordingsCount').textContent = this._isEventList()
                    ? this._plural('events.event_count', this.totalCount)
                    : BYD.i18n.plural('events.video_count', this.totalCount);
                // Server signal: the recordings index was empty but the
                // filesystem actually has files (storage hot-plug, fresh
                // boot, type-switch). The daemon kicked an async reconcile;
                // schedule one retry so the user sees the populated list
                // without manually reloading. Capped at one retry to avoid
                // a poll loop if reconcile somehow keeps failing.
                if (data.reconciling && this.totalCount === 0
                        && !this._reconcileRetryPending) {
                    this._reconcileRetryPending = true;
                    var self = this;
                    var delay = data.retryAfterMs || 1500;
                    setTimeout(function () {
                        self._reconcileRetryPending = false;
                        self.loadRecordings();
                    }, delay);
                }
                // Refresh the chip row from the dedicated places endpoint
                // — scoped by the SAME filter context (minus place
                // itself) so the user sees "places reachable under the
                // current Sentry/Dashcam/date narrowing." Kicked off
                // AFTER the recordings render so the user-visible list
                // doesn't wait on this auxiliary fetch.
                this.loadPlaceChips();
            } else {
                if (!quiet) {
                    this._replaceRecordingList(list, this._failedCardHtml());
                    this._listShowsStatus = true;
                }
            }
        } catch (e) {
            if ((reqUrl !== null && reqUrl !== this._listUrl) || seq < (this._listLast || 0)) return;
            this._listLast = seq;
            if (seq === this._listSeq) this._listPending = false;
            this._listFailed = true;
            console.error('Failed to load recordings:', e);
            if (!quiet) {
                this._replaceRecordingList(list, this._failedCardHtml());
                this._listShowsStatus = true;
            }
        }
    },

    _failedCardHtml() {
        return '<div class="empty-state"><svg class="empty-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"><circle cx="12" cy="12" r="10"/><line x1="12" y1="8" x2="12" y2="12"/><line x1="12" y1="16" x2="12.01" y2="16"/></svg><div class="empty-title">' + BYD.i18n.t('events.empty_failed_title') + '</div><div class="empty-text">' + BYD.i18n.t('events.empty_failed_text') + '</div></div>';
    },
    
    // Build the per-clip storage chip (INTERNAL / SD_CARD / USB) for the
    // recordings list meta row. Returns '' when the server didn't tag the
    // clip (rec.storage absent) so legacy rows render unchanged. Inline SVGs
    // match the existing icon style in this file; ES5-safe for the Chrome 58
    // head-unit WebView (no template literals / arrow funcs).
    _storageChip(storage) {
        var s = (storage || '').toUpperCase();
        if (s === 'SD_CARD') {
            return '<span class="storage-chip storage-sd" title="' + BYD.i18n.t('events.storage_sd_card') + '">' +
                '<svg width="11" height="11" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M4 4h11l5 5v11a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z"/><path d="M9 4v4M13 4v4M17 9v3"/></svg>' +
                BYD.i18n.t('events.storage_sd_card') + '</span>';
        }
        if (s === 'USB') {
            return '<span class="storage-chip storage-usb" title="' + BYD.i18n.t('events.storage_usb') + '">' +
                '<svg width="11" height="11" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="19" r="2"/><path d="M12 17V3M8 7l4-4 4 4M6 12h12v3a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2z"/></svg>' +
                BYD.i18n.t('events.storage_usb') + '</span>';
        }
        if (s === 'INTERNAL') {
            return '<span class="storage-chip storage-internal" title="' + BYD.i18n.t('events.storage_internal') + '">' +
                '<svg width="11" height="11" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="4" width="18" height="16" rx="2"/><line x1="7" y1="9" x2="7" y2="9"/><line x1="7" y1="15" x2="17" y2="15"/></svg>' +
                BYD.i18n.t('events.storage_internal') + '</span>';
        }
        return '';
    },

    // Stroke icons for the clip cards: actor chips and the place line.
    _CARD_ICONS: {
        person: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="7" r="4"/><path d="M5 21a7 7 0 0 1 14 0"/></svg>',
        vehicle: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M5 17H3v-5l2.2-5.1A2 2 0 0 1 7 5.7h10a2 2 0 0 1 1.8 1.2L21 12v5h-2M3 12h18M9.5 17h5"/><circle cx="7.5" cy="17" r="2"/><circle cx="16.5" cy="17" r="2"/></svg>',
        bike: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="5.5" cy="17.5" r="3.5"/><circle cx="18.5" cy="17.5" r="3.5"/><path d="M15 6h2l1.5 11.5M5.5 17.5 9 9h7.5l-5 8.5M9 9 8 6H6"/></svg>',
        animal: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="11" cy="4" r="2"/><circle cx="18" cy="8" r="2"/><circle cx="20" cy="16" r="2"/><path d="M9 10a5 5 0 0 1 5 5v3.5a3.5 3.5 0 0 1-6.8 1C6.5 17.5 6.5 17.5 4.5 16.8A3.5 3.5 0 0 1 5.5 10Z"/></svg>',
        place: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M20 10c0 6-8 12-8 12s-8-6-8-12a8 8 0 0 1 16 0Z"/><circle cx="12" cy="10" r="3"/></svg>',
        pending: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></svg>'
    },

    /** "1:05" from milliseconds. */
    _durText(ms) {
        const s = Math.round(ms / 1000), r = s % 60;
        return Math.floor(s / 60) + ':' + (r < 10 ? '0' : '') + r;
    },

    renderRecordings() {
        const list = document.getElementById('recordingsList');

        // Inflight placeholder. We only render it when there's NO active
        // narrowing filter — class/severity/proximity/place all hide it.
        // Reason: the placeholder represents a not-yet-finalized .mp4
        // whose sidecar hasn't been written, so its place/severity/etc
        // are unknowable. Showing it under an active filter would have
        // it vanish (without being replaced) when the .mp4 finalizes
        // and the filter excludes it. The filter-based bar lets the
        // user see the active recording in the unfiltered or type-only
        // views; stricter narrowing implies "show me clips matching X"
        // which the placeholder can't promise to deliver.
        const filterNarrowing = !!(this.actorFilter
                && (this.actorFilter.class || this.actorFilter.severity
                        || this.actorFilter.proximity || this.actorFilter.place));
        const inflightHtml = (this.inflightFilename && !filterNarrowing)
            ? this.renderInflightCard(this.inflightFilename)
            : '';

        // Server applies every filter (type, date, class, severity,
        // proximity, place). The list arrives ready to render.
        const visible = this.recordings;

        if (visible.length === 0) {
            if (inflightHtml) {
                this._replaceRecordingList(list, inflightHtml);
            } else if (this._indexDown) {
                // The index is down, so "empty" is unknown, not zero. Several
                // handlers (select-mode toggle, select/deselect-all, the
                // inflight poller) re-render straight from this.recordings
                // without refetching — without this branch any one of them
                // would overwrite the honest card with "No recordings found",
                // reinstating exactly the lie this fix removes.
                this._replaceRecordingList(list, this._indexDownCardHtml());
            } else {
                this._replaceRecordingList(list, '<div class="empty-state"><svg class="empty-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"><path d="m22 8-6 4 6 4V8Z"/><rect width="14" height="12" x="2" y="6" rx="2"/></svg><div class="empty-title">' + BYD.i18n.t('events.empty_none_title') + '</div><div class="empty-text">' + BYD.i18n.t('events.empty_none_text') + '</div></div>');
            }
            return;
        }

        // Day headers (mock .day-head) from the date each card used to show;
        // the list arrives newest first, so a header starts each new date.
        const icons = this._CARD_ICONS;
        let lastDay = null;
        this._replaceRecordingList(list, inflightHtml + visible.map(rec => {
            const recordingKey = this.recordingKey(rec);
            const thumbId = this._thumbDomId(recordingKey);
            const badge = rec.type === 'sentry' ? BYD.i18n.t('events.badge_sentry') : rec.type === 'proximity' ? BYD.i18n.t('events.badge_proximity') : rec.type === 'replay' ? BYD.i18n.t('events.badge_replay') : rec.type === 'oemDashcam' ? BYD.i18n.t('events.badge_oem_dashcam') : BYD.i18n.t('events.badge_normal');
            const isSelected = this.selectedFiles.has(recordingKey);
            // Events mode: the row is the 360° video and its dashcam front videos, acted on together.
            const partners = this._eventPartners(rec);
            const isEvent = partners.length > 0;
            const day = this._recDate(rec);
            const dayHead = day && day !== lastDay ? '<h2 class="day-head">' + day + '</h2>' : '';
            lastDay = day;
            
            // Checkbox for select mode
            const checkbox = this.selectMode 
                ? '<label class="select-checkbox-wrap" onclick="event.stopPropagation()"><input type="checkbox" class="select-checkbox" ' + (isSelected ? 'checked' : '') + ' onchange="BYD.events.toggleFileSelection(\'' + this._jsStr(recordingKey) + '\', event)"></label>'
                : '';
            
            // Card click handler depends on mode
            const cardClick = this.selectMode 
                ? 'BYD.events.toggleFileSelection(\'' + this._jsStr(recordingKey) + '\')'
                : 'BYD.events.playVideo(\'' + this._jsStr(recordingKey) + '\')';
            
            // v3 enrichment (item 6): use hero JPEG when present, sev badge, actor summary
            const sev = (rec.peakSeverity || '').toUpperCase();
            const sevClass = sev === 'CRITICAL' ? 'sev-critical' : sev === 'ALERT' ? 'sev-alert' : '';
            const sevLabel = sev === 'CRITICAL' ? BYD.i18n.t('events.severity_critical')
                : sev === 'ALERT' ? BYD.i18n.t('events.severity_alert')
                : sev === 'NOTICE' ? BYD.i18n.t('events.severity_notice')
                : sev;
            const sevBadge = sev ? '<span class="recording-badge sev-' + sev.toLowerCase() + '">' + sevLabel + '</span>' : '';
            const thumbUrl = rec.heroThumbnailUrl || rec.thumbnailUrl || '';
            const personCount  = rec.personCount  || rec.personSpans  || 0;
            const vehicleCount = rec.vehicleCount || rec.vehicleSpans || 0;
            const bikeCount    = rec.bikeCount    || rec.bikeSpans    || 0;
            const animalCount  = rec.animalCount  || 0;
            const proxLabel = (function(p) {
                switch ((p||'').toUpperCase()) {
                    case 'VERY_CLOSE': return BYD.i18n.t('events.prox_very_close');
                    case 'CLOSE': return BYD.i18n.t('events.prox_close');
                    case 'MID': return BYD.i18n.t('events.prox_mid');
                    case 'FAR': return BYD.i18n.t('events.prox_far');
                    default: return '';
                }
            })(rec.peakProximity);
            // Per-clip storage tag. Surfaces where the clip ACTUALLY landed
            // (INTERNAL / SD_CARD / USB) so the silent SD→internal fallback
            // — the SD card is bridged behind the USB power rail, so cutting
            // USB power unmounts it and recordings fall back to internal — is
            // visible at the file level. Omitted when the server couldn't
            // classify (rec.storage absent) so legacy rows render unchanged.
            const storageChip = this._storageChip(rec.storage);
            // Chip row (mock .ctag): actor counts, then severity, then proximity.
            let actorPills = '';
            if (personCount > 0)  actorPills += '<span class="pill" title="' + BYD.i18n.t('events.actor_person') + '">' + icons.person + personCount + '</span>';
            if (vehicleCount > 0) actorPills += '<span class="pill" title="' + BYD.i18n.t('events.actor_vehicle') + '">' + icons.vehicle + vehicleCount + '</span>';
            if (bikeCount > 0)    actorPills += '<span class="pill" title="' + BYD.i18n.t('events.actor_bike') + '">' + icons.bike + bikeCount + '</span>';
            if (animalCount > 0)  actorPills += '<span class="pill" title="' + BYD.i18n.t('events.actor_animal') + '">' + icons.animal + animalCount + '</span>';
            actorPills += sevBadge;
            if (proxLabel)        actorPills += '<span class="pill prox-' + (rec.peakProximity || 'UNKNOWN') + '">' + proxLabel + '</span>';
            // Cloud marks are indexed by action, not by the currently selected
            // setting (which may have changed since this clip was recorded).
            const deterrentFlags = rec.deterrentFlags || 0;
            const cloudActions = rec.cloudDeterrentActions;
            if (cloudActions && typeof cloudActions === 'object') {
                const labels = {
                    flash_lights: 'surveillance.deterrent_flash_option',
                    find_car: 'surveillance.deterrent_horn_option',
                    other: 'events.legend_deterrent_cloud'
                };
                for (const action of Object.keys(labels)) {
                    const count = Number(cloudActions[action]);
                    if (Number.isSafeInteger(count) && count > 0) {
                        actorPills += '<span class="pill">' + BYD.i18n.t(labels[action]) + ' ×' + count + '</span>';
                    }
                }
            } else if (deterrentFlags & 1) {
                // Older index/API without per-action data: do not invent a count.
                actorPills += '<span class="pill">' + BYD.i18n.t('events.legend_deterrent_cloud') + '</span>';
            }
            if (deterrentFlags & 2) actorPills += '<span class="pill">' + BYD.i18n.t('events.legend_deterrent_screen') + '</span>';
            const actorRow = actorPills ? '<div class="actor-summary">' + actorPills + '</div>' : '';

            // v3 geo enrichment — server-side parser populates rec.place
            // (medium/short/displayName/source/countryCode). Hidden when
            // missing so legacy clips and clips with no GPS fix render
            // exactly as before. HTML-escape the place name because it
            // can contain user-edited SafeLocation labels and
            // OpenStreetMap-emitted strings; both flow through the
            // sidecar untrusted.
            let placeRow = '';
            if (rec.place && (rec.place.medium || rec.place.short)) {
                const placeText = rec.place.medium || rec.place.short || '';
                const escaped = String(placeText)
                    .replace(/&/g, '&amp;')
                    .replace(/</g, '&lt;')
                    .replace(/>/g, '&gt;')
                    .replace(/"/g, '&quot;');
                placeRow = '<div class="recording-place">' + icons.place + escaped + '</div>';
            }
            // A dashcam front video that its event takes in shortly (the daemon pairs it within about 90 s).
            if (rec.pairPending) {
                placeRow = '<div class="recording-place">' + icons.pending + this._esc(BYD.i18n.t('events.event_pending')) + '</div>';
            }

            // Thumbnail meta (mock .clip-dur): duration when the server sends one, and the file size.
            // Events list: every row's length from its own span; an event adds both videos' size.
            const span = (isEvent || this._isEventList()) && rec.end > rec.start ? rec.end - rec.start : 0;
            const duration = span ? this._durText(span) : rec.duration;
            const sizeText = isEvent && typeof rec.eventSize === 'number' ? this._sizeText(rec.eventSize, rec.eventSizeFormatted)
                : rec.sizeFormatted ? this._sizeText(rec.size, rec.sizeFormatted) : '';
            const thumbMeta = (duration ? '<span class="duration-badge">' + duration + '</span>' : '') +
                (sizeText ? '<span>' + sizeText + '</span>' : '');
            const fileName = '<span class="recording-name" title="' + this._esc(rec.filename) + '">' + this._esc(rec.filename) + '</span>';
            const skFiles = isEvent ? ' data-sk-partners="' + this._esc(partners.map(p => p.filename).join('/'))
                + '" data-sk-sizes="' + this._esc([rec].concat(partners).map(r => r.size || 0).join('/')) + '"' : '';

            return dayHead + '<div class="recording-card' + (isEvent ? ' is-event' : '') + (isSelected ? ' selected' : '') + (sevClass ? ' ' + sevClass : '') + (rec.watched ? ' watched' : '') + '" data-recording-key="' + this._esc(recordingKey) + '" data-filename="' + this._esc(rec.filename) + '" onclick="' + this._esc(cardClick) + '">' +
                checkbox +
                '<div class="recording-thumbnail" id="' + thumbId + '" data-thumb="' + thumbUrl + '">' +
                '<div class="thumb-placeholder"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"><path d="m22 8-6 4 6 4V8Z"/><rect width="14" height="12" x="2" y="6" rx="2"/></svg></div>' +
                '<div class="play-icon"><svg width="16" height="16" viewBox="0 0 24 24" fill="white"><polygon points="5 3 19 12 5 21 5 3"/></svg></div>' +
                '<span class="recording-badge clip-type ' + rec.type + '">' + badge + '</span>' +
                (isEvent ? '<span class="clip-pair" title="' + this._esc(BYD.i18n.t('events.event_badge_aria')) + '">' + this._esc(BYD.i18n.t('events.event_badge')) + '</span>' : '') +
                (thumbMeta ? '<span class="thumb-meta">' + thumbMeta + '</span>' : '') +
                '<span class="sk-badge" data-sk-file="' + this._esc(rec.filename) + '"' + skFiles + ' hidden></span>' +
                '</div>' +
                '<div class="recording-info">' +
                '<span class="clip-watch-state clip-watch-state--unwatched"><svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><circle cx="12" cy="12" r="6"/></svg>' + this._esc(BYD.i18n.t('events.unwatched_clip')) + '</span>' +
                '<span class="clip-watch-state clip-watch-state--watched"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" aria-hidden="true"><path d="m4 12 5 5L20 6"/></svg>' + this._esc(BYD.i18n.t('events.watched_clip')) + '</span>' +
                '<div class="clip-line"><span class="clip-time">' + this._recTime(rec) + '</span>' + storageChip + '</div>' +
                placeRow +
                actorRow +
                '<div class="recording-foot">' +
                (isEvent && this.listAdvanced
                    ? '<span class="recording-names">' + fileName + partners.map(p => '<span class="recording-name" title="' + this._esc(p.filename) + '">' + this._esc(p.filename) + '</span>').join('') + '</span>'
                    : fileName) +
                (this.selectMode ? '' : 
                '<div class="recording-actions">' +
                '<button class="action-btn" onclick="event.stopPropagation(); BYD.events.createIncidentPack(\'' + this._jsStr(recordingKey) + '\')" title="' + this._esc(this._evLabel('events.pack_create_title', 'Create AI evidence pack')) + '"><svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 3v18M3 12h18"/><path d="M5 5l14 14"/></svg></button>' +
                '<button class="action-btn" onclick="event.stopPropagation(); BYD.events.downloadVideo(\'' + this._jsStr(recordingKey) + '\')" title="' + this._esc(BYD.i18n.t('common.download')) + '"><svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg></button>' +
                '<button class="action-btn delete" onclick="event.stopPropagation(); BYD.events.deleteRecording(\'' + this._jsStr(recordingKey) + '\')" title="' + this._esc(BYD.i18n.t(isEvent ? 'events.delete_event_confirm' : 'common.delete')) + '"><svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polyline points="3 6 5 6 21 6"/><path d="M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6m3 0V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2"/></svg></button>' +
                '</div>') +
                '</div>' +
                '</div>' +
                '</div>';
        }).join(''));
        
        // Load thumbnails async after render
        this.loadThumbnailsAsync();
        // SafeKeep backup badges (no-op when SafeKeep is off).
        if (window.SafeKeepBadges) window.SafeKeepBadges.decorate();
        if (window.DashcamExport) window.DashcamExport.decorate();
    },
    
    // A rendered list owns its thumbnail requests, retry timers and blob URLs.
    // Replacing it must not leave work running against detached cards.
    _replaceRecordingList(list, html) {
        const batch = this._thumbnailBatch;
        this._pauseThumbnails();
        this._thumbnailBatch = null;
        if (batch) {
            batch.urls.forEach(url => URL.revokeObjectURL(url));
            batch.urls.clear();
        }
        list.innerHTML = html;
    },

    _thumbnailIsCurrent(batch, container) {
        return this._thumbnailBatch === batch && batch.list.contains(container);
    },

    // Keep already displayed blob URLs alive. Only unfinished cards resume after playback.
    _pauseThumbnails() {
        const batch = this._thumbnailBatch;
        if (!batch || !batch.run) return;
        batch.run = null;
        if (batch.observer) batch.observer.disconnect();
        batch.observer = null;
        if (batch.controller) batch.controller.abort();
        batch.timers.forEach(timer => clearTimeout(timer));
        batch.timers.clear();
    },

    loadThumbnailsAsync() {
        const list = document.getElementById('recordingsList');
        if (!list || this._activeRecording) return;
        let batch = this._thumbnailBatch;
        if (!batch) {
            batch = this._thumbnailBatch = {
                list, timers: new Set(), urls: new Set(), pending: new Map()
            };
            list.querySelectorAll('.recording-thumbnail[data-thumb]').forEach(card => {
                if (card.dataset.thumb) batch.pending.set(card, 0);
            });
        }
        if (batch.run) return;
        batch.run = {};
        batch.controller = typeof AbortController === 'function' ? new AbortController() : null;
        const run = batch.run;
        const load = card => this.loadSingleThumbnail(batch, card, card.dataset.thumb, batch.pending.get(card) || 0);
        if (batch.pending.size <= this._THUMBS_AT_ONCE || typeof IntersectionObserver !== 'function') {
            batch.pending.forEach((attempt, card) => load(card));
            return;
        }
        batch.observer = new IntersectionObserver((entries, observer) => entries.forEach(entry => {
            if (!entry.isIntersecting) return;
            observer.unobserve(entry.target);
            if (batch.run === run && batch.pending.has(entry.target)) load(entry.target);
        }), { rootMargin: '400px 0px' });
        batch.pending.forEach((attempt, card) => batch.observer.observe(card));
    },

    _thumbnailUnavailable(container) {
        const placeholder = container.querySelector('.thumb-placeholder');
        if (placeholder) {
            placeholder.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5"><path d="m22 8-6 4 6 4V8Z"/><rect width="14" height="12" x="2" y="6" rx="2"/></svg><span>' + BYD.i18n.t('events.no_preview') + '</span>';
        }
    },

    // Keep the existing retry schedule for cards that still belong to the list.
    async loadSingleThumbnail(batch, container, url, retryCount) {
        const run = batch.run;
        const current = () => run && batch.run === run && this._thumbnailIsCurrent(batch, container);
        if (!current()) return;
        if (retryCount > 8) {
            batch.pending.delete(container);
            this._thumbnailUnavailable(container);
            return;
        }
        let imgUrl = null;
        try {
            const res = await fetch(url, batch.controller ? { signal: batch.controller.signal } : undefined);
            if (!current()) return;
            if (res.status === 202) {
                batch.pending.set(container, retryCount + 1);
                const delay = Math.min(1000 * Math.pow(1.5, retryCount), 5000);
                const timer = setTimeout(() => {
                    batch.timers.delete(timer);
                    if (current()) this.loadSingleThumbnail(batch, container, url, retryCount + 1);
                }, delay);
                batch.timers.add(timer);
                return;
            }
            const blob = res.status === 200 ? await res.blob() : null;
            if (!current()) return;
            batch.pending.delete(container);
            if (!blob || !blob.size) return;
            const placeholder = container.querySelector('.thumb-placeholder');
            if (!placeholder) return;
            const img = document.createElement('img');
            imgUrl = URL.createObjectURL(blob);
            // Keep the URL while the image is displayed (e.g. browser save image),
            // but release it when the list is replaced or image decoding fails.
            batch.urls.add(imgUrl);
            img.alt = BYD.i18n.t('events.thumbnail_alt');
            img.onload = () => {
                if (this._thumbnailIsCurrent(batch, container)) placeholder.remove();
            };
            img.onerror = () => {
                if (batch.urls.delete(imgUrl)) URL.revokeObjectURL(imgUrl);
                if (this._thumbnailIsCurrent(batch, container)) {
                    img.remove();
                    this._thumbnailUnavailable(container);
                }
            };
            container.insertBefore(img, container.firstChild);
            img.src = imgUrl;
        } catch (e) {
            if (imgUrl && batch.urls.delete(imgUrl)) URL.revokeObjectURL(imgUrl);
            if (current()) {
                batch.pending.delete(container);
                this._thumbnailUnavailable(container);
            }
        }
    },

    _cancelWatchedTimer() {
        if (this._watchTimer !== null) clearTimeout(this._watchTimer);
        this._watchTimer = null;
    },

    _bindWatchedTracking(player) {
        if (this._watchListenersReady) return;
        this._watchListenersReady = true;
        const recording = key => (this._activeRecording && this.recordingKey(this._activeRecording) === key)
            ? this._activeRecording : this.findRecording(key);
        const shortDuration = () => Number.isFinite(player.duration) && player.duration > 0
            && player.duration * 1000 <= this._WATCHED_AFTER_MS;
        const edgeTolerance = () => Math.min(0.1, player.duration * 0.1);
        const resetPlayback = () => {
            this._cancelWatchedTimer();
            this._watchShortPlayback = false;
        };
        const schedule = () => {
            const key = this._watchActiveKey;
            if (!key || this._watchTimer !== null || document.hidden
                    || player.paused || player.seeking || player.ended) return;
            const rec = recording(key);
            if (!rec || rec.watched || !rec.id) return;
            if (shortDuration() && player.currentTime <= edgeTolerance()) {
                this._watchShortPlayback = true;
            }
            // Start the threshold only when playback genuinely begins;
            // opening the modal, buffering, or seeking alone does not count.
            this._watchTimer = setTimeout(() => {
                this._watchTimer = null;
                if (this._watchActiveKey !== key || document.hidden
                        || player.paused || player.seeking || player.readyState < 2) return;
                this._persistWatched(rec, key);
            }, this._WATCHED_AFTER_MS);
        };
        player.addEventListener('playing', schedule);
        // Seeking may end without firing `playing` again when playback was
        // uninterrupted. Start a fresh threshold after the seek finishes.
        player.addEventListener('seeked', schedule);
        document.addEventListener('visibilitychange', () => {
            if (document.hidden) resetPlayback();
            else if (!player.paused && !player.seeking) schedule();
        });
        ['pause', 'waiting'].forEach(type => {
            player.addEventListener(type, () => this._cancelWatchedTimer());
        });
        ['seeking', 'emptied'].forEach(type => player.addEventListener(type, resetPlayback));
        player.addEventListener('ended', () => {
            const started = this._watchShortPlayback;
            resetPlayback();
            const key = this._watchActiveKey;
            if (!key || !started || document.hidden || !player.ended
                    || player.seeking || !shortDuration()) return;
            // A seek to the end is not playback. Require a played range covering
            // the clip, allowing only small media timestamp rounding at the edges.
            const played = player.played;
            const tolerance = edgeTolerance();
            if (played.length !== 1 || played.start(0) > tolerance
                    || played.end(0) < player.duration - tolerance) return;
            const rec = recording(key);
            if (rec && rec.id && !rec.watched) this._persistWatched(rec, key);
        });
    },

    _persistWatched(rec, key) {
        if (this._watchActiveKey !== key || rec.watched) return;
        // Do not issue repeated requests while this one is in flight.
        this._watchActiveKey = null;
        const write = this._writeWatched(rec, key);
        this._watchWrites.add(write);
        write.then(() => this._watchWrites.delete(write));
        return write;
    },

    async _writeWatched(rec, key) {
        const retryDelays = [1000, 2000, 4000];
        let lastError = null;
        for (let attempt = 0; attempt <= retryDelays.length; attempt++) {
            try {
                const response = await fetch('/api/recordings/id/' + encodeURIComponent(rec.id)
                        + '/watched', {
                    method: 'POST',
                    credentials: 'same-origin',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ sizeBytes: rec.size, mp4Mtime: rec.mp4Mtime })
                });
                if (!response.ok) {
                    const retryable = response.status === 404 || response.status === 408
                        || response.status === 429 || response.status >= 500;
                    if (!retryable || attempt === retryDelays.length) {
                        lastError = new Error('HTTP ' + response.status);
                        break;
                    }
                } else {
                    const result = await response.json();
                    if (result && result.success) {
                        rec.watched = true;
                        this._watchRevision++;
                        // The list may have been reloaded while the POST was in flight.
                        const current = this.findRecording(key);
                        if (this._activeRecording && this._activeRecording.id === rec.id
                                && this._activeRecording.size === rec.size
                                && this._activeRecording.mp4Mtime === rec.mp4Mtime) {
                            this._activeRecording.watched = true;
                        }
                        if (current && current.id === rec.id && current.size === rec.size
                                && current.mp4Mtime === rec.mp4Mtime) current.watched = true;
                        if (current && current.id === rec.id && current.size === rec.size
                                && current.mp4Mtime === rec.mp4Mtime) {
                            document.querySelectorAll('.recording-card[data-recording-key]').forEach(card => {
                                if (card.dataset.recordingKey === key) card.classList.add('watched');
                            });
                        }
                        return true;
                    }
                    lastError = new Error('Watched status not saved');
                    if (attempt === retryDelays.length) break;
                }
            } catch (error) {
                lastError = error;
                if (attempt === retryDelays.length) break;
            }
            await new Promise(resolve => setTimeout(resolve, retryDelays[attempt]));
        }
        // Keep the card unwatched on failure; a later playback can retry.
        console.warn('[events] Unable to persist watched state:', lastError);
        return false;
    },

    async markAllWatched(skipConfirmation) {
        const button = document.getElementById('eventsMarkAllWatched');
        if (!button || this._markAllWatchedBusy) return;
        this._markAllWatchedBusy = true;
        if (!skipConfirmation) {
            // It covers every recording and can't be undone, so ask first.
            const ok = await BYD.utils.confirmDialog({
                title: BYD.i18n.t('events.mark_all_watched_confirm_title'),
                body: BYD.i18n.t('events.mark_all_watched_confirm_body'),
                confirmLabel: BYD.i18n.t('events.mark_all_watched'),
                cancelLabel: BYD.i18n.t('common.cancel')
            });
            if (!ok) {
                this._markAllWatchedBusy = false;
                return;
            }
        }
        button.disabled = true;
        button.setAttribute('aria-busy', 'true');
        button.textContent = BYD.i18n.t('events.marking_all_watched');

        let marked = 0;
        let failed = 0;
        try {
            if (this._watchWrites.size) await Promise.all(Array.from(this._watchWrites));

            // No filter or group parameters: cover every indexed clip, not just the current view.
            const pageSize = 200;
            const firstResponse = await fetch('/api/recordings?page=1&pageSize=' + pageSize, {
                cache: 'no-store'
            });
            const firstData = await firstResponse.json();
            if (!firstResponse.ok || !firstData || firstData.success !== true
                    || firstData.indexUnavailable || firstData.warming || firstData.reconciling) {
                throw new Error('Unable to load the complete recordings index');
            }

            const totalCount = Number(firstData.totalCount) || 0;
            const totalPages = Math.max(1, Number(firstData.totalPages) || 1);
            const rows = Array.isArray(firstData.recordings) ? firstData.recordings.slice() : [];
            for (let page = 2; page <= totalPages; page++) {
                const response = await fetch('/api/recordings?page=' + page + '&pageSize=' + pageSize, {
                    cache: 'no-store'
                });
                const data = await response.json();
                if (!response.ok || !data || data.success !== true
                        || data.indexUnavailable || data.warming || data.reconciling
                        || Number(data.totalCount) !== totalCount
                        || Number(data.totalPages) !== totalPages) {
                    throw new Error('Recordings changed while loading');
                }
                if (Array.isArray(data.recordings)) rows.push.apply(rows, data.recordings);
            }

            const byId = new Map();
            rows.forEach(rec => {
                if (rec && rec.id) byId.set(rec.id, rec);
            });
            if (byId.size !== totalCount) throw new Error('Could not read every recording');

            const unwatched = Array.from(byId.values()).filter(rec => !rec.watched);
            if (!unwatched.length) {
                BYD.core.toast(BYD.i18n.t('events.mark_all_watched_none'), 'info');
                return;
            }

            const writable = [];
            unwatched.forEach(rec => {
                if (/^[0-9a-f]{32}$/i.test(String(rec.id))
                        && Number.isFinite(rec.size) && rec.size >= 0
                        && Number.isFinite(rec.mp4Mtime) && rec.mp4Mtime >= 0) {
                    writable.push(rec);
                } else {
                    failed++;
                }
            });

            let completed = failed;
            button.textContent = BYD.i18n.t('events.mark_all_watched_progress', {
                done: completed, total: unwatched.length
            });
            for (let offset = 0; offset < writable.length; offset += 4) {
                const batch = writable.slice(offset, offset + 4);
                const writes = batch.map(rec => {
                    const write = this._writeWatched(rec, this.recordingKey(rec));
                    this._watchWrites.add(write);
                    write.then(() => this._watchWrites.delete(write));
                    return write;
                });
                const results = await Promise.all(writes);
                results.forEach(saved => {
                    if (saved) marked++;
                    else failed++;
                });
                completed += batch.length;
                button.textContent = BYD.i18n.t('events.mark_all_watched_progress', {
                    done: completed, total: unwatched.length
                });
            }

            if (marked) await this.loadRecordings(true);
            if (failed) {
                BYD.core.toast(BYD.i18n.t('events.mark_all_watched_partial', {
                    done: marked, total: unwatched.length
                }), 'warning');
            } else {
                BYD.core.toast(this._plural('events.mark_all_watched_done', marked), 'success');
            }
        } catch (error) {
            console.error('[events] Unable to mark all recordings watched:', error);
            BYD.core.toast(BYD.i18n.t('events.mark_all_watched_failed'), 'error');
        } finally {
            this._markAllWatchedBusy = false;
            button.disabled = false;
            button.removeAttribute('aria-busy');
            button.textContent = BYD.i18n.t('events.mark_all_watched');
        }
    },

    playVideo(recordingKey) {
        const rec = this.findRecording(recordingKey);
        if (!rec) return;
        this.openRecording(rec);
    },

    /** Open a daemon-provided recording from another page using this exact player. */
    playExternalRecording(recording) {
        if (!recording || typeof recording.filename !== 'string' ||
                !/^[A-Za-z0-9][A-Za-z0-9_.-]{0,250}\.mp4$/i.test(recording.filename)) return false;
        const id = String(recording.id || '');
        if (id && !/^[a-f0-9]{32}$/i.test(id)) return false;
        const videoUrl = id ? '/video/id/' + id : '/video/' + recording.filename;
        const eventUrl = id ? '/api/events/id/' + id : '/api/events/' + recording.filename;
        if (recording.videoUrl && recording.videoUrl !== videoUrl) return false;
        if (recording.eventUrl && recording.eventUrl !== eventUrl) return false;

        this.initPlayer();
        if (!this._playerLifecycleWired) return false;
        if (this._externalRecordingKey) {
            const previousKey = this._externalRecordingKey;
            this.recordings = this.recordings.filter(r => this.recordingKey(r) !== previousKey);
        }
        const rec = Object.assign({}, recording, {
            videoUrl: videoUrl,
            eventUrl: eventUrl,
            dateFormatted: recording.dateFormatted || '',
            timeFormatted: recording.timeFormatted || '',
            sizeFormatted: recording.sizeFormatted || '',
            watched: recording.watched !== false
        });
        const key = this.recordingKey(rec);
        this.recordings.push(rec);
        this._externalRecordingKey = key;
        this.openRecording(rec);
        return true;
    },

    // Downloads keep the original bytes. Only indexed clips have a separate playback view.
    _playbackUrl(file) {
        return file.id && file.videoUrl === '/video/id/' + file.id
            ? file.videoUrl + '?playback=1' : file.videoUrl;
    },

    openRecording(rec) {
        this._clipAudioStart = null;
        this._cancelPlaylistRequest();
        this._pauseThumbnails();
        document.getElementById('videoTitle').textContent = rec.filename;
        document.getElementById('videoDate').innerHTML = '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="4" width="18" height="18" rx="2" ry="2"/><line x1="16" y1="2" x2="16" y2="6"/><line x1="8" y1="2" x2="8" y2="6"/><line x1="3" y1="10" x2="21" y2="10"/></svg> ' + this._recDate(rec);
        document.getElementById('videoTime').innerHTML = '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="10"/><polyline points="12 6 12 12 16 14"/></svg> ' + this._recTime(rec);
        
        const file = this._sourceFile(rec);
        this._setDownload(file);
        
        const player = document.getElementById('videoPlayer');
        this._cancelWatchedTimer();
        this._watchShortPlayback = false;
        this._watchActiveKey = rec.watched ? null : this.recordingKey(rec);
        this._bindWatchedTracking(player);
        this._watchSource(player, file);
        player.setAttribute('playsinline', '');
        player.setAttribute('webkit-playsinline', '');
        player.src = this._playbackUrl(file);
        this._paintSource(rec);
        document.getElementById('videoModal').classList.add('active');
        player.load();
        this._activeRecordingKey = this.recordingKey(rec);
        this._activeRecording = rec;
        this._recordingNavSerial++;
        this._recordingNavBoundary = { '-1': false, '1': false };
        this._refreshRecordingNav();

        // Bind the external transport (play/pause, mute, time, scrubber)
        // BEFORE the first frame so the controls reflect state from the
        // moment the modal appears. bindTransport itself is idempotent.
        this.bindTransport(player);

        // Show the quadrant pill on open, then arm the auto-hide so the
        // user gets a glance of where the camera selector lives before
        // the surface clears for unobstructed viewing.
        this.showQuadrantBar();

        // Hide the body-level theme FAB (theme.js mounts it at
        // z-index 9000 — higher than our modal). Skipped inside the
        // Android WebView (theme.js doesn't mount it there) but on
        // PWA / external mobile browsers the FAB would otherwise float
        // over the fullscreen player. The class on <html> drives a
        // CSS rule installed below; closeVideo() removes it.
        document.documentElement.classList.add('video-modal-open');

        // The scrubber stays visible even when no sidecar exists.
        const loading = this.loadTimeline(file, player);
        this._startAfterTimeline(player, loading, () => this._startClipPlayback(player));
    },

    _watchSource(player, file) {
        if (this._clipStream) this._clipStream.destroy();
        const card = document.getElementById(this._thumbDomId(this.recordingKey(file)));
        const thumb = card && card.querySelector('img');
        this._clipStream = BYD.clipPlayback.watch(player, file, thumb && thumb.src);
    },

    /** The video of rec on screen: its dashcam front video when the user switched to it. */
    _sourceFile(rec) {
        const front = this._srcFront && this._eventPartners(rec)[0];
        return front || rec;
    },

    _setDownload(file) {
        document.getElementById('videoSize').innerHTML = '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg> ' + this._sizeText(file.size, file.sizeFormatted);
        const downloadBtn = document.getElementById('downloadBtn');
        downloadBtn.href = file.videoUrl;
        downloadBtn.download = file.filename;
    },

    _paintSource(rec) {
        const partner = this._eventPartners(rec)[0];
        const btn = document.getElementById('videoSourceBtn');
        const wrap = document.getElementById('videoPlayerWrap');
        if (wrap) wrap.classList.toggle('vp-front', !!(partner && this._srcFront));
        const deleteOne = document.getElementById('videoDeleteOneBtn');
        if (deleteOne) deleteOne.hidden = !(partner && this.listAdvanced);
        if (!btn) return;
        btn.hidden = !partner;
        document.getElementById('videoSourceLabel').textContent =
            BYD.i18n.t(partner && this._srcFront ? 'tlview.sourceOem' : 'tlview.sourceMosaic');
    },

    /** Events: switch between the 360° video and its dashcam front video at the same moment (front = 360° − offset). */
    toggleSource() {
        const rec = this._activeRecording;
        const partner = rec && this._eventPartners(rec)[0];
        if (!partner) return;
        const player = document.getElementById('videoPlayer');
        const offset = (partner.offsetMs || 0) / 1000;
        const now = player.currentTime || 0;
        const playing = !player.paused || !!this._clipAudioStart;
        this._clipAudioStart = null;
        this._srcFront = !this._srcFront;
        const at = this._srcFront ? Math.max(0, now - offset) : now + offset;
        const file = this._sourceFile(rec);
        this._setDownload(file);
        this._paintSource(rec);
        this._watchSource(player, file);
        const stream = this._clipStream;
        player.addEventListener('loadedmetadata', () => {
            if (this._clipStream === stream) player.currentTime = Math.min(at, player.duration || at);
        }, { once: true });
        player.src = this._playbackUrl(file);
        player.load();
        const loading = this.loadTimeline(file, player);
        if (playing) this._startAfterTimeline(player, loading, () => stream.play());
        // Before the dashcam front video starts, it plays from 0:00 and says when it starts.
        const hint = document.getElementById('videoSourceHint');
        clearTimeout(this._sourceHintTimer);
        if (hint) hint.hidden = true;
        if (hint && this._srcFront && now < offset) {
            hint.textContent = BYD.i18n.t('events.front_starts_later', { seconds: Math.round(offset - now) });
            hint.hidden = false;
            this._sourceHintTimer = setTimeout(() => { hint.hidden = true; }, 2000);
        }
        this.showQuadrantBar();
    },
    
    /** Advanced options: delete only the video on screen; the other one stays and shows on its own. */
    async deleteVideoOnScreen() {
        const rec = this._activeRecording;
        if (!rec || !this._eventPartners(rec).length) return;
        const file = this._sourceFile(rec);
        const front = file !== rec;
        // Only this front video is deleted; if it runs into the next event, that event loses its first seconds.
        const overlap = front && !!file.overlapsNext;
        const t = (key) => BYD.i18n.t(key);
        const ok = await BYD.utils.confirmDialog({
            title: t(front ? 'events.delete_front_only_title' : 'events.delete_360_only_title'),
            body: t(front ? (overlap ? 'events.delete_front_only_body_overlap' : 'events.delete_front_only_body') : 'events.delete_360_only_body'),
            confirmLabel: t('events.delete_video_confirm'),
            cancelLabel: t('common.cancel'),
            danger: true
        });
        if (!ok) return;
        this.closeVideo();
        try {
            const res = await fetch(file.deleteUrl || ('/api/recordings/' + encodeURIComponent(file.filename)), { method: 'DELETE' });
            const data = await res.json();
            BYD.core.toast(t(!data.success ? 'events.alert_delete_failed_generic' : front ? 'events.toast_front_deleted' : 'events.toast_deleted'), data.success ? 'success' : 'error');
        } catch (e) {
            BYD.core.toast(t('events.alert_delete_failed_generic'), 'error');
        }
        this._invalidatePlaceMemo();
        await this.loadDatesWithRecordings();
        await this.loadStorageStats();
        await this.loadRecordings();
    },

    _startClipPlayback(player) {
        const start = this._clipAudioStart = {};
        const current = () => this._clipAudioStart === start;
        const finish = () => { if (current()) this._clipAudioStart = null; };
        const play = (muted) => {
            if (!current()) return;
            player.muted = muted;
            // Set the desired mute state BEFORE play; do not unmute a muted autoplay.
            Promise.resolve(player.play()).then(finish, (error) => {
                if (!current()) return;
                if (error && error.name === 'NotAllowedError' && !player.muted) {
                    // A browser may block audible autoplay (e.g. playlist advance).
                    // This fallback is not a change to the saved listening preference.
                    player.muted = true;
                    Promise.resolve(player.play()).then(finish, finish);
                } else {
                    finish();
                }
            });
        };
        let stored = null;
        try {
            const level = Number(localStorage.getItem('byd.events.volume'));
            if (isFinite(level) && level >= 1 && level <= 100) player.volume = level / 100;
            stored = localStorage.getItem('byd.events.unmuted');
        } catch (_) { /* storage may be unavailable */ }
        if (stored !== null) {
            // Stay in the original click's activation window where possible.
            play(stored !== '1');
            return;
        }
        player.muted = true;
        // Bound first-use audio lookup on a slow uplink. A late reply must never unmute playback.
        let timer;
        Promise.race([
            this.getAudioRecordingEnabled(),
            new Promise(resolve => { timer = setTimeout(() => resolve(false), 750); })
        ]).then(enabled => {
            clearTimeout(timer);
            play(!enabled);
        });
    },

    _takeClipAudioControl(player) {
        const start = this._clipAudioStart;
        this._clipAudioStart = null;
        // An explicit audio gesture during startup can start the clip now,
        // without being overridden by the pending lookup or play rejection.
        if (start && player.paused) Promise.resolve(player.play()).catch(function() {});
    },

    closeVideo() {
        this._clipAudioStart = null;
        this._srcFront = false;
        clearTimeout(this._sourceHintTimer);
        const sourceHint = document.getElementById('videoSourceHint');
        if (sourceHint) sourceHint.hidden = true;
        const sourceWrap = document.getElementById('videoPlayerWrap');
        if (sourceWrap) sourceWrap.classList.remove('vp-front');
        this._cancelPlaylistRequest();
        const playlistSettings = document.getElementById('videoPlaylistSettings');
        if (playlistSettings) playlistSettings.open = false;
        this._cancelWatchedTimer();
        this._watchShortPlayback = false;
        this._watchActiveKey = null;
        const player = document.getElementById('videoPlayer');
        player.pause();
        if (this._clipStream) this._clipStream.destroy();
        this._clipStream = null;
        if (this._lensDewarp) { try { this._lensDewarp.detach(); } catch (e) {} }
        const _lensWrap = document.getElementById('videoPlayerWrap');
        if (_lensWrap) _lensWrap.classList.remove('lens-dewarp');
        document.getElementById('videoModal').classList.remove('active');
        this._activeRecordingKey = null;
        this._activeRecording = null;
        this.loadThumbnailsAsync();
        this._recordingNavSerial++;
        this._recordingNavBoundary = { '-1': false, '1': false };
        this._refreshRecordingNav();
        // Restore the theme FAB (and any other body-level chrome the
        // .video-modal-open class hides).
        document.documentElement.classList.remove('video-modal-open');
        // Cancel any in-flight auto-hide timer + reset the bar state so
        // the next playVideo starts from a clean "visible" baseline.
        this.hideQuadrantBarNow();
        const bar = document.getElementById('quadrantBar');
        if (bar) bar.classList.remove('hidden');
        // SOTA: Clean up timeline
        this.destroyTimeline();
        if (this._externalRecordingKey) {
            const externalKey = this._externalRecordingKey;
            this.recordings = this.recordings.filter(r => this.recordingKey(r) !== externalKey);
            this._externalRecordingKey = null;
        }
    },
    
    downloadVideo(recordingKey) {
        const rec = this.findRecording(recordingKey);
        if (!rec) return;
        const save = (file) => {
            const a = document.createElement('a');
            a.href = file.videoUrl;
            a.download = file.filename;
            document.body.appendChild(a);
            a.click();
            document.body.removeChild(a);
        };
        const partners = this._eventPartners(rec);
        if (!partners.length || !window.DashcamExport) return save(rec);
        window.DashcamExport.chooseDownload(rec, partners, save);
    },

    async createIncidentPack(recordingKey) {
        const rec = this.findRecording(recordingKey);
        if (!rec || !rec.id || !/^[a-f0-9]{32}$/i.test(rec.id)) return;
        const tEv = (key, fallback, vars) => {
            const v = (BYD.i18n && BYD.i18n.t) ? BYD.i18n.t(key, vars) : null;
            return (v && v !== key) ? v : fallback;
        };
        const body = tEv('events.pack_confirm_body',
            'OverDrive sends only filtered event metadata to your configured AI provider. '
            + 'The video stays local and is added only to the downloaded evidence pack.');
        const confirmed = window.BYD && BYD.utils
                && BYD.utils.confirmDialog
            ? await BYD.utils.confirmDialog({
                title: tEv('events.pack_confirm_title', 'Create evidence pack?'),
                body: body,
                confirmLabel: tEv('events.pack_create', 'Create pack'),
                cancelLabel: tEv('common.cancel', 'Cancel')
            })
            : confirm(tEv('events.pack_confirm_fallback', 'Create an incident evidence pack? ' + body, {body: body}));
        if (!confirmed) return;
        try {
            const response = await fetch('/api/genai/incidents', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({
                    recordingId: rec.id,
                    language: BYD.i18n.getLang()
                })
            });
            const data = await response.json().catch(() => ({}));
            if (!response.ok || data.success === false) {
                throw new Error(data.error || tEv('events.pack_failed', 'Could not create evidence pack'));
            }
            const packId = String(data.id || data.packId || '');
            if (!/^[a-f0-9-]{36}$/i.test(packId)) {
                throw new Error(tEv('events.pack_invalid_id', 'OverDrive returned an invalid evidence pack ID'));
            }
            if (BYD.core && BYD.core.toast) {
                BYD.core.toast(tEv('events.pack_ready', 'Evidence pack ready'), 'success');
            }
            window.location.href = '/api/genai/incidents/'
                + encodeURIComponent(packId) + '/download';
        } catch (error) {
            if (BYD.core && BYD.core.toast) {
                // fetch() rejects with the browser's English TypeError ("Failed to fetch").
                BYD.core.toast(error instanceof TypeError
                    ? tEv('events.pack_failed', 'Could not create evidence pack') : error.message, 'error');
            }
        }
    },
    
    // Themed danger confirm, as on the other pages; native confirm only without core.js.
    _confirmDelete(title) {
        return window.BYD && BYD.utils && BYD.utils.confirmDialog
            ? BYD.utils.confirmDialog({ title: title, confirmLabel: BYD.i18n.t('common.delete'), danger: true })
            : Promise.resolve(confirm(title));
    },

    /** Events mode: the 360° video and its dashcam front videos go together, in one call (the 360° one first). */
    async _deleteEvents(recs) {
        const t = (key, vars) => BYD.i18n.t(key, vars);
        const one = recs.length === 1;
        const overlap = recs.some(r => r.overlapsNext || this._eventPartners(r).some(p => p.overlapsNext));
        const ok = await BYD.utils.confirmDialog({
            title: one ? t('events.delete_event_title') : this._plural('events.delete_events_title', recs.length),
            body: one ? t(overlap ? 'events.delete_event_body_overlap' : 'events.delete_event_body')
                : t(overlap ? 'events.delete_events_body' : 'events.delete_events_body_plain'),
            confirmLabel: t(one ? 'events.delete_event_confirm' : 'common.delete'),
            cancelLabel: t('common.cancel'),
            danger: true
        });
        if (!ok) return;
        const urls = [];
        recs.forEach(r => [r].concat(this._eventPartners(r)).forEach(f => urls.push(f.videoUrl)));
        try {
            const player = document.getElementById('videoPlayer');
            if (player && urls.indexOf(player.getAttribute('src')) >= 0) this.closeVideo();
        } catch (_) {}
        // The dashcam front videos on screen: one that joined after this list was drawn stays.
        const partnerIds = [];
        recs.forEach(r => this._eventPartners(r).forEach(p => { if (p.id) partnerIds.push(p.id); }));
        let data = null;
        try {
            const res = await fetch('/api/recordings/delete-events', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ ids: recs.map(r => r.id), partnerIds: partnerIds })
            });
            data = await res.json();
        } catch (e) {
            console.error('Event delete failed:', e);
        }
        if (!data || data.success !== true) {
            BYD.core.toast(t('events.event_delete_failed'), 'error');
            return;
        }
        const results = data.results || [];
        const partial = results.some(r => r.status === 'partial');
        if (one) {
            const status = results[0] && results[0].status;
            if (status === 'failed') BYD.core.toast(t('events.event_delete_failed'), 'error');
            else if (status === 'partial') BYD.core.toast(t('events.event_front_left'), 'warning', 5000);
            else BYD.core.toast(t('events.event_deleted'), 'success');
        } else {
            const deleted = (data.deleted || 0) + (data.gone || 0);
            if (data.failed > 0) BYD.core.toast(t('events.batch_deleted_with_failures', { deleted: deleted, failed: data.failed }), 'warning');
            else BYD.core.toast(this._plural('events.events_deleted', deleted), 'success');
            if (partial) BYD.core.toast(t('events.event_front_left'), 'warning', 5000);
        }
        // From the select bar, even with one event picked.
        if (this.selectMode) this.exitSelectMode();
        this._invalidatePlaceMemo();
        await this.loadDatesWithRecordings();
        await this.loadStorageStats();
        await this.loadRecordings();
    },

    async deleteRecording(recordingKey) {
        const rec = this.findRecording(recordingKey);
        if (!rec) return;
        if (this._eventPartners(rec).length && rec.id) return this._deleteEvents([rec]);
        if (!(await this._confirmDelete(BYD.i18n.t('events.confirm_delete_one', {filename: rec.filename})))) return;

        // If the modal player is currently showing this recording, pause it
        // and detach the source BEFORE the DELETE goes through. Otherwise
        // the in-flight Range request races with the file disappearing and
        // the user sees an "error: source not supported" toast.
        try {
            const player = document.getElementById('videoPlayer');
            if (player && player.getAttribute('src') === rec.videoUrl) {
                this.closeVideo();
            }
        } catch (_) {}

        try {
            const deleteUrl = rec.deleteUrl || ('/api/recordings/' + encodeURIComponent(rec.filename));
            const res = await fetch(deleteUrl, { method: 'DELETE' });
            const data = await res.json();

            if (data.success) {
                // Drop the place-chip fetch memo so the row re-derives
                // from the post-delete set; otherwise a now-empty bucket
                // would still show as a chip until the next filter flip.
                this._invalidatePlaceMemo();
                await this.loadDatesWithRecordings();
                await this.loadStorageStats();
                await this.loadRecordings();
                BYD.core.toast(BYD.i18n.t('events.toast_deleted'), 'success');
            } else {
                BYD.core.toast(BYD.i18n.t('events.alert_delete_failed', {error: data.error || BYD.i18n.t('errors.generic')}), 'error');
            }
        } catch (e) {
            console.error('Delete failed:', e);
            BYD.core.toast(BYD.i18n.t('events.alert_delete_failed_generic'), 'error');
        }
    },
    
    // ========================================================================
    // Multi-Select & Batch Delete
    // ========================================================================
    
    toggleSelectMode() {
        this.selectMode = !this.selectMode;
        this._selectAllRun = null;
        this.selectedFiles.clear();
        this._selRows.clear();
        this.updateSelectUI();
        this.renderRecordings();
    },
    
    exitSelectMode() {
        this.selectMode = false;
        this._selectAllRun = null;
        this.selectedFiles.clear();
        this._selRows.clear();
        this.updateSelectUI();
        this.renderRecordings();
    },
    
    toggleFileSelection(recordingKey, event) {
        if (event) event.stopPropagation();
        
        if (this.selectedFiles.has(recordingKey)) {
            this.selectedFiles.delete(recordingKey);
            this._selRows.delete(recordingKey);
        } else if (!this._selectFull()) {
            this.selectedFiles.add(recordingKey);
            const rec = this.findRecording(recordingKey);
            if (rec) this._selRows.set(recordingKey, rec);
        }
        this.updateSelectUI();
        this.updateCardSelection(recordingKey);
    },
    
    /** Events are deleted in one call of at most 100: the next pick is refused with a note. */
    _selectFull() {
        if (!this._isEventList() || this.selectedFiles.size < this._EVENT_SELECT_MAX) return false;
        BYD.core.toast(BYD.i18n.t('events.select_limit', { max: this._EVENT_SELECT_MAX }), 'info');
        return true;
    },

    selectAll() {
        for (const rec of this.recordings) {
            const key = this.recordingKey(rec);
            if (!this.selectedFiles.has(key) && this._selectFull()) break;
            this.selectedFiles.add(key);
            this._selRows.set(key, rec);
        }
        this.updateSelectUI();
        this.renderRecordings();
    },
    
    /**
     * Select every recording matching the current filters, not just this page: walk the list API at the
     * server page cap, then add all rows at once. Events mode keeps its 100-pick cap (one delete-events
     * call); the toast says so when more matched than could be picked.
     */
    async selectAllMatching() {
        if (this._selectAllRun) return;
        const run = this._selectAllRun = {};
        const btn = document.getElementById('selectAllMatchingBtn');
        if (btn) btn.disabled = true;
        try {
            const filters = this._recordingFilterParams();
            const capped = this._isEventList();
            const found = new Map();
            let page = 1, totalPages = 1, matched = 0;
            do {
                const params = filters.concat(['page=' + page, 'pageSize=200']);
                const res = await fetch('/api/recordings?' + params.join('&'), { cache: 'no-store' });
                const data = await res.json();
                // A warming or rebuilding index answers with an empty list, which isn't "nothing matches".
                if (!data || data.success !== true || data.warming || data.reconciling) throw new Error('list failed');
                totalPages = data.totalPages || 1;
                matched = data.totalCount || matched;
                (data.recordings || []).forEach(rec => found.set(this.recordingKey(rec), rec));
                page++;
            } while (page <= totalPages && !(capped && found.size >= this._EVENT_SELECT_MAX));
            // Deselect, Cancel or another filter while this ran: these rows are no longer wanted.
            if (this._selectAllRun !== run
                    || filters.join('&') !== this._recordingFilterParams().join('&')) return;
            found.forEach((rec, key) => {
                if (capped && !this.selectedFiles.has(key) && this.selectedFiles.size >= this._EVENT_SELECT_MAX) return;
                this.selectedFiles.add(key);
                this._selRows.set(key, rec);
            });
            if (capped && matched > this.selectedFiles.size) {
                BYD.core.toast(BYD.i18n.t('events.select_limit', { max: this._EVENT_SELECT_MAX }), 'info');
            }
            this.updateSelectUI();
            this.renderRecordings();
        } catch (e) {
            console.error('Select all matching failed:', e);
            if (this._selectAllRun === run) BYD.core.toast(BYD.i18n.t('events.select_all_matching_failed'), 'error');
        } finally {
            if (this._selectAllRun === run) this._selectAllRun = null;
            if (btn) btn.disabled = !!this._selectAllRun;
        }
    },

    deselectAll() {
        this._selectAllRun = null;
        this.selectedFiles.clear();
        this._selRows.clear();
        this.updateSelectUI();
        this.renderRecordings();
    },
    
    updateCardSelection(recordingKey) {
        const card = document.querySelector('[data-recording-key="' + this._esc(recordingKey) + '"]');
        if (card) {
            card.classList.toggle('selected', this.selectedFiles.has(recordingKey));
            const checkbox = card.querySelector('.select-checkbox');
            if (checkbox) checkbox.checked = this.selectedFiles.has(recordingKey);
        }
    },
    
    updateSelectUI() {
        const toolbar = document.getElementById('selectToolbar');
        const selectBtn = document.getElementById('selectModeBtn');
        const count = document.getElementById('selectedCount');
        const queueBtn = document.getElementById('selectSafeKeepBtn');
        if (queueBtn) queueBtn.disabled = !this.selectMode || !this.selectedFiles.size || !!this._safeKeepBusy;
        
        if (this.selectMode) {
            if (toolbar) toolbar.style.display = 'flex';
            if (selectBtn) selectBtn.classList.add('active');
            if (count) count.textContent = BYD.i18n.t('events.n_selected', {n: this.selectedFiles.size});
        } else {
            if (toolbar) toolbar.style.display = 'none';
            if (selectBtn) selectBtn.classList.remove('active');
        }
    },
    
    async batchSafeKeep() {
        if (this._safeKeepBusy || !this.selectMode || !this.selectedFiles.size || !window.SafeKeepBadges) return;
        const files = new Set();
        this.selectedFiles.forEach(key => {
            const rec = this.findRecording(key) || this._selRows.get(key);
            if (rec) [rec].concat(this._eventPartners(rec)).forEach(video => {
                if (video.filename) files.add(video.filename);
            });
        });
        if (!files.size) return;

        this._safeKeepBusy = true;
        this.updateSelectUI();
        try {
            const ok = await BYD.utils.confirmDialog({
                title: BYD.i18n.t('safekeep.queue_selected'),
                body: BYD.i18n.t('safekeep.queue_confirm', { n: files.size }),
                confirmLabel: BYD.i18n.t('safekeep.queue_selected'),
                cancelLabel: BYD.i18n.t('common.cancel')
            });
            if (ok) await window.SafeKeepBadges.queueFiles(Array.from(files));
        } finally {
            this._safeKeepBusy = false;
            this.updateSelectUI();
        }
    },

    async batchDelete() {
        const count = this.selectedFiles.size;
        if (count === 0 || this._deleteBusy) return;
        const picked = Array.from(this.selectedFiles).map(key => this.findRecording(key) || this._selRows.get(key)).filter(Boolean);
        if (picked.some(rec => this._eventPartners(rec).length) && picked.every(rec => rec.id)) {
            return this._deleteEvents(picked);
        }
        
        if (!(await this._confirmDelete(BYD.i18n.plural('events.confirm_delete_n', count)))) return;
        
        // Picks can span pages: _selRows holds the rows this page doesn't show.
        const selected = Array.from(this.selectedFiles)
            .map(key => this.findRecording(key) || this._selRows.get(key)).filter(Boolean);
        const button = document.getElementById('selectDeleteBtn');
        const label = document.getElementById('selectedCount');
        this._deleteBusy = true;
        if (button) button.disabled = true;
        let deleted = 0, failed = 0, error = '';
        try {
            // The server takes at most 100 per call. Cancel stops before the next call.
            for (let i = 0; i < selected.length && this.selectMode; i += 100) {
                const chunk = selected.slice(i, i + 100);
                const ids = chunk.map(rec => rec.id).filter(Boolean);
                const filenames = chunk.filter(rec => !rec.id).map(rec => rec.filename);
                const payload = { ids: ids, filenames: filenames };
                let data = null;
                try {
                    const res = await fetch('/api/recordings/batch-delete', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify(payload)
                    });
                    data = await res.json();
                } catch (e) {
                    console.error('Batch delete failed:', e);
                }
                if (!data || data.success !== true) {
                    // Refused (a cancelled passkey, for one): never ask again for every further 100.
                    error = (data && data.error) || BYD.i18n.t('errors.generic');
                    failed += selected.length - i;
                    break;
                }
                deleted += data.deleted || 0;
                failed += data.failed || 0;
                if (label && this.selectMode && i + 100 < selected.length) {
                    label.textContent = BYD.i18n.t('events.batch_deleted', { deleted: deleted });
                }
            }
        } finally {
            this._deleteBusy = false;
            if (button) button.disabled = false;
        }

        if (error && !deleted) {
            BYD.core.toast(BYD.i18n.t('events.batch_delete_failed', { error: error }), 'error');
        } else {
            BYD.core.toast(failed > 0
                ? BYD.i18n.t('events.batch_deleted_with_failures', { deleted: deleted, failed: failed })
                : BYD.i18n.t('events.batch_deleted', { deleted: deleted }), failed > 0 ? 'warning' : 'success');
            this.exitSelectMode();
        }
        // Same memo invalidation as single-delete: keeps the chip row in sync after a multi-clip purge.
        this._invalidatePlaceMemo();
        await this.loadDatesWithRecordings();
        await this.loadStorageStats();
        await this.loadRecordings();
    },
    
    // ========================================================================
    // Custom transport (scrubber + play/pause + time + mute).
    //
    // Why we own the chrome instead of using <video controls>:
    //   The quadrant zoom is a CSS transform: scale(2) on the <video> element.
    //   The browser's native control bar is painted INSIDE the video element,
    //   so the same transform drags it off-screen on every quadrant zoom —
    //   the user loses the timestamp and the seek bar the moment they zoom in.
    //   We render an external transport row that lives OUTSIDE the zooming
    //   surface so chrome stays put. Same vocabulary as VideoPlayerFragment +
    //   ZoomableVideoView (Matrix on TextureView, sibling FrameLayout chrome).
    // ========================================================================

    _timelineRaf: null,
    _timelineEvents: null,
    // True while the user is mid-drag on the scrubber. timeupdate suppresses
    // the playhead repaint during a drag so the user's finger position wins.
    _scrubbing: false,
    _scrubPointerId: null,
    // Bound transport handlers — captured per playVideo so closeVideo can
    // detach exactly the same function references. Keys: play_pause, mute,
    // timeupdate, durationchange, loadedmetadata, ended, scrubdown, scrubmove,
    // scrubup, surfaceclick.
    _transport: null,

    _createScrubPreview(file) {
        const image = document.getElementById('clipFrame');
        if (!image || !file || !/^[a-f0-9]{32}$/i.test(file.id)
                || !Number.isSafeInteger(file.size) || file.size <= 0
                || !Number.isSafeInteger(file.mp4Mtime) || file.mp4Mtime < 0) return null;
        const fp = file.size + '-' + file.mp4Mtime;
        let previewTimer, previewRequest, frameUrl;

        // Cancel work independently of the visible frame so a slow replacement never exposes the old video.
        function stop() {
            clearTimeout(previewTimer);
            if (previewRequest && previewRequest.controller) previewRequest.controller.abort();
            if (previewRequest && previewRequest.url) URL.revokeObjectURL(previewRequest.url);
            previewRequest = null;
        }

        function clear() {
            stop();
            image.hidden = true;
            image.removeAttribute('src');
            if (frameUrl) URL.revokeObjectURL(frameUrl);
            frameUrl = null;
        }

        function preview(seconds) {
            if (!Number.isFinite(seconds)) return;
            const at = Math.floor(seconds) * 1000;
            if (previewRequest && previewRequest.at === at) return;
            stop();
            const request = previewRequest = { at };
            previewTimer = setTimeout(async () => {
                try {
                    // The recorder applies its current lens setting. Vary the browser cache key with it.
                    const ls = BYD.LensDewarp ? await BYD.LensDewarp.fetchRectifyStrength() : null;
                    if (request !== previewRequest) return;
                    const url = '/api/timeline/frame?id=' + file.id + '&fp=' + fp + '&at=' + at + '&w=480'
                        + (Number.isFinite(ls) ? '&ls=' + ls : '');
                    const controller = request.controller = typeof AbortController === 'function' ? new AbortController() : null;
                    const response = await fetch(url, controller ? { signal: controller.signal } : undefined);
                    if (request !== previewRequest || response.status !== 200) return;
                    const blob = await response.blob();
                    if (request !== previewRequest || !blob.size) return;
                    const next = new Image();
                    next.onload = () => {
                        if (request !== previewRequest) return;
                        const previous = frameUrl;
                        image.src = frameUrl = request.url;
                        request.url = null;
                        image.hidden = false;
                        if (previous) URL.revokeObjectURL(previous);
                    };
                    next.onerror = () => { if (request === previewRequest) stop(); };
                    next.src = request.url = URL.createObjectURL(blob);
                } catch (_) { /* A busy recorder or a cancelled drag leaves the time readout available. */ }
            }, 160);
        }

        return { preview, stop, clear };
    },

    /**
     * Load event timeline markers + bind transport controls. Markers come
     * from the JSON sidecar — when none exists, the scrubber still shows
     * (so the user can still seek), just without colored event ranges.
     */
    async loadTimeline(recording, videoEl) {
        const scrubber = document.getElementById('timelineScrubber');
        const legend = document.getElementById('timelineLegend');
        const track = document.getElementById('timelineTrack');
        const playhead = document.getElementById('timelinePlayhead');
        const progress = document.getElementById('timelineProgress');

        // A newer clip owns the overlay once another load starts or the player closes.
        const seq = ++this._timelineSeq;
        this._markedPlayback = null;
        // Guard: old cached page without the new chrome — skip silently.
        if (!scrubber || !track || !playhead) return;
        const marked = this._markedPlayback = recording.type === 'sentry'
            && document.getElementById('eventsPlaylistSettings')
            ? { data: null, duration: 0, ranges: [], finished: false, skip: false, shown: false } : null;

        // Reset visual state but KEEP the scrubber visible — it's now the
        // primary seek surface, not just an event-marker overlay. Event-only
        // children get cleared; the .timeline-progress fill is preserved.
        Array.from(track.querySelectorAll('.timeline-marker')).forEach(n => n.remove());
        playhead.style.left = '0%';
        if (progress) progress.style.width = '0%';
        if (legend) legend.style.display = 'none';
        this._timelineEvents = null;
        // Reset composition layout for the new clip (overridden below once the
        // sidecar loads). Ensures a dashcam clip followed by a standard one
        // drops back to the 2x2 zoom regions.
        this._layout = 'standard';
        var _wrapReset = document.getElementById('videoPlayerWrap');
        if (_wrapReset) {
            _wrapReset.classList.remove('dashcam');
            _wrapReset.classList.remove('one-camera');
            _wrapReset.classList.remove('lens-dewarp');
        }
        if (this._lensDewarp) { try { this._lensDewarp.detach(); } catch (e) {} }

        try {
            const eventUrl = recording.eventUrl
                || ('/api/events/' + encodeURIComponent(recording.filename));
            const res = await fetch(eventUrl);
            const data = await res.json();
            if (seq !== this._timelineSeq) return;
            if (marked && res.ok) {
                marked.data = data;
                this._updateMarkedPlayback(videoEl);
            }
            // Composition layout drives the per-camera zoom regions: toggle the
            // `dashcam` class so the dashcam CSS zoom rects apply, and store it
            // for the double-tap hit-test (_quadrantAtFit).
            if (data && data.layout === 'dashcam') {
                this._layout = 'dashcam';
                var _wrap = document.getElementById('videoPlayerWrap');
                if (_wrap) _wrap.classList.add('dashcam');
            } else if (data && data.layout === 'camera') {
                // One camera saved alone: always shown whole, whatever quadrant is picked.
                this._layout = 'camera';
                var _wrapOne = document.getElementById('videoPlayerWrap');
                if (_wrapOne) _wrapOne.classList.add('one-camera');
            }
            // Raw CPU-engine clip: dewarp at playback with the live slider.
            if (data && data.lens && data.lens.raw === true && window.BYD && window.BYD.LensDewarp) {
                try {
                    const strength = await window.BYD.LensDewarp.fetchRectifyStrength();
                    const spec = window.BYD.LensDewarp.specFromSidecar(data, strength);
                    if (spec && seq === this._timelineSeq) {
                        const canvas = document.getElementById('videoDewarpCanvas');
                        var _wrapLens = document.getElementById('videoPlayerWrap');
                        if (canvas && _wrapLens) {
                            if (!this._lensDewarp) {
                                const dewarp = new window.BYD.LensDewarp(canvas);
                                // Can't draw any more: show the plain video. A lost context
                                // stays lost on its canvas, so the next clip gets a fresh one.
                                dewarp.onFail = (reason) => {
                                    _wrapLens.classList.remove('lens-dewarp');
                                    if (this._lensDewarp === dewarp) this._lensDewarp = null;
                                    if (reason === 'contextlost' && canvas.parentNode) {
                                        canvas.parentNode.replaceChild(canvas.cloneNode(false), canvas);
                                    }
                                };
                                this._lensDewarp = dewarp;
                            }
                            if (this._lensDewarp.attach(videoEl, spec)) {
                                _wrapLens.classList.add('lens-dewarp');
                            }
                        }
                    }
                } catch (e) { /* dewarp optional */ }
            }

            const deterrents = data && Array.isArray(data.deterrents) ? data.deterrents : [];
            // First segment only: the pre-roll actually saved before the trigger, and what was asked for.
            const preRollMs = data ? Number(data.preRecordMs) : NaN;
            const requestedPreRollMs = data ? Number(data.requestedPreRecordMs) : NaN;
            const hasTrigger = Number.isFinite(preRollMs) && preRollMs >= 0
                && Number.isFinite(requestedPreRollMs) && requestedPreRollMs > 0;
            if (data && ((data.events && data.events.length > 0) || deterrents.length > 0 || hasTrigger)) {
                this._timelineEvents = data;

                const renderMarkers = () => {
                    if (seq !== this._timelineSeq) return;
                    const duration = videoEl.duration;
                    if (!duration || duration <= 0) return;
                    const durationMs = data.durationMs > 0 ? data.durationMs : duration * 1000;
                    Array.from(track.querySelectorAll('.timeline-marker')).forEach(n => n.remove());
                    // The legend lists only the kinds this clip actually has, whatever today's settings.
                    const kinds = ['motion', 'person', 'car', 'bike', 'animal'];
                    const seen = {};
                    for (const ev of (data.events || [])) {
                        const type = String((ev && ev.type) || '').toLowerCase();
                        if (kinds.indexOf(type) === -1) continue;
                        seen[type] = true;
                        const marker = document.createElement('div');
                        marker.className = 'timeline-marker type-' + type;
                        const leftPct = (ev.start / durationMs) * 100;
                        const widthPct = Math.max(((ev.end - ev.start) / durationMs) * 100, 0.5);
                        marker.style.left = leftPct + '%';
                        marker.style.width = widthPct + '%';
                        track.appendChild(marker);
                    }
                    // Deterrent fire points (cloud = lights / horn sent, screen = shown on the panel).
                    const fired = { cloud: false, screen: false };
                    for (const d of deterrents) {
                        if (!d || (d.type !== 'cloud' && d.type !== 'screen')) continue;
                        if (!(d.tMs >= 0) || d.tMs > durationMs) continue;
                        const pin = document.createElement('div');
                        pin.className = 'timeline-marker deterrent-' + d.type;
                        pin.style.left = Math.min((d.tMs / durationMs) * 100, 100) + '%';
                        track.appendChild(pin);
                        fired[d.type] = true;
                    }
                    const cloudKey = document.getElementById('timelineLegendCloud');
                    const screenKey = document.getElementById('timelineLegendScreen');
                    if (cloudKey) cloudKey.style.display = fired.cloud ? '' : 'none';
                    if (screenKey) screenKey.style.display = fired.screen ? '' : 'none';
                    const showTrigger = hasTrigger && preRollMs <= durationMs;
                    if (showTrigger) {
                        const pin = document.createElement('div');
                        pin.className = 'timeline-marker trigger';
                        pin.style.left = (preRollMs / durationMs) * 100 + '%';
                        track.appendChild(pin);
                    }
                    const triggerKey = document.getElementById('timelineLegendTrigger');
                    if (triggerKey) {
                        triggerKey.style.display = showTrigger ? '' : 'none';
                        const label = triggerKey.querySelector('.legend-label');
                        if (showTrigger && label) {
                            const suffix = (BYD.units && BYD.units.secondSuffix) ? BYD.units.secondSuffix(true) : 's';
                            const sec = ms => Math.round(ms / 1000) + suffix;
                            // Within one GOP of the request counts as the full window.
                            const short = preRollMs + 2000 < requestedPreRollMs;
                            label.textContent = short
                                ? BYD.i18n.t('events.legend_trigger_short', {pre: sec(preRollMs), requested: sec(requestedPreRollMs)})
                                : BYD.i18n.t('events.legend_trigger', {pre: sec(preRollMs)});
                            triggerKey.classList.toggle('short', short);
                        }
                    }
                    let anyKind = fired.cloud || fired.screen || showTrigger;
                    for (const type of kinds) {
                        const dot = legend ? legend.querySelector('.legend-' + type) : null;
                        if (dot && dot.parentNode) dot.parentNode.style.display = seen[type] ? '' : 'none';
                        if (seen[type]) anyKind = true;
                    }
                    if (legend) legend.style.display = anyKind ? 'flex' : 'none';
                };

                if (videoEl.readyState >= 1) {
                    renderMarkers();
                } else {
                    videoEl.addEventListener('loadedmetadata', renderMarkers, { once: true });
                }
            }
        } catch (e) {
            // Best-effort marker overlay; no events file is fine.
            console.debug('No timeline data for', recording && recording.filename, e);
        }
    },

    /**
     * Wire the external transport (play/pause, time, mute, scrubber).
     * Called from playVideo each time a clip opens; closeVideo's
     * destroyTimeline tears the listeners down. Idempotent: re-binding is
     * safe because we always remove the prior handler set first.
     */
    // iPhone Safari ignores media volume (the hardware buttons own it), so the slider stays hidden there.
    _volumeAdjustable() {
        if (typeof this._volumeAdjustableCache === 'boolean') return this._volumeAdjustableCache;
        let ok = false;
        try {
            const probe = document.createElement('video');
            probe.volume = 0.5;
            ok = Math.abs(probe.volume - 0.5) < 0.01;
        } catch (e) {
            ok = false;
        }
        this._volumeAdjustableCache = ok;
        return ok;
    },

    bindTransport(videoEl) {
        this.unbindTransport();

        const self = this;
        const scrubber = document.getElementById('timelineScrubber');
        const playhead = document.getElementById('timelinePlayhead');
        const progress = document.getElementById('timelineProgress');
        const playPauseBtn = document.getElementById('videoPlayPauseBtn');
        const muteBtn = document.getElementById('videoMuteBtn');
        const fullscreenBtn = document.getElementById('videoFullscreenBtn');
        const videoOnlyBtn = document.getElementById('videoOnlyFullscreenBtn');
        const surface = document.getElementById('videoPlayer');
        if (!scrubber || !playhead || !playPauseBtn || !muteBtn) return;
        const volumeSlider = document.getElementById('videoVolumeSlider');
        const volumeAdjustable = !!volumeSlider && this._volumeAdjustable();
        if (volumeSlider) volumeSlider.hidden = !volumeAdjustable;
        const speedBtn = document.getElementById('videoSpeedBtn');
        const speedLabel = document.getElementById('videoSpeedLabel');
        const speedPanel = document.getElementById('videoSpeedPanel');
        const speedSlider = document.getElementById('videoSpeedSlider');
        const bufferedEl = document.getElementById('timelineBuffered');

        const setPct = (pct) => {
            const p = Math.max(0, Math.min(1, pct));
            playhead.style.left = (p * 100) + '%';
            if (progress) progress.style.width = (p * 100) + '%';
            try { scrubber.setAttribute('aria-valuenow', String(Math.round(p * 100))); } catch (e) {}
        };

        const formatTime = (sec) => {
            if (!isFinite(sec) || sec < 0) sec = 0;
            const m = Math.floor(sec / 60);
            const s = Math.floor(sec % 60);
            return m + ':' + (s < 10 ? '0' + s : s);
        };

        const refreshTime = () => {
            const cur = document.getElementById('videoCurTime');
            const dur = document.getElementById('videoDurTime');
            if (cur) cur.textContent = formatTime(videoEl.currentTime);
            if (dur && isFinite(videoEl.duration)) dur.textContent = formatTime(videoEl.duration);
        };

        const refreshPlayPauseIcon = () => {
            const icon = document.getElementById('videoPlayPauseIcon');
            if (!icon) return;
            // Rebuild children rather than swapping innerHTML on the SVG —
            // some Chrome 58 builds (BYD head unit) drop attribute mutations
            // on inline SVGs after innerHTML swap. Replace the SVG node
            // entirely for predictable repaint.
            const fresh = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
            fresh.setAttribute('id', 'videoPlayPauseIcon');
            fresh.setAttribute('viewBox', '0 0 24 24');
            fresh.setAttribute('fill', 'currentColor');
            if (videoEl.paused) {
                const tri = document.createElementNS('http://www.w3.org/2000/svg', 'polygon');
                tri.setAttribute('points', '6,4 20,12 6,20');
                fresh.appendChild(tri);
            } else {
                const r1 = document.createElementNS('http://www.w3.org/2000/svg', 'rect');
                r1.setAttribute('x', '6'); r1.setAttribute('y', '4');
                r1.setAttribute('width', '4'); r1.setAttribute('height', '16');
                r1.setAttribute('rx', '1');
                const r2 = document.createElementNS('http://www.w3.org/2000/svg', 'rect');
                r2.setAttribute('x', '14'); r2.setAttribute('y', '4');
                r2.setAttribute('width', '4'); r2.setAttribute('height', '16');
                r2.setAttribute('rx', '1');
                fresh.appendChild(r1); fresh.appendChild(r2);
            }
            icon.parentNode.replaceChild(fresh, icon);
        };

        const refreshMuteIcon = () => {
            const icon = document.getElementById('videoMuteIcon');
            if (!icon) return;
            const fresh = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
            fresh.setAttribute('id', 'videoMuteIcon');
            fresh.setAttribute('viewBox', '0 0 24 24');
            fresh.setAttribute('fill', 'none');
            fresh.setAttribute('stroke', 'currentColor');
            fresh.setAttribute('stroke-width', '2');
            fresh.setAttribute('stroke-linecap', 'round');
            fresh.setAttribute('stroke-linejoin', 'round');
            const speaker = document.createElementNS('http://www.w3.org/2000/svg', 'polygon');
            speaker.setAttribute('points', '11 5 6 9 2 9 2 15 6 15 11 19 11 5');
            fresh.appendChild(speaker);
            if (videoEl.muted || videoEl.volume === 0) {
                // X over the speaker.
                const x1 = document.createElementNS('http://www.w3.org/2000/svg', 'line');
                x1.setAttribute('x1', '23'); x1.setAttribute('y1', '9');
                x1.setAttribute('x2', '17'); x1.setAttribute('y2', '15');
                const x2 = document.createElementNS('http://www.w3.org/2000/svg', 'line');
                x2.setAttribute('x1', '17'); x2.setAttribute('y1', '9');
                x2.setAttribute('x2', '23'); x2.setAttribute('y2', '15');
                fresh.appendChild(x1); fresh.appendChild(x2);
            } else {
                // Sound waves.
                const w1 = document.createElementNS('http://www.w3.org/2000/svg', 'path');
                w1.setAttribute('d', 'M15.54 8.46a5 5 0 0 1 0 7.07');
                const w2 = document.createElementNS('http://www.w3.org/2000/svg', 'path');
                w2.setAttribute('d', 'M19.07 4.93a10 10 0 0 1 0 14.14');
                fresh.appendChild(w1); fresh.appendChild(w2);
            }
            icon.parentNode.replaceChild(fresh, icon);
        };

        const onPlayPause = (e) => {
            if (e) e.stopPropagation();
            self._clipAudioStart = null;
            if (videoEl.paused) {
                const p = videoEl.play();
                if (p && typeof p.catch === 'function') p.catch(function() {});
            } else {
                videoEl.pause();
            }
        };

        const onMute = (e) => {
            if (e) e.stopPropagation();
            videoEl.muted = !videoEl.muted;
            // Persist explicit user gesture so the next clip honors it.
            try {
                localStorage.setItem('byd.events.unmuted', videoEl.muted ? '0' : '1');
            } catch (_) {}
            self._takeClipAudioControl(videoEl);
            refreshMuteIcon();
        };

        // 0 mutes and keeps the last level, so unmuting returns to it.
        const syncVolumeSlider = () => {
            if (!volumeAdjustable) return;
            volumeSlider.value = String(videoEl.muted ? 0 : Math.round(videoEl.volume * 100));
        };
        const onVolumeInput = () => {
            const level = Math.max(0, Math.min(100, Math.round(Number(volumeSlider.value) || 0)));
            if (level > 0) {
                videoEl.volume = level / 100;
                videoEl.muted = false;
            } else {
                videoEl.muted = true;
            }
            try {
                if (level > 0) localStorage.setItem('byd.events.volume', String(level));
                localStorage.setItem('byd.events.unmuted', videoEl.muted ? '0' : '1');
            } catch (_) {}
            self._takeClipAudioControl(videoEl);
            refreshMuteIcon();
        };
        const onVolumeClick = (e) => { if (e) e.stopPropagation(); };
        // Keyboard steps follow the slider: a muted player reads as 0.
        const nudgeVolume = (delta) => {
            const current = videoEl.muted ? 0 : Math.round(videoEl.volume * 100);
            const level = Math.max(0, Math.min(100, current + delta));
            if (level > 0) {
                videoEl.volume = level / 100;
                videoEl.muted = false;
            } else {
                videoEl.muted = true;
            }
            try {
                if (level > 0) localStorage.setItem('byd.events.volume', String(level));
                localStorage.setItem('byd.events.unmuted', videoEl.muted ? '0' : '1');
            } catch (_) {}
            self._takeClipAudioControl(videoEl);
            refreshMuteIcon();
            syncVolumeSlider();
        };

        const onTimeUpdate = () => {
            if (self._scrubbing) return;
            if (videoEl.duration > 0) {
                setPct(videoEl.currentTime / videoEl.duration);
            }
            refreshTime();
        };

        const onDurationChange = () => refreshTime();

        /**
         * Match the wrapper's aspect-ratio to the actual mosaic dims.
         *
         * Why: recordings are a 2x2 mosaic — Seal is 2560×1920 (4:3),
         * Tang is 2560×1440 (16:9). With a fixed 16:9 wrapper, a 4:3
         * mosaic pillarboxes (black bars left+right). Zooming 2x into
         * a CORNER then surfaces half-of-pillarbox + half-of-quadrant
         * — the user reads the residual black band as broken zoom.
         *
         * The clean fix is to align the wrapper aspect to the source
         * (combined with object-fit:fill on the video). Each quadrant
         * is exactly 1/4 of the mosaic so it shares the same aspect;
         * once the wrapper matches the source, BOTH the all-view AND
         * every zoom-* corner view fill the frame edge-to-edge.
         *
         * Falls back gracefully if the browser doesn't honor
         * style.aspectRatio (very old WebViews) — the static 16/9 from
         * CSS still applies, which is the pre-fix behavior.
         */
        const onLoadedMetadata = () => {
            const wrap = document.getElementById('videoPlayerWrap');
            if (wrap && videoEl.videoWidth > 0 && videoEl.videoHeight > 0) {
                if ('aspectRatio' in wrap.style) {
                    wrap.style.aspectRatio = videoEl.videoWidth + ' / ' + videoEl.videoHeight;
                    // Lets events.html cap the frame width so it fits the screen height.
                    wrap.style.setProperty('--video-ar', (videoEl.videoWidth / videoEl.videoHeight).toFixed(4));
                } else {
                    wrap.style.paddingBottom =
                        ((videoEl.videoHeight / videoEl.videoWidth) * 100) + '%';
                }
            }
            refreshTime();
            refreshPlayPauseIcon();
            refreshMuteIcon();
        };
        const onPlay = () => { refreshPlayPauseIcon(); playhead.classList.add('smooth'); };
        const onPause = () => { refreshPlayPauseIcon(); playhead.classList.remove('smooth'); };
        const onEnded = () => refreshPlayPauseIcon();
        const onVolumeChange = () => { refreshMuteIcon(); syncVolumeSlider(); };

        // A drag previews JPEG keyframes. Repeated video seeks can saturate a slow uplink.
        let scrubLatestPct = 0;
        let resumeAfterScrub = false;
        let frames;
        const releaseScrub = () => {
            self._scrubbing = false;
            scrubber.classList.remove('dragging');
            if (self._scrubPointerId !== null) {
                try { scrubber.releasePointerCapture(self._scrubPointerId); } catch (_) {}
                self._scrubPointerId = null;
            }
        };
        const clearFrames = () => {
            if (frames) frames.clear();
            frames = null;
        };
        const cancelScrub = () => {
            releaseScrub();
            clearFrames();
        };
        const onSeeked = () => {
            // A second drag may already be in progress when the previous seek finishes.
            if (!self._scrubbing && !videoEl.seeking) clearFrames();
        };
        const pctFromEvent = (e) => {
            const rect = scrubber.getBoundingClientRect();
            if (rect.width <= 0) return 0;
            const point = e.touches ? e.touches[0] : e;
            return Math.max(0, Math.min(1, (point.clientX - rect.left) / rect.width));
        };

        const onScrubDown = (e) => {
            if (self._scrubbing || (e.button !== undefined && e.button !== 0)) return;
            if (!(videoEl.duration > 0) || !Number.isFinite(videoEl.duration)) return;
            const file = self._activeRecording && self._sourceFile(self._activeRecording);
            if (!frames) frames = self._createScrubPreview(file);
            self._scrubbing = true;
            self._scrubPointerId = e.pointerId !== undefined ? e.pointerId : null;
            scrubber.classList.add('dragging');
            playhead.classList.remove('smooth');
            try { if (e.pointerId !== undefined) scrubber.setPointerCapture(e.pointerId); } catch (_) {}
            resumeAfterScrub = !videoEl.paused;
            if (resumeAfterScrub) videoEl.pause();
            onScrubMove(e);
            e.preventDefault();
        };

        const onScrubMove = (e) => {
            if (!self._scrubbing || (self._scrubPointerId !== null && e.pointerId !== self._scrubPointerId)) return;
            scrubLatestPct = pctFromEvent(e);
            setPct(scrubLatestPct);
            if (videoEl.duration > 0) {
                const time = scrubLatestPct * videoEl.duration;
                document.getElementById('videoCurTime').textContent = formatTime(time);
                if (frames) frames.preview(time);
            }
        };

        const onScrubUp = (e) => {
            if (!self._scrubbing || (self._scrubPointerId !== null && e.pointerId !== self._scrubPointerId)) return;
            releaseScrub();
            if (videoEl.duration > 0 && !e.type.endsWith('cancel')) {
                if (frames) frames.stop();
                videoEl.currentTime = scrubLatestPct * videoEl.duration;
                if (!videoEl.seeking) clearFrames();
            } else {
                clearFrames();
            }
            onTimeUpdate();
            if (resumeAfterScrub) Promise.resolve(videoEl.play()).catch(function() {});
        };

        // Tap on the video surface = toggle play/pause (replaces what the
        // native controls used to do). Mirrors VideoPlayerFragment's
        // single-tap-confirmed → toggle path.
        const onSurfaceClick = (e) => {
            // Don't fight the dblclick→quadrant gesture: dblclick handler
            // already fires after this click, so the play/pause toggle is
            // reverted there. We just pass through.
            if (e.target !== videoEl) return;
            onPlayPause();
        };

        /* ------------------------------------------------------------------
         * Fullscreen — toggles the .video-container (NOT the <video>) so the
         * quadrant zoom + custom transport survive. Tries the standard
         * Fullscreen API first, then -webkit- (iOS Safari, older Chromium),
         * and finally falls back to a manual .is-fullscreen class for the
         * rare WebView with neither (the in-app head-unit WebView reliably
         * has the prefixed path; this is mostly a safety net).
         * ------------------------------------------------------------------ */
        const fsContainer = document.querySelector('.video-container');

        const isFsActive = () => {
            const fsEl = document.fullscreenElement || document.webkitFullscreenElement;
            return !!fsEl || (fsContainer && fsContainer.classList.contains('is-fullscreen'));
        };

        const refreshFullscreenIcon = () => {
            const icon = document.getElementById('videoFullscreenIcon');
            if (!icon) return;
            const fresh = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
            fresh.setAttribute('id', 'videoFullscreenIcon');
            fresh.setAttribute('viewBox', '0 0 24 24');
            fresh.setAttribute('fill', 'none');
            fresh.setAttribute('stroke', 'currentColor');
            fresh.setAttribute('stroke-width', '2');
            fresh.setAttribute('stroke-linecap', 'round');
            fresh.setAttribute('stroke-linejoin', 'round');
            const paths = isFsActive()
                // Exit-fullscreen: arrows pointing inward (collapse).
                ? ['M9 4v5H4', 'M15 4v5h5', 'M9 20v-5H4', 'M15 20v-5h5']
                // Enter-fullscreen: arrows pointing outward (expand).
                : ['M4 9V4h5', 'M20 9V4h-5', 'M4 15v5h5', 'M20 15v5h-5'];
            for (const d of paths) {
                const p = document.createElementNS('http://www.w3.org/2000/svg', 'path');
                p.setAttribute('d', d);
                fresh.appendChild(p);
            }
            icon.parentNode.replaceChild(fresh, icon);
        };

        const onFullscreen = (e) => {
            if (e) e.stopPropagation();
            if (!fsContainer) return;
            if (isFsActive()) {
                // Exit
                if (document.exitFullscreen) {
                    document.exitFullscreen().catch(() => {});
                } else if (document.webkitExitFullscreen) {
                    document.webkitExitFullscreen();
                } else {
                    fsContainer.classList.remove('is-fullscreen');
                    refreshFullscreenIcon();
                }
            } else {
                // Enter — request on the container so transport stays inside
                // the fullscreened subtree and remains visible.
                if (fsContainer.requestFullscreen) {
                    fsContainer.requestFullscreen().catch(() => {
                        fsContainer.classList.add('is-fullscreen');
                        refreshFullscreenIcon();
                    });
                } else if (fsContainer.webkitRequestFullscreen) {
                    try {
                        fsContainer.webkitRequestFullscreen();
                    } catch (_) {
                        fsContainer.classList.add('is-fullscreen');
                        refreshFullscreenIcon();
                    }
                } else {
                    fsContainer.classList.add('is-fullscreen');
                    refreshFullscreenIcon();
                }
            }
        };

        // The browser fires fullscreenchange when the user exits via Esc /
        // back gesture / system UI — keep the icon in sync without polling.
        // Also toggles a `show-handle` class so the pull-handle affordance
        // (CSS ::before pseudo) only renders while in fullscreen, where
        // the swipe-down-to-close gesture is the most natural exit.
        const onFullscreenChange = () => {
            refreshFullscreenIcon();
            if (fsContainer) {
                fsContainer.classList.toggle('show-handle', isFsActive());
                if (!isFsActive()) fsContainer.classList.remove('is-video-only');
            }
        };

        // Video-only fullscreen needs the real Fullscreen API: Esc or the browser's own exit
        // is the only way out once the transport is hidden, so the class fallback never offers it.
        const videoOnlySupported = !!(fsContainer
            && (fsContainer.requestFullscreen || fsContainer.webkitRequestFullscreen));
        if (videoOnlyBtn) videoOnlyBtn.hidden = !videoOnlySupported;
        const onVideoOnlyFullscreen = (e) => {
            if (e) e.stopPropagation();
            if (!fsContainer || !videoOnlySupported || isFsActive()) return;
            fsContainer.classList.add('is-video-only');
            const fail = () => fsContainer.classList.remove('is-video-only');
            if (fsContainer.requestFullscreen) {
                fsContainer.requestFullscreen().catch(fail);
            } else {
                try { fsContainer.webkitRequestFullscreen(); } catch (_) { fail(); }
            }
        };

        /* ------------------------------------------------------------------
         * Swipe-down-to-close — drag the header (or the pull-handle area
         * at the top edge) downward; release past 120 px or with strong
         * downward velocity to dismiss, otherwise spring back. Disabled
         * while the user is scrubbing so the scrubber's pointer capture
         * isn't fighting this gesture, and disabled on horizontal-leading
         * drags so a horizontal scrub doesn't accidentally close.
         *
         * Targets the header element (top strip) — the rest of the video
         * surface keeps its play/pause + double-tap-quadrant gestures.
         * In fullscreen the header is a transparent gradient strip across
         * the top of the video, so the gesture covers the natural "grab
         * the top of the sheet" affordance.
         * ------------------------------------------------------------------ */
        const headerEl = fsContainer ? fsContainer.querySelector('.video-header') : null;
        const modalEl = document.getElementById('videoModal');
        const SWIPE_DISMISS_PX = 120;       // drag-distance threshold
        const SWIPE_DISMISS_VEL = 0.6;      // px/ms threshold for fling
        let dragStartY = 0;
        let dragStartX = 0;
        let dragStartTime = 0;
        let dragLastY = 0;
        let dragLastTime = 0;
        let dragActive = false;
        let dragRejected = false;          // flipped true if user drags horizontally
        let dragPointerId = null;

        const setDragOffset = (dy) => {
            if (!fsContainer) return;
            const eased = dy < 0 ? -Math.sqrt(-dy * 4) : dy;     // resist upward drags
            fsContainer.style.transform = 'translateY(' + eased + 'px)';
            // Backdrop fade — proportional to drag, capped at 80% gone.
            if (modalEl) {
                const fade = Math.min(0.8, Math.max(0, dy) / 400);
                modalEl.style.background = 'rgba(0,0,0,' + (0.85 * (1 - fade)) + ')';
            }
        };

        const resetDrag = () => {
            if (!fsContainer) return;
            fsContainer.style.transform = '';
            if (modalEl) modalEl.style.background = '';
            if (modalEl) modalEl.classList.remove('dragging');
        };

        const dismiss = () => {
            // Fling animation: continue the translate to off-screen, then
            // close. The container's CSS transition does the curve.
            if (!fsContainer) return;
            fsContainer.style.transform = 'translateY(100vh)';
            if (modalEl) modalEl.style.background = 'rgba(0,0,0,0)';
            // After the transition fires, exit fullscreen + close the modal.
            setTimeout(() => {
                resetDrag();
                if (isFsActive()) {
                    if (document.exitFullscreen) document.exitFullscreen().catch(() => {});
                    else if (document.webkitExitFullscreen) document.webkitExitFullscreen();
                    else if (fsContainer) fsContainer.classList.remove('is-fullscreen');
                }
                self.closeVideo();
            }, 280);
        };

        const onDragStart = (e) => {
            if (self._scrubbing) return;
            // Only on primary button for mouse; touch / pen always pass.
            if (e.pointerType === 'mouse' && e.button !== 0) return;
            dragStartY = e.clientY;
            dragStartX = e.clientX;
            dragStartTime = e.timeStamp;
            dragLastY = e.clientY;
            dragLastTime = e.timeStamp;
            dragActive = true;
            dragRejected = false;
            dragPointerId = e.pointerId !== undefined ? e.pointerId : null;
        };

        const onDragMove = (e) => {
            if (!dragActive || dragRejected) return;
            const dy = e.clientY - dragStartY;
            const dx = Math.abs(e.clientX - dragStartX);
            // Within a 10 px slop circle: don't commit yet.
            if (Math.abs(dy) < 10 && dx < 10) return;
            // Horizontal-leading drag → not a dismiss gesture; release.
            if (dx > Math.abs(dy) * 1.4) {
                dragRejected = true;
                return;
            }
            // Capture so the gesture survives the cursor leaving the
            // header element (drag continues over the video).
            try { if (dragPointerId !== null && headerEl) headerEl.setPointerCapture(dragPointerId); } catch (_) {}
            if (modalEl) modalEl.classList.add('dragging');
            setDragOffset(dy);
            dragLastY = e.clientY;
            dragLastTime = e.timeStamp;
            // Prevent the header's text-selection / scrolling behaviors
            // while we own the gesture.
            e.preventDefault();
        };

        const onDragEnd = (e) => {
            if (!dragActive) return;
            const wasActive = !dragRejected;
            dragActive = false;
            try { if (dragPointerId !== null && headerEl) headerEl.releasePointerCapture(dragPointerId); } catch (_) {}
            dragPointerId = null;
            if (!wasActive) {
                resetDrag();
                return;
            }
            const dy = (e.clientY || dragLastY) - dragStartY;
            const dt = Math.max(1, (e.timeStamp || dragLastTime) - dragLastTime);
            const velY = (e.clientY ? (e.clientY - dragLastY) : 0) / dt; // px per ms (recent)
            if (dy > SWIPE_DISMISS_PX || velY > SWIPE_DISMISS_VEL) {
                dismiss();
            } else {
                resetDrag();
            }
        };

        if (headerEl) {
            if (typeof window.PointerEvent !== 'undefined') {
                headerEl.addEventListener('pointerdown', onDragStart);
                headerEl.addEventListener('pointermove', onDragMove);
                headerEl.addEventListener('pointerup', onDragEnd);
                headerEl.addEventListener('pointercancel', onDragEnd);
            } else {
                headerEl.addEventListener('mousedown', onDragStart);
                window.addEventListener('mousemove', onDragMove);
                window.addEventListener('mouseup', onDragEnd);
                headerEl.addEventListener('touchstart', (te) => {
                    const t = te.touches[0];
                    if (t) onDragStart({ pointerType: 'touch', button: 0, timeStamp: te.timeStamp, clientX: t.clientX, clientY: t.clientY });
                }, { passive: true });
                headerEl.addEventListener('touchmove', (te) => {
                    const t = te.touches[0];
                    if (t) onDragMove({ pointerType: 'touch', button: 0, timeStamp: te.timeStamp, clientX: t.clientX, clientY: t.clientY, preventDefault: () => te.preventDefault() });
                }, { passive: false });
                headerEl.addEventListener('touchend', (te) => {
                    const t = te.changedTouches[0];
                    if (t) onDragEnd({ pointerType: 'touch', button: 0, timeStamp: te.timeStamp, clientX: t.clientX, clientY: t.clientY });
                }, { passive: true });
            }
        }

        // Playback speed: each clip opens at 1.0×; the label always shows the element's actual rate.
        const formatRate = (rate) => {
            try {
                return rate.toLocaleString(document.documentElement.lang || undefined,
                    { minimumFractionDigits: 1, maximumFractionDigits: 1 }) + '×';
            } catch (_) {
                return rate.toFixed(1) + '×';
            }
        };
        const refreshSpeed = () => {
            const rate = Math.round((videoEl.playbackRate || 1) * 10) / 10;
            if (speedLabel) speedLabel.textContent = formatRate(rate);
            if (speedSlider) speedSlider.value = String(rate);
            if (speedPanel) {
                Array.prototype.forEach.call(speedPanel.querySelectorAll('[data-speed]'), (b) => {
                    const active = Math.abs(Number(b.getAttribute('data-speed')) - rate) < 0.05;
                    b.classList.toggle('active', active);
                    b.setAttribute('aria-pressed', String(active));
                });
            }
        };
        const setRate = (rate) => {
            if (!isFinite(rate)) return;
            const next = Math.max(1, Math.min(100, Math.round(rate * 10))) / 10;
            try { videoEl.playbackRate = next; } catch (_) {}
            refreshSpeed();
        };
        const stepRate = (direction) => {
            // Step in integer tenths so keyboard and buttons never jump presets.
            setRate((Math.round((videoEl.playbackRate || 1) * 10) + direction) / 10);
        };
        const setSpeedPanel = (open) => {
            if (!speedPanel || !speedBtn) return;
            speedPanel.hidden = !open;
            speedBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
        };
        const onSpeedBtn = (e) => {
            if (e) e.stopPropagation();
            if (speedPanel) setSpeedPanel(speedPanel.hidden);
        };
        const onSpeedInput = () => setRate(Number(speedSlider.value));
        const onSpeedPanelClick = (e) => {
            e.stopPropagation();
            const button = e.target && e.target.closest ? e.target.closest('[data-speed], [data-speed-step]') : null;
            if (!button) return;
            if (button.hasAttribute('data-speed-step')) stepRate(Number(button.getAttribute('data-speed-step')));
            else setRate(Number(button.getAttribute('data-speed')));
        };
        const onSpeedOutsideClick = (e) => {
            if (!speedPanel || speedPanel.hidden) return;
            if (speedPanel.contains(e.target) || (speedBtn && speedBtn.contains(e.target))) return;
            setSpeedPanel(false);
        };
        const onRateChange = () => refreshSpeed();
        const seekBy = (seconds) => {
            const dur = videoEl.duration;
            let target = (videoEl.currentTime || 0) + seconds;
            if (isFinite(dur) && dur > 0) target = Math.min(dur, target);
            videoEl.currentTime = Math.max(0, target);
        };
        if (speedPanel) {
            Array.prototype.forEach.call(speedPanel.querySelectorAll('[data-speed]'), (b) => {
                b.textContent = formatRate(Number(b.getAttribute('data-speed')));
            });
        }
        try {
            videoEl.defaultPlaybackRate = 1;
            videoEl.playbackRate = 1;
        } catch (_) {}
        setSpeedPanel(false);

        // Loaded ranges as the browser reports them; this never asks for more data.
        const renderBuffered = () => {
            if (!bufferedEl) return;
            const dur = videoEl.duration;
            const ranges = videoEl.buffered;
            const count = ranges && isFinite(dur) && dur > 0 ? ranges.length : 0;
            while (bufferedEl.children.length > count) bufferedEl.removeChild(bufferedEl.lastChild);
            while (bufferedEl.children.length < count) bufferedEl.appendChild(document.createElement('span'));
            for (let i = 0; i < count; i++) {
                let start = 0, end = 0;
                try {
                    start = Math.max(0, Math.min(1, ranges.start(i) / dur));
                    end = Math.max(start, Math.min(1, ranges.end(i) / dur));
                } catch (_) {}
                const segment = bufferedEl.children[i];
                segment.style.left = (start * 100) + '%';
                segment.style.width = ((end - start) * 100) + '%';
            }
        };
        if (bufferedEl) bufferedEl.textContent = '';

        playPauseBtn.addEventListener('click', onPlayPause);
        muteBtn.addEventListener('click', onMute);
        if (speedBtn) speedBtn.addEventListener('click', onSpeedBtn);
        if (speedSlider) speedSlider.addEventListener('input', onSpeedInput);
        if (speedPanel) speedPanel.addEventListener('click', onSpeedPanelClick);
        document.addEventListener('click', onSpeedOutsideClick);
        videoEl.addEventListener('ratechange', onRateChange);
        ['progress', 'loadedmetadata', 'durationchange', 'seeked', 'emptied'].forEach((type) => {
            videoEl.addEventListener(type, renderBuffered);
        });
        if (volumeAdjustable) {
            volumeSlider.addEventListener('input', onVolumeInput);
            volumeSlider.addEventListener('click', onVolumeClick);
        }
        if (fullscreenBtn) fullscreenBtn.addEventListener('click', onFullscreen);
        if (videoOnlyBtn) videoOnlyBtn.addEventListener('click', onVideoOnlyFullscreen);
        document.addEventListener('fullscreenchange', onFullscreenChange);
        document.addEventListener('webkitfullscreenchange', onFullscreenChange);
        videoEl.addEventListener('timeupdate', onTimeUpdate);
        videoEl.addEventListener('durationchange', onDurationChange);
        videoEl.addEventListener('loadedmetadata', onLoadedMetadata);
        videoEl.addEventListener('emptied', cancelScrub);
        videoEl.addEventListener('error', cancelScrub);
        videoEl.addEventListener('seeked', onSeeked);
        videoEl.addEventListener('play', onPlay);
        videoEl.addEventListener('pause', onPause);
        videoEl.addEventListener('ended', onEnded);
        videoEl.addEventListener('volumechange', onVolumeChange);
        if (surface) surface.addEventListener('click', onSurfaceClick);

        if (typeof window.PointerEvent !== 'undefined') {
            scrubber.addEventListener('pointerdown', onScrubDown);
            scrubber.addEventListener('pointermove', onScrubMove);
            scrubber.addEventListener('pointerup', onScrubUp);
            scrubber.addEventListener('pointercancel', onScrubUp);
        } else {
            // Mouse + touch fallback for ancient WebViews. The BYD head unit
            // is Chrome 58+ so PointerEvent is available, but the dev/PWA
            // path (e.g. iOS 12 Safari testing) lands here.
            scrubber.addEventListener('mousedown', onScrubDown);
            window.addEventListener('mousemove', onScrubMove);
            window.addEventListener('mouseup', onScrubUp);
            scrubber.addEventListener('touchstart', onScrubDown, { passive: false });
            window.addEventListener('touchmove', onScrubMove, { passive: false });
            window.addEventListener('touchend', onScrubUp);
            window.addEventListener('touchcancel', onScrubUp);
        }

        // Fullscreen fits the video above the transport row: publish its height
        // to the CSS (--fs-transport-h) and keep it current (#1799).
        const fsBox = document.querySelector('.video-container');
        const transportEl = fsBox && fsBox.querySelector('.video-transport');
        let transportObserver = null;
        if (transportEl && typeof ResizeObserver === 'function') {
            transportObserver = new ResizeObserver(() => {
                fsBox.style.setProperty('--fs-transport-h', transportEl.getBoundingClientRect().height + 'px');
            });
            transportObserver.observe(transportEl);
        }

        // Initial paint.
        refreshPlayPauseIcon();
        refreshMuteIcon();
        syncVolumeSlider();
        refreshFullscreenIcon();
        refreshTime();
        refreshSpeed();
        renderBuffered();

        this._transport = {
            videoEl: videoEl,
            scrubber: scrubber,
            surface: surface,
            playPauseBtn: playPauseBtn,
            muteBtn: muteBtn,
            volumeSlider: volumeAdjustable ? volumeSlider : null,
            fullscreenBtn: fullscreenBtn,
            videoOnlyBtn: videoOnlyBtn,
            speedBtn: speedBtn,
            speedSlider: speedSlider,
            speedPanel: speedPanel,
            bufferedEl: bufferedEl,
            transportObserver: transportObserver,
            handlers: {
                onPlayPause, onMute, onFullscreen, onFullscreenChange, onVideoOnlyFullscreen,
                onTimeUpdate, onDurationChange, onLoadedMetadata,
                onPlay, onPause, onEnded, onVolumeChange,
                onVolumeInput, onVolumeClick,
                onScrubDown, onScrubMove, onScrubUp, cancelScrub, onSeeked, onSurfaceClick,
                onDragStart, onDragMove, onDragEnd,
                onSpeedBtn, onSpeedInput, onSpeedPanelClick, onSpeedOutsideClick, onRateChange,
                renderBuffered, seekBy, stepRate, setRate, nudgeVolume
            },
            headerEl: headerEl
        };
    },

    /** Player keyboard shortcuts; true when the key was handled. */
    handlePlayerKey(e) {
        const t = this._transport;
        if (!t) return false;
        const h = t.handlers;
        // A focused control (incl. the shortcuts <summary>) keeps Space for itself.
        const onButton = !!e.target && /^(button|a|summary)$/i.test(e.target.tagName || '');
        switch (e.key) {
            case ' ':
            case 'Spacebar':
                if (onButton) return false;
                h.onPlayPause();
                return true;
            case 'k': case 'K': h.onPlayPause(); return true;
            case 'f': case 'F': h.onFullscreen(); return true;
            case 'ArrowLeft': case 'Left': h.seekBy(-5); return true;
            case 'ArrowRight': case 'Right': h.seekBy(5); return true;
            case 'ArrowUp': case 'Up': h.nudgeVolume(5); return true;
            case 'ArrowDown': case 'Down': h.nudgeVolume(-5); return true;
            case 'j': case 'J': h.seekBy(-10); return true;
            case 'l': case 'L': h.seekBy(10); return true;
            case '[': case '<': h.stepRate(-1); return true;
            case ']': case '>': h.stepRate(1); return true;
            case 'P': if (!e.shiftKey) return false; this.navigateRecording(-1); return true;
            case 'N': if (!e.shiftKey) return false; this.navigateRecording(1); return true;
            default: return false;
        }
    },

    /**
     * Detach every listener bindTransport installed. Safe to call when
     * nothing is bound (idempotent).
     */
    unbindTransport() {
        const t = this._transport;
        if (!t) return;
        const { videoEl, scrubber, surface, playPauseBtn, muteBtn, fullscreenBtn, headerEl, handlers } = t;
        videoEl.removeEventListener('emptied', handlers.cancelScrub);
        videoEl.removeEventListener('error', handlers.cancelScrub);
        videoEl.removeEventListener('seeked', handlers.onSeeked);
        handlers.cancelScrub();
        try {
            playPauseBtn.removeEventListener('click', handlers.onPlayPause);
            muteBtn.removeEventListener('click', handlers.onMute);
            if (t.speedBtn) t.speedBtn.removeEventListener('click', handlers.onSpeedBtn);
            if (t.speedSlider) t.speedSlider.removeEventListener('input', handlers.onSpeedInput);
            if (t.speedPanel) {
                t.speedPanel.removeEventListener('click', handlers.onSpeedPanelClick);
                t.speedPanel.hidden = true;
            }
            if (t.speedBtn) t.speedBtn.setAttribute('aria-expanded', 'false');
            document.removeEventListener('click', handlers.onSpeedOutsideClick);
            videoEl.removeEventListener('ratechange', handlers.onRateChange);
            ['progress', 'loadedmetadata', 'durationchange', 'seeked', 'emptied'].forEach((type) => {
                videoEl.removeEventListener(type, handlers.renderBuffered);
            });
            if (t.bufferedEl) t.bufferedEl.textContent = '';
            if (t.volumeSlider) {
                t.volumeSlider.removeEventListener('input', handlers.onVolumeInput);
                t.volumeSlider.removeEventListener('click', handlers.onVolumeClick);
            }
            if (fullscreenBtn) fullscreenBtn.removeEventListener('click', handlers.onFullscreen);
            if (t.videoOnlyBtn) t.videoOnlyBtn.removeEventListener('click', handlers.onVideoOnlyFullscreen);
            document.removeEventListener('fullscreenchange', handlers.onFullscreenChange);
            document.removeEventListener('webkitfullscreenchange', handlers.onFullscreenChange);
            // Drop the manual-fallback class + any in-flight drag styles
            // if a closeVideo happened while we were "fullscreen" via the
            // className path (no API). Otherwise the next playVideo would
            // inherit a translated container or the fullscreen layout.
            const fsContainer = document.querySelector('.video-container');
            if (t.transportObserver) t.transportObserver.disconnect();
            if (fsContainer) {
                fsContainer.style.removeProperty('--fs-transport-h');
                fsContainer.classList.remove('is-fullscreen');
                fsContainer.classList.remove('is-video-only');
                fsContainer.classList.remove('show-handle');
                fsContainer.style.transform = '';
            }
            const modalEl = document.getElementById('videoModal');
            if (modalEl) {
                modalEl.classList.remove('dragging');
                modalEl.style.background = '';
            }
            if (headerEl && handlers.onDragStart) {
                if (typeof window.PointerEvent !== 'undefined') {
                    headerEl.removeEventListener('pointerdown', handlers.onDragStart);
                    headerEl.removeEventListener('pointermove', handlers.onDragMove);
                    headerEl.removeEventListener('pointerup', handlers.onDragEnd);
                    headerEl.removeEventListener('pointercancel', handlers.onDragEnd);
                } else {
                    headerEl.removeEventListener('mousedown', handlers.onDragStart);
                    window.removeEventListener('mousemove', handlers.onDragMove);
                    window.removeEventListener('mouseup', handlers.onDragEnd);
                    // touch wrappers used anonymous closures; they GC with the DOM.
                }
            }
            videoEl.removeEventListener('timeupdate', handlers.onTimeUpdate);
            videoEl.removeEventListener('durationchange', handlers.onDurationChange);
            videoEl.removeEventListener('loadedmetadata', handlers.onLoadedMetadata);
            videoEl.removeEventListener('play', handlers.onPlay);
            videoEl.removeEventListener('pause', handlers.onPause);
            videoEl.removeEventListener('ended', handlers.onEnded);
            videoEl.removeEventListener('volumechange', handlers.onVolumeChange);
            if (surface) surface.removeEventListener('click', handlers.onSurfaceClick);
            if (typeof window.PointerEvent !== 'undefined') {
                scrubber.removeEventListener('pointerdown', handlers.onScrubDown);
                scrubber.removeEventListener('pointermove', handlers.onScrubMove);
                scrubber.removeEventListener('pointerup', handlers.onScrubUp);
                scrubber.removeEventListener('pointercancel', handlers.onScrubUp);
            } else {
                scrubber.removeEventListener('mousedown', handlers.onScrubDown);
                window.removeEventListener('mousemove', handlers.onScrubMove);
                window.removeEventListener('mouseup', handlers.onScrubUp);
                scrubber.removeEventListener('touchstart', handlers.onScrubDown);
                window.removeEventListener('touchmove', handlers.onScrubMove);
                window.removeEventListener('touchend', handlers.onScrubUp);
                window.removeEventListener('touchcancel', handlers.onScrubUp);
            }
        } catch (_) { /* best-effort cleanup */ }
        this._transport = null;
    },

    /**
     * Tear down timeline + transport for closeVideo / clip switch.
     */
    destroyTimeline() {
        this._timelineSeq++;
        if (this._timelineRaf) {
            cancelAnimationFrame(this._timelineRaf);
            this._timelineRaf = null;
        }
        this._timelineEvents = null;
        this._markedPlayback = null;

        const track = document.getElementById('timelineTrack');
        const legend = document.getElementById('timelineLegend');
        const playhead = document.getElementById('timelinePlayhead');
        const progress = document.getElementById('timelineProgress');
        const wrap = document.getElementById('videoPlayerWrap');
        if (track) Array.from(track.querySelectorAll('.timeline-marker')).forEach(n => n.remove());
        if (playhead) playhead.style.left = '0%';
        if (progress) progress.style.width = '0%';
        if (legend) legend.style.display = 'none';
        // Drop the inline aspect-ratio so the wrapper falls back to the CSS
        // 16/9 default before the next clip's metadata fires. Without this,
        // a Tang clip (16:9) opened after a Seal clip (4:3) would briefly
        // render at 4:3 dimensions until loadedmetadata corrected it.
        if (wrap) {
            wrap.style.aspectRatio = '';
            wrap.style.paddingBottom = '';
            wrap.style.removeProperty('--video-ar');
        }

        this.unbindTransport();
    }
};
