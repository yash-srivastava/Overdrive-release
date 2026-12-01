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
    console.log('Recording config hydration and reload guards passed');
})().catch(error => { console.error(error); process.exitCode = 1; });
