package app.codeg.android.shell.display

/**
 * Lay the WebView out the way a native app lays out a column, mirroring the
 * mobile frame dsh-go (`ui/shell/adaptive/adaptive_layout.dart`,
 * `ui/common/side_insets.dart`) uses for phones:
 *
 * - **Symmetric side insets.** A phone on its side reports its cutout on one
 *   edge only. The web root already pads for `env(safe-area-inset-*)`
 *   (`workspace/layout.tsx`, `globals.css`); with one edge unpadded, a centred
 *   column and the title bar's mirrored key pairs drift off the glass. The
 *   shell gives both sides the larger inset, as a landscape browser does.
 * - **One keyboard rule.** `viewport-fit=cover` plus `dvh` is not enough on a
 *   WebView: the keyboard is an overlay, not a layout inset, and the web CSS
 *   never mentions the IME. The shell adds the IME's bottom inset on the same
 *   root, so the composer stays above the keys; ImeFocus.kt still scrolls a
 *   focused editor into view for the in-page scroll case.
 *
 * The two insets are dp (as Compose measures them); they are written as px
 * payloads at the page's initial scale, so the browser's page zoom (text
 * scaling) still applies to the page as it did before.
 *
 * The root is the element carrying the web's compiled safe-area padding class
 * (`.pt-\[env\(safe-area-inset-top\)\]`). Computed styles cannot reveal
 * `env()` values while they are zero, so the class name is the signal;
 * Tailwind escapes it in the DOM as `pt-\[env\(safe-area-inset-top\)\]`.
 * Missing it only means no shell inset. Evaluated on every page finished; the
 * id guard keeps it to one stylesheet and one attribute.
 */
internal fun mobileFrameScript(sideInsetDp: Float, bottomInsetDp: Float): String {
    val side = sideInsetDp.coerceAtLeast(0f).toString()
    val bottom = bottomInsetDp.coerceAtLeast(0f).toString()
    return """
        (() => {
          if (window !== window.top) return;
          if (!document.head) return;
          if (!document.getElementById('codeg-shell-mobile-frame')) {
            const style = document.createElement('style');
            style.id = 'codeg-shell-mobile-frame';
            // The keyboard's inset eases in (dsh-go's `EasedKeyboardInset`):
            // Chrome WebView reports the IME on every frame of its animation,
            // but some phones only report the final height, which would jump
            // the composer. 220ms ease-out matches the system's own curve.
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
          // The document's own root: the first element the web pads for the
          // safe area. Tailwind keeps the class name but escapes the brackets.
          const root = Array.from(document.getElementsByTagName('*')).find((el) =>
            /(^|\s)pt-\\\[env\\\(safe-area-inset-top\\\)\\](\s|$)/.test(el.className.baseVal ?? el.className ?? ''));
          if (!root) return;
          const px = (value) => { const n = parseFloat(value); return Number.isFinite(n) ? n : 0; };
          const sidePx = +'${side}';
          const bottomPx = +'${bottom}';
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