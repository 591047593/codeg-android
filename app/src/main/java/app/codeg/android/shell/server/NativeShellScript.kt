package app.codeg.android.shell.server

import org.json.JSONObject

/**
 * Exposes the Codeg v0.57–v0.60 `/mobile` native shell contract on the selected
 * server's top-level document:
 * - Marks `window.__CODEG_MOBILE__ = true` so `/mobile` renders the native
 *   "Switch computer" action, keeps the conversation snapshot cache, and
 *   enables feature negotiation.
 * - Intercepts same-origin `fetch('/__codeg_native/v1/...')` calls and routes
 *   them to `CodegShellNative` using an unguessable per-document token.
 *
 * Advertised capabilities: `switcher`, `haptics`, `open-external`, `reconnect`.
 * When `/switcher?reason=revoked` is posted (triggered by `RefusalDialog` after
 * a 401 on a direct/reverse-proxy server), the shell clears the expired web
 * token and routes to `/login` so the user can sign in again instead of looping
 * back to the server list.
 */
internal fun nativeShellScript(origin: String, token: String): String {
    val originJson = JSONObject.quote(origin)
    val tokenJson = JSONObject.quote(token)
    return """
        (() => {
          try {
            if (window !== window.top && window.top.location.origin !== location.origin) return;
          } catch (_) {
            if (window !== window.top) return;
          }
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
          const handleNative = (endpoint, searchParams, method, input, init) => {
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
                if (searchParams && searchParams.get('reason') === 'revoked') {
                  try {
                    localStorage.removeItem('codeg_token');
                    localStorage.removeItem('codeg_proxy_auth');
                  } catch (_) {}
                  if (typeof bridge.relogin === 'function') {
                    bridge.relogin(secret);
                  } else {
                    location.assign(new URL('/login', expectedOrigin).href);
                  }
                  return Promise.resolve(jsonResponse(204, null));
                }
                const ok = bridge.openSwitcher(secret);
                return Promise.resolve(ok ? jsonResponse(204, null) : jsonResponse(403, { error: 'denied' }));
              } catch (_) {
                return Promise.resolve(jsonResponse(500, { error: 'failed' }));
              }
            }
            if (endpoint === 'reconnect' && method === 'POST') {
              try {
                if (typeof bridge.reconnect === 'function') bridge.reconnect(secret);
                return Promise.resolve(jsonResponse(204, null));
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
          const socket = window.WebSocket && window.WebSocket.prototype;
          if (socket && typeof socket.send === 'function') {
            const eventsUrl = expectedOrigin.replace(/^http/, 'ws') + '/ws/events';
            const send = socket.send;
            socket.send = function(data) {
              if (data === '{"type":"ping"}' && this.url === eventsUrl) {
                return send.call(this, '{"action":"ping"}');
              }
              return send.apply(this, arguments);
            };
          }
          const readAgents = async (input, init) => {
            const signal = init.signal;
            try {
              const response = await nativeFetch(input, init);
              if (![502, 503, 504].includes(response.status) ||
                  response.headers.has('retry-after') || response.headers.has('x-codeg-native-error') ||
                  response.headers.has('x-codeg-native-unsent')) return response;
            } catch (error) {
              if (error?.name !== 'TypeError' || signal?.aborted) throw error;
            }
            await new Promise(resolve => setTimeout(resolve, 500));
            signal?.throwIfAborted();
            return nativeFetch(input, init);
          };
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
            if (url.origin !== expectedOrigin) return nativeFetch(input, init);
            if (method === 'POST' && typeof input === 'string' && typeof init?.body === 'string' &&
                (url.pathname === '/api/acp_list_agents' || url.pathname === '/api/acp_get_agent_status')) {
              return readAgents(input, init);
            }
            if (!url.pathname.startsWith(PREFIX)) return nativeFetch(input, init);
            const handled = typeof window.__codegNativeHandle === 'function'
              ? window.__codegNativeHandle(url.pathname.slice(PREFIX.length), url.searchParams, method, input, init)
              : null;
            return handled || nativeFetch(input, init);
          };
          window.__codegNativeFetchInstalled = true;
        })();
    """.trimIndent()
}
