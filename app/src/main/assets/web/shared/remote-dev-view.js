(function () {
    'use strict';

    if (typeof BYDAuth === 'undefined' || !BYDAuth.requireAuth()) return;

    function t(key, fallback, vars) {
        var v = (window.BYD && BYD.i18n && BYD.i18n.t) ? BYD.i18n.t(key, vars) : null;
        if (v && v !== key) return v;
        return fallback || key;
    }

    var session = null;
    var stopped = true;
    var fetchingFrame = false;
    var forceRefresh = false;
    var currentObjectUrl = null;
    var inputChain = Promise.resolve();
    var pollTimer = null;
    var lastMoveAt = 0;
    var consecutiveFrameFailures = 0;
    var frameSocket = null;
    var reconnectTimer = null;
    var reconnectAttempts = 0;
    var pollingFallback = false;
    var renderingFrame = false;
    var pendingFrameBlob = null;
    var frameGeneration = 0;
    var frameTimes = [];
    var screenshotInFlight = false;
    var pendingKeyboardText = '';
    var keyboardTextTimer = null;
    var keyboardComposing = false;

    var startButton = document.getElementById('startButton');
    var stopButton = document.getElementById('stopButton');
    var refreshButton = document.getElementById('refreshButton');
    var backButton = document.getElementById('backButton');
    var fullscreenButton = document.getElementById('fullscreenButton');
    var fullscreenBackButton = document.getElementById('fullscreenBackButton');
    var fullscreenKeyboardButton = document.getElementById('fullscreenKeyboardButton');
    var fullscreenScreenshotButton = document.getElementById('fullscreenScreenshotButton');
    var fullscreenRefreshButton = document.getElementById('fullscreenRefreshButton');
    var fullscreenStopButton = document.getElementById('fullscreenStopButton');
    var fullscreenExitButton = document.getElementById('fullscreenExitButton');
    var viewerCard = document.getElementById('viewerCard');
    var image = document.getElementById('remoteFrame');
    var frameContext = image.getContext('2d', { alpha: false });
    var placeholder = document.getElementById('framePlaceholder');
    var message = document.getElementById('message');
    var liveDot = document.getElementById('liveDot');
    var connectionState = document.getElementById('connectionState');
    var dimensions = document.getElementById('frameDimensions');
    var pixelCopyState = document.getElementById('pixelCopyState');
    var activityState = document.getElementById('activityState');
    var keyboardButton = document.getElementById('keyboardButton');
    var keyboardCapture = document.getElementById('keyboardCapture');
    var screenshotButton = document.getElementById('screenshotButton');

    function setMessage(text, isError) {
        message.textContent = text || '';
        message.className = isError ? 'error' : '';
    }

    function clearFrame(placeholderText) {
        frameGeneration += 1;
        pendingFrameBlob = null;
        if (currentObjectUrl) {
            URL.revokeObjectURL(currentObjectUrl);
            currentObjectUrl = null;
        }
        frameContext.clearRect(0, 0, image.width, image.height);
        image.style.display = 'none';
        placeholder.style.display = 'block';
        if (placeholderText) placeholder.textContent = placeholderText;
    }

    function setRunning(running) {
        stopped = !running;
        startButton.disabled = running;
        startButton.textContent = running
            ? t('remote_dev.session_active', 'Session active')
            : t('remote_dev.start_session', 'Start session');
        stopButton.disabled = !running;
        refreshButton.disabled = !running;
        backButton.disabled = !running;
        fullscreenButton.disabled = !running;
        fullscreenBackButton.disabled = !running;
        keyboardButton.disabled = !running;
        fullscreenKeyboardButton.disabled = !running;
        keyboardCapture.disabled = !running;
        screenshotButton.disabled = !running || screenshotInFlight;
        fullscreenScreenshotButton.disabled = !running || screenshotInFlight;
        fullscreenRefreshButton.disabled = !running;
        fullscreenStopButton.disabled = !running;
        liveDot.className = running ? 'status-dot live' : 'status-dot';
        connectionState.textContent = running ? t('remote_dev.connected', 'Connected') : t('remote_dev.stopped', 'Stopped');
        if (!running) {
            exitFullscreen();
            closeFrameStream();
            clearFrame(t('remote_dev.placeholder', 'Start a session to view Overdrive.'));
            fetchingFrame = false;
            consecutiveFrameFailures = 0;
            pollingFallback = false;
            renderingFrame = false;
            pendingFrameBlob = null;
            frameTimes = [];
            pendingKeyboardText = '';
            if (keyboardTextTimer) window.clearTimeout(keyboardTextTimer);
            keyboardTextTimer = null;
            keyboardCapture.value = '';
            keyboardCapture.blur();
            if (pollTimer) window.clearTimeout(pollTimer);
            pollTimer = null;
        }
    }

    function nativeFullscreenElement() {
        return document.fullscreenElement || document.webkitFullscreenElement || null;
    }

    function isFullscreen() {
        return nativeFullscreenElement() === viewerCard ||
            document.body.classList.contains('dev-view-focus');
    }

    function syncFullscreenState() {
        var active = isFullscreen();
        fullscreenButton.textContent = active ? t('remote_dev.exit_fullscreen', 'Exit fullscreen') : t('remote_dev.fullscreen', 'Fullscreen');
        fullscreenButton.setAttribute('aria-pressed', active ? 'true' : 'false');
    }

    function enableFullscreenFallback() {
        document.body.classList.add('dev-view-focus');
        syncFullscreenState();
    }

    function enterFullscreen() {
        if (!session || isFullscreen()) return;
        var request = viewerCard.requestFullscreen || viewerCard.webkitRequestFullscreen;
        if (!request) {
            enableFullscreenFallback();
            return;
        }
        try {
            var result = request.call(viewerCard);
            if (result && typeof result.catch === 'function') {
                result.catch(enableFullscreenFallback);
            }
        } catch (error) {
            enableFullscreenFallback();
        }
    }

    function exitFullscreen() {
        document.body.classList.remove('dev-view-focus');
        var active = nativeFullscreenElement();
        var exit = document.exitFullscreen || document.webkitExitFullscreen;
        if (active === viewerCard && exit) {
            try {
                var result = exit.call(document);
                if (result && typeof result.catch === 'function') result.catch(function () {});
            } catch (error) {}
        }
        syncFullscreenState();
    }

    function toggleFullscreen() {
        if (isFullscreen()) exitFullscreen();
        else enterFullscreen();
    }

    function requestError(response, data) {
        var error = new Error(data.error || data.detail || data.pixelCopyResult || ('HTTP ' + response.status));
        // Step-up and sign-in replies bring their own localized message.
        var fromApi = !data.message;
        error.sessionInvalid = response.status === 403;
        error.sessionExpired = error.sessionInvalid && fromApi;
        error.remoteLocked = data.pixelCopyResult === 'LOCKED' || data.reason === 'locked';
        error.bridgeUnavailable = response.status === 503 && fromApi && !data.pixelCopyResult;
        error.reason = data.reason || '';
        return error;
    }

    // Server details stay English for logs; known cases get the page's own text.
    function errorText(error) {
        if (error.remoteLocked) return t('remote_dev.unlock_resume', 'Unlock the physical Overdrive UI to resume.');
        if (error.reason === 'compat_display') {
            return t('remote_dev.compat_display', "This Android build blocks Remote Dev View's private display. " +
                'Open and unlock Overdrive on the head unit, then retry.');
        }
        if (error.reason === 'no_activity') return t('remote_dev.no_activity', 'No Overdrive activity is ready.');
        if (error.bridgeUnavailable) return t('remote_dev.bridge_unavailable', 'App-process bridge is unavailable.');
        if (error.sessionExpired) return t('remote_dev.session_expired', 'Developer-view session expired.');
        return error.message;
    }

    function jsonRequest(path, method, payload) {
        return BYDAuth.fetch(path, {
            method: method,
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload || {})
        }).then(function (response) {
            return response.json().then(function (data) {
                if (!response.ok || data.success === false) throw requestError(response, data);
                return data;
            });
        });
    }

    function startSession() {
        if (session) return;
        startButton.disabled = true;
        startButton.textContent = t('remote_dev.starting', 'Starting...');
        connectionState.textContent = t('remote_dev.start', 'Starting');
        setMessage('', false);
        jsonRequest('/api/dev-view/session', 'POST', { confirm: 'I UNDERSTAND' })
            .then(function (data) {
                session = data.session;
                setRunning(true);
                placeholder.textContent = data.activityReady
                    ? t('remote_dev.connecting_stream', 'Connecting live stream...')
                    : t('remote_dev.waiting_render', 'Waiting for Overdrive to render...');
                setMessage('', false);
                openFrameStream();
                try { viewerCard.focus({ preventScroll: true }); }
                catch (error) { viewerCard.focus(); }
            })
            .catch(function (error) {
                session = null;
                setRunning(false);
                setMessage(errorText(error), true);
            });
    }

    function closeFrameStream() {
        if (reconnectTimer) window.clearTimeout(reconnectTimer);
        reconnectTimer = null;
        var socket = frameSocket;
        frameSocket = null;
        if (!socket) return;
        socket.onopen = null;
        socket.onmessage = null;
        socket.onerror = null;
        socket.onclose = null;
        try { socket.close(1000, 'stream stopped'); } catch (error) {}
    }

    function streamUrl() {
        var protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
        var url = protocol + '//' + window.location.host + '/ws/dev-view';
        var jwt = BYDAuth.getToken();
        if (jwt) url += '?token=' + encodeURIComponent(jwt);
        return url;
    }

    function openFrameStream() {
        if (stopped || !session || document.hidden) return;
        if (typeof WebSocket === 'undefined' || !BYDAuth.getToken()) {
            startPollingFallback(t('remote_dev.compat_unavailable', 'Live stream is unavailable; using compatibility mode.'));
            return;
        }

        closeFrameStream();
        pollingFallback = false;
        if (pollTimer) window.clearTimeout(pollTimer);
        pollTimer = null;
        var token = session;
        var socket;
        try {
            // The JWT authenticates the WebSocket upgrade. The memory-only
            // developer capability travels as a subprotocol, never in the URL.
            socket = new WebSocket(streamUrl(), ['overdrive-dev-view', token]);
        } catch (error) {
            startPollingFallback(t('remote_dev.compat_start_failed', 'Live stream could not start; using compatibility mode.'));
            return;
        }
        frameSocket = socket;
        socket.binaryType = 'blob';

        socket.onopen = function () {
            if (socket !== frameSocket || token !== session) return;
            reconnectAttempts = 0;
            connectionState.textContent = t('remote_dev.live_stream', 'Live stream');
            setMessage('', false);
        };

        socket.onmessage = function (event) {
            if (socket !== frameSocket || token !== session) return;
            if (typeof event.data === 'string') {
                handleStreamMetadata(event.data);
                return;
            }
            var blob = event.data instanceof Blob
                ? event.data
                : new Blob([event.data], { type: 'image/jpeg' });
            renderFrame(blob);
        };

        socket.onerror = function () {
            if (socket === frameSocket) connectionState.textContent = t('remote_dev.stream_reconnecting', 'Stream reconnecting');
        };

        socket.onclose = function (event) {
            if (socket !== frameSocket) return;
            frameSocket = null;
            if (stopped || token !== session || document.hidden) return;
            if (event && event.code === 1008) {
                session = null;
                setRunning(false);
                setMessage(t('remote_dev.session_expired', 'Developer-view session expired.'), true);
                return;
            }
            reconnectAttempts += 1;
            if (reconnectAttempts <= 3) {
                connectionState.textContent = t('remote_dev.stream_reconnecting', 'Stream reconnecting');
                reconnectTimer = window.setTimeout(openFrameStream,
                    Math.min(1500, reconnectAttempts * 350));
            } else {
                startPollingFallback(t('remote_dev.compat_disconnected', 'Live stream disconnected; using compatibility mode.'));
            }
        };
    }

    function handleStreamMetadata(text) {
        var data;
        try { data = JSON.parse(text); } catch (error) { return; }
        if (data.type === 'ready') {
            connectionState.textContent = t('remote_dev.live_stream', 'Live stream');
            return;
        }
        if (data.type !== 'frame') return;

        if (!data.success) {
            consecutiveFrameFailures += 1;
            if (data.pixelCopyResult === 'LOCKED') {
                clearFrame(t('remote_dev.unlock_resume', 'Unlock the physical Overdrive UI to resume.'));
                connectionState.textContent = t('remote_dev.locked', 'Locked');
                setMessage(t('remote_dev.unlock_resume', 'Unlock the physical Overdrive UI to resume.'), true);
                return;
            }
            if (!currentObjectUrl) {
                connectionState.textContent = t('remote_dev.waiting_frame', 'Waiting for a stable frame');
                placeholder.textContent = t('remote_dev.waiting_frame_long', 'Waiting for a stable app frame...');
            }
            return;
        }

        if (data.width && data.height) {
            dimensions.textContent = data.width + ' × ' + data.height;
        }
        pixelCopyState.textContent = (data.captureBackend || 'PixelCopy') + ' ' +
            (data.pixelCopyResult || '--') + ' (' +
            (typeof data.pixelCopyCode === 'number' ? data.pixelCopyCode : '--') + ')';
        activityState.textContent = t('remote_dev.activity', 'Activity {name}', {name: shortActivity(data.activity)});
        consecutiveFrameFailures = 0;
        setMessage('', false);
    }

    function renderFrame(blob) {
        if (!blob || !blob.size) return;
        if (renderingFrame) {
            // Browser decode/display can lag behind the producer. Keep only
            // the newest waiting frame so controls never show a stale backlog.
            pendingFrameBlob = blob;
            return;
        }
        renderingFrame = true;
        var generation = frameGeneration;
        var nextUrl = URL.createObjectURL(blob);
        var loader = new Image();
        loader.onload = function () {
            if (stopped || generation !== frameGeneration) {
                URL.revokeObjectURL(nextUrl);
                renderingFrame = false;
                return;
            }
            var previousUrl = currentObjectUrl;
            currentObjectUrl = nextUrl;
            if (image.width !== loader.naturalWidth || image.height !== loader.naturalHeight) {
                image.width = loader.naturalWidth;
                image.height = loader.naturalHeight;
            }
            frameContext.drawImage(loader, 0, 0, image.width, image.height);
            renderingFrame = false;
            image.style.display = 'block';
            placeholder.style.display = 'none';
            noteDisplayedFrame();
            if (previousUrl) {
                window.setTimeout(function () { URL.revokeObjectURL(previousUrl); }, 1000);
            }
            if (pendingFrameBlob) {
                var newest = pendingFrameBlob;
                pendingFrameBlob = null;
                renderFrame(newest);
            }
        };
        loader.onerror = function () {
            URL.revokeObjectURL(nextUrl);
            renderingFrame = false;
        };
        loader.src = nextUrl;
    }

    function noteDisplayedFrame() {
        var now = Date.now();
        frameTimes.push(now);
        if (frameTimes.length > 12) frameTimes.shift();
        if (frameTimes.length >= 2) {
            var elapsed = frameTimes[frameTimes.length - 1] - frameTimes[0];
            if (elapsed > 0) {
                var fps = (frameTimes.length - 1) * 1000 / elapsed;
                var fpsText = window.BYD && BYD.units && BYD.units.num ? BYD.units.num(fps, 1) : fps.toFixed(1);
                connectionState.textContent = t('remote_dev.live', 'Live') + ' · ' + t('recording.unit_fps', fpsText + ' fps', { n: fpsText });
            }
        }
    }

    function startPollingFallback(reason) {
        if (stopped || !session) return;
        closeFrameStream();
        pollingFallback = true;
        connectionState.textContent = t('remote_dev.connected_compat', 'Connected · compatibility');
        if (reason) setMessage(reason, false);
        requestFrame();
    }

    function scheduleFrame(delay) {
        if (stopped || !session || !pollingFallback) return;
        if (pollTimer) window.clearTimeout(pollTimer);
        pollTimer = window.setTimeout(requestFrame, delay);
    }

    function requestFrame() {
        if (stopped || !session || !pollingFallback || fetchingFrame || document.hidden) return;
        fetchingFrame = true;
        var frameFailed = false;
        var token = session;
        BYDAuth.fetch('/api/dev-view/frame', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ session: token, maxWidth: 960, quality: 55 }),
            cache: 'no-store'
        }).then(function (response) {
            if (!response.ok) {
                return response.json().then(function (data) {
                    throw requestError(response, data);
                });
            }
            dimensions.textContent = response.headers.get('X-Overdrive-Width') + ' × ' +
                response.headers.get('X-Overdrive-Height');
            pixelCopyState.textContent =
                (response.headers.get('X-Overdrive-Capture-Backend') || 'PixelCopy') + ' ' +
                (response.headers.get('X-Overdrive-PixelCopy-Result') || '--') + ' (' +
                (response.headers.get('X-Overdrive-PixelCopy-Code') || '--') + ')';
            activityState.textContent = t('remote_dev.activity', 'Activity {name}', {
                name: shortActivity(response.headers.get('X-Overdrive-Activity'))
            });
            return response.blob();
        }).then(function (blob) {
            if (!blob || token !== session) return;
            renderFrame(blob);
            consecutiveFrameFailures = 0;
            setMessage('', false);
        }).catch(function (error) {
            frameFailed = true;
            consecutiveFrameFailures += 1;
            if (error.sessionInvalid) {
                session = null;
                setRunning(false);
            }
            if (error.remoteLocked) {
                clearFrame(t('remote_dev.unlock_resume', 'Unlock the physical Overdrive UI to resume.'));
                connectionState.textContent = t('remote_dev.locked', 'Locked');
                setMessage(errorText(error), true);
            } else if (error.sessionInvalid) setMessage(errorText(error), true);
            else {
                connectionState.textContent = currentObjectUrl
                    ? t('remote_dev.holding_last_frame', 'Connected - holding last frame')
                    : t('remote_dev.waiting_frame', 'Waiting for a stable frame');
                if (!currentObjectUrl) placeholder.textContent = t('remote_dev.waiting_frame_long', 'Waiting for a stable app frame...');
            }
        }).then(function () {
            fetchingFrame = false;
            var delay = forceRefresh ? 0 : (frameFailed
                ? Math.min(1000, 120 * consecutiveFrameFailures)
                : 100);
            forceRefresh = false;
            scheduleFrame(delay);
        });
    }

    function shortActivity(name) {
        if (!name) return '--';
        var index = name.lastIndexOf('.');
        return index >= 0 ? name.substring(index + 1) : name;
    }

    function sendInput(payload) {
        if (!session) return Promise.reject(new Error('No active session'));
        payload.session = session;
        inputChain = inputChain.then(function () {
            return jsonRequest('/api/dev-view/input', 'POST', payload);
        }).then(function () {
            if (pollingFallback) {
                forceRefresh = true;
                if (!fetchingFrame) requestFrame();
            }
        }).catch(function (error) {
            if (error.sessionInvalid) {
                session = null;
                setRunning(false);
            }
            setMessage(errorText(error), true);
        });
        return inputChain;
    }

    function flushKeyboardText() {
        if (keyboardTextTimer) window.clearTimeout(keyboardTextTimer);
        keyboardTextTimer = null;
        if (!pendingKeyboardText || !session) {
            pendingKeyboardText = '';
            return;
        }
        var text = pendingKeyboardText;
        pendingKeyboardText = '';
        sendInput({ type: 'text', text: text });
    }

    function queueKeyboardText(text) {
        if (!text || !session) return;
        pendingKeyboardText += text;
        if (pendingKeyboardText.length >= 256) {
            var overflow = pendingKeyboardText.substring(256);
            pendingKeyboardText = pendingKeyboardText.substring(0, 256);
            flushKeyboardText();
            if (overflow) queueKeyboardText(overflow);
            return;
        }
        if (keyboardTextTimer) window.clearTimeout(keyboardTextTimer);
        keyboardTextTimer = window.setTimeout(flushKeyboardText, 120);
    }

    function mappedRemoteKey(key) {
        switch (key) {
            case 'Escape': return 'back';
            case 'Backspace': return 'delete';
            case 'Enter': return 'enter';
            case 'Tab': return 'tab';
            case 'ArrowUp': return 'dpad_up';
            case 'ArrowDown': return 'dpad_down';
            case 'ArrowLeft': return 'dpad_left';
            case 'ArrowRight': return 'dpad_right';
            default: return null;
        }
    }

    function forwardKeyboardEvent(event, captureTextLocally) {
        if (stopped || event.defaultPrevented || event.ctrlKey || event.metaKey || event.altKey) {
            return false;
        }
        var mapped = mappedRemoteKey(event.key);
        if (mapped) {
            event.preventDefault();
            flushKeyboardText();
            sendInput({ type: 'key', key: mapped });
            return true;
        }
        if (!captureTextLocally && event.key && event.key.length === 1) {
            event.preventDefault();
            queueKeyboardText(event.key);
            return true;
        }
        return false;
    }

    function focusRemoteKeyboard() {
        if (!session) return;
        keyboardCapture.value = '';
        try { keyboardCapture.focus({ preventScroll: true }); }
        catch (error) { keyboardCapture.focus(); }
    }

    function setScreenshotBusy(busy) {
        screenshotInFlight = busy;
        screenshotButton.disabled = stopped || busy;
        fullscreenScreenshotButton.disabled = stopped || busy;
        screenshotButton.textContent = busy ? t('remote_dev.capturing', 'Capturing...') : t('remote_dev.screenshot', 'Screenshot');
        fullscreenScreenshotButton.textContent = busy ? t('remote_dev.capturing', 'Capturing...') : t('remote_dev.screenshot', 'Screenshot');
    }

    function captureScreenshot() {
        if (!session || screenshotInFlight) return;
        var token = session;
        setScreenshotBusy(true);
        BYDAuth.fetch('/api/dev-view/frame', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                session: token,
                maxWidth: 1920,
                quality: 100,
                format: 'png'
            }),
            cache: 'no-store'
        }).then(function (response) {
            if (!response.ok) {
                return response.json().then(function (data) {
                    throw requestError(response, data);
                });
            }
            return response.blob();
        }).then(function (blob) {
            if (!blob || !blob.size || token !== session) return;
            var url = URL.createObjectURL(blob);
            var link = document.createElement('a');
            link.href = url;
            link.download = 'overdrive-dev-view-' +
                new Date().toISOString().replace(/[:.]/g, '-') + '.png';
            link.style.display = 'none';
            document.body.appendChild(link);
            link.click();
            document.body.removeChild(link);
            window.setTimeout(function () { URL.revokeObjectURL(url); }, 2000);
            setMessage('', false);
        }).catch(function (error) {
            if (error.sessionInvalid) {
                session = null;
                setRunning(false);
            }
            setMessage(t('remote_dev.screenshot_failed', 'Screenshot failed: {error}', {error: errorText(error)}), true);
        }).then(function () {
            setScreenshotBusy(false);
        });
    }

    function frameContentRect() {
        var rect = image.getBoundingClientRect();
        var naturalWidth = image.width || 16;
        var naturalHeight = image.height || 9;
        var imageAspect = naturalWidth / naturalHeight;
        var boxAspect = rect.width / Math.max(1, rect.height);
        if (boxAspect > imageAspect) {
            var width = rect.height * imageAspect;
            return {
                left: rect.left + (rect.width - width) / 2,
                top: rect.top,
                width: width,
                height: rect.height
            };
        }
        var height = rect.width / imageAspect;
        return {
            left: rect.left,
            top: rect.top + (rect.height - height) / 2,
            width: rect.width,
            height: height
        };
    }

    function pointerPayload(event, phase) {
        var rect = frameContentRect();
        var clientX = event.clientX;
        var clientY = event.clientY;
        if (event.touches && event.touches.length) {
            clientX = event.touches[0].clientX;
            clientY = event.touches[0].clientY;
        } else if (event.changedTouches && event.changedTouches.length) {
            clientX = event.changedTouches[0].clientX;
            clientY = event.changedTouches[0].clientY;
        }
        if (typeof clientX !== 'number' || typeof clientY !== 'number') {
            clientX = rect.left + rect.width / 2;
            clientY = rect.top + rect.height / 2;
        }
        return {
            type: 'touch', phase: phase,
            x: Math.max(0, Math.min(1, (clientX - rect.left) / rect.width)),
            y: Math.max(0, Math.min(1, (clientY - rect.top) / rect.height))
        };
    }

    function bindPointer() {
        var dragging = false;
        image.addEventListener('mousedown', function (event) {
            dragging = true;
            event.preventDefault();
            sendInput(pointerPayload(event, 'down'));
        });
        window.addEventListener('mousemove', function (event) {
            if (!dragging) return;
            var now = Date.now();
            if (now - lastMoveAt < 50) return;
            lastMoveAt = now;
            event.preventDefault();
            sendInput(pointerPayload(event, 'move'));
        });
        window.addEventListener('mouseup', function (event) {
            if (!dragging) return;
            dragging = false;
            event.preventDefault();
            sendInput(pointerPayload(event, 'up'));
        });
        image.addEventListener('touchstart', function (event) {
            dragging = true;
            event.preventDefault();
            sendInput(pointerPayload(event, 'down'));
        }, { passive: false });
        image.addEventListener('touchmove', function (event) {
            if (!dragging) return;
            var now = Date.now();
            if (now - lastMoveAt < 50) return;
            lastMoveAt = now;
            event.preventDefault();
            sendInput(pointerPayload(event, 'move'));
        }, { passive: false });
        image.addEventListener('touchend', function (event) {
            if (!dragging) return;
            dragging = false;
            event.preventDefault();
            sendInput(pointerPayload(event, 'up'));
        }, { passive: false });
        image.addEventListener('touchcancel', function (event) {
            if (!dragging) return;
            dragging = false;
            event.preventDefault();
            sendInput(pointerPayload(event, 'cancel'));
        }, { passive: false });
    }

    function endSession(silent) {
        var token = session;
        session = null;
        setRunning(false);
        if (!token) return Promise.resolve();
        return jsonRequest('/api/dev-view/session', 'DELETE', { session: token })
            .then(function () {
                if (!silent) setMessage(t('remote_dev.session_ended', 'Developer-view session ended.'), false);
            }).catch(function (error) {
                if (!silent) setMessage(errorText(error), true);
            });
    }

    startButton.addEventListener('click', startSession);
    stopButton.addEventListener('click', function () { endSession(false); });
    fullscreenStopButton.addEventListener('click', function () { endSession(false); });
    backButton.addEventListener('click', function () {
        sendInput({ type: 'key', key: 'back' });
    });
    fullscreenButton.addEventListener('click', toggleFullscreen);
    screenshotButton.addEventListener('click', captureScreenshot);
    fullscreenScreenshotButton.addEventListener('click', captureScreenshot);
    fullscreenExitButton.addEventListener('click', exitFullscreen);
    fullscreenBackButton.addEventListener('click', function () {
        sendInput({ type: 'key', key: 'back' });
    });
    keyboardButton.addEventListener('click', focusRemoteKeyboard);
    fullscreenKeyboardButton.addEventListener('click', focusRemoteKeyboard);
    refreshButton.addEventListener('click', function () {
        if (pollingFallback) {
            forceRefresh = true;
            if (!fetchingFrame) requestFrame();
        } else {
            reconnectAttempts = 0;
            openFrameStream();
        }
    });
    fullscreenRefreshButton.addEventListener('click', function () {
        if (pollingFallback) {
            forceRefresh = true;
            if (!fetchingFrame) requestFrame();
        } else {
            reconnectAttempts = 0;
            openFrameStream();
        }
    });
    keyboardCapture.addEventListener('focus', function () {
        keyboardButton.textContent = t('remote_dev.keyboard_active', 'Keyboard active');
        fullscreenKeyboardButton.textContent = t('remote_dev.keyboard_active', 'Keyboard active');
    });
    keyboardCapture.addEventListener('blur', function () {
        flushKeyboardText();
        keyboardButton.textContent = t('remote_dev.keyboard', 'Keyboard');
        fullscreenKeyboardButton.textContent = t('remote_dev.keyboard', 'Keyboard');
    });
    keyboardCapture.addEventListener('compositionstart', function () {
        keyboardComposing = true;
    });
    keyboardCapture.addEventListener('compositionend', function (event) {
        keyboardComposing = false;
        var text = keyboardCapture.value || event.data || '';
        keyboardCapture.value = '';
        queueKeyboardText(text);
    });
    keyboardCapture.addEventListener('input', function () {
        if (keyboardComposing) return;
        var text = keyboardCapture.value;
        keyboardCapture.value = '';
        queueKeyboardText(text);
    });
    keyboardCapture.addEventListener('keydown', function (event) {
        forwardKeyboardEvent(event, true);
    });
    document.addEventListener('visibilitychange', function () {
        if (document.hidden) {
            closeFrameStream();
            clearFrame(t('remote_dev.resume_tab', 'Return to this tab to resume the live view.'));
            if (pollTimer) window.clearTimeout(pollTimer);
            pollTimer = null;
        } else if (session) {
            reconnectAttempts = 0;
            openFrameStream();
        }
    });
    document.addEventListener('fullscreenchange', syncFullscreenState);
    document.addEventListener('webkitfullscreenchange', syncFullscreenState);
    document.addEventListener('keydown', function (event) {
        if (event.defaultPrevented) return;
        if (event.key === 'Escape' && isFullscreen()) {
            event.preventDefault();
            exitFullscreen();
            return;
        }
        var target = event.target;
        if (target !== keyboardCapture && target && target.closest &&
                target.closest('button, a, input, textarea, select')) return;
        forwardKeyboardEvent(event, target === keyboardCapture);
    });
    window.addEventListener('beforeunload', function () {
        if (session) endSession(true);
    });

    // Idle labels the markup ships in English; re-applied once the catalog loads.
    function applyIdleLabels() {
        // A start already in flight owns the labels ("Starting…"); the catalog can land meanwhile.
        if (session || !stopped || startButton.disabled) return;
        startButton.textContent = t('remote_dev.start_session', 'Start session');
        connectionState.textContent = t('remote_dev.stopped', 'Stopped');
        if (!currentObjectUrl) placeholder.textContent = t('remote_dev.placeholder', 'Start a session to view Overdrive.');
        syncFullscreenState();
        backButton.textContent = t('remote_dev.back', 'Back');
        keyboardButton.textContent = t('remote_dev.keyboard', 'Keyboard');
        fullscreenKeyboardButton.textContent = t('remote_dev.keyboard', 'Keyboard');
        if (!screenshotInFlight) {
            screenshotButton.textContent = t('remote_dev.screenshot', 'Screenshot');
            fullscreenScreenshotButton.textContent = t('remote_dev.screenshot', 'Screenshot');
        }
        pixelCopyState.textContent = t('remote_dev.capture_idle', 'Capture --');
        activityState.textContent = t('remote_dev.activity', 'Activity {name}', {name: '--'});
        keyboardCapture.setAttribute('aria-label', t('remote_dev.keyboard_input_aria', 'Remote keyboard input'));
    }

    bindPointer();
    setRunning(false);
    syncFullscreenState();
    if (window.BYD && BYD.i18n && BYD.i18n.init) {
        var i18nReady = BYD.i18n.init();
        if (i18nReady && typeof i18nReady.then === 'function') i18nReady.then(applyIdleLabels);
    }
})();
