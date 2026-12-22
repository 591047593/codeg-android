'use strict';

// Run with Node 22: node --test scripts/test_mobile_frame.cjs
// Executes the Kotlin-embedded mobile-frame script in a real Chromium against
// the web root's compiled safe-area markup (Tailwind escapes the class as
// `pt-\[env\(safe-area-inset-top\)\]`). Headless Chromium reports no env()
// insets, which is exactly the WebView-on-landscape case the shell fills.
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
  '../app/src/main/java/app/codeg/android/shell/display/MobileFrame.kt');
let server;
let profile;
let browserSocketUrl;
let browserProcess;
let results;

// Mirrors the compiled web root: one frame that pads with env() and an inner
// element that also pads (it must not be mistaken for the root).
const fixtureCss = `
  html, body { margin: 0; }
  [data-codeg-shell-frame] { transition: padding-bottom 220ms ease; }
  .pt-\\[env\\(safe-area-inset-top\\)\\] { padding-top: env(safe-area-inset-top); }
  .pr-\\[env\\(safe-area-inset-right\\)\\] { padding-right: env(safe-area-inset-right); }
  .pb-\\[env\\(safe-area-inset-bottom\\)\\] { padding-bottom: env(safe-area-inset-bottom); }
  .pl-\\[env\\(safe-area-inset-left\\)\\] { padding-left: env(safe-area-inset-left); }
  .inner { padding: 8px; }
`;

// Real Tailwind HTML class tokens are unescaped; CSS selectors escape brackets.
const ROOT_CLASS = 'fixed inset-0 flex flex-col pt-[env(safe-area-inset-top)] pr-[env(safe-area-inset-right)] pb-[env(safe-area-inset-bottom)] pl-[env(safe-area-inset-left)]';

function browserFixture(injection) {
  const encoded = JSON.stringify(injection).replaceAll('<', '\\u003c');
  return `<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
  <style>${fixtureCss}</style></head><body>
  <div id="root" class="${ROOT_CLASS}"><div class="inner" id="inner">content</div></div>
  <script>
  const injection = ${encoded};
  const checks = [];
  const check = (name, actual, expected) => checks.push({ name, actual, expected });
  const root = () => document.getElementById('root');
  const inner = () => document.getElementById('inner');
  const pad = (el, side) => getComputedStyle(el)['padding' + side];
  const style = () => document.getElementById('codeg-shell-mobile-frame');
  const report = result => fetch('/results', { method: 'POST', body: JSON.stringify(result) });
  (async () => {
    let kbEvents = 0;
    window.addEventListener('codeg:shell-keyboard', () => { kbEvents += 1; });
    new Function(injection)();
    check('root marked', root().hasAttribute('data-codeg-shell-frame'), true);
    check('inner untouched', inner().hasAttribute('data-codeg-shell-frame'), false);
    check('left symmetric', pad(root(), 'Left'), '12px');
    check('right symmetric', pad(root(), 'Right'), '12px');
    check('shell contract exposed', window.__codegShell && window.__codegShell.platform, 'android');
    check('shell keyboard inset reported', window.__codegShell && window.__codegShell.keyboardInset, 40);
    check('shell keyboard event fired once', kbEvents, 1);
    check('native safe left css var set', document.documentElement.style.getPropertyValue('--native-safe-left'), '12px');
    check('native safe bottom css var set', document.documentElement.style.getPropertyValue('--native-safe-bottom'), '40px');
    // The inset eases for 220ms; the fixture reads the settled value.
    await new Promise((resolve) => setTimeout(resolve, 300));
    check('bottom includes ime', pad(root(), 'Bottom'), '40px');
    check('top left to the web', pad(root(), 'Top'), '0px');
    check('inner padding kept', pad(inner(), 'Left'), '8px');
    check('one stylesheet', document.querySelectorAll('#codeg-shell-mobile-frame').length, 1);
    check('bottom padding eases', getComputedStyle(root()).transitionProperty, 'padding-bottom');
    check('easing honours reduced motion', style().textContent.includes('prefers-reduced-motion'), true);

    // A web remount loses the inline paddings; the bridge puts them back.
    const calls = [];
    window.CodegShellFrame = { apply: () => calls.push(1) };
    new Function(injection.replaceAll("'12'", "'16'"))();
    check('reapply restores the padding after a remount', pad(root(), 'Left'), '16px');
    check('rebinding happens once', (() => { window.__codegShellFrameBound = false; new Function(injection)(); new Function(injection)(); return window.__codegShellFrameBound; })(), true);

    // Zero residual insets (container already padded by Compose) clear inline overrides without double padding.
    new Function(injection.replaceAll("'12'", "'0'").replaceAll("'40'", "'0'"))();
    check('zero insets clear shell marker', root().hasAttribute('data-codeg-shell-frame'), false);
    check('zero insets update shell keyboardInset to 0', window.__codegShell.keyboardInset, 0);
    check('zero insets emit shell keyboard event on change', kbEvents, 2);
    check('zero insets clear inline padding-bottom', root().style.paddingBottom, '');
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
  const raw = source.match(/return """([\s\S]*?)"""\.trimIndent\(\)/);
  assert.ok(raw, 'Expected the actual mobileFrameScript Kotlin raw string.');
  const injection = raw[1]
    .replace('${side}', () => '12')
    .replace('${bottom}', () => '40');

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

  profile = await fs.mkdtemp(path.join(os.tmpdir(), 'codeg-mobile-frame-'));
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

test('mobile frame mirrors side insets and carries the keyboard inset', () => {
  for (const check of results) assert.deepEqual(check.actual, check.expected, check.name);
});
