'use strict';

// Standalone regression harness: node app/src/test/js/voice_assistant_state_harness.js
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const source = fs.readFileSync(path.join(__dirname,
    '../../main/assets/web/shared/voice-assistant.js'), 'utf8');
const state = { textContent: '' };
const context = vm.createContext({
    document: { getElementById: id => (id === 'voiceState' ? state : null) }
});
context.window = context;
vm.runInContext(source, context);
const card = context.VoiceAssistantCard;

function label(wakeWord, wakeModelPresent) {
    card.config = { enabled: true, wakeWord };
    card.status = { runtime: { state: 'push_to_talk', wakeModelPresent } };
    card.renderRuntime();
    return state.textContent;
}

assert.strictEqual(label(false, true), 'Push-to-talk only (wake word off)', 'wake word turned off');
assert.strictEqual(label(false, false), 'Push-to-talk only (wake word off)', 'off wins over a missing model');
assert.strictEqual(label(true, false), 'Push-to-talk only (wake model not installed)', 'model missing');
assert.strictEqual(label(undefined, false), 'Push-to-talk only (wake model not installed)', 'older daemon config');
assert.strictEqual(label(true, true), 'Push-to-talk only', 'model present but not loaded');
assert.strictEqual(label(true, undefined), 'Push-to-talk only', 'model presence not reported');

card.status = { runtime: { state: 'listening', wakeModelPresent: true } };
card.renderRuntime();
assert.strictEqual(state.textContent, 'Listening for “OverDrive”', 'other states unchanged');

console.log('voice assistant state harness: ok');
