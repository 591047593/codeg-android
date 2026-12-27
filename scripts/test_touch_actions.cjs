'use strict';

// Run with Node 22: node --test scripts/test_touch_actions.cjs
// Executes the Kotlin-embedded touch-action stylesheet in a real Chromium
// against a fixture of codeg web's hover-only controls. The touch capability is
// stubbed at matchMedia, as the phone WebView reports it; the browser's own
// pointer media does not need emulation.
const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const { existsSync } = require('node:fs');
const fs = require('node:fs/promises');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const { before, after, test } = require('node:test');
const { setTimeout: delay } = require('node:timers/promises');

const scriptPath = path.resolve(__dirname,
  '../app/src/main/java/app/codeg/android/shell/display/TouchActions.kt');
let server;
let profile;
let browserSocketUrl;
let browserProcess;
let results;

const fixtureCss = `
  .opacity-0 { opacity: 0; }
  .opacity-50 { opacity: .5; }
  .pointer-events-none { pointer-events: none; }
`;

function frameFixture(injection) {
  const encoded = JSON.stringify(injection).replaceAll('<', '\\u003c');
  return `<!doctype html><html><head></head><body><script>
    window.matchMedia = query => ({
      matches: query === '(hover: none)' || query === '(pointer: coarse)',
      media: query, addListener() {}, removeListener() {},
      addEventListener() {}, removeEventListener() {}, dispatchEvent() { return false; }
    });
    new Function(${encoded})();
  </script></body></html>`;
}

