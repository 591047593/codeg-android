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
  fetch,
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
    fetch: fetch ?? fallbackFetch,
    setTimeout,
    WebSocket: class {
      constructor(url) { this.url = url; }
      send(data) { this.sent = data; }
    },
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
  const foreignSend = foreign.win.WebSocket.prototype.send;
  vm.runInContext(buildScript('https://codeg.test', 'secret'), foreign.sandbox);
  assert.equal(foreign.win.WebSocket.prototype.send, foreignSend);
  assert.equal(foreign.win.__CODEG_MOBILE__, undefined);
  assert.equal(foreign.win.__codegNativeFetchInstalled, undefined);

  const child = createPage({ url: 'https://codeg.test/mobile', topFrame: false });
  const childSend = child.win.WebSocket.prototype.send;
  vm.runInContext(buildScript('https://codeg.test', 'secret'), child.sandbox);
  assert.equal(child.win.WebSocket.prototype.send, childSend);
  assert.equal(child.win.__CODEG_MOBILE__, undefined);
  assert.equal(child.win.__codegNativeFetchInstalled, undefined);
});

test('only legacy pings on the selected events socket use the server action field', () => {
  const ping = '{"type":"ping"}';
  for (const origin of ['https://codeg.test', 'http://192.168.1.4:3080']) {
    const { sandbox, win } = createPage({ url: origin + '/mobile' });
    const events = origin.replace(/^http/, 'ws') + '/ws/events';
    const existing = new win.WebSocket(events);
    vm.runInContext(buildScript(origin, 'first'), sandbox);
    const send = win.WebSocket.prototype.send;
    vm.runInContext(buildScript(origin, 'second'), sandbox);
    assert.equal(win.WebSocket.prototype.send, send);
    for (const socket of [existing, new win.WebSocket(events)]) {
      socket.send(ping);
      assert.equal(socket.sent, '{"action":"ping"}');
      for (const frame of ['{"action":"ping"}', '{"action":"attach"}', '{"action":"detach"}',
        '{"type":"ping","extra":1}', new Uint8Array([0, 1])]) {
        socket.send(frame);
        assert.equal(socket.sent, frame);
      }
    }
    for (const url of ['wss://other.test/ws/events', events + '/other', events + '?query=1']) {
      const socket = new win.WebSocket(url);
      socket.send(ping);
      assert.equal(socket.sent, ping);
    }
  }
});

test('a transient registry or agent status failure gets one bounded retry with the original request', async () => {
  for (const failure of [502, 503, 504, 'network']) {
    const input = failure === 503 ? '/api/acp_get_agent_status' : 'https://codeg.test/api/acp_list_agents';
    const init = { method: 'POST', body: '{}', signal: new AbortController().signal };
    const calls = [];
    const { sandbox, win } = createPage({ fetch: async (...args) => {
      calls.push(args);
      if (calls.length > 1) return new Response('[]', { status: failure === 504 ? 504 : 200 });
      if (failure === 'network') throw new TypeError('Failed to fetch');
      return new Response(null, { status: failure });
    } });
    win.setTimeout = resolve => resolve();
    vm.runInContext(buildScript('https://codeg.test', 'secret'), sandbox);
    const response = await win.fetch(input, init);
    assert.equal(response.status, failure === 504 ? 504 : 200);
    assert.deepEqual(calls, [[input, init], [input, init]]);
  }
});

test('no replay of session actions, foreign requests, auth failures or server-managed backoffs', async () => {
  const calls = [];
  let answer = new Response(null, { status: 502 });
  const { sandbox, win } = createPage({ fetch: async input => { calls.push(input); return answer; } });
  win.setTimeout = resolve => resolve();
  vm.runInContext(buildScript('https://codeg.test', 'secret'), sandbox);
  const registry = '/api/acp_list_agents';
  const init = { method: 'POST', body: '{}' };
  const inputs = ['/api/acp_connect', '/api/acp_disconnect', '/api/acp_prompt', '/api/create_chat_dir',
    '/api/acp_set_config_option', 'https://other.test' + registry,
    new Request('https://codeg.test' + registry, init)];
  for (const input of inputs) await win.fetch(input, init);
  assert.deepEqual(calls, inputs);
  await win.fetch(registry, { method: 'GET' });
  assert.equal(calls.length, inputs.length + 1);
  for (const [status, headers] of [[200], [401], [403], [429], [503, { 'Retry-After': '10' }],
    [502, { 'x-codeg-native-error': 'revoked' }], [502, { 'x-codeg-native-unsent': '1' }]]) {
    answer = new Response(null, { status, headers });
    const before = calls.length;
    assert.equal(await win.fetch(registry, init), answer);
    assert.equal(calls.length, before + 1);
  }
});

test('cancelling an agent request during backoff prevents a second attempt', async () => {
  const controller = new AbortController();
  let calls = 0;
  const { sandbox, win } = createPage({ fetch: async () => {
    calls++;
    return new Response(null, { status: 503 });
  } });
  win.setTimeout = resolve => { controller.abort(); resolve(); };
  vm.runInContext(buildScript('https://codeg.test', 'secret'), sandbox);
  const pending = win.fetch('/api/acp_list_agents', { method: 'POST', body: '{}', signal: controller.signal });
  await assert.rejects(pending, { name: 'AbortError' });
  assert.equal(calls, 1);
});
