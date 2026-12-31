'use strict';

// Run with node app/src/test/js/events_excerpt_harness.js
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

function element(tag) {
    return Object.assign(new EventTarget(), {
        tag, style: {}, classList: { add() {} }, children: [],
        setAttribute(name, value) { this[name] = value; },
        appendChild(el) { this.children.push(el); el.parentNode = this; },
        remove() { this.parentNode.children = this.parentNode.children.filter(el => el !== this); },
        querySelector(name) { return this.children.find(el => el.tag === name); },
        focus() {}
    });
}

const record = { id: 'a'.repeat(32), size: 60000, mp4Mtime: 700, type: 'sentry' };
const front = { id: 'b'.repeat(32), size: 24000, mp4Mtime: 800, type: 'oemDashcam' };
const events = {
    _activeRecording: record, _sourceFile: rec => rec, _sizeText: String,
    closeVideo() { this._activeRecording = null; }
};
const body = element('body'), excerpt = element('button');
const requests = [], delays = [];
const context = {
    BYD: { events },
    document: {
        body,
        createElement(tag) {
            const node = element(tag);
            if (tag === 'input') {
                Object.defineProperty(node, 'valueAsNumber', { get() { return Number(this.value); } });
                node.validity = { valid: true };
            }
            return node;
        },
        createTextNode: () => element('text'),
        getElementById: name => name === 'clipExcerpt' ? excerpt : null
    },
    setTimeout(fn) { delays.push(fn); },
    fetch(url, opts) {
        requests.push({ url, body: JSON.parse(opts.body) });
        return Promise.resolve({ json: async () => ({ success: false, code: 'unavailable' }) });
    }
};
context.window = context;
const source = path.resolve(__dirname, '../../main/assets/web/shared/dashcam-export.js');
vm.runInNewContext(fs.readFileSync(source, 'utf8'), context);
const api = context.DashcamExport;
const card = () => body.children[0].children[0];
const video = Object.assign(element('video'), { duration: 60, currentTime: 30, paused: true, pause() {} });

async function test() {
    const saved = [];
    const download = () => api.chooseDownload(record, [front], file => saved.push(file.id));
    download();
    const options = () => card().children.filter(el => el.tag === 'button');
    options()[1].onclick();
    assert.deepEqual(saved, [front.id]);
    assert.equal(delays.length, 0);
    download();
    options()[2].onclick();
    assert.deepEqual(saved, [front.id, record.id]);
    delays.shift()();
    assert.deepEqual(saved, [front.id, record.id, front.id]);

    api.bindExcerpt(video);
    video.dispatchEvent(new Event('loadedmetadata'));
    assert.equal(excerpt.hidden, false);
    excerpt.onclick();
    const fields = card().children.filter(el => el.tag === 'label').map(el => el.querySelector('input'));
    const ok = card().querySelector('div').children[1];
    assert.equal(fields[0].valueAsNumber, 30);
    assert.equal(fields[1].valueAsNumber, 45);
    fields[1].value = '30.2';
    fields[1].dispatchEvent(new Event('input'));
    assert(ok.disabled);
    fields[1].value = '45';
    fields[1].dispatchEvent(new Event('input'));
    assert(!ok.disabled);
    ok.dispatchEvent(new Event('click'));
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(requests, [{ url: '/api/recordings/dashcam-view/excerpt', body: {
        id: record.id, fp: '60000-700', startMs: 30000, endMs: 45000, layout: 'grid', audio: true
    } }]);
    assert.equal(events._activeRecording, null);
    video.dispatchEvent(new Event('emptied'));
    assert(excerpt.hidden);
    events._activeRecording = front;
    video.dispatchEvent(new Event('loadedmetadata'));
    assert(excerpt.hidden);
    console.log('events_excerpt_harness: original downloads, clip bounds and source switching passed');
}

test().catch(error => { console.error(error); process.exitCode = 1; });
