package app.codeg.android.shell.display

/**
 * Synchronizes the native shell's viewport contract with the loaded Codeg page:
 *
 * Compose already applies symmetric horizontal cutout padding, system bar
 * padding, and live IME height padding around the WebView container. This
 * script tells Codeg v0.57+ `/mobile` that the native Android shell owns those
 * insets (`--native-safe-* = 0px`, `window.__codegShell.keyboardInset = 0`),
 * preventing double safe-area or keyboard padding.
 */
internal fun mobileFrameScript(): String = """
    (() => {
      if (window !== window.top) return;
      const docRoot = document.documentElement;
      if (docRoot) {
        docRoot.style.setProperty('--native-safe-top', '0px');
        docRoot.style.setProperty('--native-safe-right', '0px');
        docRoot.style.setProperty('--native-safe-bottom', '0px');
        docRoot.style.setProperty('--native-safe-left', '0px');
      }
      const shell = (window.__codegShell && typeof window.__codegShell === 'object')
        ? window.__codegShell
        : (window.__codegShell = {});
      shell.platform = 'android';
      if (shell.keyboardInset !== 0) {
        shell.keyboardInset = 0;
        window.dispatchEvent(new Event('codeg:shell-keyboard'));
      }
    })();
""".trimIndent()
