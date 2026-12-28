/* One recording at a time in the shared Events and Parking player. */
window.BYD = window.BYD || {};
BYD.clipPlayback = (function () {
    'use strict';

    const INDEX_TIMEOUT_MS = 3000;
    const RETRY_AFTER_MS = 7000;
    let loadingHls;

    // Keep the player library off the normal MP4 path. Timeline may have loaded it already.
    function loadHls() {
        if (window.Hls) return Promise.resolve(window.Hls);
        if (!loadingHls) {
            loadingHls = new Promise(resolve => {
                const script = document.createElement('script');
                script.src = '../shared/vendor/hls.light.min.js?v=1.7.4';
                script.onload = () => resolve(window.Hls);
                script.onerror = () => {
                    loadingHls = null;
                    script.remove();
                    resolve(null);
                };
                document.head.appendChild(script);
            });
        }
        return loadingHls;
    }

    function authorizeSegment(xhr, src) {
        if (new URL(src, location.href).origin !== location.origin) return;
        const auth = window.BYDAuth;
        const token = auth && auth.getToken && auth.getToken();
        if (!token) return;
        if (!xhr.readyState) xhr.open('GET', src, true);
        xhr.setRequestHeader('Authorization', 'Bearer ' + token);
    }

    function watch(video, file, poster) {
        const panel = document.getElementById('clipStatus');
        const message = document.getElementById('clipMessage');
        const retry = document.getElementById('clipRetry');
        const progress = document.getElementById('clipProgress');
        const indexed = /^[a-f0-9]{32}$/i.test(file.id) && file.videoUrl === '/video/id/' + file.id;
        const fp = indexed && Number.isSafeInteger(file.size) && file.size > 0
            && Number.isSafeInteger(file.mp4Mtime) && file.mp4Mtime >= 0
            ? file.size + '-' + file.mp4Mtime : null;
        let hls, watchdog, retryTimer;
        let generation = 0;
        let target = 0;
        let mode = 'progressive';
        let rate;
        let hasFrame = false;

        function status(key) {
            clearTimeout(retryTimer);
            panel.hidden = !key;
            if (!key) return;
            message.textContent = BYD.i18n.t('events.' + key);
            retry.hidden = key !== 'clip_failed';
            progress.hidden = !retry.hidden;
            if (retry.hidden) retryTimer = setTimeout(() => { retry.hidden = false; }, RETRY_AFTER_MS);
        }

        function cancelWatchdog() {
            clearTimeout(watchdog);
            video.removeEventListener('play', trySegments);
        }

        function reset() {
            generation++;
            hasFrame = false;
            cancelWatchdog();
            if (hls) {
                hls.destroy();
                hls = null;
            }
            video.removeAttribute('src');
            video.load();
        }

        function metadata() {
            cancelWatchdog();
            if (target > 0) video.currentTime = Math.min(target, video.duration || target);
            if (rate) video.playbackRate = rate;
        }

        function ready() {
            if (video.readyState >= 2) {
                hasFrame = true;
                target = 0;
                status(null);
                video.removeAttribute('poster');
            }
        }

        function waiting() {
            if (!video.paused && !video.seeking && video.readyState < 3 && panel.hidden) status('clip_buffering');
        }

        function play() {
            const id = generation;
            Promise.resolve(video.play()).catch(error => {
                if (id !== generation || error.name === 'AbortError') return;
                if (error.name === 'NotAllowedError' && !video.muted) {
                    video.muted = true;
                    play();
                } else if (error.name === 'NotAllowedError') {
                    status(null);
                } else {
                    failed();
                }
            });
        }

        // If a manifest or codec is unavailable, the original is still playable and downloadable.
        // Never cycle between transports or restart a clip the user has already started watching.
        function failed() {
            if (mode === 'segments' && !hasFrame) {
                startOriginal();
                return;
            }
            cancelWatchdog();
            if (hls) hls.stopLoad();
            status('clip_failed');
        }

        function startOriginal() {
            mode = 'original';
            reset();
            status('clip_opening');
            video.src = file.videoUrl;
            video.load();
            play();
        }

        // After the deadline, wait for an actual play request without resuming a paused clip.
        function canSwitch(id) {
            if (generation !== id || mode !== 'progressive' || video.readyState || video.error) return false;
            if (!video.paused) return true;
            video.addEventListener('play', trySegments, { once: true });
            return false;
        }

        async function trySegments() {
            const id = generation;
            if (!canSwitch(id)) return;
            // Chromium can advertise native HLS even when the bundled player is available.
            const mse = window.MediaSource || window.ManagedMediaSource || window.WebKitMediaSource;
            const Hls = mse ? await loadHls() : null;
            if (!canSwitch(id)) return;
            if (mse) {
                if (!Hls || !Hls.isSupported()) return;
            } else if (!video.canPlayType('application/vnd.apple.mpegurl')) return;
            const url = '/hls/id/' + file.id + '/' + fp + '/main.m3u8';
            mode = 'segments';
            rate = video.playbackRate;
            reset();
            status('clip_segments');
            const current = generation;
            try {
                if (!Hls) {
                    video.src = url;
                } else {
                    hls = new Hls({
                        lowLatencyMode: false,
                        maxBufferLength: 12,
                        maxMaxBufferLength: 24,
                        backBufferLength: 12,
                        xhrSetup: authorizeSegment
                    });
                    hls.on(Hls.Events.ERROR, (_, data) => {
                        if (generation === current && data.fatal) failed();
                    });
                    hls.attachMedia(video);
                    if (generation === current) hls.loadSource(url);
                }
                if (generation === current) play();
            } catch (_) {
                if (generation === current) failed();
            }
        }

        const listeners = { loadedmetadata: metadata, loadeddata: ready, playing: ready, waiting, error: failed };
        Object.keys(listeners).forEach(name => video.addEventListener(name, listeners[name]));
        retry.onclick = e => {
            e.stopPropagation();
            target = video.currentTime || target;
            rate = video.playbackRate;
            startOriginal();
        };
        if (poster) video.poster = poster;
        status(poster ? 'clip_preview' : 'clip_opening');
        if (fp) watchdog = setTimeout(trySegments, INDEX_TIMEOUT_MS);

        return {
            play,
            destroy() {
                Object.keys(listeners).forEach(name => video.removeEventListener(name, listeners[name]));
                retry.onclick = null;
                status(null);
                video.removeAttribute('poster');
                reset();
            }
        };
    }

    return { watch };
})();
