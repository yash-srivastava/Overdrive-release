// Exercise initial hydration and periodic refresh with mocked recording settings APIs.
'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const script = fs.readFileSync(path.join(__dirname, '../../main/assets/web/shared/recording.js'), 'utf8');
const clone = value => JSON.parse(JSON.stringify(value));

function fixture() {
    const BYD = {};
    const cards = { rectifyCard: { style: {} }, dl5FisheyeCard: { style: {} } };
    const responses = {
        '/api/settings/quality': { success: true, lastModified: 10, recordingQuality: 'HIGH', segmentDurationMinutes: 5 },
        '/api/recording/mode': { status: 'ok', mode: 'CONTINUOUS' },
        '/api/settings/unified': { success: true, config: {
            recording: { mode: 'PROXIMITY', rectifyStrength: 120, segmentDurationMinutes: 10 },
            camera: { cameraMode: 'dilink5' },
            vehicle: { modelId: 'Tang', modelSource: 'auto' },
            proximityGuard: { blindSpotTrigger: true }
        } }
    };
    let beforeRead = () => {};
    const calls = [];
    vm.runInNewContext(script, {
        BYD, window: { BYD }, console: { log() {}, warn() {} },
        document: { getElementById: id => cards[id], querySelectorAll: () => [] },
        fetch: async url => {
            calls.push(url);
            beforeRead(url);
            return { json: async () => clone(responses[url]) };
        }
    });
    const page = BYD.recording;
    for (const name of ['renderCodecAvailability', 'showDl5FisheyeStrength', 'updateUI',
        'loadTelemetryOverlay', 'loadAudioRecording', 'loadOemDashcam', 'loadRecordingLayout']) {
        page[name] = () => {};
    }
    return { page, cards, responses, calls, onRead: fn => { beforeRead = fn; } };
}

