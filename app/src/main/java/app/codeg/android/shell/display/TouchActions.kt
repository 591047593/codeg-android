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
 * The marker scopes the rule to the top selected-server document,
 * and the check keeps it off devices that really can hover. `kbd` is excluded:
 * the sidebar's shortcut hints are the same opacity-on-hover pattern but are
 * keyboard chrome, not touch actions. Injected after the page finishes, like
 * [mobileTurnStatsScript]; the id guard makes repeat callbacks harmless.
 */
internal fun touchActionsScript(quotedRetryAgents: String): String = """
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
      style.textContent = `
        [data-codeg-shell-touch] [class~="opacity-0"][class*="group-hover"]:not(kbd):not([aria-hidden="true"]):not([role="separator"]) {
          opacity: 1 !important;
          pointer-events: auto !important;
        }
        [data-codeg-shell-touch] [data-slot="settings-agent"] {
          min-height: 40px;
          width: 100%;
        }
        [data-codeg-shell-touch] [data-slot="popover-content"]:has([data-slot="settings-agent"])
          :is(button[data-roving], button[role="option"], button[data-setting-row]) {
          min-height: 40px;
          align-items: center;
        }
        [data-codeg-shell-touch] [data-codeg-reload-agents] {
          flex-shrink: 0;
          margin: 0 12px 12px;
          min-height: 44px;
          border: 1px solid currentColor;
          border-radius: 12px;
          overflow-wrap: anywhere;
        }
        [data-slot="popover-content"]:has([data-slot="settings-agent"], [data-slot="settings-no-agents"]) > [data-codeg-reload-agents] {
          display: none;
        }
        [data-codeg-reload-agents]:disabled { opacity: 0.5; }
      `;
      document.head.appendChild(style);
      document.addEventListener('click', event => {
        const trigger = event.target.closest?.('[data-slot="settings-slot"] button[aria-haspopup="dialog"]');
        if (!trigger || !['/mobile', '/mobile/'].includes(location.pathname) ||
            new URLSearchParams(location.search).get('v') !== 'new') return;
        requestAnimationFrame(() => {
          const panel = document.getElementById(trigger.getAttribute('aria-controls'));
          if (!panel?.matches('[data-slot="popover-content"][data-state="open"]') ||
              !panel.querySelector('[role="group"][aria-label]:empty') ||
              panel.querySelector('[data-codeg-reload-agents], [data-slot="settings-agent"], [data-slot="settings-no-agents"]')) return;
          const retry = document.createElement('button');
          retry.type = 'button';
          retry.setAttribute('data-codeg-reload-agents', '');
          retry.textContent = $quotedRetryAgents;
          retry.addEventListener('click', () => {
            retry.disabled = true;
            window.dispatchEvent(new Event('focus'));
            setTimeout(() => { retry.disabled = false; }, 3000);
          });
          panel.appendChild(retry);
        });
      }, true);
    })();
""".trimIndent()
