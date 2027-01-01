// SPDX-License-Identifier: AGPL-3.0-or-later
(function () {
  "use strict";

  const STORAGE_KEY = "coda_tv_connect_session_v2";
  const MULTI_TV_KEY = "coda_tv_known_endpoints_v1";
  const $ = (id) => document.getElementById(id);

  if (location.protocol === "https:") {
    for (const label of document.querySelectorAll("[data-transport-label]")) label.textContent = "HTTPS";
  }

  let session = loadSession();
  let state = null;
  let sse = null;
  let ws = null;
  let wsOpened = false;
  let wsPingTimer = null;
  let wsFallbackUntil = 0;
  let rememberedTv = null;
  let reconnectTimer = null;
  let missed = 0;
  let lastEvent = 0;
  let pendingFiles = [];
  let editingPlugin = null;

  let lastInputId = "";
  let lastInputActive = false;

  // Search & Library state
  let searchId = 0;
  let collectionId = 0;
  let currentCollection = null; // { title, subtitle, artwork, tracks }

  function isWsOpen() {
    return Boolean(ws && ws.readyState === WebSocket.OPEN);
  }

  function wsSend(payload) {
    if (!isWsOpen()) return false;
    try {
      ws.send(JSON.stringify(payload));
      return true;
    } catch {
      return false;
    }
  }

  const player = window.createCodaPlayer({
    command: sendCommand,
    key: sendKey,
    tilt: sendTouchTilt,
    isWsOpen,
    browse: switchSection,
    openPlayer: openNowPlaying,
    closePlayer: closeNowPlaying,
    openDrawer: openSideDrawer,
    formatTime,
  });

  let pointerNonce = "", pointerSeq = 0;
  const pointerAvailable = () => Boolean(session && pointerNonce && isWsOpen());
  const pointer = window.createCodaPointer({
    available: pointerAvailable, system: () => state?.system, cancelPad: player.cancelPad, toast,
    send(action, dx, dy, smooth) {
      if (!pointerAvailable() || (action === "move" && ws.bufferedAmount > 8192)) return;
      const seq = ++pointerSeq;
      const path = [pointerNonce, action, dx, dy, smooth].join("/");
      const sig = window.CodaCrypto.signRequest(session.secretKey, "POINTER", path, seq);
      wsSend({type: "pointer", action, dx, dy, smooth, seq, sig});
    }
  });

  const queue = window.createCodaQueue({
    api, command: sendCommand, action, icon, thumbnail, trackLabel, formatTime, toast
  });

  const library = window.createCodaLibrary({
    api, renderTrackRows, renderEntryCards, openCollection, toast
  });

  const preferences = window.createCodaSettings({
    api, secureApi, icon, onOpen: id => {
      if (id === "diagnostics" && session) refreshDiagnosticsSummary();
    }
  });

  function icon(name) {
    const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    svg.setAttribute("class", "icon");
    svg.setAttribute("aria-hidden", "true");
    const use = document.createElementNS(svg.namespaceURI, "use");
    use.setAttribute("href", "#i-" + name);
    svg.appendChild(use);
    return svg;
  }

  function action(name, label, click) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "icon-btn";
    btn.title = label;
    btn.setAttribute("aria-label", label);
    btn.appendChild(icon(name));
    btn.onclick = click;
    return btn;
  }

  function thumbnail(url, className) {
    const frame = document.createElement("span");
    frame.className = className;
    frame.appendChild(icon("note"));
    if (url) {
      const img = document.createElement("img");
      img.alt = "";
      img.loading = "lazy";
      img.onerror = () => img.remove();
      img.src = url;
      frame.appendChild(img);
    }
    return frame;
  }

  function loadSession() {
    try {
      const raw = localStorage.getItem(STORAGE_KEY);
      if (!raw) return null;
      const obj = JSON.parse(raw);
      return obj && obj.deviceId && obj.secretKey ? obj : null;
    } catch { return null; }
  }

  function saveSession(next) {
    session = next;
    try {
      if (next) localStorage.setItem(STORAGE_KEY, JSON.stringify(next));
      else localStorage.removeItem(STORAGE_KEY);
    } catch { /* Storage can be disabled. Keep this tab connected in memory. */ }
  }

  function loadKnownTvs() {
    try {
      const raw = localStorage.getItem(MULTI_TV_KEY);
      const arr = raw ? JSON.parse(raw) : [];
      return Array.isArray(arr) ? arr.filter((x) => x && x.origin) : [];
    } catch { return []; }
  }

  function saveKnownTvs(list) {
    try { localStorage.setItem(MULTI_TV_KEY, JSON.stringify(list.slice(0, 20))); }
    catch { /* Private browsing can disable persistent bookmarks. */ }
  }

  function rememberCurrentTv(tvName) {
    const origin = window.location.origin;
    if (!origin || origin === "null") return;
    const list = loadKnownTvs();
    const existing = list.find((item) => item.origin === origin);
    const now = Date.now();
    if (existing) {
      if (tvName) existing.tvName = tvName;
      existing.lastSeen = now;
    } else {
      list.unshift({ origin, tvName: tvName || "Coda TV", alias: "", lastSeen: now });
    }
    saveKnownTvs(list);
    renderMultiTvList();
  }

  function nextSeq() {
    if (!session) return 1;
    session.seq = (Number(session.seq) || 0) + 1;
    saveSession(session);
    return session.seq;
  }

  function toast(msg) {
    const host = $("toast-host");
    const target = document.querySelector("dialog[open]") || document.body;
    if (host.parentElement !== target) target.appendChild(host);
    const el = document.createElement("div");
    el.className = "toast";
    el.textContent = msg;
    host.appendChild(el);
    setTimeout(() => el.remove(), 3200);
  }

  function formatTime(ms) {
    const total = Math.max(0, Math.floor((ms || 0) / 1000));
    const m = Math.floor(total / 60);
    const s = total % 60;
    return m + ":" + String(s).padStart(2, "0");
  }

  function signPathOnly(pathWithQuery) {
    const idx = pathWithQuery.indexOf("?");
    return idx >= 0 ? pathWithQuery.slice(0, idx) : pathWithQuery;
  }

  function authHeaders(method, pathWithQuery) {
    if (!session) throw new Error("未配对");
    const ts = Math.floor(Date.now() / 1000);
    const sig = window.CodaCrypto.signRequest(session.secretKey, method, signPathOnly(pathWithQuery), ts);
    return {
      "X-Coda-Device": session.deviceId,
      "X-Coda-Ts": String(ts),
      "X-Coda-Sig": sig,
    };
  }

  async function api(method, path, bodyObj) {
    const owner = session;
    const headers = authHeaders(method, path);
    if (bodyObj !== undefined) headers["Content-Type"] = "application/json";
    const resp = await fetch(path, {
      signal: path.startsWith("/api/catalog/") ? AbortSignal.timeout?.(25000) : undefined,
      method,
      headers,
      body: bodyObj !== undefined ? JSON.stringify(bodyObj) : undefined,
    });
    const data = await resp.json().catch(() => ({}));
    if (session !== owner) throw new Error("电视连接已更改");
    if (resp.status === 401) {
      disconnectLocal(false);
      throw new Error(data.error || "连接已失效，请重新配对");
    }
    if (!resp.ok) throw new Error(data.error || "请求失败 (" + resp.status + ")");
    return data;
  }

  async function secureApi(path, purpose, payloadObj) {
    if (!session) {
      openPairDialog();
      throw new Error("请先连接电视");
    }
    const seq = nextSeq();
    const aad = session.deviceId + ":" + seq + ":" + purpose;
    const env = window.CodaCrypto.encryptAesGcmText(session.secretKey, JSON.stringify(payloadObj), aad);
    return api("POST", path, { seq, iv: env.iv, ct: env.ct });
  }

  function setConnStatus(online, tvName) {
    const label = online ? "已连接" : (session ? "连接中…" : "未连接");
    document.body.dataset.paired = String(!!session);
    $("connection-alert").hidden = online || !session || !missed;
    const transportHint = !online ? label : (isWsOpen() ? "已通过 WebSocket 实时连接" : "已连接");
    for (const id of ["sidebar-conn-status", "mobile-conn-status"]) {
      const el = $(id);
      if (el) {
        el.textContent = label;
        el.title = transportHint;
        el.classList.toggle("online", online);
      }
    }
    if (tvName) {
      $("sidebar-tv-name").textContent = $("remote-tv-name").textContent = tvName;
      $("mobile-tv-name").textContent = tvName;
      document.title = tvName + " · Coda";
      if (online && tvName !== rememberedTv) {
        rememberedTv = tvName;
        rememberCurrentTv(tvName);
      }
    }
    $("btn-pair-disconnect").hidden = !session;
  }

  let firstRealtimeState = true;

  function closeRealtime() {
    pointer.stop();
    pointerNonce = "";
    clearInterval(wsPingTimer);
    wsPingTimer = null;
    if (ws) {
      const cur = ws;
      ws = null;
      wsOpened = false;
      cur.onopen = cur.onmessage = cur.onerror = cur.onclose = null;
      try { cur.close(); } catch { /* ignore */ }
    }
    if (sse) {
      sse.close();
      sse = null;
    }
    clearTimeout(reconnectTimer);
    firstRealtimeState = true;
  }

  function handleRealtimeEvent(type, data) {
    if (!data || typeof data !== "object") return;
    if (type === "state") {
      const previous = state;
      state = data;
      missed = 0;
      setConnStatus(true, state.tvName);
      renderAll(previous);
      library.sync(state, firstRealtimeState);
      firstRealtimeState = false;
    } else if (type === "tick") {
      if (state) player.tick(data);
    } else if (type === "input_focus") {
      if (state) state.input = data;
      renderInputBridge(data);
    } else if (type === "diagnostics_access") {
      if (!session || data.deviceId === session.deviceId) {
        refreshDiagnosticsSummary();
      }
    } else if (type === "login_qr") {
      updateQrLoginUi(data);
    } else if (type === "login_result") {
      toast(data.message || (data.approved ? "电视端已保存账号" : "电视端已取消账号保存"));
      if (data.approved && $("remote-qr-dialog").open) {
        qrSessionActive = false;
        $("remote-qr-dialog").close();
      }
    } else if (type === "approval_result") {
      toast(data.message || (data.approved ? "电视端已确认" : "电视端已拒绝"));
    }
  }

  function connectSse() {
    closeRealtime();
    if (!session) {
      setConnStatus(false);
      return;
    }
    setConnStatus(false, session.tvName);
    document.body.dataset.transport = "sse";
    lastEvent = Date.now();
    const ts = Math.floor(Date.now() / 1000);
    const sig = window.CodaCrypto.signRequest(session.secretKey, "GET", "/api/events", ts);
    const url = "/api/events?d=" + encodeURIComponent(session.deviceId) + "&ts=" + ts + "&sig=" + encodeURIComponent(sig);
    sse = new EventSource(url);
    function listen(type) {
      sse.addEventListener(type, (event) => {
        if (event.target !== sse) return;
        lastEvent = Date.now();
        let data;
        try { data = JSON.parse(event.data); } catch { return; }
        handleRealtimeEvent(type, data);
      });
    }
    listen("state");
    listen("tick");
    listen("input_focus");
    listen("diagnostics_access");
    listen("login_qr");
    listen("login_result");
    listen("approval_result");
    sse.onerror = (event) => {
      if (!session || event.target !== sse) return;
      ++missed;
      setConnStatus(false, session.tvName);
      sse.close();
      sse = null;
      // EventSource does not expose a 401. A signed probe can distinguish revocation from a lost LAN.
      if (missed === 1) api("GET", "/api/state").catch(() => {});
      reconnectTimer = setTimeout(connectRealtime, Math.min(15000, 1500 * 2 ** Math.min(missed, 4)));
    };
  }

  function connectWs() {
    closeRealtime();
    if (!session) {
      setConnStatus(false);
      return;
    }
    setConnStatus(false, session.tvName);
    lastEvent = Date.now();
    const ts = Math.floor(Date.now() / 1000);
    const sig = window.CodaCrypto.signRequest(session.secretKey, "GET", "/api/ws", ts);
    const proto = window.location.protocol === "https:" ? "wss:" : "ws:";
    const url = proto + "//" + window.location.host + "/api/ws?d=" +
      encodeURIComponent(session.deviceId) + "&ts=" + ts + "&sig=" + encodeURIComponent(sig);
    let sock;
    try {
      sock = new WebSocket(url);
    } catch {
      wsFallbackUntil = Date.now() + 30000;
      connectSse();
      return;
    }
    ws = sock;
    wsOpened = false;
    let handledDrop = false;
    const handleDrop = () => {
      if (handledDrop || ws !== sock) return;
      handledDrop = true;
      clearInterval(wsPingTimer);
      wsPingTimer = null;
      const wasOpen = wsOpened;
      pointerNonce = "";
      pointer.stop();
      ws = null;
      wsOpened = false;
      sock.onopen = sock.onmessage = sock.onerror = sock.onclose = null;
      if (!session) return;
      // If WebSocket handshake could not establish (e.g. proxy or SSE-only host), fall back immediately to SSE.
      if (!wasOpen) {
        wsFallbackUntil = Date.now() + 30000;
        connectSse();
        return;
      }
      ++missed;
      setConnStatus(false, session.tvName);
      if (missed === 1) api("GET", "/api/state").catch(() => {});
      reconnectTimer = setTimeout(connectRealtime, Math.min(15000, 1500 * 2 ** Math.min(missed, 4)));
    };
    sock.onopen = () => {
      if (ws !== sock || !session) return;
      wsOpened = true;
      lastEvent = Date.now();
      document.body.dataset.transport = "ws";
      clearInterval(wsPingTimer);
      wsPingTimer = setInterval(() => {
        if (ws === sock && sock.readyState === WebSocket.OPEN) {
          wsSend({ type: "ping", t: Date.now() });
        }
      }, 20000);
    };
    sock.onmessage = (event) => {
      if (ws !== sock) return;
      lastEvent = Date.now();
      let msg;
      try { msg = JSON.parse(event.data); } catch { return; }
      if (msg?.type === "state" && typeof msg.pointerNonce === "string" && !pointerNonce) {
        pointerNonce = msg.pointerNonce;
        pointerSeq = 0;
      }
      if (msg?.type === "pointer_pause" && msg.data?.connection === pointerNonce) pointer.pause();
      if (msg && typeof msg.type === "string" && msg.type !== "pong") {
        handleRealtimeEvent(msg.type, msg.data);
      }
    };
    sock.onerror = () => {
      if (!wsOpened) handleDrop();
    };
    sock.onclose = handleDrop;
  }

  function connectRealtime() {
    if (!session) {
      closeRealtime();
      setConnStatus(false);
      return;
    }
    if (typeof WebSocket === "function" && window.location.host && Date.now() >= wsFallbackUntil) {
      connectWs();
    } else {
      connectSse();
    }
  }

  function resumeConnection() {
    if (session && ((!ws && !sse) || Date.now() - lastEvent > 20000)) connectRealtime();
  }
  window.addEventListener("online", resumeConnection);
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden) resumeConnection();
  });

  function resetConnection(next) {
    closeRealtime();
    wsFallbackUntil = 0;
    delete document.body.dataset.transport;
    clearTimeout(inputDebounce);
    lastInputActive = false;
    lastInputId = "";
    $("live-input-field").value = "";
    library.reset();
    preferences.reset();
    rememberedTv = null;
    missed = 0;
    state = null;
    queue.render({});
    saveSession(next);
    setConnStatus(false, next?.tvName || "Coda TV");
    clearSearch();
    closeNowPlaying();
    closeSideDrawer();
    switchSection("remote");
    player.render({}, null);
    document.querySelectorAll("dialog[open]").forEach((dlg) => dlg.close());
  }

  function disconnectLocal(showMsg) {
    resetConnection(null);
    openPairDialog();
    if (showMsg) $("pair-pin-input").focus();
  }

  async function tryQrAutoPair() {
    const hash = window.location.hash || "";
    if (!hash.startsWith("#")) return false;
    const params = new URLSearchParams(hash.slice(1));
    const pin = (params.get("p") || "").trim();
    const qrKey = (params.get("k") || "").trim();
    if (!pin || !qrKey) return false;
    try { history.replaceState(null, "", "/"); } catch { location.hash = ""; }
    try {
      const payload = JSON.stringify({ pin, deviceName: defaultBrowserName(), clientType: "web" });
      const env = window.CodaCrypto.encryptAesGcmText(qrKey, payload, "qr-pair");
      const resp = await fetch("/api/pair", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(env),
      });
      const data = await resp.json();
      if (!resp.ok || !data.encrypted) throw new Error(data.error || "二维码配对失败");
      const dec = JSON.parse(window.CodaCrypto.decryptAesGcmText(qrKey, data.encrypted.iv, data.encrypted.ct, "qr-pair-resp"));
      saveSession({ deviceId: dec.deviceId, secretKey: dec.secretKey, tvName: dec.tvName || "Coda TV", seq: 0 });
      toast("已通过加密二维码持久连接 " + (dec.tvName || "Coda TV"));
      connectRealtime();
      return true;
    } catch (e) {
      toast(e.message || "二维码已过期，请输入 6 位配对码");
      return false;
    }
  }

  function defaultBrowserName() {
    const ua = navigator.userAgent || "";
    if (/iPhone/i.test(ua)) return "iPhone 浏览器";
    if (/iPad/i.test(ua)) return "iPad 浏览器";
    if (/Android/i.test(ua)) return "Android 浏览器";
    if (/Macintosh/i.test(ua)) return "Mac 浏览器";
    return "Web 浏览器";
  }

  function updateCode() {
    const input = $("pair-pin-input");
    const digits = input.value.replace(/[^0-9]/g, "").slice(0, 6);
    if (digits !== input.value) input.value = digits;
    const cursor = Math.min(5, input.selectionStart ?? digits.length);
    Array.from($("digits").children).forEach((slot, index) => {
      slot.textContent = digits[index] || "";
      slot.classList.toggle("cursor", cursor === index);
    });
  }
  function openPairDialog() {
    const dlg = $("pair-dialog");
    $("pair-device-name").value = $("pair-device-name").value || defaultBrowserName();
    $("pair-pin-input").value = "";
    $("btn-pair-disconnect").hidden = !session;
    $("btn-pair-close").hidden = !session;
    $("pair-error").hidden = true;
    if (!dlg.open) dlg.showModal();
    updateCode();
    if (location.protocol !== "https:") {
      $("pair-pin-input").disabled = true;
      $("pair-pin-input").closest("label").hidden = true;
      $("pair-device-name").closest("label").hidden = true;
      dlg.querySelector(".dialog-sub").textContent = "请扫描电视上的连接二维码，或打开 HTTPS 页面，核对电视显示的证书指纹后输入配对码。";
      const button = $("btn-pair-submit");
      button.hidden = true;
      fetch("/api/info").then(r => r.json()).then(({httpsPort}) => {
        if (!Number.isInteger(httpsPort) || httpsPort < 1 || httpsPort > 65535) return;
        const target = new URL("/", location.origin);
        target.protocol = "https:";
        target.port = String(httpsPort);
        button.type = "button";
        button.textContent = "打开 HTTPS 配对";
        button.onclick = () => location.assign(target.href);
        button.hidden = false;
      }).catch(() => {});
    } else if (matchMedia("(pointer:fine)").matches) $("pair-pin-input").focus();
  }

  // ---- Shared Queue / Lyrics Mounting (Single Source of Truth between Side Drawer & Full-Screen Player) ----
  const widePlayer = matchMedia("(min-width: 860px) and (min-height: 540px)");
  const desktopDrawerQuery = matchMedia("(min-width: 820px)");
  let drawerTab = "queue";
  let npView = "cover";

  function mountPlaybackPanes(targetContainer) {
    const q = $("subpane-queue");
    const l = $("subpane-lyrics");
    if (q.parentElement !== targetContainer) targetContainer.appendChild(q);
    if (l.parentElement !== targetContainer) targetContainer.appendChild(l);
  }

  function syncDrawerChrome() {
    const drawerOpen = !$("side-drawer").hidden && $("now-playing-sheet").hidden;
    document.body.dataset.drawer = drawerOpen ? "open" : "closed";
    $("btn-drawer-lyrics").setAttribute("aria-pressed", String(drawerOpen && drawerTab === "lyrics"));
    $("btn-drawer-queue").setAttribute("aria-pressed", String(drawerOpen && drawerTab === "queue"));
    $("side-open-lyrics").classList.toggle("active", drawerOpen && drawerTab === "lyrics");
    $("side-open-queue").classList.toggle("active", drawerOpen && drawerTab === "queue");
  }

  function openSideDrawer(tab) {
    pointer.stop();
    const next = tab === "lyrics" ? "lyrics" : "queue";
    if (!desktopDrawerQuery.matches) {
      openNowPlaying(next);
      return;
    }
    const drawer = $("side-drawer");
    if (!drawer.hidden && $("now-playing-sheet").hidden && drawerTab === next) {
      closeSideDrawer();
      return;
    }
    closeNowPlaying();
    drawerTab = next;
    mountPlaybackPanes($("side-drawer-body"));
    drawer.hidden = false;
    selectTab("drawer", "data-drawer-tab", next, "subpane-");
    syncDrawerChrome();
    player.viewChanged();
    if (next === "queue") queue.locate();
  }

  function closeSideDrawer() {
    $("side-drawer").hidden = true;
    syncDrawerChrome();
  }

  function setNowPlayingView(requested) {
    const sheet = $("now-playing-sheet");
    const split = widePlayer.matches;
    if (requested === "cover" && split) {
      npView = "lyrics";
    } else if (requested === "lyrics" || requested === "queue" || requested === "cover") {
      npView = requested;
    } else {
      npView = split ? "lyrics" : "cover";
    }
    sheet.dataset.npView = npView;
    const showLyrics = npView === "lyrics" || (split && npView !== "queue");
    const showQueue = npView === "queue";
    $("subpane-lyrics").hidden = !showLyrics;
    $("subpane-queue").hidden = !showQueue;
    $("np-btn-lyrics").setAttribute("aria-pressed", String(showLyrics));
    $("np-btn-queue").setAttribute("aria-pressed", String(showQueue));
    $("btn-focus").hidden = !showLyrics;
    player.viewChanged();
    if (showQueue) queue.locate();
  }

  function openNowPlaying(view) {
    pointer.stop();
    const sheet = $("now-playing-sheet");
    mountPlaybackPanes($("np-panel-slot"));
    sheet.hidden = false;
    document.body.dataset.player = "open";
    syncDrawerChrome();
    setNowPlayingView(view || (widePlayer.matches ? "lyrics" : "cover"));
  }

  function closeNowPlaying() {
    const sheet = $("now-playing-sheet");
    if (sheet.hidden) return;
    if (player.isFocusLyrics()) player.focusLyrics(false);
    sheet.hidden = true;
    document.body.dataset.player = "closed";
    mountPlaybackPanes($("side-drawer-body"));
    selectTab("drawer", "data-drawer-tab", drawerTab, "subpane-");
    syncDrawerChrome();
    player.viewChanged();
  }

  widePlayer.addEventListener("change", () => {
    if (!$("now-playing-sheet").hidden) setNowPlayingView(npView);
  });
  desktopDrawerQuery.addEventListener("change", () => {
    if (!desktopDrawerQuery.matches && !$("side-drawer").hidden) closeSideDrawer();
  });

  // ---- Top-Level Navigation (3 Clean Workspaces: remote / discover / manage) ----
  function switchSection(target) {
    pointer.stop();
    let section = target;
    let manageSub = null;
    if (target === "devices" || target === "plugins" || target === "settings" || target === "diagnostics") {
      section = "manage";
      manageSub = target;
    }
    if (!["remote", "discover", "manage"].includes(section)) section = "remote";
    closeNowPlaying();
    document.body.dataset.section = section;
    const heading = { remote: "遥控器", discover: "音乐库", manage: "设置" };
    $("section-title").textContent = heading[section] || "遥控器";
    document.querySelectorAll("[data-tab]").forEach((b) => {
      const active = b.getAttribute("data-tab") === section;
      b.classList.toggle("active", active);
      if (active) b.setAttribute("aria-current", "page");
      else b.removeAttribute("aria-current");
    });
    document.querySelectorAll(".tab-panel").forEach((p) => {
      p.classList.toggle("active", p.getAttribute("data-panel") === section);
    });
    if (section === "manage") preferences.open(manageSub || "home");
    else preferences.leave();
    window.scrollTo(0, 0);
    player.viewChanged();
    if (section === "discover" && session) library.open();
    if (section === "manage") renderMultiTvList();
  }

  // ---- Accessible Tablist Helper ----
  function selectTab(tablistKey, attrName, value, panelPrefix) {
    const bar = document.querySelector('[data-tablist="' + tablistKey + '"]');
    if (!bar) return;
    if (tablistKey === "drawer") drawerTab = value;
    const tabs = Array.from(bar.querySelectorAll('[role="tab"]'));
    tabs.forEach((tab) => {
      const selected = tab.getAttribute(attrName) === value;
      tab.setAttribute("aria-selected", selected ? "true" : "false");
      tab.tabIndex = selected ? 0 : -1;
      const key = tab.getAttribute(attrName);
      const panel = $(panelPrefix + key);
      if (panel) {
        panel.hidden = !selected;
        if (selected) panel.setAttribute("tabindex", "0");
        else panel.removeAttribute("tabindex");
      }
    });
    if (tablistKey === "drawer") {
      syncDrawerChrome();
      player.viewChanged();
      if (value === "queue") queue.locate();

    }
  }

  // State events also arrive every four seconds. Rebuilding unchanged lists loses user focus and scroll.
  function renderAll(previous) {
    if (!state) return;
    const changed = (...keys) => !previous || keys.some(k => JSON.stringify(previous[k]) !== JSON.stringify(state[k]));
    $("sidebar-meta-route").textContent = "正在显示 · " + (state.playerExpanded ? "播放中" : state.routeTitle || "推荐");
    player.render(state, previous);
    if (changed("input")) renderInputBridge(state.input);
    if (changed("queue", "queueSize", "queueIndex", "queueGeneration")) queue.render(state);
    if (changed("plugins")) renderPlugins();
    if (changed("settings")) preferences.render(state.settings || {});
    if (changed("accounts")) {
      preferences.accounts(state.accounts || []);
      renderAccounts();
    }
    if (changed("appVersion", "plugins")) preferences.summary(state);
    if (changed("appVersion", "system", "tvName", "routeTitle", "devices", "pendingApprovals", "pendingApprovalItems")) {
      renderDevicesAndSystem();
    }
  }

  function showKeyboard() {
    if ($("options-dialog").open) $("options-dialog").close();
    if (state?.input?.active) $("live-input-field").value = state.input.value || "";
    if (!$("keyboard-dialog").open) $("keyboard-dialog").showModal();
    $("live-input-field").focus();
  }

  function renderInputBridge(input) {
    const field = $("live-input-field");
    const active = !!input?.active;
    const fresh = active && (!lastInputActive || input.id !== lastInputId);
    $("live-input-badge").hidden = !active;
    $("live-input-label").textContent = active ? (input.label || "电视输入") : "向电视输入文字";
    $("live-input-submit").textContent = active && input.submitLabel || "发送";
    document.querySelectorAll('[data-action="keyboard"]').forEach(b => {
      b.classList.toggle("hot", active);
      b.title = active ? "输入到电视 · " + (input.label || "当前输入框") : "向电视输入文字";
    });
    // TV focus is a passive hint. Only the user's keyboard button opens this dialog.
    if (fresh || (!active && lastInputActive)) {
      clearTimeout(inputDebounce);
      $("keyboard-dialog").close();
      field.value = active ? input.value || "" : "";
    } else if (active && document.activeElement !== field) {
      field.value = input.value || "";
    }
    lastInputId = active ? input.id : "";
    lastInputActive = active;
  }

  function trackLabel(title, subtitle, click) {
    const main = document.createElement("button");
    main.type = "button";
    main.className = "list-main";
    main.innerHTML = '<span class="list-title"></span><span class="list-sub"></span>';
    main.firstChild.textContent = title || "未知曲目";
    main.lastChild.textContent = subtitle || "";
    main.onclick = click;
    return main;
  }

  function renderPlugins() {
    const pData = state.plugins || {};
    const plugins = pData.plugins || [];
    const lx = pData.lxSources || [];
    const indexes = pData.indexes || [];

    const pList = $("plugins-list");
    if (!plugins.length) {
      pList.innerHTML = '<div class="empty-note">电视端尚未安装插件</div>';
    } else {
      pList.innerHTML = "";
      plugins.forEach((p) => {
        const row = document.createElement("div");
        row.className = "list-row";
        const main = document.createElement("div");
        main.className = "list-main";
        const perms = (p.grantedPermissions || []).join("、") || "无能力权限";
        const hostsCount = (p.grantedHosts || []).length;
        main.innerHTML = '<div class="list-title"></div><div class="list-sub"></div>';
        main.querySelector(".list-title").textContent = p.name + " · v" + p.version + (p.enabled ? "（已启用）" : "（已停用）");
        main.querySelector(".list-sub").textContent = "已授权限 · " + perms + (hostsCount ? " · 域名 " + hostsCount + " 个" : "");
        row.appendChild(main);
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "pill-btn";
        btn.textContent = "管理";
        btn.onclick = () => openPluginPermDialog(p);
        row.appendChild(btn);
        pList.appendChild(row);
      });
    }

    const lList = $("lx-list");
    if (!lx.length) {
      lList.innerHTML = '<div class="empty-note">暂无自定义 LX 音源</div>';
    } else {
      lList.innerHTML = "";
      lx.forEach((s) => {
        const row = document.createElement("div");
        row.className = "list-row";
        row.innerHTML = '<div class="list-main"><div class="list-title"></div><div class="list-sub"></div></div>';
        row.querySelector(".list-title").textContent = s.name + (s.enabled ? "（已启用）" : "（已停用）");
        row.querySelector(".list-sub").textContent = [s.version, s.author].filter(Boolean).join(" · ") || "LX 自定义音源";
        lList.appendChild(row);
      });
    }

    const iList = $("plugin-indexes-list");
    if (!indexes.length) {
      iList.innerHTML = '<div class="empty-note">暂无已订阅插件源</div>';
    } else {
      iList.innerHTML = "";
      indexes.forEach((idx) => {
        const row = document.createElement("div");
        row.className = "list-row";
        row.innerHTML = '<div class="list-main"><div class="list-title"></div><div class="list-sub"></div></div>';
        row.querySelector(".list-title").textContent = idx.name || "插件源";
        row.querySelector(".list-sub").textContent = idx.url || "";
        iList.appendChild(row);
      });
    }
  }

  function renderAccounts() {
    const list = $("accounts-list");
    const accounts = state.accounts || [];
    if (!accounts.length) {
      list.innerHTML = '<div class="empty-note">尚未启用任何音乐平台插件，请返回设置，在「插件与自定义源」中添加。</div>';
      return;
    }
    list.innerHTML = "";
    accounts.forEach((acc) => {
      const row = document.createElement("div");
      row.className = "list-row";
      row.innerHTML = '<div class="list-main"><div class="list-title"></div><div class="list-sub"></div></div>';
      row.querySelector(".list-title").textContent = acc.label;
      let sub = acc.signedIn ? ("已登录：" + (acc.nickname || acc.userId)) : "未登录";
      if (!acc.signedIn && !acc.supportsQr && !acc.supportsSms && acc.supportsWeb) {
        sub += " · 建议使用手机 Coda 登录后一键同步";
      }
      row.querySelector(".list-sub").textContent = sub;
      const actions = document.createElement("div");
      actions.className = "row-actions";
      if (acc.supportsQr) {
        const qrBtn = document.createElement("button");
        qrBtn.type = "button";
        qrBtn.className = "pill-btn";
        qrBtn.textContent = "扫码登录";
        qrBtn.onclick = () => openRemoteQrDialog(acc);
        actions.appendChild(qrBtn);
      }
      if (acc.supportsSms) {
        const smsBtn = document.createElement("button");
        smsBtn.type = "button";
        smsBtn.className = "ghost-btn";
        smsBtn.textContent = "短信登录";
        smsBtn.onclick = () => openRemoteSmsDialog(acc);
        actions.appendChild(smsBtn);
      }
      if (actions.childElementCount > 0) row.appendChild(actions);
      list.appendChild(row);
    });
  }

  function renderDevicesAndSystem() {
    const sys = state.system || {};
    $("sys-app-version").textContent = "版本 " + (state.appVersion || "—");
    $("sys-tv-name").textContent = state.tvName || "Coda TV";
    $("sys-route-title").textContent = state.routeTitle || "推荐";
    const addrs = (sys.addresses || []).map((a) => "http://" + a.ip + ":" + (sys.port || "")).join(" / ");
    $("sys-lan-addrs").textContent = addrs || window.location.origin;
    $("sys-nsd-status").textContent = sys.nsdRegistered ? "已广播 (_coda-tv._tcp)" : "仅手动 IP 访问";

    // Pending TV Approvals Audit
    const pendingItems = state.pendingApprovalItems || [];
    const pendingCount = Number(state.pendingApprovals) || pendingItems.length;
    const sbBadge = $("sidebar-pending-badge");
    sbBadge.hidden = pendingCount <= 0;
    sbBadge.textContent = String(pendingCount);
    const manageBadge = $("manage-pending-badge");
    if (manageBadge) {
      manageBadge.hidden = pendingCount <= 0;
      manageBadge.textContent = String(pendingCount);
    }
    const mobileDot = $("mobile-manage-dot");
    if (mobileDot) mobileDot.hidden = pendingCount <= 0;
    $("btn-mobile-approvals").hidden = pendingCount <= 0;
    $("mobile-pending-count").textContent = String(pendingCount);

    const aprList = $("pending-approvals-list");
    if (!pendingItems.length) {
      aprList.innerHTML = '<div class="empty-note">当前没有待电视确认的敏感请求</div>';
    } else {
      aprList.innerHTML = "";
      pendingItems.forEach((apr) => {
        const card = document.createElement("div");
        card.className = "approval-card";
        const title = document.createElement("div");
        title.className = "list-title";
        title.textContent = apr.title || "待确认请求";
        const sub = document.createElement("div");
        sub.className = "list-sub";
        sub.textContent = "来源：" + (apr.fromDeviceName || "已配对设备") + (apr.viaBrowser ? "（浏览器）" : "（手机 App）");
        card.appendChild(title);
        card.appendChild(sub);
        if (Array.isArray(apr.details) && apr.details.length) {
          const ul = document.createElement("ul");
          ul.className = "approval-details";
          apr.details.forEach((line) => {
            const li = document.createElement("li");
            li.textContent = String(line);
            ul.appendChild(li);
          });
          card.appendChild(ul);
        }
        aprList.appendChild(card);
      });
    }

    // Paired Devices on active TV
    const dList = $("paired-devices-list");
    const devices = state.devices || [];
    if (!devices.length) {
      dList.innerHTML = '<div class="empty-note">暂无已配对设备</div>';
    } else {
      dList.innerHTML = "";
      devices.forEach((d) => {
        const row = document.createElement("div");
        row.className = "list-row";
        row.innerHTML = '<div class="list-main"><div class="list-title"></div><div class="list-sub"></div></div>';
        row.querySelector(".list-title").textContent = d.name + (session && d.id === session.deviceId ? "（本机）" : "");
        row.querySelector(".list-sub").textContent = (d.clientType === "android" ? "Coda 手机 App" : "Web 浏览器") + (d.online ? " · 在线" : " · 离线");
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "ghost-btn";
        btn.textContent = "移除";
        btn.onclick = async () => {
          try {
            await api("POST", "/api/devices/revoke", { deviceId: d.id });
            if (session && d.id === session.deviceId) disconnectLocal(true);
            else toast("已移除设备 " + d.name);
          } catch (e) { toast(e.message); }
        };
        row.appendChild(btn);
        dList.appendChild(row);
      });
    }

    renderMultiTvList();
  }

  function renderMultiTvList() {
    const host = $("multi-tv-list");
    const list = loadKnownTvs();
    const curOrigin = window.location.origin;
    if (!list.length) {
      host.innerHTML = '<div class="empty-note">连接电视后将自动记录，便于多台电视间一键切换</div>';
      return;
    }
    host.innerHTML = "";
    list.forEach((tv) => {
      const isCurrent = tv.origin === curOrigin;
      const row = document.createElement("div");
      row.className = "list-row" + (isCurrent ? " current" : "");
      const main = document.createElement("div");
      main.className = "list-main";
      main.innerHTML = '<div class="list-title"></div><div class="list-sub"></div>';
      main.querySelector(".list-title").textContent = (tv.alias || tv.tvName || "Coda TV") + (isCurrent ? "（当前）" : "");
      main.querySelector(".list-sub").textContent = tv.origin;
      row.appendChild(main);

      const actions = document.createElement("div");
      actions.className = "row-actions";
      if (!isCurrent) {
        const go = document.createElement("button");
        go.type = "button";
        go.className = "pill-btn";
        go.textContent = "切换";
        go.onclick = () => { window.location.href = tv.origin; };
        actions.appendChild(go);
      }
      const rm = document.createElement("button");
      rm.type = "button";
      rm.className = "ghost-btn";
      rm.textContent = "移除";
      rm.onclick = () => {
        saveKnownTvs(loadKnownTvs().filter((x) => x.origin !== tv.origin));
        renderMultiTvList();
      };
      actions.appendChild(rm);
      row.appendChild(actions);
      host.appendChild(row);
    });
  }

  // ---- Search & Music Library Casting ----
  function syncProviderSelect(providers) {
    const sel = $("catalog-search-provider");
    const prev = sel.value || "all";
    sel.innerHTML = '<option value="all">全部平台</option><option value="local">本地音乐</option>';
    (providers || []).forEach((p) => {
      const opt = document.createElement("option");
      opt.value = p.id;
      opt.textContent = p.label || p.id;
      sel.appendChild(opt);
    });
    if (Array.from(sel.options).some((o) => o.value === prev)) sel.value = prev;
  }

  function renderTrackRows(container, tracks) {
    container.replaceChildren();
    if (!tracks?.length) {
      container.innerHTML = '<div class="empty-note">暂无曲目</div>';
      return;
    }
    tracks.forEach((track, idx) => {
      const row = document.createElement("div");
      row.className = "list-row";
      const sub = [track.artist, track.album, track.providerLabel].filter(Boolean).join(" · ");
      const play = () => playTracksOnTv(tracks, idx, "play");
      const main = trackLabel(track.title, sub, play);
      const actions = document.createElement("div");
      actions.className = "row-actions";
      actions.append(
        action("play", "播放", play),
        action("listnext", "下一首播放", () => playTracksOnTv([track], 0, "next")),
        action("listadd", "加入待播", () => playTracksOnTv([track], 0, "append"))
      );
      row.append(thumbnail(track.artwork, "list-thumb"), main, actions);
      container.appendChild(row);
    });
  }

  function renderEntryCards(container, entries, emptyText) {
    container.replaceChildren();
    if (!entries?.length) {
      const note = document.createElement("div");
      note.className = "empty-note";
      note.textContent = emptyText;
      container.appendChild(note);
      return;
    }
    entries.forEach((entry) => {
      const card = document.createElement("article");
      card.className = "entry-card";
      const req = { type: "collection", entry, title: entry.title };
      const main = document.createElement("button");
      main.className = "entry-open";
      main.innerHTML = '<b class="album-label"></b><small class="album-by"></small>';
      main.firstChild.textContent = entry.title || "未命名";
      main.lastChild.textContent = [entry.subtitle, entry.trackCount > 0 ? entry.trackCount + " 首" : "", entry.providerLabel].filter(Boolean).join(" · ");
      main.prepend(thumbnail(entry.artwork, "entry-thumb"));
      main.onclick = () => openCollection(req);
      card.append(main, action("play", "在电视上播放 " + entry.title, () => playCollectionOnTv(req, "play")));
      container.appendChild(card);
    });
  }

  function clearSearch() {
    ++searchId;
    $("search-results").hidden = $("btn-clear-search").hidden = true;
    $("catalog-search-input").value = "";
    $("btn-catalog-search").disabled = false;
    $("btn-catalog-search").textContent = "搜索";
    $("btn-collection-close").click();
  }

  async function runCatalogSearch(query, provider) {
    if (!session) { openPairDialog(); return; }
    const request = ++searchId;
    $("btn-clear-search").hidden = false;
    $("btn-collection-close").click();
    const btn = $("btn-catalog-search");
    btn.disabled = true;
    btn.textContent = "搜索中…";
    try {
      const params = new URLSearchParams({ q: query });
      if (provider && provider !== "all") params.set("provider", provider);
      const data = await api("GET", "/api/catalog/search?" + params.toString());
      if (request !== searchId) return;
      $("search-results").hidden = false;
      if (Array.isArray(data.providers) && data.providers.length) {
        syncProviderSelect(data.providers);
      }
      const songs = data.songs || [];
      const playlists = data.playlists || [];
      const albums = data.albums || [];
      $("search-songs-count").textContent = songs.length ? "(" + songs.length + ")" : "";
      $("search-playlists-count").textContent = playlists.length ? "(" + playlists.length + ")" : "";
      $("search-albums-count").textContent = albums.length ? "(" + albums.length + ")" : "";
      renderTrackRows($("search-songs-list"), songs);
      renderEntryCards($("search-playlists-list"), playlists, "未找到相关歌单");
      renderEntryCards($("search-albums-list"), albums, "未找到相关专辑");
    } catch (e) {
      if (request === searchId) toast(e.message || "搜索失败");
    } finally {
      if (request === searchId) {
        btn.disabled = false;
        btn.textContent = "搜索";
      }
    }
  }

  async function openCollection(req) {
    if (!session) { openPairDialog(); return; }
    const request = ++collectionId;
    currentCollection = null;
    $("btn-collection-play-all").disabled = $("btn-collection-append-all").disabled = true;
    $("collection-cover").hidden = true;
    $("collection-cover-empty").hidden = false;
    const card = $("collection-detail-card");
    card.hidden = false;
    $("collection-title").textContent = req.title || "正在加载…";
    $("collection-subtitle").textContent = "正在从电视获取曲目列表…";
    $("collection-tracks-list").innerHTML = '<div class="empty-note">加载中…</div>';
    card.scrollIntoView({ behavior: "smooth", block: "nearest" });
    try {
      const data = await api("POST", "/api/catalog/collection", req);
      if (request !== collectionId) return;
      if (data.ok === false || !Array.isArray(data.tracks)) throw new Error(data.error || "未能读取曲目");
      currentCollection = data;
      $("btn-collection-play-all").disabled = $("btn-collection-append-all").disabled = !data.tracks?.length;
      $("collection-title").textContent = data.title || req.title || "曲目列表";
      const tracks = data.tracks || [];
      $("collection-subtitle").textContent = [data.subtitle, tracks.length + " 首曲目"].filter(Boolean).join(" · ");
      if (data.artwork) {
        $("collection-cover").onerror = () => {
          $("collection-cover").hidden = true;
          $("collection-cover-empty").hidden = false;
        };
        $("collection-cover").src = data.artwork;
        $("collection-cover").hidden = false;
        $("collection-cover-empty").hidden = true;
      } else {
        $("collection-cover").hidden = true;
        $("collection-cover-empty").hidden = false;
      }
      renderTrackRows($("collection-tracks-list"), tracks);
    } catch (e) {
      if (request !== collectionId) return;
      $("collection-subtitle").textContent = e.name === "TimeoutError" ? "电视响应超时" : e.message || "加载歌单失败";
      const retry = document.createElement("button");
      retry.type = "button";
      retry.className = "pill-btn";
      retry.textContent = "重新加载曲目";
      retry.onclick = () => openCollection(req);
      $("collection-tracks-list").replaceChildren(retry);
    }
  }

  async function playTracksOnTv(tracks, index, mode) {
    if (!tracks || !tracks.length) return;
    try {
      const res = await api("POST", "/api/catalog/play", { mode: mode || "play", index: index || 0, tracks });
      const actionLabel = mode === "next" ? "已加入下一首：" : (mode === "append" ? "已加入待播：" : "电视正在播放：");
      toast(actionLabel + (res.title || tracks[index || 0].title || "曲目"));
    } catch (e) { toast(e.message); }
  }

  async function playCollectionOnTv(collectionReq, mode) {
    try {
      const res = await api("POST", "/api/catalog/play", { mode: mode || "play", collection: collectionReq });
      toast((mode === "append" ? "已加入待播：" : "电视正在播放：") + (res.title || collectionReq.title || "歌单"));
    } catch (e) { toast(e.message); }
  }

  // ---- Plugin Permission & Host Modal ----
  function openPluginPermDialog(plugin) {
    editingPlugin = plugin;
    $("perm-dialog-title").textContent = plugin.name + " · 权限与域名";
    $("perm-enable-toggle").checked = Boolean(plugin.enabled);
    $("perm-login-toggle").checked = Boolean(plugin.loginPage);
    $("perm-media-toggle").checked = Boolean(plugin.dynamicMedia);

    const list = $("perm-checkbox-list");
    list.innerHTML = "";
    const granted = new Set(plugin.grantedPermissions || []);
    const declared = plugin.declaredPermissions || [];
    if (!declared.length) {
      list.innerHTML = '<div class="hint">该插件未声明额外能力权限</div>';
    } else {
      declared.forEach((perm) => {
        const label = document.createElement("label");
        label.className = "setting-row";
        const span = document.createElement("span");
        span.className = "setting-title";
        span.textContent = perm;
        const cb = document.createElement("input");
        cb.type = "checkbox";
        cb.value = perm;
        cb.checked = granted.has(perm);
        label.appendChild(span);
        label.appendChild(cb);
        list.appendChild(label);
      });
    }

    const hostsHead = $("perm-hosts-head");
    const hostsList = $("perm-hosts-list");
    hostsList.innerHTML = "";
    const declaredHosts = plugin.declaredHosts || [];
    const grantedHosts = new Set(plugin.grantedHosts || []);
    if (declaredHosts.length) {
      hostsHead.hidden = false;
      hostsList.hidden = false;
      declaredHosts.forEach((host) => {
        const label = document.createElement("label");
        label.className = "setting-row";
        const span = document.createElement("span");
        span.className = "setting-title";
        span.textContent = host;
        const cb = document.createElement("input");
        cb.type = "checkbox";
        cb.value = host;
        cb.checked = grantedHosts.has(host);
        label.appendChild(span);
        label.appendChild(cb);
        hostsList.appendChild(label);
      });
    } else {
      hostsHead.hidden = true;
      hostsList.hidden = true;
    }

    $("plugin-perm-dialog").showModal();
  }

  // ---- Remote Actions ----
  // Keep the HTTP fallback in the same order as WebSocket frames, even across reconnects.
  let pendingControl = null;
  function control(path, type, body) {
    if (!pendingControl && wsSend({ type, ...body })) return Promise.resolve(true);
    const owner = session;
    const next = (pendingControl || Promise.resolve()).then(async () => {
      if (!owner || owner !== session) return false;
      try {
        await api("POST", path, body);
        return true;
      } catch (e) {
        toast(e.message);
        return false;
      }
    });
    pendingControl = next;
    next.finally(() => { if (pendingControl === next) pendingControl = null; });
    return next;
  }

  function sendCommand(action, extra) {
    const body = { action, ...extra };
    if (action === "seek") {
      body.expectedTrackId = state?.playback?.track?.id || "";
      if (state?.playback?.slotId) body.expectedSlotId = state.playback.slotId;
    }
    return control("/api/remote/command", "command", body);
  }

  async function sendKey(key, count) {
    if (pointer.key(key)) return;
    const steps = Math.max(1, Math.min(4, Number(count) || 1));
    player.indicate(key, steps);
    return control("/api/remote/key", "key", steps > 1 || isWsOpen() ? { key, count: steps } : { key });
  }

  function sendTouchTilt(nx, ny, active) {
    wsSend({
      type: "touch_tilt",
      nx: Math.round(nx * 1000) / 1000,
      ny: Math.round(ny * 1000) / 1000,
      active: Boolean(active),
    });
  }

  // ---- Event Wiring ----
  document.querySelectorAll("[data-tab]").forEach((btn) => {
    btn.addEventListener("click", () => switchSection(btn.getAttribute("data-tab")));
  });
  $("btn-mobile-approvals").onclick = () => switchSection("devices");

  document.querySelectorAll("[data-drawer-tab]").forEach((btn) => {
    btn.addEventListener("click", () => selectTab("drawer", "data-drawer-tab", btn.getAttribute("data-drawer-tab"), "subpane-"));
  });
  document.querySelectorAll("[data-search-tab]").forEach((btn) => {
    btn.addEventListener("click", () => selectTab("search", "data-search-tab", btn.getAttribute("data-search-tab"), "search-pane-"));
  });

  // Persistent PlayerBar, Slide-Over Drawer, & Full-Screen Now Playing Sheet triggers
  $("btn-drawer-lyrics").onclick = $("side-open-lyrics").onclick = () => openSideDrawer("lyrics");
  $("btn-drawer-queue").onclick = $("side-open-queue").onclick = () => openSideDrawer("queue");
  $("btn-drawer-close").onclick = closeSideDrawer;
  $("btn-drawer-expand").onclick = () => openNowPlaying(drawerTab);
  $("mini-open").onclick = $("btn-bar-expand").onclick = $("side-open-player").onclick = () => openNowPlaying();
  $("btn-np-close").onclick = $("btn-np-handle").onclick = closeNowPlaying;
  $("np-btn-lyrics").onclick = () => setNowPlayingView(!widePlayer.matches && npView === "lyrics" ? "cover" : "lyrics");
  $("np-btn-queue").onclick = () => setNowPlayingView(!widePlayer.matches && npView === "queue" ? "cover" : "queue");
  $("np-mini-cover-btn").onclick = () => setNowPlayingView("cover");

  // Mobile gesture parity: swipe up on mini-player to open Now Playing, swipe down on handle to close
  (function bindSheetSwipes() {
    let startX = 0, startY = 0, tracking = false;
    const bar = $("player-bar");
    bar.addEventListener("touchstart", (e) => {
      if (e.touches.length !== 1 || e.target.closest("input")) return;
      startX = e.touches[0].clientX;
      startY = e.touches[0].clientY;
      tracking = true;
    }, { passive: true });
    bar.addEventListener("touchend", (e) => {
      if (!tracking || !e.changedTouches.length) return;
      tracking = false;
      const dx = e.changedTouches[0].clientX - startX;
      const dy = e.changedTouches[0].clientY - startY;
      if (dy < -36 && Math.abs(dy) > Math.abs(dx) * 1.4) openNowPlaying();
    }, { passive: true });

    let closeX = 0, closeY = 0, closeTrack = false;
    const chrome = $("now-playing-sheet").querySelector(".np-sheet-chrome");
    chrome.addEventListener("touchstart", (e) => {
      if (e.touches.length !== 1) return;
      closeX = e.touches[0].clientX;
      closeY = e.touches[0].clientY;
      closeTrack = true;
    }, { passive: true });
    chrome.addEventListener("touchend", (e) => {
      if (!closeTrack || !e.changedTouches.length) return;
      closeTrack = false;
      const dx = e.changedTouches[0].clientX - closeX;
      const dy = e.changedTouches[0].clientY - closeY;
      if (dy > 44 && Math.abs(dy) > Math.abs(dx) * 1.4) closeNowPlaying();
    }, { passive: true });
  })();

  document.querySelectorAll('[role="tablist"]').forEach((bar) => {
    const tabs = Array.from(bar.querySelectorAll('[role="tab"]'));
    for (const tab of tabs) {
      tab.tabIndex = tab.getAttribute("aria-selected") === "true" ? 0 : -1;
      if (tab.dataset.searchTab) tab.setAttribute("aria-controls", "search-pane-" + tab.dataset.searchTab);
    }
    bar.addEventListener("keydown", (e) => {
      const available = tabs.filter(tab => !tab.hidden);
      const idx = available.indexOf(document.activeElement);
      if (idx < 0) return;
      let next = -1;
      if (e.key === "ArrowRight") next = (idx + 1) % available.length;
      if (e.key === "ArrowLeft") next = (idx - 1 + available.length) % available.length;
      if (e.key === "Home") next = 0;
      if (e.key === "End") next = available.length - 1;
      if (next >= 0) {
        e.preventDefault();
        available[next].focus();
        available[next].click();
      }
    });
  });

  $("btn-key-guide").onclick = $("btn-more").onclick = $("bar-more").onclick = () => $("options-dialog").showModal();
  document.querySelector('[data-action="library"]').onclick = () => switchSection("discover");
  document.querySelectorAll("[data-close]").forEach(b => b.onclick = () => $(b.dataset.close).close());
  document.querySelectorAll('[data-action="keyboard"]').forEach(b => b.onclick = showKeyboard);
  $("btn-clear-search").onclick = clearSearch;
  $("catalog-search-input").addEventListener("input", (e) => { if (!e.target.value) clearSearch(); });
  $("btn-pair-close").onclick = () => $("pair-dialog").close();
  $("pair-dialog").addEventListener("cancel", (e) => { if (!session) e.preventDefault(); });
  $("pair-pin-input").addEventListener("input", () => { $("pair-error").hidden = true; updateCode(); });
  for (const name of ["click", "keyup", "select"]) $("pair-pin-input").addEventListener(name, updateCode);
  $("pair-pin-input").addEventListener("paste", (event) => {
    const code = event.clipboardData?.getData("text").replace(/\s|-/g, "");
    if (/^[0-9]{6}$/.test(code)) {
      event.preventDefault();
      $("pair-pin-input").value = code;
      $("pair-error").hidden = true;
      updateCode();
    }
  });
  $("connection-alert").onclick = () => { wsFallbackUntil = 0; connectRealtime(); };
  $("btn-open-pair").onclick = openPairDialog;
  $("btn-open-pair-side").onclick = openPairDialog;
  $("btn-devices-re-pair").onclick = openPairDialog;
  $("btn-pair-disconnect").onclick = () => disconnectLocal(true);

  $("pair-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    if (location.protocol !== "https:") return;
    const pin = $("pair-pin-input").value.trim();
    if (!/^[0-9]{6}$/.test(pin) || $("btn-pair-submit").disabled) return;
    $("btn-pair-submit").disabled = true;
    $("btn-pair-submit").textContent = "正在连接…";
    $("pair-error").hidden = true;
    const deviceName = $("pair-device-name").value.trim() || defaultBrowserName();
    try {
      const resp = await fetch("/api/pair", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ pin, deviceName, clientType: "web" }),
      });
      const data = await resp.json();
      if (!resp.ok || !data.deviceId) throw new Error(data.error || "配对失败");
      resetConnection({ deviceId: data.deviceId, secretKey: data.secretKey, tvName: data.tvName || "Coda TV", seq: 0 });
      $("pair-pin-input").value = "";
      toast("已连接 " + (data.tvName || "Coda TV"));
      connectRealtime();
    } catch (err) {
      $("pair-error").textContent = err.message || "请检查配对码";
      $("pair-error").hidden = false;
      $("pair-pin-input").select();
    } finally {
      $("btn-pair-submit").disabled = false;
      $("btn-pair-submit").textContent = "连接电视";
    }
  });

  // Live Keyboard Form
  $("live-input-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    clearTimeout(inputDebounce);
    const text = $("live-input-field").value;
    const targetId = lastInputId;
    try {
      if (!wsSend({ type: "input", text, submit: true, targetId })) {
        await api("POST", "/api/remote/input", { text, submit: true, targetId });
      }
      if (targetId !== lastInputId) return;
      $("keyboard-dialog").close();
      $("live-input-field").value = "";
      toast("已发送到电视");
    } catch (err) { toast(err.message); }
  });
  let inputDebounce = null;
  $("keyboard-dialog").addEventListener("close", () => clearTimeout(inputDebounce));
  $("live-input-field").addEventListener("input", () => {
    clearTimeout(inputDebounce);
    if (!lastInputActive || !$("keyboard-dialog").open) return;
    const targetId = lastInputId;
    inputDebounce = setTimeout(() => {
      if (!$("keyboard-dialog").open || targetId !== lastInputId) return;
      const text = $("live-input-field").value;
      if (!wsSend({ type: "input", text, submit: false, targetId })) {
        api("POST", "/api/remote/input", { text, submit: false, targetId }).catch(() => {});
      }
    }, 140);
  });

  $("btn-tv-player").onclick = () => sendCommand(state?.playerExpanded ? "close_player" : "open_player");
  $("btn-tv-pure-lyrics").onclick = () => sendCommand("toggle_pure_lyrics");
  $("btn-tv-coverflow").onclick = () => sendCommand("toggle_coverflow");
  $("btn-quick-player").onclick = () => sendCommand(state?.playerExpanded ? "close_player" : "open_player");
  document.querySelector("#btn-browse kbd").textContent = /Mac|iPad|iPhone/.test(navigator.platform) ? "⌘ K" : "Ctrl K";

  // Desktop Keyboard Shortcuts for TV Remote, Drawer & Now Playing Sheet
  document.addEventListener("keydown", (e) => {
    if (e.defaultPrevented || !session || document.querySelector("dialog[open]")) return;
    if (e.isComposing) return;
    if ((e.metaKey || e.ctrlKey) && !e.altKey && !e.shiftKey && e.key.toLowerCase() === "k") {
      e.preventDefault();
      $("btn-browse").click();
      $("catalog-search-input").select();
      return;
    }
    const active = document.activeElement;
    const tag = active ? active.tagName : "";
    const typing = tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || (active && active.isContentEditable);
    if (e.key === "Escape" && !typing) {
      if (player.isFocusLyrics()) { e.preventDefault(); player.focusLyrics(false); return; }
      if (!$("now-playing-sheet").hidden) { e.preventDefault(); closeNowPlaying(); return; }
      if (!$("side-drawer").hidden) { e.preventDefault(); closeSideDrawer(); return; }
      if (document.body.dataset.section === "manage" && preferences.back()) { e.preventDefault(); return; }
    }
    if (typing || e.metaKey || e.ctrlKey || e.altKey) return;
    if (active && active.getAttribute("role") === "tab" && (e.key === "ArrowLeft" || e.key === "ArrowRight" || e.key === "Enter" || e.key === " ")) return;
    if (tag === "BUTTON" && (e.key === "Enter" || e.key === " ")) return;

    // Allow Space to toggle playback even inside the Full-Screen Now Playing sheet
    if (!$("now-playing-sheet").hidden) {
      if (e.key === " " && !e.repeat) {
        e.preventDefault();
        sendCommand("toggle");
      }
      return;
    }

    if (!$("toggle-kbd-remote").checked || !$("panel-remote").classList.contains("active")) return;

    const map = {
      ArrowUp: () => sendKey("up"),
      ArrowDown: () => sendKey("down"),
      ArrowLeft: () => sendKey("left"),
      ArrowRight: () => sendKey("right"),
      Enter: () => sendKey(e.shiftKey ? "long_center" : "center"),
      Escape: () => sendKey("back"),
      Backspace: () => sendKey("back"),
      " ": () => sendCommand("toggle"),
      m: () => sendKey("menu"),
      M: () => sendKey("menu"),
    };
    const fn = map[e.key];
    if (fn) {
      e.preventDefault();
      if (e.repeat && !e.key.startsWith("Arrow")) return;
      fn();
    }
  });

  document.querySelectorAll("[data-key]").forEach((b) => {
    b.addEventListener("click", () => sendKey(b.getAttribute("data-key")));
  });
  document.querySelectorAll("[data-nav]").forEach((b) => {
    b.addEventListener("click", () => sendCommand("navigate", { tab: b.getAttribute("data-nav") }));
  });

  // Search & Library Events
  $("catalog-search-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const q = $("catalog-search-input").value.trim();
    if (!q) return;
    runCatalogSearch(q, $("catalog-search-provider").value);
  });
  document.querySelectorAll("[data-lib-type]").forEach((tile) => {
    tile.addEventListener("click", () => {
      const type = tile.getAttribute("data-lib-type");
      const title = tile.querySelector(".tile-title").textContent;
      openCollection({ type, title });
    });
  });
  $("btn-collection-close").onclick = () => {
    ++collectionId;
    $("collection-detail-card").hidden = true;
    currentCollection = null;
  };
  $("btn-collection-play-all").onclick = () => {
    if (currentCollection && currentCollection.tracks && currentCollection.tracks.length) {
      playTracksOnTv(currentCollection.tracks, 0, "play");
    }
  };
  $("btn-collection-append-all").onclick = () => {
    if (currentCollection && currentCollection.tracks && currentCollection.tracks.length) {
      playTracksOnTv(currentCollection.tracks, 0, "append");
    }
  };

  // File Upload & URL Import
  function renderSelectedFiles() {
    const host = $("selected-files-list");
    host.innerHTML = "";
    pendingFiles.forEach((f) => {
      const chip = document.createElement("span");
      chip.className = "file-chip";
      chip.textContent = f.name;
      host.appendChild(chip);
    });
    $("btn-upload-files").disabled = pendingFiles.length === 0;
  }

  $("plugin-file-input").addEventListener("change", (e) => {
    pendingFiles = Array.from(e.target.files || []).slice(0, 16);
    renderSelectedFiles();
  });

  const dz = $("upload-dropzone");
  dz.addEventListener("dragover", (e) => { e.preventDefault(); dz.classList.add("dragover"); });
  dz.addEventListener("dragleave", () => dz.classList.remove("dragover"));
  dz.addEventListener("drop", (e) => {
    e.preventDefault();
    dz.classList.remove("dragover");
    pendingFiles = Array.from(e.dataTransfer.files || []).slice(0, 16);
    renderSelectedFiles();
  });

  $("btn-upload-files").addEventListener("click", async () => {
    if (!pendingFiles.length) return;
    $("btn-upload-files").disabled = true;
    try {
      for (const file of pendingFiles) {
        const headers = authHeaders("POST", "/api/upload");
        headers["X-Coda-Filename"] = encodeURIComponent(file.name);
        headers["Content-Type"] = "application/octet-stream";
        const resp = await fetch("/api/upload", { method: "POST", headers, body: file });
        const data = await resp.json().catch(() => ({}));
        if (!resp.ok) throw new Error(data.error || "上传失败");
      }
      const res = await api("POST", "/api/commit", {});
      pendingFiles = [];
      $("plugin-file-input").value = "";
      renderSelectedFiles();
      toast(res.message || "已发送到电视审核");
    } catch (err) {
      toast(err.message);
      $("btn-upload-files").disabled = false;
    }
  });

  $("url-import-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    const url = $("import-url-input").value.trim();
    try {
      const res = await api("POST", "/api/import/url", { url });
      $("import-url-input").value = "";
      toast(res.message || "链接已发送到电视");
    } catch (err) { toast(err.message); }
  });

  // Plugin Permission Modal Submit
  $("btn-perm-cancel").onclick = () => $("plugin-perm-dialog").close();
  $("perm-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    if (!editingPlugin) return;
    const perms = Array.from($("perm-checkbox-list").querySelectorAll("input:checked")).map((el) => el.value);
    const hosts = Array.from($("perm-hosts-list").querySelectorAll("input:checked")).map((el) => el.value);
    const body = {
      pluginId: editingPlugin.id,
      pluginName: editingPlugin.name,
      enable: $("perm-enable-toggle").checked,
      loginPage: $("perm-login-toggle").checked,
      dynamicMedia: $("perm-media-toggle").checked,
      permissions: perms,
    };
    if ((editingPlugin.declaredHosts || []).length) body.hosts = hosts;
    try {
      const res = await secureApi("/api/secure/plugin-action", "plugin-action", body);
      $("plugin-perm-dialog").close();
      toast(res.message || "已发送到电视确认");
    } catch (err) { toast(err.message); }
  });

  // Refresh Pairing PIN on TV
  $("btn-refresh-pin").addEventListener("click", async () => {
    try {
      const res = await api("POST", "/api/pairing/refresh", {});
      toast(res.message || "已刷新电视配对码与二维码");
    } catch (err) { toast(err.message); }
  });

  // Add another TV to Multi-TV directory
  $("add-tv-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const rawUrl = $("add-tv-url").value.trim();
    const alias = $("add-tv-name").value.trim();
    try {
      const parsed = new URL(rawUrl);
      if (parsed.protocol !== "http:" && parsed.protocol !== "https:") throw new Error("请填写 http:// 局域网地址");
      const list = loadKnownTvs().filter((x) => x.origin !== parsed.origin);
      list.unshift({ origin: parsed.origin, tvName: alias || parsed.host, alias, lastSeen: Date.now() });
      saveKnownTvs(list);
      $("add-tv-url").value = "";
      $("add-tv-name").value = "";
      renderMultiTvList();
      toast("已添加电视：" + (alias || parsed.host));
    } catch (err) {
      toast(err.message || "电视地址格式无效");
    }
  });

  // Encrypted .coda-sync Bundle Upload
  $("bundle-import-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    const file = $("bundle-file-input").files && $("bundle-file-input").files[0];
    const passphrase = $("bundle-passphrase").value.trim();
    if (!file) { toast("请先选择 .coda-sync 文件"); return; }
    try {
      const bundleText = await file.text();
      const res = await secureApi("/api/secure/bundle", "bundle", { bundleText, passphrase });
      $("bundle-passphrase").value = "";
      toast(res.message || "加密同步包已发送到电视审核");
    } catch (err) { toast(err.message); }
  });

  // Encrypted Account Credential Sync
  $("account-import-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    try {
      const creds = JSON.parse($("acc-credentials").value.trim());
      if (!creds || typeof creds !== "object" || Array.isArray(creds)) throw new Error("凭证必须是 JSON 对象");
      const res = await secureApi("/api/secure/account", "account", {
        provider: $("acc-provider").value.trim(),
        userID: $("acc-userid").value.trim(),
        nickname: $("acc-nickname").value.trim() || $("acc-userid").value.trim(),
        credentials: creds,
      });
      $("acc-credentials").value = "";
      toast(res.message || "账号凭证已加密发送，请在电视端确认");
    } catch (err) { toast(err.message); }
  });

  // ---- Remote QR Login Dialog (Plugin-Generic auth@1) ----
  let qrTargetAccount = null;
  let qrSelectedChannel = "";
  let qrSessionActive = false;

  async function startRemoteQrSession() {
    if (!qrTargetAccount) return;
    $("qr-login-img").hidden = true;
    $("qr-login-placeholder").hidden = false;
    $("qr-login-placeholder").textContent = "正在获取 " + qrTargetAccount.label + " 二维码…";
    $("qr-login-status").textContent = "正在请求电视插件生成登录二维码…";
    try {
      const res = await api("POST", "/api/login/qr/start", {
        provider: qrTargetAccount.provider,
        channel: qrSelectedChannel || undefined,
        showOnTv: Boolean($("qr-show-on-tv").checked),
      });
      qrSessionActive = true;
      updateQrLoginUi(res);
    } catch (err) {
      qrSessionActive = false;
      $("qr-login-placeholder").textContent = err.message || "启动扫码登录失败";
      $("qr-login-status").textContent = err.message || "启动扫码登录失败";
    }
  }

  function openRemoteQrDialog(acc) {
    qrTargetAccount = acc;
    const channels = Array.isArray(acc.qrChannels) ? acc.qrChannels : [];
    qrSelectedChannel = channels.length ? (channels[0].id || "") : "";
    $("qr-dialog-title").textContent = acc.label + " · 扫码登录";
    const chHost = $("qr-login-channels");
    chHost.replaceChildren();
    if (channels.length > 1) {
      chHost.hidden = false;
      channels.forEach((ch) => {
        const b = document.createElement("button");
        b.type = "button";
        b.className = ch.id === qrSelectedChannel ? "primary-btn" : "pill-btn";
        b.textContent = ch.name || ch.id;
        b.onclick = () => {
          qrSelectedChannel = ch.id || "";
          Array.from(chHost.children).forEach((el, idx) => {
            el.className = (channels[idx]?.id || "") === qrSelectedChannel ? "primary-btn" : "pill-btn";
          });
          startRemoteQrSession();
        };
        chHost.appendChild(b);
      });
    } else {
      chHost.hidden = true;
    }
    const dlg = $("remote-qr-dialog");
    if (!dlg.open) dlg.showModal();
    startRemoteQrSession();
  }

  function updateQrLoginUi(data) {
    if (!data || !$("remote-qr-dialog").open) return;
    if (qrTargetAccount && data.provider && data.provider !== qrTargetAccount.provider) return;
    qrSessionActive = Boolean(data.active);
    const img = $("qr-login-img");
    const placeholder = $("qr-login-placeholder");
    if (typeof data.qrDataUrl === "string" && data.qrDataUrl.startsWith("data:image/")) {
      img.src = data.qrDataUrl;
      img.hidden = false;
      placeholder.hidden = true;
    } else {
      img.hidden = true;
      placeholder.hidden = false;
      placeholder.textContent = data.message || (data.phase === "awaiting_tv_confirm" ? "请在电视端按遥控器确认保存账号" : "正在准备二维码…");
    }
    $("qr-login-status").textContent = data.message || "";
  }

  $("btn-qr-refresh").addEventListener("click", () => startRemoteQrSession());
  $("btn-qr-cancel").addEventListener("click", () => $("remote-qr-dialog").close());
  $("remote-qr-dialog").addEventListener("close", () => {
    if (qrSessionActive && session) {
      qrSessionActive = false;
      api("POST", "/api/login/qr/cancel", {}).catch(() => {});
    }
  });

  // ---- Remote Encrypted SMS Login Dialog ----
  let smsTargetAccount = null;
  let smsCountdownTimer = null;
  let smsCountdown = 0;

  function openRemoteSmsDialog(acc) {
    smsTargetAccount = acc;
    $("sms-dialog-title").textContent = acc.label + " · 短信登录";
    $("sms-code").value = "";
    $("sms-login-status").hidden = true;
    const dlg = $("remote-sms-dialog");
    if (!dlg.open) dlg.showModal();
    $("sms-phone").focus();
  }

  function startSmsCountdown(sec) {
    clearInterval(smsCountdownTimer);
    smsCountdown = Math.max(0, Number(sec) || 60);
    const btn = $("btn-sms-send");
    const tick = () => {
      if (smsCountdown <= 0) {
        clearInterval(smsCountdownTimer);
        btn.disabled = false;
        btn.textContent = "发送验证码";
        return;
      }
      btn.disabled = true;
      btn.textContent = smsCountdown + "s 后重发";
      smsCountdown--;
    };
    tick();
    smsCountdownTimer = setInterval(tick, 1000);
  }

  $("btn-sms-send").addEventListener("click", async () => {
    if (!smsTargetAccount) return;
    const country = $("sms-country").value.trim() || "86";
    const phone = $("sms-phone").value.trim();
    if (!phone) { toast("请输入手机号"); return; }
    $("btn-sms-send").disabled = true;
    try {
      const res = await secureApi("/api/secure/login/sms/send", "login-sms-send", {
        provider: smsTargetAccount.provider,
        country,
        phone,
      });
      $("sms-login-status").hidden = false;
      $("sms-login-status").textContent = res.message || "验证码已发送，请查收短信";
      startSmsCountdown(res.retrySeconds || 60);
    } catch (err) {
      $("btn-sms-send").disabled = false;
      $("sms-login-status").hidden = false;
      $("sms-login-status").textContent = err.message || "发送验证码失败";
    }
  });

  $("remote-sms-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    if (!smsTargetAccount) return;
    const country = $("sms-country").value.trim() || "86";
    const phone = $("sms-phone").value.trim();
    const code = $("sms-code").value.trim();
    const submitBtn = $("btn-sms-verify");
    submitBtn.disabled = true;
    try {
      const res = await secureApi("/api/secure/login/sms/verify", "login-sms-verify", {
        provider: smsTargetAccount.provider,
        country,
        phone,
        code,
      });
      $("sms-code").value = "";
      $("remote-sms-dialog").close();
      toast(res.message || "验证成功，请在电视端确认保存账号");
    } catch (err) {
      $("sms-login-status").hidden = false;
      $("sms-login-status").textContent = err.message || "验证失败";
    } finally {
      submitBtn.disabled = false;
    }
  });

  // ---- TV Diagnostics & Remote Log Export ----
  let diagSummary = null;
  let diagOffset = 0;

  function formatBytes(n) {
    const v = Number(n) || 0;
    if (v >= 1024 * 1024) return (v / (1024 * 1024)).toFixed(2) + " MiB";
    if (v >= 1024) return (v / 1024).toFixed(1) + " KiB";
    return v + " B";
  }

  function diagFilterParams(offset) {
    const p = new URLSearchParams();
    const mod = $("diag-filter-module").value;
    const lvl = $("diag-filter-level").value;
    const q = $("diag-filter-query").value.trim();
    if (mod) p.set("module", mod);
    if (lvl) p.set("level", lvl);
    if (q) p.set("q", q);
    if (offset > 0) p.set("offset", String(offset));
    p.set("limit", "100");
    return p;
  }

  async function refreshDiagnosticsSummary() {
    if (!session) return;
    try {
      const data = await api("GET", "/api/diagnostics/summary");
      diagSummary = data;
      const modeNames = { OFF: "关闭", ERRORS: "仅错误", STANDARD: "标准", DETAILED: "详细诊断" };
      $("diag-mode-val").textContent = modeNames[data.mode] || data.mode || "—";
      $("diag-mode-select").value = data.mode || "STANDARD";
      $("diag-disk-val").textContent = formatBytes(data.diskBytes) + " / 缓存 " + formatBytes(data.bufferBytes);
      $("diag-dropped-val").textContent = String(data.dropped || 0);
      const granted = Boolean(data.accessGranted);
      const mins = Math.max(1, Math.ceil((Number(data.accessRemainingSeconds) || 0) / 60));
      $("diag-access-val").textContent = granted ? ("已授权（约 " + mins + " 分钟内有效）") : "未授权（需电视端确认）";
      const env = data.environment || {};
      const envParts = [
        env.appVersion ? ("v" + env.appVersion) : "",
        env.android ? ("Android " + env.android) : "",
        env.interfaceMode ? ("界面 " + env.interfaceMode) : "",
        env.lowEndTv === "true" ? "低配 TV 优化" : "",
        env.overscanPreset ? ("边距 " + env.overscanPreset) : "",
      ].filter(Boolean);
      $("diag-env-val").textContent = envParts.join(" · ") || "—";

      $("btn-diag-request").hidden = granted;
      $("btn-diag-revoke").hidden = !granted;
      $("btn-diag-export-zip").disabled = !granted;
      $("btn-diag-export-jsonl").disabled = !granted;
      $("btn-diag-export-txt").disabled = !granted;
      $("btn-diag-filter").disabled = !granted;
      if (granted) {
        loadDiagnosticsEntries(false);
      } else {
        $("diag-entries-count").textContent = "授权后可浏览脱敏日志";
        $("diag-entries-list").innerHTML = '<div class="empty-note">请先点击上方「申请电视日志授权」并在电视端确认</div>';
        $("btn-diag-more").hidden = true;
      }
    } catch (err) {
      toast(err.message || "获取电视诊断状态失败");
    }
  }

  async function loadDiagnosticsEntries(append) {
    if (!session || !diagSummary?.accessGranted) return;
    const nextOffset = append ? diagOffset : 0;
    try {
      const data = await api("GET", "/api/diagnostics/entries?" + diagFilterParams(nextOffset).toString());
      const entries = Array.isArray(data.entries) ? data.entries : [];
      const host = $("diag-entries-list");
      if (!append) host.replaceChildren();
      if (!entries.length && !append) {
        host.innerHTML = '<div class="empty-note">当前筛选条件下暂无日志记录</div>';
      } else {
        entries.forEach((e) => {
          const row = document.createElement("div");
          row.className = "diag-row";
          const head = document.createElement("div");
          head.className = "diag-row-head";
          const lvl = document.createElement("span");
          lvl.className = "diag-badge level-" + (e.level || "INFO");
          lvl.textContent = e.level || "INFO";
          const mod = document.createElement("span");
          mod.className = "diag-badge";
          mod.textContent = e.moduleTitle || e.module || "";
          const name = document.createElement("b");
          name.textContent = e.name || "";
          const time = document.createElement("span");
          time.className = "diag-time";
          time.textContent = e.atMs ? new Date(e.atMs).toLocaleTimeString() : "";
          head.append(lvl, mod, name, time);
          const body = document.createElement("div");
          body.className = "diag-text";
          body.textContent = (e.description ? e.description + "\n" : "") + (e.text || "");
          row.append(head, body);
          host.appendChild(row);
        });
      }
      diagOffset = nextOffset + entries.length;
      $("diag-entries-count").textContent = "已加载 " + diagOffset + " 条脱敏日志";
      $("btn-diag-more").hidden = !data.hasOlder;
    } catch (err) {
      toast(err.message || "读取日志失败");
    }
  }

  async function downloadDiagnostics(format) {
    if (!session) return;
    const params = diagFilterParams(0);
    params.set("format", format);
    const path = "/api/diagnostics/export?" + params.toString();
    try {
      const headers = authHeaders("GET", path);
      const resp = await fetch(path, { method: "GET", headers });
      if (!resp.ok) {
        const err = await resp.json().catch(() => ({}));
        throw new Error(err.error || "导出诊断日志失败 (" + resp.status + ")");
      }
      const blob = await resp.blob();
      const disp = resp.headers.get("Content-Disposition") || "";
      const m = disp.match(/filename="([^"]+)"/);
      const filename = m ? m[1] : ("Coda-TV-diagnostics." + format);
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = filename;
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(url), 5000);
      toast("已开始下载 " + filename);
    } catch (err) {
      toast(err.message || "下载诊断日志失败");
    }
  }

  $("btn-diag-refresh").addEventListener("click", () => refreshDiagnosticsSummary());
  $("btn-diag-request").addEventListener("click", async () => {
    try {
      const res = await api("POST", "/api/diagnostics/access/request", {});
      toast(res.message || "已发送授权请求，请在电视端按确认");
      if (res.granted) refreshDiagnosticsSummary();
    } catch (err) { toast(err.message); }
  });
  $("btn-diag-revoke").addEventListener("click", async () => {
    try {
      await api("POST", "/api/diagnostics/access/revoke", {});
      toast("已撤销日志访问授权");
      refreshDiagnosticsSummary();
    } catch (err) { toast(err.message); }
  });
  $("diag-mode-select").addEventListener("change", async () => {
    try {
      const mode = $("diag-mode-select").value;
      await api("POST", "/api/diagnostics/mode", { mode, minutes: mode === "DETAILED" ? 15 : 0 });
      toast("已更新电视日志模式");
      refreshDiagnosticsSummary();
    } catch (err) { toast(err.message); }
  });
  $("diag-filter-form").addEventListener("submit", (e) => {
    e.preventDefault();
    loadDiagnosticsEntries(false);
  });
  $("btn-diag-more").addEventListener("click", () => loadDiagnosticsEntries(true));
  $("btn-diag-export-zip").addEventListener("click", () => downloadDiagnostics("zip"));
  $("btn-diag-export-jsonl").addEventListener("click", () => downloadDiagnostics("jsonl"));
  $("btn-diag-export-txt").addEventListener("click", () => downloadDiagnostics("txt"));

  // Light-dismiss fallback for browsers without closedby
  if (!("closedBy" in HTMLDialogElement.prototype)) {
    const outside = (e, d) => {
      const r = d.getBoundingClientRect();
      return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
    };
    document.querySelectorAll('dialog[closedby="any"]').forEach((d) => {
      let downOut = false;
      d.addEventListener("pointerdown", (e) => { downOut = outside(e, d); });
      d.addEventListener("pointerup", (e) => { if (downOut && outside(e, d)) d.close(); });
    });
  }

  // Boot
  (async function boot() {
    syncDrawerChrome();
    switchSection("remote");
    renderMultiTvList();
    const autoPaired = await tryQrAutoPair();
    if (!autoPaired) {
      if (session) connectRealtime();
      else openPairDialog();
    }
  })();
})();