function browserFixture(injection) {
  const encoded = JSON.stringify(injection).replaceAll('<', '\\u003c');
  return `<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
  <style>${fixtureCss}</style></head><body>
  <button id="edit" class="opacity-0 group-hover/user-msg:opacity-100 transition-opacity">edit</button>
  <button id="copy" class="opacity-0 group-hover/user-msg:opacity-100">copy</button>
  <button id="assistant" class="pointer-events-none absolute opacity-0 group-hover/msg:opacity-100 group-hover/msg:pointer-events-auto">assistant</button>
  <button id="tab" class="opacity-0 group-hover/filetab:opacity-100 group-hover/filetab:pointer-events-auto">tab</button>
  <button id="half" class="opacity-50 group-hover/user-msg:opacity-100">half</button>
  <button id="plain" class="opacity-0">plain</button>
  <button id="disabled" class="disabled:opacity-0 group-hover/row:opacity-100">disabled</button>
  <kbd id="shortcut" class="opacity-0 group-hover:opacity-100">Ctrl K</kbd>
  <span id="decorative" aria-hidden="true" class="opacity-0 group-hover:opacity-100"></span>
  <div data-slot="settings-slot">
    <button id="settings" aria-controls="panel" aria-haspopup="dialog">Agent</button>
  </div>
  <div id="panel" data-slot="popover-content" data-state="open">
    <div id="rail" role="group" aria-label="Agents"></div>
    <button id="model" data-roving>Model</button>
  </div>
  <button id="unrelated" data-roving>Other</button>
  <script>
  const injection = ${encoded};
  const checks = [];
  const check = (name, actual, expected) => checks.push({ name, actual, expected });
  const touch = on => {
    window.matchMedia = query => ({
      matches: on && (query === '(hover: none)' || query === '(pointer: coarse)'),
      media: query, addListener() {}, removeListener() {},
      addEventListener() {}, removeEventListener() {}, dispatchEvent() { return false; }
    });
  };
  const style = () => document.getElementById('codeg-shell-touch-actions');
  const install = () => new Function(injection)();
  const report = result => fetch('/results', { method: 'POST', body: JSON.stringify(result) });
  const computed = (id, property) => getComputedStyle(document.getElementById(id))[property];
  (async () => {
    touch(true);
    install(); install();
    check('touch style added', !!style(), true);
    check('repeated install keeps one style', document.querySelectorAll('#codeg-shell-touch-actions').length, 1);
    check('touch marker set', document.documentElement.hasAttribute('data-codeg-shell-touch'), true);
    check('user edit action visible', computed('edit', 'opacity'), '1');
    check('user copy action visible', computed('copy', 'opacity'), '1');
    check('assistant action visible', computed('assistant', 'opacity'), '1');
    check('assistant action tappable', computed('assistant', 'pointerEvents'), 'auto');
    check('tab close visible', computed('tab', 'opacity'), '1');
    check('plain opacity-0 stays hidden', computed('plain', 'opacity'), '0');
    check('opacity-50 action not forced', computed('half', 'opacity'), '0.5');
    check('disabled variant not selected', document.getElementById('disabled').matches('[class~="opacity-0"][class*="group-hover"]'), false);
    check('keyboard hint not revealed', computed('shortcut', 'opacity'), '0');
    check('aria-hidden decoration not revealed', computed('decorative', 'opacity'), '0');
    check('style targets the marker', style().textContent.includes('[data-codeg-shell-touch] [class~="opacity-0"][class*="group-hover"]'), true);
    check('style excludes keyboard and aria-hidden chrome', style().textContent.includes(':not(kbd):not([aria-hidden="true"])'), true);

    const open = async path => {
      history.replaceState(null, '', path);
      document.getElementById('settings').click();
      await new Promise(requestAnimationFrame);
    };
    const reload = () => document.querySelector('[data-codeg-reload-agents]');
    const rail = document.getElementById('rail');
    await open('/mobile?v=conv&id=1');
    check('existing session unchanged', !!reload(), false);
    await open('/workspace?v=new');
    check('desktop page unchanged', !!reload(), false);
    rail.dataset.slot = 'settings-no-agents';
    await open('/mobile?v=new&chat=1');
    check('no enabled agents state unchanged', !!reload(), false);
    delete rail.dataset.slot;
    await open('/mobile?v=new&chat=1');
    await open('/mobile?v=new&folderId=1');
    check('single reload action for empty rail', document.querySelectorAll('[data-codeg-reload-agents]').length, 1);
    check('localized reload label', reload().textContent, 'Reload agents');
    let refreshes = 0;
    window.addEventListener('focus', event => { if (!event.isTrusted) refreshes++; });
    reload().click();
    reload().click();
    check('double tap requests one registry refresh', refreshes, 1);
    const agent = document.createElement('button');
    agent.dataset.slot = 'settings-agent';
    rail.appendChild(agent);
    check('reload hidden after agent recovery', getComputedStyle(reload()).display, 'none');
    check('touch agent height', getComputedStyle(agent).minHeight, '40px');
    check('touch model height', computed('model', 'minHeight'), '40px');
    check('unrelated control unchanged', computed('unrelated', 'minHeight') === '40px', false);
    reload().remove();
    await open('/mobile?v=new&folderId=1');
    check('healthy picker unchanged', !!reload(), false);

    const frame = document.createElement('iframe');
    const loaded = new Promise(resolve => { frame.onload = resolve; });
    frame.src = '/frame';
    document.body.appendChild(frame);
    await loaded;
    check('child frame is untouched', !!frame.contentDocument.getElementById('codeg-shell-touch-actions'), false);
    check('child frame marker is untouched', frame.contentDocument.documentElement.hasAttribute('data-codeg-shell-touch'), false);
    frame.remove();

    style().remove();
    document.documentElement.removeAttribute('data-codeg-shell-touch');
    touch(false);
    install();
    check('non-touch adds no style', !!style(), false);
    check('non-touch leaves no marker', document.documentElement.hasAttribute('data-codeg-shell-touch'), false);
    check('non-touch keeps edit hidden', computed('edit', 'opacity'), '0');
    await report({ checks });
  })().catch(error => report({ error: error.stack }));
  </script></body></html>`;
}