// The new interface (#1944): one Dashcam switch and one question, each tap saved at once.
async function newInterface() {
    const BYD = {
        i18n: { t: (key, v) => key === 'recording.unit_fps'
            ? v.n + ' fps' : key + (v ? ':' + v.n : '') },
        utils: { toast: (m, kind) => toasts.push(kind) }
    };
    const toasts = [], posts = [], els = {};
    const element = value => ({ value, style: {}, textContent: '', classes: new Set(), dataset: {},
        setAttribute() {}, classList: { add() {}, remove() {}, toggle(c, on) { if (on) this.owner.classes.add(c); else this.owner.classes.delete(c); } } });
    const get = id => { if (!els[id]) { els[id] = element(); els[id].classList.owner = els[id]; } return els[id]; };
    const radios = ['DRIVE_MODE', 'CONTINUOUS', 'PROXIMITY_GUARD'].map(element);
    let ui = 'simple', reply = () => ({ success: true, status: 'ok' });
    vm.runInNewContext(script, {
        BYD, console: { log() {}, warn() {}, error() {} }, setTimeout() {},
        window: { BYD, location: { pathname: '/recording.html' }, localStorage: { getItem: () => 'capture' }, OT_TABS: [{ id: 'capture' }] },
        document: { documentElement: { getAttribute: () => ui }, getElementById: get, querySelector: () => null,
            querySelectorAll: sel => sel === 'input[name="recWhen"]' ? radios : [] },
        fetch: async (url, opts) => {
            if (!opts) return { json: async () => ({ status: 'ok', success: true, mode: 'CONTINUOUS', config: { recording: { mode: 'CONTINUOUS' } } }) };
            const body = JSON.parse(opts.body);
            posts.push([url, body]);
            const data = await reply(url, body);
            return { ok: data.success !== false, status: 200, json: async () => data };
        }
    });
    const page = BYD.recording;
    for (const name of ['renderHeroSummary', 'renderActiveEstimate', 'refetchQualityOptions', 'loadOemDashcam']) page[name] = () => {};
    const picked = () => radios.filter(r => r.checked).map(r => r.value).join();
    const state = () => els.recDashState.textContent;

    // Nothing is claimed, nor saved, before the car's mode is known.
    page.savedConfig = clone(page.config);
    page._hydrated = true;
    page.renderSimple();
    assert.equal(state(), '');
    await page.setDashcam(true);
    assert.deepEqual([posts, toasts, els.recDashOn.checked], [[], ['error'], false]);

    // Off, then on: "While driving" the first time; the last choice after that, also kept on the car.
    page._modeLoaded = page._unifiedLoaded = page._qualityLoaded = true;
    page.renderSimple();
    assert.equal(state(), 'recording.simple_state_off');
    await page.setDashcam(true);
    assert.deepEqual([page.savedConfig.recordingMode, picked(), state()], ['DRIVE_MODE', 'DRIVE_MODE', 'recording.simple_state_driving']);
    await page.setMode('CONTINUOUS');
    posts.length = 0;
    await page.setDashcam(false);
    assert.deepEqual(clone(posts), [['/api/recording/mode', { mode: 'NONE' }],
        ['/api/settings/unified', { section: 'recording', data: { mode: 'NONE', lastMode: 'CONTINUOUS' } }]]);
    assert.deepEqual([els.recDashOn.checked, els.recDash.classes.has('is-on'), picked()], [false, false, '']);
    await page.setDashcam(true);
    assert.equal(page.config.recordingMode, 'CONTINUOUS');
    assert.equal(page.hasUnsavedChanges, false);

    // The car's report counts for the mode on screen only.
    const status = (configuredMode, isRecording, gear) => page.updateFromStatus({ recordingStatus: {
        configuredMode, isRecording, modeActive: isRecording, pipelineRunning: true, gear, accOn: true } });
    status('CONTINUOUS', true, 'D');
    assert.equal(state(), 'recording.simple_state_recording');
    status('DRIVE_MODE', true, 'D');
    assert.equal(state(), 'recording.simple_state_car_on');
    status('CONTINUOUS', false, 'D');
    assert.deepEqual([state(), els.recDash.classes.has('is-fault')], ['recording.state_problem', true]);

    // A refused save goes back to the car's mode and says so; a newer tap is not undone by it.
    toasts.length = 0;
    reply = () => ({ success: false });
    await page.setMode('DRIVE_MODE');
    assert.deepEqual([page.config.recordingMode, picked(), toasts], ['CONTINUOUS', 'CONTINUOUS', ['error']]);
    reply = (url, body) => ({ success: (body.mode || body.data.mode) !== 'DRIVE_MODE', status: '' });
    await Promise.all([page.setMode('DRIVE_MODE'), page.setMode('PROXIMITY_GUARD')]);
    assert.deepEqual([page.config.recordingMode, page.savedConfig.recordingMode], ['PROXIMITY_GUARD', 'PROXIMITY_GUARD']);

    // Integer sliders preserve arbitrary camera and fixed OEM output rates.
    page.setFps(22);
    assert.equal(page.config.cameraFps, 22);
    assert.equal(els.cameraFpsValue.textContent, '22 fps');
    page._oemFpsLoaded = true;
    page.setOemFps(3);
    assert.deepEqual([page.config.oemFpsMode, page.config.oemFps, els.oemFpsValue.textContent],
        ['fixed', 3, '3 fps']);
    page.setOemFps('follow');
    assert.equal(page.config.oemFpsMode, 'follow');

    // A settings read that started before the tap does not bring the old mode back.
    reply = () => ({ success: true });
    const reload = page._loadRecordingConfig;
    let finish;
    page._loadQualityConfig = () => new Promise(resolve => { finish = resolve; });
    const reading = reload.call(page, true);
    await page.setMode('NONE');
    finish();
    await reading;
    assert.deepEqual([page.config.recordingMode, page._lastMode], ['NONE', 'PROXIMITY_GUARD']);

    // One page: Apply saves every changed group, quality last (a new engine restarts the camera service).
    reply = () => ({ success: true, status: 'ok' });
    page.config.cameraFps = 20;
    page.config.oemRecordingMode = 'smart';
    page.config.proximityGuard.preRecordSeconds = 7;
    page._pollOemDashcamUntilSettled = () => {};
    page.markChanged();
    assert.equal(els.btnApply.disabled, false);
    posts.length = toasts.length = 0;
    await page.saveSettings();
    const urls = posts.map(p => p[0]);
    assert.ok(urls.indexOf('/api/oem-dashcam/config') > 0);
    assert.ok(urls.indexOf('/api/settings/quality') > urls.indexOf('/api/oem-dashcam/config'));
    assert.deepEqual([page.hasUnsavedChanges, els.btnApply.disabled], [false, true]);
    assert.deepEqual(toasts, ['success']);
    // Apply does not send the mode again: it may have changed elsewhere since.
    assert.equal(urls.includes('/api/recording/mode'), false);
    // Part of it refused: one error, no "applied", and that group stays to be saved.
    toasts.length = 0;
    page.config.cameraFps = 30;
    page.config.proximityGuard.preRecordSeconds = 9;
    reply = url => ({ success: url !== '/api/settings/quality' });
    await page.saveSettings();
    assert.deepEqual([toasts, page._tabDirty().quality, page._tabDirty().capture], [['error'], true, false]);
    reply = () => ({ success: true, status: 'ok' });
    await page.saveSettings();

    // Off then on while an earlier save still runs comes back to the mode that was on.
    await page.setMode('CONTINUOUS');
    posts.length = 0;
    await Promise.all([page.setDashcam(false), page.setDashcam(true)]);
    assert.deepEqual([page.savedConfig.recordingMode, posts[1][1].data.lastMode], ['CONTINUOUS', 'CONTINUOUS']);
    // Off during Apply: the mode to come back to is still kept on the car.
    page.config.proximityGuard.preRecordSeconds = 8;
    const applying = page.saveSettings();
    await Promise.resolve();
    posts.length = 0;
    await Promise.all([applying, page.setDashcam(false)]);
    assert.deepEqual(clone(posts[posts.length - 1][1].data), { mode: 'NONE', lastMode: 'CONTINUOUS' });

    // Classic keeps one tab per Apply.
    ui = null;
    page.config.cameraFps = 25;
    page.markChanged();
    assert.deepEqual([page.hasUnsavedChanges, els.btnApply.disabled], [true, true]);
}

