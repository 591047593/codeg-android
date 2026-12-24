'use strict';

// Run with Node 22: node --test scripts/test_back_navigation.cjs
// Verifies BackScript integrates with `/mobile` (`codeg:native-back` for
// history-backed image previews/drawers and sub-screens) while keeping Escape
// dismissal for menus/popovers and legacy `/workspace` routes.
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const vm = require('node:vm');

const scriptPath = path.resolve(
  __dirname,
  '../app/src/main/java/app/codeg/android/shell/nav/BackScript.kt',
);
const source = readFileSync(scriptPath, 'utf8');

function extractConst(name) {
  const match = source.match(new RegExp(`private const val ${name} =([\\s\\S]*?)(?=\\n\\n|private const val|internal val)`));
  assert.ok(match, `Missing const ${name}`);
  return [...match[1].matchAll(/"((?:\\.|[^"\\])*)"/g)]
    .map(m => JSON.parse(`"${m[1]}"`))
    .join('');
}

const TRANSIENT = extractConst('TRANSIENT_LAYER_SELECTOR');
const DIALOG = extractConst('DIALOG_LAYER_SELECTOR');
const LAYER = `${TRANSIENT},${DIALOG}`;

function extractScript(name) {
  const match = source.match(new RegExp(`internal val ${name} = """([\\s\\S]*?)"""\\.trimIndent\\(\\)`));
  assert.ok(match, `Missing script ${name}`);
  return match[1]
    .replaceAll('${quote(TRANSIENT_LAYER_SELECTOR)}', JSON.stringify(TRANSIENT))
    .replaceAll('${quote(DIALOG_LAYER_SELECTOR)}', JSON.stringify(DIALOG))
    .replaceAll('${quote(LAYER_SELECTOR)}', JSON.stringify(LAYER));
}

const dismissLayerScript = extractScript('dismissLayerScript');
const escapeDialogFallbackScript = extractScript('escapeDialogFallbackScript');

function makeEl({ role = null, slot = null, state = 'open', closedAttr = false, visible = true } = {}) {
  const attrs = new Map();
  if (role) attrs.set('role', role);
  if (slot) attrs.set('data-slot', slot);
  if (state != null) attrs.set('data-state', state);
  if (closedAttr) attrs.set('data-closed', '');
  return {
    hidden: !visible,
    getAttribute: (k) => attrs.get(k) ?? null,
    hasAttribute: (k) => attrs.has(k),
    getClientRects: () => (visible ? [{ width: 100, height: 100 }] : []),
    matchesSingle(sel) {
      const m = sel.match(/^\[([^=\]]+)="([^"]*)"\]$/);
      if (!m) return false;
      return attrs.get(m[1]) === m[2];
    },
  };
}

function runBack({ url, elements = [], historyState = null, script = dismissLayerScript }) {
  const parsed = new URL(url);
  const escaped = [];
  const nativeBackEvents = [];
  const body = {
    dispatchEvent(event) {
      escaped.push(event);
      return true;
    },
  };
  const document = {
    activeElement: null,
    body,
    querySelectorAll(selector) {
      const parts = selector.split(',').map(s => s.trim()).filter(Boolean);
      return elements.filter(el => parts.some(part => el.matchesSingle(part)));
    },
  };
  const win = {
    location: { pathname: parsed.pathname, search: parsed.search },
    history: { state: historyState },
    document,
    URLSearchParams,
    getComputedStyle: () => ({ visibility: 'visible' }),
    KeyboardEvent: class KeyboardEvent {
      constructor(type, init) { this.type = type; Object.assign(this, init); }
    },
    Event: class Event {
      constructor(type, init) { this.type = type; Object.assign(this, init); }
    },
    dispatchEvent(event) {
      nativeBackEvents.push(event.type);
      return true;
    },
  };
  win.window = win;
  const result = vm.runInContext(script, vm.createContext(win));
  return { result, escaped, nativeBackEvents };
}

test('mobile back closes transient menus via Escape even over a history-backed image preview', () => {
  const { result, escaped, nativeBackEvents } = runBack({
    url: 'https://codeg.test/mobile?tab=conversations&v=conv&id=12',
    elements: [
      makeEl({ role: 'dialog' }),
      makeEl({ slot: 'context-menu-content' }),
    ],
    historyState: { codegBackDismissDepth: 1 },
  });
  assert.equal(result, 'escape');
  assert.equal(escaped.length, 1);
  assert.equal(escaped[0].key, 'Escape');
  assert.deepEqual(nativeBackEvents, []);
});

test('mobile back dispatches codeg:native-back for history-backed image preview and drawers', () => {
  const { result, escaped, nativeBackEvents } = runBack({
    url: 'https://codeg.test/mobile?tab=conversations&v=conv&id=12',
    elements: [makeEl({ role: 'dialog' })],
    historyState: { codegBackDismissDepth: 1 },
  });
  assert.equal(result, 'mobile-layer');
  assert.equal(escaped.length, 0);
  assert.deepEqual(nativeBackEvents, ['codeg:native-back']);

  // If a plain dialog stayed open after native-back, fallback sends Escape.
  const fallback = runBack({
    url: 'https://codeg.test/mobile?tab=conversations&v=conv&id=12',
    elements: [makeEl({ role: 'dialog' })],
    script: escapeDialogFallbackScript,
  });
  assert.equal(fallback.result, true);
  assert.equal(fallback.escaped.length, 1);
});

test('mobile back dispatches codeg:native-back for sub-screens and reports mobile-root on tab roots', () => {
  const sub = runBack({
    url: 'https://codeg.test/mobile?tab=conversations&v=conv&id=42',
    historyState: null,
  });
  assert.equal(sub.result, 'mobile-view');
  assert.deepEqual(sub.nativeBackEvents, ['codeg:native-back']);

  const root = runBack({
    url: 'https://codeg.test/mobile?tab=conversations',
    historyState: { codegBackDismissDepth: 1 }, // closed layer leftover
  });
  assert.equal(root.result, 'mobile-root');
  assert.deepEqual(root.nativeBackEvents, []);
});

test('legacy workspace routes keep Escape dismissal and standard history fallback', () => {
  const withDialog = runBack({
    url: 'https://codeg.test/workspace',
    elements: [makeEl({ slot: 'dialog-content' })],
  });
  assert.equal(withDialog.result, 'escape');
  assert.equal(withDialog.escaped.length, 1);

  const plain = runBack({
    url: 'https://codeg.test/workspace',
  });
  assert.equal(plain.result, 'none');
});
