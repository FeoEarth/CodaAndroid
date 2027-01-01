// SPDX-License-Identifier: AGPL-3.0-or-later
"use strict";

// Library requests belong to one TV/account snapshot. Streaming playback ticks
// must not replace a focused card or restart a provider refresh.
window.createCodaLibrary = function createCodaLibrary({api, renderTrackRows, renderEntryCards, openCollection, toast}) {
  const $ = id => document.getElementById(id);
  const groups = $("library-playlists-container");
  const refresh = $("btn-refresh-library");
  const status = $("library-status");
  const retry = $("btn-library-retry");
  const more = $("btn-library-more");
  let source = null;
  let request = 0;
  let timer = null;
  let validUntil = 0;
  let next = null;
  let busy = false;

  function message(text, canRetry = false) {
    status.textContent = text;
    status.hidden = !text;
    retry.hidden = !canRetry;
  }

  function renderOverview(data) {
    const recent = data.history || [];
    $("history-section").hidden = !recent.length;
    renderTrackRows($("history-shelf"), recent.slice(0, 6));
    const counts = data.counts || {};
    $("lib-count-favorites").textContent = (counts.favorites || 0) + " 首";
    $("lib-count-history").textContent = (counts.history || 0) + " 首";
    $("lib-count-downloads").textContent = (counts.downloads || 0) + " 首";
    $("lib-count-local").textContent = counts.hasLocal ? "可浏览本地曲目" : "暂无本地音乐";
    const daily = data.dailyProviders || [];
    $("library-daily-section").hidden = !daily.length;
    const chips = $("library-daily-chips");
    chips.replaceChildren();
    daily.forEach(p => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "pill-btn";
      btn.textContent = (p.label || p.id) + " · 每日推荐";
      btn.onclick = () => openCollection({type: "daily", providerId: p.id, title: btn.textContent});
      chips.appendChild(btn);
    });
  }

  function renderGroups(pages, append) {
    if (!append) groups.replaceChildren();
    for (const page of pages) {
      if (!page.items?.length) continue;
      const id = page.providerId || page.providerLabel;
      let block = Array.from(groups.children).find(item => item.dataset.provider === id);
      if (!block) {
        block = document.createElement("div");
        block.dataset.provider = id;
        block.className = "lib-group-block";
        const head = document.createElement("div");
        head.className = "section-subhead";
        head.textContent = (page.providerLabel || id) + " 歌单";
        const grid = document.createElement("div");
        grid.className = "entry-grid";
        block.append(head, grid);
        groups.appendChild(block);
      }
      const cards = document.createDocumentFragment();
      renderEntryCards(cards, page.items, "暂无歌单");
      block.querySelector(".entry-grid").appendChild(cards);
    }
  }

  function reset() {
    ++request;
    clearTimeout(timer);
    timer = null;
    source = null;
    validUntil = 0;
    busy = false;
    next = null;
    groups.replaceChildren();
    groups.removeAttribute("aria-busy");
    renderOverview({});
    refresh.disabled = false;
    more.hidden = true;
    message("");
  }

  async function load({force = false, offset = 0, attempt = 0} = {}) {
    if (busy || source === null) return;
    clearTimeout(timer);
    timer = null;
    const id = ++request;
    busy = true;
    groups.setAttribute("aria-busy", "true");
    refresh.disabled = more.disabled = true;
    message(offset ? "正在加载更多歌单…" : "正在从电视加载歌单…");
    const query = offset ? "?offset=" + offset : force ? "?refresh=1" : "";
    try {
      const data = await api("GET", "/api/catalog/library" + query);
      if (request !== id) return;
      if (!offset) renderOverview(data);
      renderGroups(data.playlistGroups || [], offset > 0);
      next = data.nextPlaylistOffset;
      more.hidden = !(next > offset) || !!data.playlistsLoading;
      const failed = data.playlistErrors || [];
      validUntil = Date.now() + 5000;
      if (data.playlistsLoading) {
        if (attempt < 5) {
          timer = setTimeout(() => load({attempt: attempt + 1}), Math.min(1000 * (attempt + 1), 3500));
        } else {
          message("部分平台仍未返回歌单", true);
        }
      } else if (failed.length) {
        message(failed.join("、") + " 的歌单加载失败", true);
      } else {
        validUntil = Date.now() + 30000;
        message(groups.childElementCount ? "" : data.playlistSources
          ? "当前账号还没有歌单" : "在电视上登录支持歌单的音乐平台后，即可查看歌单。");
        if (force) toast("电视音乐库已刷新");
      }
    } catch (error) {
      if (request !== id) return;
      validUntil = Date.now() + 5000;
      message(offset ? "更多歌单加载失败" : "电视音乐库加载失败", true);
      if (force) toast(error.message);
    } finally {
      if (id === request) {
        busy = false;
        refresh.disabled = more.disabled = false;
        groups.removeAttribute("aria-busy");
      }
    }
  }

  function sync(state, connected) {
    const key = JSON.stringify([state.accounts, state.plugins?.plugins?.map(p => [p.id, p.enabled, p.version])]);
    if (source !== key) {
      if (source !== null) $("btn-collection-close").click();
      reset();
      source = key;
      load();
    } else if (connected) {
      load();
    }
  }

  refresh.onclick = retry.onclick = () => load({force: true});
  more.onclick = () => load({offset: next});
  return { reset, sync, open: () => { if (Date.now() >= validUntil && !timer) load(); } };
};
