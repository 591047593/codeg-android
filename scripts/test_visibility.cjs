'use strict';

// Run with Node 22: node --test scripts/test_visibility.cjs
// Verifies VisibilityScript overrides document.hidden, visibilityState, and
// document.hasFocus() so both `when=hidden` and `when=unfocused` notifications
// work reliably when Android backgrounds the WebView.
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const vm = require('node:vm');

const scriptPath = path.resolve(
  __dirname,
  '../app/src/main/java/app/codeg/android/shell/web/VisibilityScript.kt',
);
const source = readFileSync(scriptPath, 'utf8');
const match = source.match(/internal val visibilityScript = """([\s\S]*?)"""\.trimIndent\(\)/);
assert.ok(match, 'Expected visibilityScript Kotlin raw string');
const visibilityScript = match[1];

function createSandbox({ nativeHidden = false, nativeFocused = true, topFrame = true } = {}) {
  const docEvents = [];
  const winEvents = [];
  const DocumentProto = {
    hasFocus() { return nativeFocused; },
  };
  Object.defineProperty(DocumentProto, 'hidden', {
    configurable: true,
    get() { return nativeHidden; },
  });
  Object.defineProperty(DocumentProto, 'visibilityState', {
    configurable: true,
    get() { return nativeHidden ? 'hidden' : 'visible'; },
  });
  const document = Object.create(DocumentProto);
  document.dispatchEvent = (event) => { docEvents.push(event.type); return true; };

  const windowObj = {
    document,
    Document: { prototype: DocumentProto },
    Event: class Event {
      constructor(type, init) { this.type = type; this.bubbles = Boolean(init && init.bubbles); }
    },
    dispatchEvent: (event) => { winEvents.push(event.type); return true; },
  };
  windowObj.window = windowObj;
  windowObj.top = topFrame ? windowObj : {};
  return { sandbox: vm.createContext(windowObj), document, windowObj, docEvents, winEvents };
}

test('visibility script synchronizes hidden, visibilityState, hasFocus, and events', () => {
  const { sandbox, document, windowObj, docEvents, winEvents } = createSandbox();
  vm.runInContext(visibilityScript, sandbox);

  assert.equal(document.hidden, false);
  assert.equal(document.visibilityState, 'visible');
  assert.equal(document.hasFocus(), true);

  windowObj.__codegShellSetHidden(true);
  assert.equal(document.hidden, true);
  assert.equal(document.visibilityState, 'hidden');
  assert.equal(document.hasFocus(), false);
  assert.deepEqual(docEvents, ['visibilitychange']);
  assert.deepEqual(winEvents, ['blur']);

  // Redundant call is a no-op.
  windowObj.__codegShellSetHidden(true);
  assert.deepEqual(docEvents, ['visibilitychange']);
  assert.deepEqual(winEvents, ['blur']);

  windowObj.__codegShellSetHidden(false);
  assert.equal(document.hidden, false);
  assert.equal(document.visibilityState, 'visible');
  assert.equal(document.hasFocus(), true);
  assert.deepEqual(docEvents, ['visibilitychange', 'visibilitychange']);
  assert.deepEqual(winEvents, ['blur', 'focus']);
});

test('visibility script preserves real unfocused state while foregrounded and skips child frames', () => {
  const fgUnfocused = createSandbox({ nativeHidden: false, nativeFocused: false });
  vm.runInContext(visibilityScript, fgUnfocused.sandbox);
  assert.equal(fgUnfocused.document.hasFocus(), false);

  const child = createSandbox({ topFrame: false });
  vm.runInContext(visibilityScript, child.sandbox);
  assert.equal(child.windowObj.__codegShellVisibilityInstalled, undefined);
  assert.equal(child.windowObj.__codegShellSetHidden, undefined);
});
