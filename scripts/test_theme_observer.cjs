'use strict';

// Run with Node 22: node --test scripts/test_theme_observer.cjs
// Executes the Kotlin-embedded theme observer in a real Chromium and verifies
// that colors applied through <html data-theme> / <html data-workspace-bg>
// reach the native status-bar bridge. codeg web (v0.54) sets both attributes;
// watching only class/style would leave the system bars stale.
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
  '../app/src/main/java/app/codeg/android/shell/display/DisplayFeature.kt');
let server;
let profile;
let browserSocketUrl;
let browserProcess;
let results;

function browserFixture(injection) {
  const encoded = JSON.stringify(injection).replaceAll('<', '\\u003c');
  return `<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
  <style>
    html, body { margin: 0; }
    body { background: rgb(255, 255, 255); }
    [data-theme="red"] body { background: rgb(255, 0, 0); }
    [data-workspace-bg="on"] body { background: rgb(0, 128, 0); }
  </style></head><body><script>
  const injection = ${encoded};
  const checks = [];
  const check = (name, actual, expected) => checks.push({ name, actual, expected });
  const reports = [];
  const reports2 = [];
  window.CodegShellDisplay = {
    report(token, r, g, b) {
      if (token !== 'test-token') return;
      reports.push([r, g, b]);
      reports2.push([r, g, b]);
    }
  };
  const nextFrame = () => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
  const report = result => fetch('/results', { method: 'POST', body: JSON.stringify(result) });
  (async () => {
    new Function(injection)();
    await nextFrame();
    check('initial body background reported', reports.at(-1), [255, 255, 255]);
    reports.length = 0;
    document.documentElement.setAttribute('data-theme', 'red');
    await nextFrame();
    check('data-theme change reports the new background', reports.at(-1), [255, 0, 0]);
    reports.length = 0;
    document.documentElement.setAttribute('data-workspace-bg', 'on');
    await nextFrame();
    check('data-workspace-bg change reports the new background', reports.at(-1), [0, 128, 0]);
    reports.length = 0;
    document.documentElement.setAttribute('data-unrelated', 'x');
    await nextFrame();
    check('unrelated attributes stay quiet', reports.length, 0);
    check('token is passed through the bridge', reports2.length > 0, true);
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
  const raw = source.match(/themeObserver\(quotedToken: String\): String = """([\s\S]*?)"""\.trimIndent\(\)/);
  assert.ok(raw, 'Expected the actual themeObserver Kotlin raw string.');
  const injection = raw[1].replace('$quotedToken', () => JSON.stringify('test-token'));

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
    res.end(browserFixture(injection));
  });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));

  profile = await fs.mkdtemp(path.join(os.tmpdir(), 'codeg-theme-observer-'));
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

test('theme observer follows data-theme and workspace-background changes', () => {
  for (const check of results) assert.deepEqual(check.actual, check.expected, check.name);
});