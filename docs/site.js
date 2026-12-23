/*
 * Copyright (C) 2026 Hleb Kukleuski <hlebkukleuskiprojectssupport@gmail.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://gnu.org>.
 */

(() => {
  "use strict";

  const hasPopover = Object.hasOwn(HTMLElement.prototype, "popover");

  function initNavbar() {
    const header = document.querySelector(".site-header");
    if (!header) return;
    const inner = header.querySelector(".header-inner");
    const menuBtn = header.querySelector(".menu-button");
    const menu = header.querySelector(".site-menu");
    if (!inner || !menuBtn || !menu) return;

    let lastHeaderWidth = header.clientWidth;

    function syncMenuState() {
      const wasWide = header.classList.contains("is-wide");
      const wasOpen = !wasWide && (hasPopover ? menu.matches(":popover-open") : menu.classList.contains(":popover-open"));

      header.classList.add("is-measuring", "is-wide");
      menu.removeAttribute("popover");
      const fits = inner.scrollWidth <= inner.clientWidth + 1;
      header.classList.toggle("is-wide", fits);

      if (fits) {
        menu.removeAttribute("popover");
        menu.classList.remove(":popover-open");
        menuBtn.setAttribute("aria-expanded", "false");
      } else {
        menu.setAttribute("popover", "auto");
        if (wasOpen) {
          if (hasPopover) {
            try { menu.showPopover(); } catch (_) { /* ignore */ }
          } else {
            menu.classList.add(":popover-open");
          }
        }
      }

      requestAnimationFrame(() => {
        header.classList.remove("is-measuring");
      });
    }

    if (!hasPopover) {
      menuBtn.addEventListener("click", () => {
        const open = menu.classList.toggle(":popover-open");
        menuBtn.setAttribute("aria-expanded", String(open));
      });
      document.addEventListener("keydown", (event) => {
        if (event.key === "Escape" && menu.classList.contains(":popover-open")) {
          menu.classList.remove(":popover-open");
          menuBtn.setAttribute("aria-expanded", "false");
          menuBtn.focus();
        }
      });
    } else {
      menu.addEventListener("toggle", (event) => {
        menuBtn.setAttribute("aria-expanded", String(event.newState === "open"));
      });
    }

    menu.addEventListener("click", (event) => {
      if (header.classList.contains("is-wide")) return;
      if (event.target.closest("a")) {
        if (hasPopover && menu.matches(":popover-open")) {
          menu.hidePopover();
        } else {
          menu.classList.remove(":popover-open");
          menuBtn.setAttribute("aria-expanded", "false");
        }
      }
    });

    if ("ResizeObserver" in window) {
      const ro = new ResizeObserver(() => {
        const currentWidth = header.clientWidth;
        if (!header.classList.contains("is-wide") && currentWidth <= lastHeaderWidth) {
          lastHeaderWidth = currentWidth;
          return;
        }
        lastHeaderWidth = currentWidth;
        syncMenuState();
      });
      ro.observe(header);
    } else {
      window.addEventListener("resize", syncMenuState);
    }

    syncMenuState();
  }

  function initScrollspy() {
    const menu = document.querySelector(".site-menu[data-scrollspy]");
    if (!menu) return;

    const items = Array.from(menu.querySelectorAll('a[href^="#"]'))
      .map((link) => {
        const id = (link.getAttribute("href") || "").slice(1);
        const section = id ? document.getElementById(id) : null;
        return section ? { link, section } : null;
      })
      .filter(Boolean);

    if (items.length === 0) return;

    const supportsScrollTargetGroup =
      typeof CSS !== "undefined" &&
      typeof CSS.supports === "function" &&
      CSS.supports("scroll-target-group: auto");

    if (supportsScrollTargetGroup) {
      const headerEl = document.querySelector(".site-header");
      let ariaRafId = 0;
      let trailingRafId = 0;
      const isMenuHiddenPopover = () =>
        Boolean(
          headerEl &&
          !headerEl.classList.contains("is-wide") &&
          menu.hasAttribute("popover") &&
          !menu.matches(":popover-open")
        );
      const isNearBottom = () =>
        window.scrollY > 0 &&
        window.innerHeight + window.scrollY >= document.documentElement.scrollHeight - 4;
      const syncNativeScrollspy = () => {
        // Chromium drops :target-current while a closed popover menu is display:none;
        // skip fallback tagging until the popover opens and re-sync on toggle.
        if (isMenuHiddenPopover()) return;
        const nearBottom = isNearBottom();
        const nativeCurrent = menu.querySelector("a:target-current");
        const firstLink = items[0].link;
        const lastLink = items[items.length - 1].link;
        const forceBottom = nearBottom && nativeCurrent !== lastLink;
        const forceTopFallback = !forceBottom && nativeCurrent === null;
        const currentLink = forceBottom ? lastLink : (nativeCurrent || firstLink);

        if (forceBottom) {
          menu.setAttribute("data-scrollspy-bottom", "true");
        } else {
          menu.removeAttribute("data-scrollspy-bottom");
        }
        items.forEach(({ link }) => {
          const isFallback = (forceBottom && link === lastLink) || (forceTopFallback && link === firstLink);
          link.classList.toggle("target-current", isFallback);
          link.setAttribute("aria-current", link === currentLink ? "true" : "false");
        });
      };
      const scheduleNativeSync = () => {
        // Immediately release bottom override when scrolling upward so the last tab never sticks.
        if (menu.hasAttribute("data-scrollspy-bottom") && !isNearBottom()) {
          menu.removeAttribute("data-scrollspy-bottom");
          items[items.length - 1].link.classList.remove("target-current");
        }
        // Throttle (never cancel) per-frame updates during continuous scrolling so state stays live.
        if (ariaRafId) return;
        ariaRafId = window.requestAnimationFrame(() => {
          ariaRafId = 0;
          syncNativeScrollspy();
        });
      };
      const scheduleTrailingSync = () => {
        if (trailingRafId) window.cancelAnimationFrame(trailingRafId);
        // Double-rAF once on scrollend/resize/hashchange/toggle to catch Chromium's post-scroll :target-current update.
        trailingRafId = window.requestAnimationFrame(() => {
          trailingRafId = window.requestAnimationFrame(() => {
            trailingRafId = 0;
            syncNativeScrollspy();
          });
        });
      };

      scheduleTrailingSync();
      menu.addEventListener("toggle", scheduleTrailingSync);
      document.addEventListener("scrollend", scheduleTrailingSync, { passive: true });
      window.addEventListener("scrollend", scheduleTrailingSync, { passive: true });
      window.addEventListener("scroll", scheduleNativeSync, { passive: true });
      window.addEventListener("resize", scheduleTrailingSync, { passive: true });
      window.addEventListener("hashchange", scheduleTrailingSync);
      return;
    }

    const header = document.querySelector(".site-header");
    let rafId = 0;

    function updateFallback() {
      rafId = 0;
      const headerHeight = header ? header.offsetHeight : 64;
      const activationLine = headerHeight + Math.min(window.innerHeight * 0.25, 160);
      const nearBottom =
        window.scrollY > 0 &&
        window.innerHeight + window.scrollY >= document.documentElement.scrollHeight - 4;
      let activeIndex = 0;

      if (nearBottom) {
        activeIndex = items.length - 1;
      } else {
        for (let i = 0; i < items.length; i += 1) {
          if (items[i].section.getBoundingClientRect().top <= activationLine) {
            activeIndex = i;
          } else {
            break;
          }
        }
      }

      items.forEach(({ link }, idx) => {
        const isActive = idx === activeIndex;
        link.classList.toggle("target-current", isActive);
        link.setAttribute("aria-current", isActive ? "true" : "false");
      });
    }

    function scheduleUpdate() {
      if (!rafId) rafId = window.requestAnimationFrame(updateFallback);
    }

    if ("IntersectionObserver" in window) {
      const observer = new IntersectionObserver(scheduleUpdate, {
        rootMargin: "-15% 0px -60% 0px",
        threshold: 0
      });
      items.forEach(({ section }) => observer.observe(section));
    }

    window.addEventListener("scroll", scheduleUpdate, { passive: true });
    window.addEventListener("resize", scheduleUpdate, { passive: true });
    window.addEventListener("hashchange", scheduleUpdate);
    updateFallback();
  }

  function initTabs() {
    const tabGroups = document.querySelectorAll("[data-tabs]");
    for (const root of tabGroups) {
      const tablist = root.querySelector('[role="tablist"]');
      if (!tablist) continue;
      const tabs = Array.from(tablist.querySelectorAll('[role="tab"]'));
      const panels = tabs.map((tab) => {
        const targetId = tab.getAttribute("data-panel");
        return targetId ? document.getElementById(targetId) : null;
      });

      function activate(index, moveFocus) {
        tabs.forEach((tab, idx) => {
          const selected = idx === index;
          tab.setAttribute("aria-selected", String(selected));
          tab.tabIndex = selected ? 0 : -1;
          const panel = panels[idx];
          if (panel) {
            if (selected) {
              panel.removeAttribute("hidden");
              panel.tabIndex = 0;
            } else {
              panel.setAttribute("hidden", "until-found");
              panel.removeAttribute("tabindex");
            }
          }
          if (selected) {
            tab.scrollIntoView({ block: "nearest", inline: "nearest" });
            if (moveFocus) tab.focus();
          }
        });
      }

      tablist.addEventListener("click", (event) => {
        const tab = event.target.closest('[role="tab"]');
        if (!tab) return;
        const idx = tabs.indexOf(tab);
        if (idx >= 0) activate(idx, false);
      });

      tablist.addEventListener("keydown", (event) => {
        const current = tabs.indexOf(document.activeElement);
        if (current < 0) return;
        let next = -1;
        if (event.key === "ArrowRight") next = (current + 1) % tabs.length;
        else if (event.key === "ArrowLeft") next = (current - 1 + tabs.length) % tabs.length;
        else if (event.key === "Home") next = 0;
        else if (event.key === "End") next = tabs.length - 1;
        if (next >= 0) {
          event.preventDefault();
          activate(next, true);
        }
      });

      root.addEventListener("beforematch", (event) => {
        const panel = event.target.closest('[role="tabpanel"]');
        if (!panel) return;
        const idx = panels.indexOf(panel);
        if (idx >= 0) activate(idx, false);
      });

      root._activateTabByPanelId = (panelId) => {
        const idx = panels.findIndex((p) => p && p.id === panelId);
        if (idx >= 0) activate(idx, false);
      };
    }
  }

  function initFormatFilter() {
    const input = document.getElementById("format-search");
    const status = document.getElementById("format-search-status");
    const emptyBox = document.getElementById("format-empty");
    const resetBtn = document.getElementById("format-reset");
    const tabsRoot = document.getElementById("formats-tabs");
    const allPanel = document.getElementById("panel-fmt-all");
    if (!input || !status || !tabsRoot || !allPanel) return;

    const cards = Array.from(allPanel.querySelectorAll(".format-card"));
    const chips = Array.from(allPanel.querySelectorAll(".ext-chip"));
    const totalCount = chips.length;

    function applyFilter() {
      const query = input.value.trim().toLowerCase();
      if (!query) {
        cards.forEach((card) => { card.hidden = false; });
        chips.forEach((chip) => {
          chip.classList.remove("is-dim", "is-match");
        });
        if (emptyBox) emptyBox.hidden = true;
        status.textContent = `${totalCount} format entries across 7 categories`;
        return;
      }

      if (typeof tabsRoot._activateTabByPanelId === "function") {
        tabsRoot._activateTabByPanelId("panel-fmt-all");
      }

      let matches = 0;
      cards.forEach((card) => {
        const cardTitle = card.querySelector("h3")?.textContent.toLowerCase() || "";
        const cardTags = Array.from(card.querySelectorAll(".ext-chip"));
        const titleMatched = cardTitle.includes(query);
        let cardHasMatch = titleMatched;
        let chipHits = 0;

        cardTags.forEach((chip) => {
          const text = chip.textContent.toLowerCase();
          const keywords = (chip.getAttribute("data-keywords") || "").toLowerCase();
          const hit = text.includes(query) || keywords.includes(query);
          chip.classList.toggle("is-match", hit);
          chip.classList.toggle("is-dim", !hit && !titleMatched);
          if (hit) {
            cardHasMatch = true;
            chipHits += 1;
            matches += 1;
          }
        });
        if (titleMatched && chipHits === 0) {
          matches += cardTags.length;
        }

        card.hidden = !cardHasMatch;
      });

      if (emptyBox) emptyBox.hidden = matches > 0 || cards.some((c) => !c.hidden);
      status.textContent = matches > 0
        ? `${matches} matching ${matches === 1 ? "format" : "formats"} for "${input.value.trim()}"`
        : `No formats matched "${input.value.trim()}"`;
    }

    input.addEventListener("input", applyFilter);
    if (resetBtn) {
      resetBtn.addEventListener("click", () => {
        input.value = "";
        applyFilter();
        input.focus();
      });
    }
  }

  function initReleaseVerification() {
    const versionBadge = document.getElementById("release-version-badge");
    const shaEl = document.getElementById("release-sha256");
    const downloadLinks = document.querySelectorAll("[data-apk-download]");
    const copyBtn = document.getElementById("copy-sha-btn");
    const copyStatus = document.getElementById("copy-sha-status");

    if (window.location.protocol.startsWith("http") && (versionBadge || shaEl || downloadLinks.length)) {
      fetch("version.json", { cache: "no-cache" })
        .then((res) => (res.ok ? res.json() : null))
        .then((manifest) => {
          if (!manifest) return;
          if (versionBadge && manifest.versionName && manifest.versionCode) {
            versionBadge.textContent = `v${manifest.versionName} (code ${manifest.versionCode})`;
          }
          if (shaEl && manifest.sha256) {
            shaEl.textContent = manifest.sha256;
          }
          if (manifest.versionName) {
            document.querySelectorAll("[data-release-version]").forEach((el) => {
              el.textContent = `v${manifest.versionName}`;
            });
            document.querySelectorAll("[data-release-apk-name]").forEach((el) => {
              el.textContent = `sha256sum fullfilestudio-v${manifest.versionName}-imp-release.apk`;
            });
          }
          if (manifest.apkUrl) {
            downloadLinks.forEach((link) => {
              link.setAttribute("href", manifest.apkUrl);
            });
          }
        })
        .catch(() => {
          /* Keep static pre-rendered values */
        });
    }

    if (copyBtn && shaEl && copyStatus) {
      copyBtn.addEventListener("click", async () => {
        const value = shaEl.textContent.trim();
        let copied = false;
        if (navigator.clipboard && window.isSecureContext) {
          try {
            await navigator.clipboard.writeText(value);
            copied = true;
          } catch (_) {
            copied = false;
          }
        }
        if (!copied) {
          const temp = document.createElement("textarea");
          temp.value = value;
          temp.setAttribute("readonly", "");
          temp.style.position = "fixed";
          temp.style.insetInlineStart = "-9999px";
          document.body.appendChild(temp);
          temp.select();
          try { copied = document.execCommand("copy"); } catch (_) { copied = false; }
          document.body.removeChild(temp);
        }
        copyStatus.textContent = copied ? "SHA-256 copied to clipboard" : "Select the hash to copy manually";
      });
    }
  }

  function initLicenseSearch() {
    const pre = document.getElementById("license-pre");
    const input = document.getElementById("license-search");
    const prevBtn = document.getElementById("license-prev");
    const nextBtn = document.getElementById("license-next");
    const clearBtn = document.getElementById("license-clear");
    const status = document.getElementById("license-status");
    const jumpBtns = document.querySelectorAll("[data-license-jump]");
    if (!pre || !input || !status) return;

    const rawText = pre.textContent || "";
    let marks = [];
    let currentIdx = -1;

    function renderPlain() {
      pre.textContent = rawText;
      marks = [];
      currentIdx = -1;
      status.textContent = "Showing full third-party license text";
      if (prevBtn) prevBtn.disabled = true;
      if (nextBtn) nextBtn.disabled = true;
    }

    function focusMark(idx) {
      if (!marks.length) return;
      marks.forEach((m) => m.classList.remove("is-current"));
      currentIdx = ((idx % marks.length) + marks.length) % marks.length;
      const target = marks[currentIdx];
      target.classList.add("is-current");
      target.scrollIntoView({ block: "center", behavior: "auto" });
      status.textContent = `Match ${currentIdx + 1} of ${marks.length}`;
    }

    function runSearch(term) {
      const q = term.trim();
      if (!q || q.length < 2) {
        renderPlain();
        return;
      }

      const lowerRaw = rawText.toLowerCase();
      const lowerQ = q.toLowerCase();
      const frag = document.createDocumentFragment();
      let cursor = 0;
      let count = 0;

      while (cursor < rawText.length && count < 400) {
        const idx = lowerRaw.indexOf(lowerQ, cursor);
        if (idx === -1) break;
        if (idx > cursor) {
          frag.appendChild(document.createTextNode(rawText.slice(cursor, idx)));
        }
        const mark = document.createElement("mark");
        mark.textContent = rawText.slice(idx, idx + q.length);
        frag.appendChild(mark);
        cursor = idx + q.length;
        count += 1;
      }
      if (cursor < rawText.length) {
        frag.appendChild(document.createTextNode(rawText.slice(cursor)));
      }

      pre.replaceChildren(frag);
      marks = Array.from(pre.querySelectorAll("mark"));
      if (prevBtn) prevBtn.disabled = marks.length === 0;
      if (nextBtn) nextBtn.disabled = marks.length === 0;

      if (marks.length) {
        focusMark(0);
      } else {
        status.textContent = `No matches for "${q}"`;
      }
    }

    input.addEventListener("input", () => runSearch(input.value));
    input.addEventListener("keydown", (event) => {
      if (event.key === "Enter" && marks.length) {
        event.preventDefault();
        focusMark(event.shiftKey ? currentIdx - 1 : currentIdx + 1);
      }
    });
    if (prevBtn) prevBtn.addEventListener("click", () => focusMark(currentIdx - 1));
    if (nextBtn) nextBtn.addEventListener("click", () => focusMark(currentIdx + 1));
    if (clearBtn) {
      clearBtn.addEventListener("click", () => {
        input.value = "";
        renderPlain();
        input.focus();
      });
    }
    jumpBtns.forEach((btn) => {
      btn.addEventListener("click", () => {
        const term = btn.getAttribute("data-license-jump") || "";
        input.value = term;
        runSearch(term);
      });
    });
  }

  function initRatings() {
    const section = document.getElementById("ratings");
    if (!section) return;
    const url = section.getAttribute("data-ratings-url");
    const averageEl = document.getElementById("rating-average");
    const countEl = document.getElementById("rating-count");
    const starsEl = document.getElementById("rating-stars");
    const fillEl = document.getElementById("rating-stars-fill");
    if (!url || !averageEl || !countEl || !starsEl || !fillEl) return;

    function render(counts) {
      const total = counts.reduce((sum, value) => sum + value, 0);
      const weighted = counts.reduce((sum, value, index) => sum + value * (index + 1), 0);
      section.querySelectorAll("[data-star]").forEach((bar) => {
        const star = Number(bar.getAttribute("data-star"));
        const value = counts[star - 1] || 0;
        bar.style.width = total ? `${(value / total) * 100}%` : "0%";
      });
      section.querySelectorAll("[data-star-count]").forEach((cell) => {
        const star = Number(cell.getAttribute("data-star-count"));
        cell.textContent = String(counts[star - 1] || 0);
      });
      if (!total) {
        averageEl.textContent = "\u2013";
        fillEl.style.width = "0%";
        starsEl.setAttribute("aria-label", "No ratings yet");
        countEl.textContent = "No ratings yet";
        return;
      }
      const average = weighted / total;
      averageEl.textContent = average.toFixed(1);
      fillEl.style.width = `${(average / 5) * 100}%`;
      starsEl.setAttribute("aria-label", `Average rating ${average.toFixed(1)} out of 5`);
      countEl.textContent = total === 1 ? "Based on 1 rating" : `Based on ${total.toLocaleString("en-US")} ratings`;
    }

    if (!window.location.protocol.startsWith("http")) {
      render([0, 0, 0, 0, 0]);
      return;
    }

    fetch(url, { cache: "no-store", credentials: "omit", referrerPolicy: "no-referrer" })
      .then((res) => (res.ok ? res.json() : Promise.reject(new Error(`HTTP ${res.status}`))))
      .then((data) => {
        const counts = [0, 0, 0, 0, 0];
        if (data && typeof data === "object") {
          Object.values(data).forEach((entry) => {
            const stars = entry && Number(entry.stars);
            if (Number.isInteger(stars) && stars >= 1 && stars <= 5) counts[stars - 1] += 1;
          });
        }
        render(counts);
      })
      .catch(() => {
        averageEl.textContent = "\u2013";
        countEl.textContent = "Ratings are temporarily unavailable";
      });
  }

  function initSponsors() {
    const section = document.getElementById("sponsors");
    if (!section) return;
    const base = section.getAttribute("data-firebase-url");
    const apiKey = (section.getAttribute("data-api-key") || "").trim();
    const list = document.getElementById("sponsor-list");
    const empty = document.getElementById("sponsor-empty");
    const form = document.getElementById("sponsor-form");
    const nameInput = document.getElementById("sponsor-name");
    const submit = document.getElementById("sponsor-submit");
    const remove = document.getElementById("sponsor-remove");
    const status = document.getElementById("sponsor-status");
    if (!base || !list || !empty || !form || !nameInput || !submit || !remove || !status) return;

    const SESSION_KEY = "ffs-firebase-session";
    const LATIN = "A-Za-z\u00C0-\u00D6\u00D8-\u00F6\u00F8-\u017F";
    const CYRILLIC = "\u0400-\u0481\u048A-\u04FF";
    const HAN = "\u4E00-\u9FFF";
    const SINGLE_SCRIPT = [LATIN, CYRILLIC, HAN].map((letters) => new RegExp(`^[0-9 _'${letters}-]+$`));
    const HAS_LETTER = new RegExp(`[${LATIN}${CYRILLIC}${HAN}]`);
    const API_KEY_PATTERN = /^AIza[0-9A-Za-z_-]{35}$/;
    const UID_PATTERN = /^[A-Za-z0-9]{6,128}$/;
    let ownUid = null;
    let idToken = null;
    let idTokenExpiresAt = 0;

    function normalizeName(raw) {
      if (typeof raw !== "string") return null;
      const name = raw.normalize("NFC").replace(/[\t\n\v\f\r \p{Z}]+/gu, " ").replace(/^ | $/g, "");
      if (name.length < 2 || name.length > 32) return null;
      if (!SINGLE_SCRIPT.some((pattern) => pattern.test(name)) || !HAS_LETTER.test(name)) return null;
      const lower = name.toLowerCase();
      if (lower.includes("http") || lower.includes("www")) return null;
      return name;
    }

    function loadSession() {
      try {
        const stored = JSON.parse(window.localStorage.getItem(SESSION_KEY) || "null");
        if (stored && UID_PATTERN.test(stored.uid || "") && typeof stored.refreshToken === "string" && stored.refreshToken) return stored;
      } catch (_) {
        return null;
      }
      return null;
    }

    function saveSession(uid, refreshToken) {
      try {
        window.localStorage.setItem(SESSION_KEY, JSON.stringify({ uid, refreshToken }));
      } catch (_) {
        return;
      }
    }

    async function exchange(url, init, signUpRequest) {
      const res = await fetch(url, { ...init, credentials: "omit", referrerPolicy: "no-referrer", cache: "no-store" });
      const body = await res.json().catch(() => null);
      if (!res.ok || !body) return { ok: false, status: res.status };
      const uid = signUpRequest ? body.localId : body.user_id;
      const token = signUpRequest ? body.idToken : body.id_token;
      const refreshToken = signUpRequest ? body.refreshToken : body.refresh_token;
      const expiresIn = Number(signUpRequest ? body.expiresIn : body.expires_in) || 3600;
      if (!UID_PATTERN.test(uid || "") || typeof token !== "string" || !token || typeof refreshToken !== "string" || !refreshToken) {
        return { ok: false, status: 0 };
      }
      return { ok: true, uid, token, refreshToken, expiresIn };
    }

    async function session() {
      if (ownUid && idToken && Date.now() < idTokenExpiresAt - 300000) return { uid: ownUid, token: idToken };
      const stored = loadSession();
      let result = null;
      if (stored) {
        result = await exchange(`https://securetoken.googleapis.com/v1/token?key=${encodeURIComponent(apiKey)}`, {
          method: "POST",
          headers: { "Content-Type": "application/x-www-form-urlencoded" },
          body: `grant_type=refresh_token&refresh_token=${encodeURIComponent(stored.refreshToken)}`
        }, false);
        if (result.ok && result.uid !== stored.uid) result = { ok: false, status: 400 };
        if (!result.ok && result.status !== 400) throw new Error("auth unavailable");
      }
      if (!result || !result.ok) {
        result = await exchange(`https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=${encodeURIComponent(apiKey)}`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ returnSecureToken: true })
        }, true);
        if (!result.ok) throw new Error("auth unavailable");
      }
      saveSession(result.uid, result.refreshToken);
      ownUid = result.uid;
      idToken = result.token;
      idTokenExpiresAt = Date.now() + Math.min(result.expiresIn, 3600) * 1000;
      return { uid: ownUid, token: idToken };
    }

    async function writeOwnEntry(method, payload) {
      for (let attempt = 0; attempt < 2; attempt += 1) {
        const { uid, token } = await session();
        const res = await fetch(`${base}/sponsors/${uid}.json?auth=${encodeURIComponent(token)}`, {
          method,
          headers: { "Content-Type": "application/json" },
          body: payload === undefined ? undefined : JSON.stringify(payload),
          credentials: "omit",
          referrerPolicy: "no-referrer",
          cache: "no-store"
        });
        if (res.ok) return true;
        const text = (await res.text().catch(() => "")).toLowerCase();
        if (attempt === 0 && (res.status === 401 || res.status === 403) && (text.includes("token") || text.includes("expired"))) {
          idToken = null;
          continue;
        }
        return false;
      }
      return false;
    }

    function renderSponsors(data) {
      list.replaceChildren();
      const entries = data && typeof data === "object" ? Object.entries(data) : [];
      const valid = entries
        .map(([uid, entry]) => ({ uid, name: entry ? normalizeName(entry.name) : null, since: Number(entry && entry.since) || 0 }))
        .filter((entry) => entry.name)
        .sort((a, b) => a.since - b.since);
      const own = ownUid || (loadSession() || {}).uid;
      remove.hidden = !valid.some((entry) => entry.uid === own);
      if (!valid.length) {
        empty.textContent = "Be the first name on the wall.";
        list.appendChild(empty);
        return;
      }
      valid.forEach((entry) => {
        const li = document.createElement("li");
        li.textContent = entry.name;
        list.appendChild(li);
      });
    }

    function refreshWall() {
      if (!window.location.protocol.startsWith("http")) {
        renderSponsors(null);
        return Promise.resolve();
      }
      return fetch(`${base}/sponsors.json`, { cache: "no-store", credentials: "omit", referrerPolicy: "no-referrer" })
        .then((res) => (res.ok ? res.json() : Promise.reject(new Error(`HTTP ${res.status}`))))
        .then(renderSponsors)
        .catch(() => {
          empty.textContent = "The sponsor wall is temporarily unavailable.";
          list.replaceChildren(empty);
        });
    }

    refreshWall();

    if (!API_KEY_PATTERN.test(apiKey)) {
      nameInput.disabled = true;
      submit.disabled = true;
      status.textContent = "Adding names will open soon.";
      return;
    }

    async function run(action, successText, failureText) {
      submit.disabled = true;
      remove.disabled = true;
      status.textContent = "Sending\u2026";
      try {
        const ok = await action();
        status.textContent = ok ? successText : failureText;
        if (ok) await refreshWall();
        return ok;
      } catch (_) {
        status.textContent = "Network error. Please try again later.";
        return false;
      } finally {
        submit.disabled = false;
        remove.disabled = false;
      }
    }

    form.addEventListener("submit", async (event) => {
      event.preventDefault();
      const name = normalizeName(nameInput.value);
      if (!name) {
        status.textContent = "Use 2\u201332 characters: letters of one alphabet, digits, spaces, - _ or '. Links are not allowed.";
        return;
      }
      const ok = await run(
        () => writeOwnEntry("PUT", { name, since: { ".sv": "timestamp" } }),
        "Thank you! Your name is on the wall.",
        "The name was rejected. Please wait a minute and try again."
      );
      if (ok) form.reset();
    });

    remove.addEventListener("click", () => {
      run(
        () => writeOwnEntry("DELETE"),
        "Your name has been removed from the wall.",
        "The name could not be removed. Please wait a minute and try again."
      );
    });
  }

  document.addEventListener("DOMContentLoaded", () => {
    initNavbar();
    initScrollspy();
    initTabs();
    initFormatFilter();
    initReleaseVerification();
    initLicenseSearch();
    initRatings();
    initSponsors();
  });
})();
