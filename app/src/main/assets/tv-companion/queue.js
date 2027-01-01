// SPDX-License-Identifier: AGPL-3.0-or-later
"use strict";

// Keep the TV's occurrence IDs and absolute positions. Filtering the list never renumbers a move.
window.createCodaQueue = function createCodaQueue({ api, command, action, icon, thumbnail, trackLabel, formatTime, toast }) {
  const $ = id => document.getElementById(id);
  const list = $("queue-list");
  const input = $("queue-query");
  const filter = $("queue-filter");
  const confirm = $("queue-confirm");
  let snapshot = [];
  let offset = 0, size = 0, current = -1, pageSize = 60;
  let request = 0, debounce = null, reveal = false;
  let cache = new Map();

  function makeRow(item, index) {
    const row = document.createElement("div");
    row.className = "list-row" + (item.current ? " current" : "");
    const number = document.createElement("span");
    number.className = "queue-number";
    number.textContent = index + 1;
    const main = trackLabel(item.title, item.artist, () => command("queue_play", { slotId: item.id }));
    main.title = [item.title, item.artist].filter(Boolean).join(" · ");
    const thumb = thumbnail(item.artwork, "list-thumb");
    if (item.current) {
      thumb.appendChild(icon("wave"));
      main.setAttribute("aria-current", "true");
    }
    const duration = document.createElement("span");
    duration.className = "queue-duration";
    duration.textContent = item.durationMs > 0 ? formatTime(item.durationMs) : "";
    const actions = document.createElement("div");
    actions.className = "row-actions";
    const move = to => command("queue_move", { from: index, to, slotId: item.id });
    if (index > 0) actions.appendChild(action("up", "上移", () => move(index - 1)));
    if (index + 1 < size) actions.appendChild(action("down", "下移", () => move(index + 1)));
    if (!item.current) actions.appendChild(action("close", "移除", () => command("queue_remove", {slotId: item.id})));
    row.append(number, thumb, main, duration, actions);
    return row;
  }

  function locate() {
    if (!reveal || !list.clientHeight) return;
    const row = list.querySelector(".current");
    if (!row) return;
    list.scrollTop = row.offsetTop - (list.clientHeight - row.offsetHeight) / 2;
    reveal = false;
  }

  function show(items, total) {
    const query = input.value.trim();
    $("queue-count").textContent = "共 " + size + " 首";
    $("queue-head").hidden = !size || !filter.hidden;
    $("btn-queue-locate").hidden = current < 0;
    $("btn-clear-queue").hidden = current >= size - 1;
    $("queue-pages").hidden = total <= pageSize;
    $("queue-page").textContent = (offset + 1) + "–" + (offset + items.length) + " / " + total;
    $("queue-prev").disabled = !offset;
    $("queue-next").disabled = offset + items.length >= total;
    if (!items.length) {
      const empty = document.createElement("div");
      empty.className = "record-empty";
      const title = document.createElement("h2");
      title.textContent = query ? "队列里没有匹配的歌曲" : "待播队列为空";
      const search = document.createElement("button");
      search.type = "button";
      search.className = "pill-btn";
      search.append(icon("search"), query ? "去音乐库搜索" : "搜索点歌");
      search.onclick = () => {
        $("btn-browse").click();
        if (query) {
          $("catalog-search-input").value = query;
          $("catalog-search-form").requestSubmit();
        }
      };
      empty.append(icon("queue"), title, search);
      list.replaceChildren(empty);
      cache.clear();
      return;
    }
    // Reuse unchanged rows and artwork. A tick or a different song changing must not reset focus.
    const next = new Map();
    const focused = document.activeElement;
    const focusedRow = list.contains(focused) ? focused.closest(".list-row") : null;
    const previousIndex = focusedRow && Array.from(list.children).indexOf(focusedRow);
    items.forEach((item, i) => {
      const index = item.index ?? offset + i;
      const key = item.id;
      const signature = JSON.stringify([index, index + 1 < size, item]);
      const cached = cache.get(key);
      const row = cached?.signature === signature ? cached.row : makeRow(item, index);
      row.dataset.slot = key;
      next.set(key, { signature, row });
      if (list.children[i] !== row) list.insertBefore(row, list.children[i] || null);
    });
    while (list.children.length > items.length) list.lastChild.remove();
    cache = next;
    if (focusedRow && !focused.isConnected) {
      const target = next.get(focusedRow.dataset.slot)?.row || list.children[Math.min(previousIndex, items.length - 1)];
      target.querySelector(".list-main").focus({ preventScroll: true });
    }
    locate();
  }

  async function refresh() {
    clearTimeout(debounce);
    const id = ++request;
    const q = input.value.trim();
    list.removeAttribute("aria-busy");
    if (size <= pageSize || (!offset && !q)) {
      const match = text => String(text || "").toLowerCase().includes(q.toLowerCase());
      const items = q ? snapshot.filter(item => match(item.title) || match(item.artist)) : snapshot;
      show(items, q ? items.length : size);
      return;
    }
    try {
      list.setAttribute("aria-busy", "true");
      const data = await api("GET", "/api/queue?" + new URLSearchParams({ offset, q }));
      if (request !== id) return;
      size = data.size;
      if (offset && offset >= data.total) {
        offset = 0;
        return refresh();
      }
      show(data.queue, data.total);
    } catch (err) {
      if (request === id) toast(err.message);
    } finally {
      if (request === id) list.removeAttribute("aria-busy");
    }
  }

  function toggleFilter(open) {
    $("btn-queue-find").setAttribute("aria-expanded", String(open));
    filter.hidden = !open;
    $("queue-head").hidden = open || !size;
    if (open) input.focus();
    else {
      input.value = "";
      offset = 0;
      refresh();
      $("btn-queue-find").focus();
    }
  }
  $("btn-queue-find").onclick = () => toggleFilter(true);
  $("btn-queue-done").onclick = () => toggleFilter(false);
  input.onkeydown = e => {
    if (e.key === "Escape") { e.preventDefault(); toggleFilter(false); }
  };
  input.oninput = () => {
    offset = 0;
    reveal = false;
    ++request;
    clearTimeout(debounce);
    if (size > pageSize) debounce = setTimeout(refresh, 180);
    else refresh();
  };
  function go(start, center) {
    offset = Math.max(0, start);
    reveal = center;
    list.scrollTop = 0;
    refresh();
  }
  $("queue-prev").onclick = () => go(offset - pageSize, false);
  $("queue-next").onclick = () => go(offset + pageSize, false);
  $("btn-queue-locate").onclick = () => go(Math.floor(current / pageSize) * pageSize, true);
  $("btn-clear-queue").onclick = () => confirm.showModal();
  $("queue-clear-confirm").onclick = () => {
    confirm.close();
    command("queue_clear");
  };

  function render(state) {
    const first = !size;
    snapshot = (state.queue || []).map((item, index) => ({ ...item, index: item.index ?? index }));
    size = state.queueSize ?? snapshot.length;
    current = state.queueIndex ?? snapshot.findIndex(item => item.current);
    pageSize = state.queuePageSize || 60;
    if (!size) {
      filter.hidden = true;
      input.value = "";
      $("btn-queue-find").setAttribute("aria-expanded", "false");
    }
    if (confirm.open) confirm.close();
    if (first || offset >= size) go(Math.floor(current / pageSize) * pageSize, current >= 0);
    else refresh();
  }
  return { render, locate };
};
