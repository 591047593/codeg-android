'use strict';

// Run with Node 22: node --test scripts/test_native_shell.cjs
// Verifies NativeShellScript exposes window.__CODEG_MOBILE__ and routes
// same-origin /__codeg_native/v1/* fetch calls to CodegShellNative while
// isolating foreign origins, child frames, and normal API requests.
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const vm = require('node:vm');

const scriptPath = path.resolve(
  __dirname,
  '../app/src/main/java/app/codeg/android/shell/server/NativeShellScript.kt',
);
const source = readFileSync(scriptPath, 'utf8');
const raw = source.match(/return """([\s\S]*?)"""\.trimIndent\(\)/);
assert.ok(raw, 'Expected nativeShellScript Kotlin raw string');
const template = raw[1];

function buildScript(origin, token) {
  return template
    .replace(/\$originJson/g, () => JSON.stringify(origin))
    .replace(/\$tokenJson/g, () => JSON.stringify(token));
}

function createPage({
  url = 'https://codeg.test/mobile',
  topFrame = true,
  bridge = null,
} = {}) {
  const passthrough = [];
  const fallbackFetch = async (input, init) => {
    passthrough.push({ input, init });
    return new Response('{"upstream":true}', {
      status: 200,
      headers: { 'content-type': 'application/json' },
    });
  };
  const parsed = new URL(url);
  const win = {
    location: { href: parsed.href, origin: parsed.origin, pathname: parsed.pathname },
    URL,
    Response,
    Request,
    Headers,
    fetch: fallbackFetch,
    CodegShellNative: bridge,
  };
  win.window = win;
  win.top = topFrame ? win : {};
  return { sandbox: vm.createContext(win), win, passthrough };
}

test('native shell exposes __CODEG_MOBILE__ and handles info, switcher, haptic, and open-external', async () => {
  const calls = [];
  const bridge = {
    info: (token) => {
      calls.push(['info', token]);
      return JSON.stringify({
        contract: 1,
        app: { version: '1.1.205', platform: 'android' },
        host: { id: 'srv-1', name: 'Office Mac' },
        route: 'direct',
        features: ['switcher', 'haptics', 'open-external', 'reconnect'],
      });
    },
    openSwitcher: (token) => { calls.push(['switcher', token]); return true; },
    relogin: (token) => { calls.push(['relogin', token]); return true; },
    reconnect: (token) => { calls.push(['reconnect', token]); return true; },
    haptic: (token, kind) => { calls.push(['haptic', token, kind]); return true; },
    openExternal: (token, url) => { calls.push(['openExternal', token, url]); return true; },
  };
  const { sandbox, win, passthrough } = createPage({ bridge });
  const storage = new Map([['codeg_token', 'stale-token'], ['codeg_proxy_auth', '1']]);
  win.localStorage = {
    getItem: (k) => (storage.has(k) ? storage.get(k) : null),
    removeItem: (k) => storage.delete(k),
  };
  vm.runInContext(buildScript('https://codeg.test', 'secret-1'), sandbox);

  assert.equal(win.__CODEG_MOBILE__, true);
  assert.equal(win.__codegNativeToken, undefined, 'Token must remain inside closure');

  const infoRes = await win.fetch('/__codeg_native/v1/info', { credentials: 'same-origin' });
  assert.equal(infoRes.status, 200);
  const info = await infoRes.json();
  assert.equal(info.host.name, 'Office Mac');
  assert.deepEqual(info.features, ['switcher', 'haptics', 'open-external', 'reconnect']);

  const switchRes = await win.fetch('/__codeg_native/v1/switcher', { method: 'POST' });
  assert.equal(switchRes.status, 204);

  const revokedRes = await win.fetch('/__codeg_native/v1/switcher?reason=revoked', { method: 'POST' });
  assert.equal(revokedRes.status, 204);
  assert.equal(storage.has('codeg_token'), false);
  assert.equal(storage.has('codeg_proxy_auth'), false);

  const reconnectRes = await win.fetch('/__codeg_native/v1/reconnect', { method: 'POST' });
  assert.equal(reconnectRes.status, 204);

  const hapticRes = await win.fetch('/__codeg_native/v1/haptic', {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ kind: 'success' }),
  });
  assert.equal(hapticRes.status, 204);

  const extRes = await win.fetch('/__codeg_native/v1/open-external', {
    method: 'POST',
    headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ url: 'https://example.com/docs' }),
  });
  assert.equal(extRes.status, 204);

  const unsupported = await win.fetch('/__codeg_native/v1/push');
  assert.equal(unsupported.status, 404);

  // Ordinary server API requests and cross-origin URLs pass through untouched.
  const apiRes = await win.fetch('/api/health', { method: 'POST' });
  assert.equal(apiRes.status, 200);
  assert.equal(passthrough.length, 1);
  assert.equal(passthrough[0].input, '/api/health');

  // Reinjection rotates the closure secret without double-wrapping fetch.
  vm.runInContext(buildScript('https://codeg.test', 'secret-2'), sandbox);
  await win.fetch('/__codeg_native/v1/switcher', { method: 'POST' });

  assert.deepEqual(calls, [
    ['info', 'secret-1'],
    ['switcher', 'secret-1'],
    ['relogin', 'secret-1'],
    ['reconnect', 'secret-1'],
    ['haptic', 'secret-1', 'success'],
    ['openExternal', 'secret-1', 'https://example.com/docs'],
    ['switcher', 'secret-2'],
  ]);
});

test('native shell isolates foreign origins and child frames', async () => {
  const foreign = createPage({ url: 'https://evil.test/mobile' });
  vm.runInContext(buildScript('https://codeg.test', 'secret'), foreign.sandbox);
  assert.equal(foreign.win.__CODEG_MOBILE__, undefined);
  assert.equal(foreign.win.__codegNativeFetchInstalled, undefined);

  const child = createPage({ url: 'https://codeg.test/mobile', topFrame: false });
  vm.runInContext(buildScript('https://codeg.test', 'secret'), child.sandbox);
  assert.equal(child.win.__CODEG_MOBILE__, undefined);
  assert.equal(child.win.__codegNativeFetchInstalled, undefined);
});
