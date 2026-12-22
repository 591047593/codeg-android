package app.codeg.android.shell.server

import org.json.JSONObject

/**
 * Exposes the Codeg v0.57 `/mobile` native shell contract on the selected
 * server's top-level document:
 * - Marks `window.__CODEG_MOBILE__ = true` so `/mobile` renders the native
 *   "Switch computer" action in Settings and enables feature negotiation.
 * - Intercepts same-origin `fetch('/__codeg_native/v1/...')` calls and routes
 *   them to `CodegShellNative` using an unguessable per-document token.
 *
 * Only capabilities listed in `/info` (`switcher`, `haptics`, `open-external`)
 * are advertised, leaving downloads, theme syncing, and notifications to the
 * shell's dedicated features without conflict.
 */
internal fun nativeShellScript(origin: String, token: String): String {
    val originJson = JSONObject.quote(origin)
    val tokenJson = JSONObject.quote(token)
    return """
        (() => {
          if (window !== window.top) return;
          let expectedOrigin;
          try { expectedOrigin = new URL($originJson).origin; } catch (_) { return; }
          if (location.origin !== expectedOrigin) return;
          const secret = $tokenJson;
          window.__CODEG_MOBILE__ = true;
          const PREFIX = '/__codeg_native/v1/';
          const jsonResponse = (status, body) => new Response(
            body == null ? null : JSON.stringify(body),
            {
              status,
              headers: body == null
                ? { 'cache-control': 'no-store' }
                : { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' },
            },
          );
          const readBody = async (input, init) => {
            if (init && typeof init.body === 'string') return init.body;
            if (typeof Request !== 'undefined' && input instanceof Request) {
              try { return await input.clone().text(); } catch (_) { return ''; }
            }
            return '';
          };
          const handleNative = (endpoint, method, input, init) => {
            const bridge = window.CodegShellNative;
            if (!bridge) return null;
            if (endpoint === 'info' && method === 'GET') {
              try {
                const raw = bridge.info(secret);
                if (raw) {
                  return Promise.resolve(new Response(raw, {
                    status: 200,
                    headers: { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' },
                  }));
                }
              } catch (_) {}
              return Promise.resolve(jsonResponse(503, { error: 'unavailable' }));
            }
            if (endpoint === 'switcher' && method === 'POST') {
              try {
                const ok = bridge.openSwitcher(secret);
                return Promise.resolve(ok ? jsonResponse(204, null) : jsonResponse(403, { error: 'denied' }));
              } catch (_) {
                return Promise.resolve(jsonResponse(500, { error: 'failed' }));
              }
            }
            if (endpoint === 'haptic' && method === 'POST') {
              return readBody(input, init).then((text) => {
                let kind = 'light';
                try {
                  const parsed = JSON.parse(text || '{}');
                  if (parsed && typeof parsed.kind === 'string') kind = parsed.kind;
                } catch (_) {}
                try { bridge.haptic(secret, kind); } catch (_) {}
                return jsonResponse(204, null);
              });
            }
            if (endpoint === 'open-external' && method === 'POST') {
              return readBody(input, init).then((text) => {
                let target = '';
                try {
                  const parsed = JSON.parse(text || '{}');
                  if (parsed && typeof parsed.url === 'string') target = parsed.url;
                } catch (_) {}
                if (!target) return jsonResponse(400, { error: 'missing_url' });
                try {
                  const ok = bridge.openExternal(secret, target);
                  return ok ? jsonResponse(204, null) : jsonResponse(400, { error: 'rejected' });
                } catch (_) {
                  return jsonResponse(500, { error: 'failed' });
                }
              });
            }
            return Promise.resolve(jsonResponse(404, { error: 'not_supported' }));
          };
          window.__codegNativeHandle = handleNative;
          if (window.__codegNativeFetchInstalled) return;
          const nativeFetch = typeof window.fetch === 'function' ? window.fetch.bind(window) : null;
          if (!nativeFetch) return;
          window.fetch = function(input, init) {
            let url;
            let method = 'GET';
            try {
              const rawUrl = typeof input === 'string'
                ? input
                : (input && typeof input.url === 'string' ? input.url : String(input));
              url = new URL(rawUrl, location.href);
              method = String((init && init.method) || (input && input.method) || 'GET').toUpperCase();
            } catch (_) {
              return nativeFetch(input, init);
            }
            if (url.origin !== expectedOrigin || !url.pathname.startsWith(PREFIX)) {
              return nativeFetch(input, init);
            }
            const handled = typeof window.__codegNativeHandle === 'function'
              ? window.__codegNativeHandle(url.pathname.slice(PREFIX.length), method, input, init)
              : null;
            return handled || nativeFetch(input, init);
          };
          window.__codegNativeFetchInstalled = true;
        })();
    """.trimIndent()
}
