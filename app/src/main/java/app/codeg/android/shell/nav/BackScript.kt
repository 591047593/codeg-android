package app.codeg.android.shell.nav

/**
 * Content nodes only: open triggers and collapsibles are not dismissible layers.
 *
 * Checked against codeg web v0.46–v0.59 `src/components/ui/` and `/mobile`:
 * - Radix surfaces carry `data-slot` and `data-state="open|closed"` (`dialog`,
 *   `alert-dialog`, `popover`, `dropdown-menu`, `context-menu`, `select`,
 *   `hover-card`).
 * - Base UI surfaces (`drawer`, `combobox`) carry `data-slot` and the boolean
 *   `data-open` / `data-closed` attributes instead — no `data-state` at all.
 * - Streamdown's fullscreen views portal to `<body>` as `role="dialog"` with no
 *   `data-state`; they only exist while open.
 * - On `/mobile` (v0.57–v0.59), `ImagePreviewDialog`, drawers, and sub-screens
 *   register `useHistoryBackDismiss` (`history.state.codegBackDismissDepth`)
 *   and listen for `codeg:native-back` so a back press unwinds history cleanly
 *   without leaving leftover entries and returns to the tab root even from
 *   cold-started notification links.
 *
 * An element with no state attribute at all is treated as open (that is the
 * Streamdown case), and `data-closed` marks the exit animation of a Base UI
 * surface, which must not be reported as still open.
 */
private const val TRANSIENT_LAYER_SELECTOR =
    "[role=\"alertdialog\"],[role=\"menu\"],[role=\"listbox\"]," +
        "[data-slot=\"alert-dialog-content\"]," +
        "[data-slot=\"popover-content\"],[data-slot=\"dropdown-menu-content\"]," +
        "[data-slot=\"dropdown-menu-sub-content\"],[data-slot=\"context-menu-content\"]," +
        "[data-slot=\"context-menu-sub-content\"],[data-slot=\"select-content\"]," +
        "[data-slot=\"combobox-content\"],[data-slot=\"hover-card-content\"]," +
        "[data-streamdown=\"table-fullscreen\"],[data-streamdown=\"mermaid-fullscreen\"]"

private const val DIALOG_LAYER_SELECTOR =
    "[role=\"dialog\"],[data-slot=\"dialog-content\"],[data-slot=\"drawer-popup\"]"

private const val LAYER_SELECTOR = "$TRANSIENT_LAYER_SELECTOR,$DIALOG_LAYER_SELECTOR"

/**
 * Handles one Android system back press inside the page:
 * - `"escape"`: dispatched Escape to a visible popover/menu/dialog.
 * - `"mobile-layer"`: dispatched `codeg:native-back` for a history-backed dialog
 *   or drawer on `/mobile` (caller may follow up with [escapeDialogFallbackScript]).
 * - `"mobile-view"`: dispatched `codeg:native-back` to leave a `/mobile` sub-screen.
 * - `"mobile-root"`: on a `/mobile` tab root with no overlay; shell should run
 *   the exit prompt rather than stepping back onto stale history entries.
 * - `"none"`: not handled inside the page; shell may call `WebView.goBack()`.
 */
internal val dismissLayerScript = """
(function() {
  var isOpen = function(el) {
    return el.getAttribute('data-state') !== 'closed' && !el.hasAttribute('data-closed') &&
      !el.hidden && el.getAttribute('aria-hidden') !== 'true' &&
      getComputedStyle(el).visibility !== 'hidden' && el.getClientRects().length > 0;
  };
  var hasVisible = function(selector) {
    return Array.from(document.querySelectorAll(selector)).some(isOpen);
  };
  var sendEscape = function() {
    (document.activeElement || document.body).dispatchEvent(new KeyboardEvent('keydown', {
      key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true, cancelable: true
    }));
  };
  if (hasVisible(${quote(TRANSIENT_LAYER_SELECTOR)})) {
    sendEscape();
    return 'escape';
  }
  var path = (location.pathname || '').replace(/\/+$/, '');
  var onMobile = path === '/mobile' || path.indexOf('/mobile/') === 0;
  if (onMobile) {
    var hasDialog = hasVisible(${quote(DIALOG_LAYER_SELECTOR)});
    var state = window.history && window.history.state;
    var backDepth = state && typeof state === 'object' && typeof state.codegBackDismissDepth === 'number'
      ? state.codegBackDismissDepth : 0;
    if (hasDialog) {
      if (backDepth > 0) {
        window.dispatchEvent(new Event('codeg:native-back', { cancelable: true }));
        return 'mobile-layer';
      }
      sendEscape();
      return 'escape';
    }
    var params = new URLSearchParams(location.search || '');
    if (params.has('v') || params.has('harness')) {
      window.dispatchEvent(new Event('codeg:native-back', { cancelable: true }));
      return 'mobile-view';
    }
    return 'mobile-root';
  }
  if (hasVisible(${quote(DIALOG_LAYER_SELECTOR)})) {
    sendEscape();
    return 'escape';
  }
  return 'none';
})()
""".trimIndent()

/** If a `/mobile` dialog did not own the history entry, dismiss it via Escape. */
internal val escapeDialogFallbackScript = """
(function() {
  var open = Array.from(document.querySelectorAll(${quote(DIALOG_LAYER_SELECTOR)})).some(function(el) {
    return el.getAttribute('data-state') !== 'closed' && !el.hasAttribute('data-closed') &&
      !el.hidden && el.getAttribute('aria-hidden') !== 'true' &&
      getComputedStyle(el).visibility !== 'hidden' && el.getClientRects().length > 0;
  });
  if (!open) return false;
  (document.activeElement || document.body).dispatchEvent(new KeyboardEvent('keydown', {
    key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true, cancelable: true
  }));
  return true;
})()
""".trimIndent()

/** Separate evaluation lets React commit dismissal before we inspect the DOM again. */
internal val layerStillOpenScript = """
(function() {
  return Array.from(document.querySelectorAll(${quote(LAYER_SELECTOR)})).some(function(el) {
    return el.getAttribute('data-state') !== 'closed' && !el.hasAttribute('data-closed') &&
      !el.hidden && el.getAttribute('aria-hidden') !== 'true' &&
      getComputedStyle(el).visibility !== 'hidden' && el.getClientRects().length > 0;
  });
})()
""".trimIndent()

/** JSON-quote for embedding inside the IIFE (no dependency on org.json here). */
private fun quote(value: String): String = buildString {
    append('"')
    value.forEach { ch ->
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            else -> append(ch)
        }
    }
    append('"')
}
