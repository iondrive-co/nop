(() => {
    if (location.protocol !== "https:" || location.hostname !== "app.slack.com") return;
    if (window.__nopSlackLayout) {
        window.__nopSlackLayout.refresh();
        return;
    }

    const scope = 'html[data-nop-slack-layout="channels-right"]';
    const style = document.createElement("style");
    style.id = "nop-slack-layout";
    const themeStyle = document.createElement("style");
    themeStyle.id = "nop-slack-theme";
    style.textContent = `
        ${scope} { color-scheme: var(--nop-color-scheme); }
        ${scope} body { background: var(--nop-background) !important; color: var(--nop-foreground) !important; }
        ${scope} .p-ia4_top_nav, ${scope} .p-tab_rail { display: none !important; }
        ${scope} .p-client_workspace_wrapper {
            height: 100% !important;
            grid-template-columns: minmax(0, 1fr) !important;
            grid-template-rows: minmax(0, 1fr) auto !important;
            grid-template-areas: "p-client-workspace" "p-client__banners" !important;
        }
        ${scope} .p-client_workspace { padding: 0 !important; margin: 0 !important; grid-template-columns: minmax(0, 1fr) !important; }
        ${scope} .p-client_workspace__tabpanel[data-nop-channels-right] {
            grid-template-columns: minmax(0, 1fr) min(var(--nop-channel-width, 216px), 45%) !important;
            grid-template-areas: "p-view_contents--primary p-view_contents--sidebar" !important;
        }
        /* Slack's nested layout, which it serves to some workspaces, places the panes by line number
           (sidebar 1/1/3/2, channel 1/2/3/3) rather than by area name, and that would put the channel
           list in the wide first column. Place both by line number too. */
        ${scope} .p-client_workspace__tabpanel[data-nop-channels-right] .p-view_contents--primary {
            grid-area: 1 / 1 / -1 / 2 !important;
        }
        ${scope} .p-client_workspace__tabpanel[data-nop-channels-right] .p-view_contents--sidebar {
            grid-area: 1 / 2 / -1 / 3 !important;
        }
        /* A search or thread opens Slack's secondary pane. Slack then uses two rows (the channel
           header over the channel body and the pane) and places the channel at columns 2-4 and the
           pane at column 3 by line number, counting its sidebar as column 1. Without this the
           channel lands in the sidebar's column and a row of blank space fills the bottom. Here the
           columns are channel body | pane | sidebar, with the header spanning the first two. */
        ${scope} .p-client_workspace__tabpanel[data-nop-channels-right]:has(.p-view_contents--secondary) {
            grid-template-columns: minmax(0, 1fr) minmax(0, var(--ia4-layout-secondary-width, 40%))
                min(var(--nop-channel-width, 216px), 45%) !important;
            grid-template-rows: auto minmax(0, 1fr) !important;
            grid-template-areas:
                "p-view_contents--primary p-view_contents--secondary p-view_contents--sidebar"
                "p-view_contents--primary p-view_contents--secondary p-view_contents--sidebar" !important;
        }
        ${scope} .p-client_workspace__tabpanel[data-nop-channels-right] .p-view_contents--primary.nested.p-view_contents--secondary-visible {
            grid-area: 1 / 1 / 3 / 3 !important;
        }
        ${scope} .p-client_workspace__tabpanel[data-nop-channels-right] .p-view_contents--secondary.nested {
            grid-area: 2 / 2 / 3 / 3 !important;
        }
        ${scope} .p-client_workspace__tabpanel[data-nop-channels-right]:has(.p-view_contents--secondary) .p-view_contents--sidebar {
            grid-area: 1 / 3 / 3 / 4 !important;
        }
        ${scope} .p-ia4_client__resizer--sidebar {
            left: auto !important;
            right: calc(min(var(--nop-channel-width, 216px), 45%) - 4px) !important;
            cursor: col-resize !important;
        }
        ${scope} .p-view_contents { min-width: 0 !important; border-radius: 0 !important; }
        /* Slack caps each pane at the viewport less its top bar, which this layout hides. */
        ${scope} :is(.p-view_contents--primary, .p-view_contents--secondary, .p-view_contents--sidebar) {
            max-height: none !important;
        }
        /* The bar under the composer holds the typing notice and the formatting hint;
           collapsing it ends the conversation just below the composer. */
        ${scope} .p-notification_bar { height: 8px !important; padding: 0 !important; overflow: hidden !important; }
        ${scope} .p-notification_bar > * { display: none !important; }
        ${scope} .p-view_contents--sidebar { border-left: 1px solid var(--nop-border) !important; }
        ${scope} :is(.p-ia4_client, .p-client_workspace, .p-client_workspace__layout, .p-client_workspace__tabpanel,
            .p-view_contents--primary, .p-workspace__primary_view_body, .p-message_pane,
            .c-virtual_list__scroll_container, .c-message_kit__background, .c-message_kit__message) {
            background: var(--nop-background) !important;
            color: var(--nop-foreground) !important;
        }
        ${scope} :is(.p-view_contents--sidebar, .p-channel_sidebar, .p-channel_sidebar__list,
            .p-ia4_home_header, .p-channel_sidebar__section_heading) {
            background: var(--nop-panel) !important;
            color: var(--nop-foreground) !important;
        }
        ${scope} :is(.p-workspace__input, .p-message_input, .p-message_input_field, .ql-toolbar, .ql-container,
            .p-message_pane_input_inner_main, input, textarea, [contenteditable="true"]) {
            background: var(--nop-background) !important;
            color: var(--nop-foreground) !important;
            border-color: var(--nop-border) !important;
        }
        ${scope} .p-channel_sidebar__link { color: var(--nop-foreground) !important; }
        ${scope} .p-channel_sidebar__link:hover { background: var(--nop-hover) !important; }
        /* Slack marks the selected row on the link and on the row around it, and gives both its theme
           highlight (an -hgl token, which themeTokens keeps), so nop's text colour needs nop's
           selection behind it on both. */
        ${scope} :is(.p-channel_sidebar__link--selected, .p-channel_sidebar__channel--selected) {
            background: var(--nop-selection) !important;
        }
        /* Slack's pencil beside a channel that has a draft, as a plain icon or as the button that lists
           them. Drafts nobody typed (nop 1.7.2 and 1.7.3) keep it showing for good, so it is hidden;
           Slack's "Drafts & sent" still lists every draft. */
        ${scope} :is([data-qa="sidebar-channel-draft-icon-suffix"], .p-channel_sidebar__draft_menu_trigger) {
            display: none !important;
        }
        ${scope} .p-ia4_channel_list > .p-autoclog__hook:has(> [data-qa="upgrades-kit-upgrade-button"]),
        ${scope} .p-sidebar_text_filter_input_header { display: none !important; }
        ${scope} :is(a, .c-link) { color: var(--nop-accent) !important; }
        ${scope} .p-channel_sidebar :is(.p-channel_sidebar__channel, .p-channel_sidebar__link,
            .p-channel_sidebar__name, .p-channel_sidebar__section_heading,
            .p-channel_sidebar__section_heading_label,
            .p-channel_sidebar__channel_icon:not(.c-presence--active)),
        ${scope} .p-channel_sidebar :is(.p-channel_sidebar__name, .p-channel_sidebar__section_heading_label) *:not(.c-presence--active) {
            color: var(--nop-foreground) !important;
            opacity: 1 !important;
        }
        ${scope} .p-channel_sidebar__channel--selected .c-presence--active {
            color: var(--dt_color-theme-base-inv-hgl-2, #2bac76) !important;
        }
        /* Keep text selection clearly visible in both themes regardless of embedded window focus. */
        :where(${scope}) ::selection {
            background: var(--nop-text-selection);
            color: var(--nop-foreground);
        }
        ${scope} :is(.c-timestamp, .c-timestamp__label, .c-message_kit__timestamp, [data-qa="message_timestamp"]),
        ${scope} :is(.c-timestamp, .c-timestamp__label, .c-message_kit__timestamp, [data-qa="message_timestamp"]) * {
            color: var(--nop-foreground) !important;
            opacity: 1 !important;
        }
        ${scope} .c-button--primary { background: var(--nop-accent) !important; color: white !important; }
        ${scope} :is(.p-view_header, .p-ia4_view_header, .p-message_pane__foreword, .p-workspace__primary_view_footer,
            .p-workspace__primary_view_footer--float) { background-color: var(--nop-background) !important; }
        ${scope} :is(.c-menu, .c-popover__content, .c-dialog, .c-fullscreen_modal, .c-select_options_list,
            .p-client__banners, .p-ia_banner) {
            background: var(--nop-panel) !important;
            color: var(--nop-foreground) !important;
            border-color: var(--nop-border) !important;
        }
        ${scope} .c-menu_item__button:hover { background: var(--nop-hover) !important; }
        /* Slack paints the hover toolbar in the conversation's own background with a 13% outline,
           so it needs a raised surface and a visible edge to stand apart from the message under it. */
        ${scope} .c-message_actions__group {
            background: var(--nop-raised) !important;
            box-shadow: 0 0 0 1px var(--nop-outline), 0 2px 8px var(--nop-shadow) !important;
        }
        ${scope} .c-message_actions__button { color: var(--nop-foreground) !important; }
        ${scope} .c-message_actions__button:is(:hover, :focus-visible) {
            background: var(--nop-raised-hover) !important;
            color: var(--nop-foreground) !important;
        }
        /* Slack fixes its control strip (create, focus mode, the avatar menu) to the bottom of the
           rail this layout hides; the channel list runs to the bottom instead. */
        ${scope} .p-control_strip { display: none !important; }
    `;

    const defaults = { dark: true, background: "#1e1f22", panel: "#2b2d30", foreground: "#dfe1e5", muted: "#9da0a8",
        border: "#43454a", hover: "#35373b", selection: "#2e436e", accent: "#6b9bfa" };
    let appearance = defaults;
    let pending = 0;
    let current = null;
    let panel = null;
    let sidebar = null;
    let primary = null;
    let themed = false;
    let drag = null;
    let channelWidth = 216;
    const observer = new MutationObserver(schedule);

    function rgb(hex) {
        return [1, 3, 5].map(index => parseInt(hex.slice(index, index + 2), 16)).join(", ");
    }

    function setTheme(next) {
        appearance = { ...defaults, ...next };
        const root = document.documentElement;
        for (const key of Object.keys(defaults)) {
            if (key === "dark") continue;
            const color = /^#[0-9a-f]{6}$/i.test(appearance[key]) ? appearance[key] : defaults[key];
            root.style.setProperty(`--nop-${key}`, color);
            root.style.setProperty(`--nop-${key}-rgb`, rgb(color));
        }
        root.style.setProperty("--nop-color-scheme", appearance.dark ? "dark" : "light");
        // Floating controls need a surface of their own: nop's panel colour often equals its background.
        root.style.setProperty("--nop-raised", appearance.dark
            ? "color-mix(in srgb, var(--nop-foreground) 10%, var(--nop-background))"
            : "color-mix(in srgb, #ffffff 80%, var(--nop-background))");
        root.style.setProperty("--nop-raised-hover", "color-mix(in srgb, var(--nop-foreground) 14%, var(--nop-raised))");
        root.style.setProperty("--nop-outline", "color-mix(in srgb, var(--nop-foreground) 40%, var(--nop-background))");
        root.style.setProperty("--nop-shadow", appearance.dark ? "rgba(0, 0, 0, .55)" : "rgba(0, 0, 0, .16)");
        root.style.setProperty("--nop-text-selection", appearance.dark
            ? "color-mix(in srgb, var(--nop-accent) 45%, var(--nop-background))"
            : "color-mix(in srgb, var(--nop-accent) 32%, var(--nop-background))");
    }

    function themeTokens(sidebar) {
        const variables = new Set();
        for (const element of [document.documentElement, document.body, sidebar,
            ...[...document.querySelectorAll('[class*="sk-client-theme"]')].slice(0, 6)]) {
            if (element) for (const name of getComputedStyle(element)) variables.add(name);
        }
        const rules = [];
        for (const name of variables) {
            // Preserve semantic status, highlight, danger, and education tokens (such as active
            // green presence --dt_color-theme-base-inv-hgl-2) instead of flattening them to greys.
            if (/^--dt_color-/.test(name) && /-(hgl|imp|education)(?:-|$)/.test(name)) continue;
            let value = null;
            if (/^--dt_color-(theme-)?(content|text)-/.test(name)) {
                value = /-(sec|ter)$/.test(name) ? "var(--nop-muted)" : "var(--nop-foreground)";
            } else if (/^--dt_color-(theme-)?(otl|border)-/.test(name)) {
                value = "var(--nop-border)";
            } else if (/^--dt_color-(theme-)?(base|surf|surface|background)-/.test(name)) {
                value = /-(hover|pressed)$/.test(name) ? "var(--nop-hover)" : "var(--nop-panel)";
            } else if (name === "--sk_primary_background") value = "var(--nop-background-rgb)";
            else if (name === "--sk_primary_foreground") value = "var(--nop-foreground-rgb)";
            else if (name === "--sk_secondary_foreground") value = "var(--nop-muted-rgb)";
            // The solid steps are opaque greys by strength: max and high colour icons and secondary
            // text, mid and low draw rules, min and soft fill quiet surfaces.
            else if (/^--sk_foreground_(max|high)_solid$/.test(name)) value = "var(--nop-muted-rgb)";
            else if (/^--sk_foreground_(min|soft)_solid$/.test(name)) value = "var(--nop-hover-rgb)";
            else if (/^--sk_foreground_\w+_solid$/.test(name)) value = "var(--nop-border-rgb)";
            else if (/^--sk_foreground_/.test(name)) value = "var(--nop-foreground-rgb)";
            else if (/^--sk_(highlight|brand_foreground|focused)/.test(name)) value = "var(--nop-accent-rgb)";
            else if (name === "--p-team_sidebar__nav-bg") value = "var(--nop-panel)";
            else if (name.startsWith("--p-team_sidebar__text-color")) value = "var(--nop-foreground)";
            else if (name.startsWith("--p-team_sidebar__badge")) value = "var(--nop-selection)";
            if (value) rules.push(`${name}: ${value} !important;`);
        }
        themeStyle.textContent = `${scope}, ${scope} :is(body, [class*="sk-client-theme"], .p-view_contents, .p-workspace__input) { ${rules.join("\n")} }`;
        if (!themeStyle.isConnected) document.head.append(themeStyle);
        themed = true;
    }

    function metadata() {
        let config = {};
        try { config = JSON.parse(localStorage.getItem("localConfig_v2") || "{}"); } catch (_) {}
        const teams = config.teams && typeof config.teams === "object" ? config.teams : {};
        const workspaces = Object.values(teams).slice(0, 128)
            .filter(team => team && /^T[A-Z0-9]{1,31}$/.test(team.id) && typeof team.name === "string")
            .map(team => ({ id: team.id, name: team.name.slice(0, 120) }));
        const id = workspaceId();
        const heading = document.querySelector(".p-ia4_home_header_menu__team_name")?.textContent?.trim();
        const name = heading || workspaces.find(team => team.id === id)?.name;
        // Slack's title carries notification counts even when the conversation isn't visible.
        const titleCount = Number(document.title.match(/^\s*\((\d+)\)/)?.[1] || 0);
        const count = element => parseInt(element.textContent.trim(), 10) || 0;
        const channels = [...document.querySelectorAll('.p-channel_sidebar__channel .p-channel_sidebar__badge')]
            .reduce((total, element) => total + count(element), 0);
        const badges = [...document.querySelectorAll('.p-tab_rail__badge, [data-qa="mention_badge"]')];
        const mentions = Math.max(titleCount, channels, ...badges.map(count));
        const unread = mentions > 0 || /^\s*\*/.test(document.title) ||
            !!document.querySelector('.p-channel_sidebar__link--unread, .p-channel_sidebar__channel--unread:not(.p-channel_sidebar__channel--muted), .p-channel_sidebar__section_heading--unreads');
        return { current: id && name ? { id, name: name.slice(0, 120) } : null, workspaces,
            attention: { unread, mentions: Math.min(9999, mentions) } };
    }

    // Keep Slack's sidebar rows, section membership, heights and offsets native. Its
    // virtualizer mounts only a window of rows, and headings may be outside that
    // window. Hiding inferred sections or reflowing rows breaks expansion/scrolling.

    function workspaceId() { return location.pathname.match(/^\/client\/(T[A-Z0-9]{1,31})(?:\/|$)/)?.[1]; }
    function storageKey() { return `nop.channelWidth.${workspaceId() || "default"}`; }

    function observeLayout() {
        observer.disconnect();
        if (!panel) {
            // During sign-in/loading, wait for the workspace shell to appear.
            observer.observe(document.documentElement, { childList: true, subtree: true });
            return;
        }
        // Message streaming and virtual rows change inside these panes. Only their
        // ancestors can replace the shell; observe those direct children, not all content.
        const ancestors = new Set([document.documentElement, document.head]);
        for (const pane of [sidebar, primary]) {
            for (let parent = pane.parentElement; parent; parent = parent.parentElement) ancestors.add(parent);
        }
        for (const element of ancestors) if (element) observer.observe(element, { childList: true });
    }

    // The control strip is not inside the panel, so the shared root carries the width for it too.
    function showChannelWidth() {
        panel.style.setProperty("--nop-channel-width", `${channelWidth}px`);
        document.documentElement.style.setProperty("--nop-channel-width", `${channelWidth}px`);
    }

    function clear() {
        panel?.removeAttribute("data-nop-channels-right");
        document.documentElement.removeAttribute("data-nop-slack-layout");
        current = null;
        panel = null;
        sidebar = null;
        primary = null;
        themed = false;
    }

    function refresh() {
        pending = 0;
        const wrapper = /^\/client(?:\/|$)/.test(location.pathname)
            ? [...document.querySelectorAll(".p-client_workspace_wrapper")].find(element =>
                element.getBoundingClientRect().width > 0 && element.querySelector(".p-client_workspace"))
            : null;
        if (!wrapper) { clear(); observeLayout(); return; }
        const nextSidebar = wrapper.querySelector(".p-view_contents--sidebar");
        const tabpanel = nextSidebar?.closest(".p-client_workspace__tabpanel");
        const nextPrimary = tabpanel?.querySelector(".p-view_contents--primary");
        if (!tabpanel || !nextPrimary) { clear(); observeLayout(); return; }
        if (current !== wrapper || panel !== tabpanel || sidebar !== nextSidebar || primary !== nextPrimary) {
            clear();
            current = wrapper;
            panel = tabpanel;
            sidebar = nextSidebar;
            primary = nextPrimary;
            try {
                const saved = Number(localStorage.getItem(storageKey()));
                channelWidth = saved >= 120 && saved <= 600 ? saved : sidebar.getBoundingClientRect().width || 216;
            } catch (_) { channelWidth = 216; }
            showChannelWidth();
        }
        if (!style.isConnected) document.head.append(style);
        if (!themed || !themeStyle.isConnected) themeTokens(sidebar);
        if (!panel.hasAttribute("data-nop-channels-right")) panel.setAttribute("data-nop-channels-right", "");
        if (document.documentElement.getAttribute("data-nop-slack-layout") !== "channels-right") {
            document.documentElement.setAttribute("data-nop-slack-layout", "channels-right");
        }
        observeLayout();
    }

    function schedule() { if (!pending) pending = requestAnimationFrame(refresh); }

    function pointerDown(event) {
        const resizer = event.target.closest?.(".p-ia4_client__resizer--sidebar");
        if (!resizer || event.button !== 0 || !panel || !document.documentElement.hasAttribute("data-nop-slack-layout")) return;
        const sidebar = panel.querySelector(".p-view_contents--sidebar");
        drag = { id: event.pointerId, x: event.clientX, width: sidebar.getBoundingClientRect().width, element: resizer };
        resizer.setPointerCapture(event.pointerId);
        event.preventDefault();
        event.stopImmediatePropagation();
    }

    function pointerMove(event) {
        if (!drag || event.pointerId !== drag.id || !panel) return;
        const max = Math.max(100, panel.getBoundingClientRect().width * .45);
        channelWidth = Math.max(Math.min(160, max), Math.min(max, drag.width - (event.clientX - drag.x)));
        showChannelWidth();
        event.preventDefault();
        event.stopImmediatePropagation();
    }

    function pointerUp(event) {
        if (!drag || event.pointerId !== drag.id) return;
        try { drag.element.releasePointerCapture(drag.id); localStorage.setItem(storageKey(), String(channelWidth)); } catch (_) {}
        drag = null;
        event.preventDefault();
        event.stopImmediatePropagation();
    }

    // Nothing here writes to Slack's message editor: its Quill instance observes every attribute of
    // the composer, and turning spellcheck on there whenever it was focused (1.7.2) came with Slack
    // saving drafts nobody had typed. Spelling follows Slack's own "Enable spellcheck" preference.

    function hasSelectionAt(event) {
        const selection = window.getSelection();
        if (!selection || selection.isCollapsed || !selection.toString()) return false;
        if (event.target instanceof Node && selection.containsNode(event.target, true)) return true;
        for (let i = 0; i < selection.rangeCount; i++) {
            for (const rect of selection.getRangeAt(i).getClientRects()) {
                if (event.clientX >= rect.left - 4 && event.clientX <= rect.right + 4 &&
                    event.clientY >= rect.top - 4 && event.clientY <= rect.bottom + 4) return true;
            }
        }
        return false;
    }

    // Use Slack's own menu so permissions, edit history and the editor stay native, while keeping
    // Chromium's context menu when the user right-clicks selected text to copy it.
    function messageMenu(event) {
        if (!panel || event.shiftKey || hasSelectionAt(event) ||
            event.target.closest?.('a, img, input, textarea, [contenteditable="true"]')) return;
        const rows = '[data-qa="message_container"], .c-message_kit__message, .c-message_kit__background, .c-message_kit__hover';
        let message = event.target.closest?.(rows);
        let menu = null;
        while (message && !menu) {
            menu = message.querySelector('[data-qa="message-actions-menu"], [data-qa="more_message_actions"]') ||
                [...message.querySelectorAll('button, [role="button"]')].find(button => /^(more actions|more message actions)$/i.test(button.getAttribute('aria-label') || ''));
            message = message.parentElement?.closest(rows);
        }
        if (!menu || menu.disabled || menu.getAttribute('aria-disabled') === 'true') return;
        event.preventDefault();
        event.stopImmediatePropagation();
        menu.click();
    }

    addEventListener("popstate", schedule);
    addEventListener("hashchange", schedule);
    document.addEventListener("pointerdown", pointerDown, true);
    document.addEventListener("pointermove", pointerMove, true);
    document.addEventListener("pointerup", pointerUp, true);
    document.addEventListener("pointercancel", pointerUp, true);
    document.addEventListener("contextmenu", messageMenu, true);
    window.__nopSlackLayout = {
        refresh: schedule, metadata, setTheme,
        dispose() {
            observer.disconnect();
            removeEventListener("popstate", schedule);
            removeEventListener("hashchange", schedule);
            document.removeEventListener("pointerdown", pointerDown, true);
            document.removeEventListener("pointermove", pointerMove, true);
            document.removeEventListener("pointerup", pointerUp, true);
            document.removeEventListener("pointercancel", pointerUp, true);
            document.removeEventListener("contextmenu", messageMenu, true);
            if (pending) cancelAnimationFrame(pending);
            clear();
            style.remove(); themeStyle.remove();
            delete window.__nopSlackLayout;
        }
    };
    setTheme(appearance);
    refresh();
})();
