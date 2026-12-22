package app.codeg.android.shell.display

/**
 * Reveal hover-only action controls on touch devices.
 *
 * codeg web marks most hover-revealed controls with a touch fallback
 * (`[@media(hover:none)]:opacity-100`), but a few clusters still use only
 * `opacity-0 group-hover/...:opacity-100`. The user-message actions
 * (`message-list-view.tsx`: edit / copy / create task) are the visible example:
 * on a phone there is no hover, so "edit and resend" exists in the DOM but can
 * never be seen or tapped. Several newer surfaces (task cards, personal-agent
 * messages, canvas boards, tab close buttons) share the same pattern.
 *
 * This is a display adaptation, not new behaviour: it only lifts the hidden
 * state and restores pointer events on elements that already have the action
 * in the DOM. The marker scopes the rule to the top selected-server document,
 * and the check keeps it off devices that really can hover. `kbd` is excluded:
 * the sidebar's shortcut hints are the same opacity-on-hover pattern but are
 * keyboard chrome, not touch actions. Injected after the page finishes, like
 * [mobileTurnStatsScript]; the id guard makes repeat callbacks harmless.
 */
internal fun touchActionsScript(): String = """
    (() => {
      if (window !== window.top) return;
      if (!document.head) return;
      if (document.getElementById('codeg-shell-touch-actions')) return;
      if (typeof window.matchMedia !== 'function') return;
      const touch = window.matchMedia('(hover: none)').matches ||
        window.matchMedia('(pointer: coarse)').matches;
      if (!touch) return;
      document.documentElement.setAttribute('data-codeg-shell-touch', '');
      const style = document.createElement('style');
      style.id = 'codeg-shell-touch-actions';
      style.textContent = '[data-codeg-shell-touch] [class~="opacity-0"][class*="group-hover"]' +
        ':not(kbd):not([aria-hidden="true"]):not([role="separator"]) {' +
        'opacity: 1 !important;' +
        'pointer-events: auto !important;' +
        '}';
      document.head.appendChild(style);
    })();
""".trimIndent()