before(async () => {
  const candidates = [process.env.CHROME_BIN,
    'C:/Program Files/Google/Chrome/Application/chrome.exe',
    'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',
    '/usr/bin/google-chrome', '/usr/bin/google-chrome-stable', '/usr/bin/chromium'];
  const browser = candidates.find(value => value && existsSync(value));
  assert.ok(browser, 'Set CHROME_BIN to an installed Chromium browser; this test never downloads one.');
  const source = await fs.readFile(scriptPath, 'utf8');
  const raw = source.match(/=\s*"""([\s\S]*?)"""\.trimIndent\(\)/);
  assert.ok(raw, 'Expected the actual touchActionsScript Kotlin raw string.');
  const injection = raw[1].replace('$quotedRetryAgents', JSON.stringify('Reload agents'));

  let fixtureResult;
  server = http.createServer(async (req, res) => {
    if (req.method === 'POST' && req.url === '/results') {
      try {
        let body = '';
        for await (const chunk of req) {
          body += chunk;
          if (body.length > 64 * 1024) throw new Error('Fixture report is too large');
        }
        fixtureResult = JSON.parse(body);
        res.writeHead(204).end();
      } catch (error) {
        fixtureResult = { error: error.message };
        res.writeHead(400).end();
      }
      return;
    }
    res.setHeader('Content-Type', 'text/html; charset=utf-8');
    res.end(req.url === '/frame' ? frameFixture(injection) : browserFixture(injection));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));

  profile = await fs.mkdtemp(path.join(os.tmpdir(), 'codeg-touch-actions-'));
  const args = ['--headless=new', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
    '--disable-background-networking', '--disable-component-update', '--disable-sync',
    '--disable-dev-shm-usage', '--window-size=390,844', '--remote-debugging-port=0',
    '--user-data-dir=' + profile, 'http://127.0.0.1:' + server.address().port];
  if (process.platform === 'linux' && process.getuid?.() === 0) args.unshift('--no-sandbox');
  browserProcess = spawn(browser, args, { stdio: 'ignore' });
  let launchError;
  browserProcess.on('error', error => { launchError = error; });

  const deadline = Date.now() + 30000;
  while (Date.now() < deadline) {
    if (launchError) throw launchError;
    if (!browserSocketUrl) {
      try {
        const [port, browserPath] = (await fs.readFile(path.join(profile, 'DevToolsActivePort'), 'utf8')).trim().split(/\r?\n/);
        browserSocketUrl = 'ws://127.0.0.1:' + port + browserPath;
      } catch {}
    }
    if (fixtureResult && browserSocketUrl) break;
    await delay(100);
  }
  assert.ok(fixtureResult, 'Browser fixture did not report within 30 seconds.');
  assert.ifError(fixtureResult.error);
  results = fixtureResult.checks;
});

after(async () => {
  if (browserSocketUrl) {
    await new Promise((resolve, reject) => {
      const socket = new WebSocket(browserSocketUrl);
      const timer = setTimeout(() => { socket.close(); reject(new Error('Could not close the owned browser')); }, 5000);
      socket.addEventListener('open', () => socket.send(JSON.stringify({ id: 1, method: 'Browser.close' })));
      socket.addEventListener('close', () => { clearTimeout(timer); resolve(); });
      socket.addEventListener('error', error => { clearTimeout(timer); reject(error); });
    });
  } else if (browserProcess && browserProcess.exitCode === null) {
    browserProcess.kill();
  }
  if (server) await new Promise(resolve => server.close(resolve));
  if (profile) await fs.rm(profile, { recursive: true, force: true, maxRetries: 20, retryDelay: 200 });
});

test('touch devices reveal hover-only message and card actions', () => {
  const names = [
    'touch style added', 'repeated install keeps one style', 'touch marker set',
    'user edit action visible', 'user copy action visible',
    'assistant action visible', 'assistant action tappable',
    'tab close visible', 'plain opacity-0 stays hidden',
    'opacity-50 action not forced', 'disabled variant not selected',
    'keyboard hint not revealed', 'aria-hidden decoration not revealed',
    'style targets the marker', 'style excludes keyboard and aria-hidden chrome',
  ];
  for (const name of names) {
    const check = results.find(result => result.name === name);
    assert.ok(check, 'Missing check: ' + name);
    assert.deepEqual(check.actual, check.expected, name);
  }
});

test('mobile drafts can refresh an empty agent rail without reloading the page', () => {
  for (const name of [
    'existing session unchanged', 'desktop page unchanged', 'no enabled agents state unchanged',
    'single reload action for empty rail', 'localized reload label', 'double tap requests one registry refresh',
    'reload hidden after agent recovery', 'touch agent height', 'touch model height',
    'unrelated control unchanged', 'healthy picker unchanged',
  ]) {
    const check = results.find(result => result.name === name);
    assert.ok(check, 'Missing check: ' + name);
    assert.deepEqual(check.actual, check.expected, name);
  }
});

test('child frames and non-touch devices are untouched', () => {
  const names = [
    'child frame is untouched', 'child frame marker is untouched',
    'non-touch adds no style', 'non-touch leaves no marker',
    'non-touch keeps edit hidden',
  ];
  for (const name of names) {
    const check = results.find(result => result.name === name);
    assert.ok(check, 'Missing check: ' + name);
    assert.deepEqual(check.actual, check.expected, name);
  }
});