(async () => {
    const { page, cards, responses, calls, onRead } = fixture();
    await page.loadConfig();
    assert.deepEqual(calls, Object.keys(responses));
    assert.equal(page.config.recordingQuality, 'HIGH');
    assert.equal(page.config.recordingCodec, 'H264');
    assert.equal(page.config.recordingMode, 'PROXIMITY');
    assert.equal(page.config.rectifyStrength, 100);
    assert.equal(page.config.segmentDurationMinutes, 5);
    assert.equal(page.config.proximityGuard.blindSpotTrigger, true);
    assert.equal(cards.rectifyCard.style.display, 'none');
    assert.equal(cards.dl5FisheyeCard.style.display, '');
    assert.equal(page._tabLoaded('quality'), true);
    assert.equal(page._tabLoaded('capture'), true);

    const oneFps = fixture();
    oneFps.responses['/api/settings/quality'].cameraFps = 1;
    await oneFps.page.loadConfig();
    assert.equal(oneFps.page.config.cameraFps, 1);

    // Unified clip duration refreshes even if the quality timestamp did not advance.
    page.savedConfig = clone(page.config);
    responses['/api/settings/quality'].recordingQuality = 'MAX';
    await page.reloadConfig();
    assert.equal(page.config.recordingQuality, 'HIGH');
    assert.equal(page.config.segmentDurationMinutes, 10);
    assert.equal(page.savedConfig.segmentDurationMinutes, 10);

    // An edit during the unified read must survive without rebasing savedConfig.
    const baseline = clone(page.savedConfig);
    onRead(url => {
        if (url === '/api/settings/unified') {
            page.hasUnsavedChanges = true;
            page.config.rectifyStrength = 42;
            page.config.recordingMode = 'NONE';
        }
    });
    await page.reloadConfig();
    assert.equal(page.config.rectifyStrength, 42);
    assert.equal(page.config.recordingMode, 'NONE');
    assert.deepEqual(clone(page.savedConfig), baseline);

    // The changing Follow estimate is only shown when Follow is selected.
    const dvr = fixture();
    const note = dvr.cards.oemFpsFollowNote = { style: {} };
    for (const fps of [15, 30]) {
        dvr.page._hydrateOemFps({ fpsMode: 'fixed', fps, followEncodeFps: 15 });
        assert.equal(note.style.display, 'none');
        dvr.page.savedConfig = clone(dvr.page.config);
        dvr.page._hydrateOemFps({ fpsMode: 'fixed', fps, followEncodeFps: 25 });
        assert.equal(dvr.page.config.oemFpsMode, 'fixed');
        assert.equal(dvr.page.config.oemFps, fps);
        assert.equal(note.style.display, 'none');
    }
    dvr.page._hydrateOemFps({ fpsMode: 'follow', fps: 30, followEncodeFps: 25 });
    assert.equal(note.style.display, '');
    assert.match(note.textContent, /25 fps/);
    dvr.page._hydrateOemFps({ fpsMode: 'follow', fps: 30, followEncodeFps: 15, followEncodeFpsParked: 10 });
    assert.match(note.textContent, /15 fps driving, 10 fps parked/);
    dvr.page._hydrateOemFps({ fpsMode: 'follow', fps: 30 });
    assert.equal(note.style.display, 'none');
    dvr.page._hydrateOemFps({ fpsMode: 'fixed', fps: 15, followEncodeFps: 25 });
    assert.equal(dvr.page.config.oemFpsMode, 'fixed');
    assert.equal(note.style.display, 'none');

    const failed = fixture();
    failed.responses['/api/settings/quality'] = { success: false };
    failed.responses['/api/settings/unified'] = { success: false };
    await failed.page.loadConfig();
    assert.equal(failed.page._tabLoaded('quality'), false);
    assert.equal(failed.page._tabLoaded('capture'), false);
    assert.equal(failed.page.config.recordingMode, 'CONTINUOUS');
    await newInterface();
    console.log('Recording config hydration and reload guards passed');
})().catch(error => { console.error(error); process.exitCode = 1; });
