package app.codeg.android.shell.display

/**
 * Synchronizes the native shell's frame contract with the loaded Codeg page:
 *
 * - Exposes `window.__codegShell` (`platform`, `keyboardInset`) and dispatches
 *   `codeg:shell-keyboard` so Codeg v0.57+ `/mobile` recognizes the Android
 *   shell and reads the container-adjusted keyboard inset (`0` when Compose
 *   already resized the WebView, preventing double keyboard padding).
 * - Sets `--native-safe-*` variables on `:root` to the residual shell insets
 *   (`0px` when Compose already applied symmetric safe-drawing padding).
 * - When residual side/bottom insets are non-zero (e.g. an unpadded container),
 *   applies symmetric horizontal padding and eased bottom padding to the web
 *   safe-area root (`pt-[env(safe-area-inset-top)]`).
 *
 * Evaluated on page start/finish and inset changes; id guards keep installation
 * idempotent and restricted to the top document.
 */
internal fun mobileFrameScript(sideInsetDp: Float, bottomInsetDp: Float): String {
    val side = sideInsetDp.coerceAtLeast(0f).toString()
    val bottom = bottomInsetDp.coerceAtLeast(0f).toString()
    return """
        (() => {
          if (window !== window.top) return;
          if (!document.head) return;
          const sidePx = +'${side}';
          const bottomPx = +'${bottom}';
          const docRoot = document.documentElement;
          if (docRoot) {
            docRoot.style.setProperty('--native-safe-top', '0px');
            docRoot.style.setProperty('--native-safe-left', sidePx + 'px');
            docRoot.style.setProperty('--native-safe-right', sidePx + 'px');
            docRoot.style.setProperty('--native-safe-bottom', bottomPx + 'px');
          }
          const shell = (window.__codegShell && typeof window.__codegShell === 'object')
            ? window.__codegShell
            : (window.__codegShell = {});
          shell.platform = 'android';
          const nextKb = Math.max(0, Math.round(bottomPx));
          if (shell.keyboardInset !== nextKb) {
            shell.keyboardInset = nextKb;
            window.dispatchEvent(new Event('codeg:shell-keyboard'));
          }
          if (!document.getElementById('codeg-shell-mobile-frame')) {
            const style = document.createElement('style');
            style.id = 'codeg-shell-mobile-frame';
            style.textContent = '[data-codeg-shell-frame] {' +
              ' box-sizing: border-box !important;' +
              ' transition: padding-bottom 220ms cubic-bezier(0.2, 0, 0, 1);' +
              ' }' +
              ' @media (prefers-reduced-motion: reduce) {' +
              ' [data-codeg-shell-frame] { transition: none; } }';
            document.head.appendChild(style);
          }
          const previous = document.querySelector('[data-codeg-shell-frame]');
          if (previous) previous.removeAttribute('data-codeg-shell-frame');
          // Match real Tailwind HTML class names (`pt-[env(safe-area-inset-top)]`)
          // as well as legacy escaped class fixtures.
          const root = Array.from(document.getElementsByTagName('*')).find((el) => {
            const cls = el.className && typeof el.className === 'object' ? el.className.baseVal : el.className;
            if (!cls) return false;
            const tokens = String(cls).split(/\s+/);
            return tokens.includes('pt-[env(safe-area-inset-top)]') ||
              tokens.includes('pt-\\[env\\(safe-area-inset-top\\)\\]');
          });
          if (!root) return;
          if (sidePx <= 0 && bottomPx <= 0) {
            root.style.removeProperty('padding-left');
            root.style.removeProperty('padding-right');
            root.style.removeProperty('padding-bottom');
            return;
          }
          const px = (value) => { const n = parseFloat(value); return Number.isFinite(n) ? n : 0; };
          // The web's own safe-area value first (it may exceed the shell's on a
          // notched device), never a shell value this script set earlier.
          const web = (side) => {
            const probe = document.createElement('div');
            probe.style.cssText = 'position:absolute;visibility:hidden;padding-' + side + ':env(safe-area-inset-' + side + ');';
            root.appendChild(probe);
            const value = px(getComputedStyle(probe)['padding' + side[0].toUpperCase() + side.slice(1)]);
            probe.remove();
            return value;
          };
          root.style.setProperty('padding-left', Math.max(web('left'), sidePx) + 'px', 'important');
          root.style.setProperty('padding-right', Math.max(web('right'), sidePx) + 'px', 'important');
          const bottom = Math.max(web('bottom'), bottomPx);
          // Marked before the bottom changes, so the first paint eases too.
          root.setAttribute('data-codeg-shell-frame', '');
          root.style.setProperty('padding-bottom', bottom + 'px', 'important');
          if (!window.__codegShellFrameBound && window.CodegShellFrame) {
            window.__codegShellFrameBound = true;
            let timer = 0;
            const again = () => {
              clearTimeout(timer);
              timer = setTimeout(() => window.CodegShellFrame.apply(), 120);
            };
            window.addEventListener('resize', () => {
              if (!document.querySelector('[data-codeg-shell-frame]')) again();
            });
            window.visualViewport?.addEventListener('resize', again);
          }
        })();
    """.trimIndent()
}
