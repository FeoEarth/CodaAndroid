// SPDX-License-Identifier: AGPL-3.0-or-later
"use strict";
// Unified playback controller: drives persistent Coda PlayerBar, slide-over Lyrics/Queue drawer,
// full-screen Now Playing sheet (with fluid artwork backdrop), and Apple TV Siri Remote touchpad.
window.createCodaPlayer = function createCodaPlayer({ command, key, tilt, isWsOpen, browse, openPlayer, closePlayer, openDrawer, formatTime }) {
  const $ = (id) => document.getElementById(id);
  const sheet = $("now-playing-sheet");
  const deck = sheet.querySelector(".deck");
  const list = $("lyrics-list");
  const seek = $("np-progress");
  const volume = $("np-volume");
  const barVolume = $("bar-volume");
  const cover = $("np-cover");
  const miniNpCover = $("np-mini-cover");
  const background = $("ambient-image");
  const windowAmbient = $("window-ambient-img");
  const mini = $("mini-art");
  const reduce = matchMedia("(prefers-reduced-motion: reduce)");
  const focused = () => sheet.classList.contains("focus-lyrics");
  const pressed = (id, on) => { const el = $(id); if (el) el.setAttribute("aria-pressed", String(!!on)); };
  const emitTilt = typeof tilt === "function" ? tilt : () => {};
  const wsReady = typeof isWsOpen === "function" ? isWsOpen : () => false;

  function glyph(id, icon, title) {
    const button = $(id);
    if (!button) return;
    const use = button.querySelector("use");
    if (use && use.getAttribute("href") !== "#i-" + icon) use.setAttribute("href", "#i-" + icon);
    button.title = title;
    button.setAttribute("aria-label", title);
  }

  let playback = {};
  let dragging = null;
  let lastLiveVolAt = 0;
  function clearDragging() {
    if (dragging) dragging.classList.remove("scrubbing");
    dragging = null;
  }
  window.addEventListener("blur", clearDragging);

  function setArt(element, url, fallback, onReady) {
    const restore = () => {
      element.hidden = true;
      if (fallback) fallback.removeAttribute("hidden");
      if (onReady) onReady(false);
    };
    if (!url) {
      element.removeAttribute("src");
      restore();
      return;
    }
    if (element.getAttribute("src") === url && !element.hidden) return;
    restore();
    element.onerror = () => {
      element.removeAttribute("src");
      restore();
    };
    element.onload = () => {
      if (element.getAttribute("src") !== url) return;
      element.hidden = false;
      if (fallback) fallback.setAttribute("hidden", "");
      if (onReady) onReady(true, url);
    };
    element.src = url;
  }

  function setRange(slider, value, label) {
    if (!slider) return;
    slider.value = value;
    slider.style.setProperty("--fill", (Number(slider.value) * 100 / slider.max) + "%");
    slider.setAttribute("aria-valuetext", label);
  }
  function progress(position) {
    const duration = Number(playback.durationMs) || 0;
    const ms = Math.max(0, Math.min(position || 0, duration));
    const fraction = duration ? ms / duration : 0;
    const elapsed = formatTime(ms);
    const remaining = formatTime(duration - ms);
    setRange(seek, Math.round(fraction * 1000), elapsed + " / " + formatTime(duration));
    $("np-time-cur").textContent = elapsed;
    $("np-time-total").textContent = duration ? "−" + remaining : remaining;
    $("mini-progress").style.transform = "scaleX(" + fraction + ")";
  }
  $("np-toggle").onclick = () => $("btn-play").click();

  function updatePlay() {
    const playing = !!(playback.track && playback.playing);
    const label = playback.track ? (playback.playing ? "暂停" : "播放") : "去音乐库点歌";
    $("np-status").textContent = !playback.track ? "电视播放" : playback.buffering ? "缓冲中" : playback.playing ? "正在播放" : "已暂停";
    $("np-toggle").setAttribute("aria-label", label);
    $("np-toggle").title = label;
    if (deck) deck.classList.toggle("is-playing", playing);
    $("player-bar").classList.toggle("is-playing", playing);
    for (const id of ["btn-play", "mini-play"]) {
      glyph(id, playback.playing ? "pause" : "play", playback.track ? (playback.playing ? "暂停" : "播放") : "去音乐库点歌");
    }
  }

  let releaseTimer = null;
  function releaseDragLater() {
    clearTimeout(releaseTimer);
    if (dragging) dragging.classList.remove("scrubbing");
    releaseTimer = setTimeout(() => { dragging = null; }, 600);
  }
  for (const slider of [volume, barVolume, seek].filter(Boolean)) {
    slider.addEventListener("pointerdown", () => {
      clearTimeout(releaseTimer);
      dragging = slider;
      slider.classList.add("scrubbing");
    });
    slider.addEventListener("pointercancel", () => {
      clearTimeout(releaseTimer);
      clearDragging();
      if (slider === seek) progress(playback.positionMs);
    });
    slider.addEventListener("pointerup", releaseDragLater);
    slider.addEventListener("blur", () => {
      clearTimeout(releaseTimer);
      clearDragging();
    });
  }

  function requestedTime() {
    return Math.round(Number(seek.value) * (playback.durationMs || 0) / 1000);
  }
  seek.oninput = () => progress(requestedTime());
  seek.onchange = () => {
    if (playback.durationMs > 0) {
      const target = requestedTime();
      playback.positionMs = target;
      command("seek", { positionMs: target });
      releaseDragLater();
    }
  };

  function setVolume(level) {
    const pct = Math.max(0, Math.min(100, Number(level) || 0));
    if (dragging !== volume) setRange(volume, pct, pct + "%");
    if (dragging !== barVolume) setRange(barVolume, pct, pct + "%");
    $("np-volume-pct").value = pct + "%";
    const remotePct = $("remote-vol-pct");
    if (remotePct) remotePct.textContent = pct + "%";
  }

  function bindVolumeSlider(slider) {
    if (!slider) return;
    slider.oninput = () => {
      const v = Number(slider.value);
      setRange(slider, v, v + "%");
      if (slider !== volume) setRange(volume, v, v + "%");
      if (slider !== barVolume) setRange(barVolume, v, v + "%");
      $("np-volume-pct").value = v + "%";
      if ($("remote-vol-pct")) $("remote-vol-pct").textContent = v + "%";
      if (wsReady()) {
        const now = performance.now();
        if (now - lastLiveVolAt >= 75) {
          lastLiveVolAt = now;
          command("volume", { level: v / 100 });
        }
      }
    };
    slider.onchange = () => {
      lastLiveVolAt = performance.now();
      command("volume", { level: Number(slider.value) / 100 });
      releaseDragLater();
    };
  }
  bindVolumeSlider(volume);
  bindVolumeSlider(barVolume);

  // Playback buttons across Now Playing sheet & persistent PlayerBar
  for (const prefix of ["btn-", "mini-"]) {
    $(prefix + "play").onclick = () => playback.track ? command("toggle") : (closePlayer(), browse("discover"));
    $(prefix + "prev").onclick = () => command("previous");
    $(prefix + "next").onclick = () => command("next");
  }
  for (const id of ["btn-shuffle", "bar-shuffle"]) {
    if ($(id)) $(id).onclick = () => command("shuffle");
  }
  for (const id of ["btn-repeat", "bar-repeat"]) {
    if ($(id)) $(id).onclick = () => command("repeat");
  }
  for (const id of ["btn-vol-down", "bar-vol-down", "remote-vol-down"]) {
    if ($(id)) $(id).onclick = () => command("volume", { delta: -1 });
  }
  for (const id of ["btn-vol-up", "remote-vol-up"]) {
    if ($(id)) $(id).onclick = () => command("volume", { delta: 1 });
  }
  for (const id of ["btn-favorite", "bar-favorite"]) {
    if ($(id)) $(id).onclick = () => {
      command("open_favorite");
      closePlayer();
      browse("remote");
    };
  }
  for (const id of ["btn-tv-comments", "np-btn-comments"]) {
    if ($(id)) $(id).onclick = () => {
      if ($("options-dialog").open) $("options-dialog").close();
      command("open_comments");
      closePlayer();
      browse("remote");
    };
  }
  $("btn-output").onclick = () => {
    closePlayer();
    browse("devices");
  };
  $("btn-browse").onclick = () => {
    closePlayer();
    browse("discover");
    $("catalog-search-input").focus();
  };
  $("np-quality").onclick = () => {
    closePlayer();
    browse("settings");
    $("set-wifi-quality").focus();
  };

  // ---- Dynamic Lyrics ----
  let lines = [];
  let active = -1;
  let hold = 0;
  function lyricsVisible() {
    const pane = $("subpane-lyrics");
    return Boolean(pane && !pane.hidden && list.clientHeight > 0);
  }
  function centerLine(smooth) {
    if (!lyricsVisible()) return;
    const row = list.children[active < 0 ? 0 : active];
    if (!row) return;
    const top = row.offsetTop + row.offsetHeight / 2 - list.clientHeight * (focused() ? .46 : .44);
    list.scrollTo({ top: Math.max(0, top), behavior: smooth && !reduce.matches ? "smooth" : "instant" });
  }
  function follow() {
    clearTimeout(hold);
    hold = 0;
    centerLine(false);
  }
  function pauseFollowing() {
    clearTimeout(hold);
    hold = setTimeout(() => { hold = 0; centerLine(true); }, 4500);
  }
  for (const type of ["wheel", "touchmove", "keydown"]) list.addEventListener(type, pauseFollowing, { passive: true });
  list.addEventListener("keydown", (event) => {
    if (event.defaultPrevented || !["ArrowUp", "ArrowDown"].includes(event.key)) return;
    event.preventDefault();
    const next = event.key === "ArrowDown" ? event.target.nextElementSibling : event.target.previousElementSibling;
    next?.focus();
  });
  if ("ResizeObserver" in window) new ResizeObserver(() => { if (!hold) centerLine(false); }).observe(list);
  else window.addEventListener("resize", follow);

  function highlight(repaint) {
    if (!lines.length) return;
    const position = Number(playback.positionMs) || 0;
    let lo = 0, hi = lines.length;
    while (lo < hi) {
      const mid = (lo + hi) >> 1;
      if (lines[mid].timeMs <= position) lo = mid + 1;
      else hi = mid;
    }
    const index = lo - 1;
    if (!repaint && index === active) return;
    const old = list.children[active];
    if (old) { old.classList.remove("active"); old.removeAttribute("aria-current"); old.tabIndex = -1; }
    active = index;
    const current = list.children[index];
    if (list.children[0]) list.children[0].tabIndex = index > 0 ? -1 : 0;
    if (current) { current.classList.add("active"); current.setAttribute("aria-current", "true"); current.tabIndex = 0; }
    if (!hold) centerLine(!repaint);
  }

  function renderLines(next, settings) {
    lines = next;
    active = -1;
    clearTimeout(hold);
    hold = 0;
    const empty = $("lyrics-empty");
    empty.hidden = lines.length !== 0;
    list.hidden = !lines.length;
    empty.querySelector("h2").textContent = playback.track ? "暂无同步歌词" : "暂未播放";
    const rows = document.createDocumentFragment();
    for (const line of lines) {
      const row = document.createElement("button");
      row.type = "button";
      row.className = "lyric-line";
      row.tabIndex = -1;
      row.textContent = line.text || "···";
      for (const extra of [
        settings?.showLyricsRomanization && line.romanization,
        settings?.showLyricsTranslation !== false && line.translation
      ]) {
        if (!extra) continue;
        const tr = document.createElement("span");
        tr.className = "lyric-tr";
        tr.textContent = extra;
        row.appendChild(tr);
      }
      row.onclick = () => {
        command("seek", { positionMs: line.timeMs });
        clearTimeout(hold);
        hold = 0;
      };
      rows.appendChild(row);
    }
    list.replaceChildren(rows);
    highlight(true);
  }

  function focusLyrics(on) {
    sheet.classList.toggle("focus-lyrics", on);
    glyph("btn-focus", on ? "collapse" : "full", on ? "退出纯享歌词" : "纯享全屏歌词");
    pressed("btn-focus", on);
    if (on) openPlayer("lyrics");
    if (!on && document.fullscreenElement === document.documentElement) document.exitFullscreen().catch(() => {});
    follow();
  }
  $("btn-focus").onclick = () => {
    const enter = !focused();
    focusLyrics(enter);
    if (enter && document.documentElement.requestFullscreen && document.fullscreenEnabled) {
      document.documentElement.requestFullscreen().catch(() => {});
    }
  };
  document.addEventListener("fullscreenchange", () => {
    if (!document.fullscreenElement && focused()) focusLyrics(false);
  });

  function viewChanged() {
    if (focused() && (sheet.hidden || $("subpane-lyrics").hidden)) focusLyrics(false);
    follow();
  }

  // ---- Apple TV Siri Remote Touchpad Engine ----
  const pad = $("tv-touchpad");
  const status = $("touchpad-status");
  const hint = status.textContent;
  let press = null;
  let feedback = null;
  let coastTimers = [];
  let lastTiltSentAt = 0;
  let lastTiltState = { nx: 0, ny: 0, active: false };
  let glowRaf = 0;
  let pendingGlow = null;

  const DEADZONE_PX = 10;
  const LOCK_PX = 14;
  const ORTHO_UNLOCK_PX = 42;
  const SLOW_STEP_PX = 40;
  const FAST_STEP_PX = 18;
  const LONG_PRESS_MS = 460;
  const TILT_RADIUS_PX = 38;

  function haptic(ms) {
    if (reduce.matches || typeof navigator === "undefined" || typeof navigator.vibrate !== "function") return;
    try { navigator.vibrate(ms); } catch { /* ignore */ }
  }

  function indicate(direction, count) {
    const label = { up: "向上", down: "向下", left: "向左", right: "向右", center: "已确认", long_center: "长按确认", back: "返回", menu: "菜单", home: "首页" }[direction];
    if (!label) return;
    haptic(direction === "long_center" ? 22 : (direction === "center" || direction === "back" || direction === "menu" || direction === "home") ? 12 : 7);
    clearTimeout(feedback);
    pad.dataset.pressed = direction;
    pad.classList.add("has-feedback");
    status.textContent = count > 1 ? label + " ×" + count : label;
    feedback = setTimeout(() => {
      delete pad.dataset.pressed;
      pad.classList.remove("has-feedback");
      status.textContent = hint;
    }, 650);
  }

  function cancelCoast() {
    if (!coastTimers.length) return;
    for (const id of coastTimers) clearTimeout(id);
    coastTimers = [];
    delete pad.dataset.coasting;
  }

  function flushGlow() {
    glowRaf = 0;
    if (!pendingGlow) return;
    pad.style.setProperty("--glow-x", pendingGlow.x + "px");
    pad.style.setProperty("--glow-y", pendingGlow.y + "px");
    pendingGlow = null;
  }

  function updateGlow(clientX, clientY) {
    if (reduce.matches) return;
    const rect = pad.getBoundingClientRect();
    pendingGlow = {
      x: Math.max(0, Math.min(rect.width, clientX - rect.left)),
      y: Math.max(0, Math.min(rect.height, clientY - rect.top)),
    };
    if (!glowRaf) glowRaf = requestAnimationFrame(flushGlow);
  }

  function pushTilt(nx, ny, active, force) {
    const cx = active ? Math.max(-1, Math.min(1, nx)) : 0;
    const cy = active ? Math.max(-1, Math.min(1, ny)) : 0;
    const now = performance.now();
    if (!force && active && now - lastTiltSentAt < 32) return;
    if (!force && active === lastTiltState.active &&
        Math.abs(cx - lastTiltState.nx) < 0.04 && Math.abs(cy - lastTiltState.ny) < 0.04) {
      return;
    }
    lastTiltSentAt = now;
    lastTiltState = { nx: cx, ny: cy, active };
    emitTilt(cx, cy, active);
  }

  function stepThresholdForSpeed(speedPxPerMs) {
    const t = Math.max(0, Math.min(1, (speedPxPerMs - 0.25) / 0.95));
    return SLOW_STEP_PX - t * (SLOW_STEP_PX - FAST_STEP_PX);
  }

  function computeVelocity(samples, now) {
    if (samples.length < 2) return { vx: 0, vy: 0, speed: 0 };
    const cutoff = now - 95;
    let first = samples[0];
    for (let i = samples.length - 1; i >= 0; i--) {
      if (samples[i].t <= cutoff) {
        first = samples[i];
        break;
      }
      first = samples[i];
    }
    const last = samples[samples.length - 1];
    const dt = Math.max(12, last.t - first.t);
    const vx = (last.x - first.x) / dt;
    const vy = (last.y - first.y) / dt;
    return { vx, vy, speed: Math.hypot(vx, vy) };
  }

  function scheduleFlickCoast(direction, axisSpeed) {
    cancelCoast();
    if (reduce.matches || axisSpeed < 0.78) return;
    const steps = axisSpeed >= 2.5 ? 4 : axisSpeed >= 1.8 ? 3 : axisSpeed >= 1.25 ? 2 : 1;
    pad.dataset.coasting = direction;
    let elapsed = 0;
    let interval = Math.max(54, Math.min(82, 105 - axisSpeed * 18));
    for (let i = 0; i < steps; i++) {
      elapsed += Math.round(interval);
      interval *= 1.38;
      const isLast = i === steps - 1;
      coastTimers.push(setTimeout(() => {
        key(direction, 1);
        if (isLast) {
          coastTimers = [];
          delete pad.dataset.coasting;
        }
      }, elapsed));
    }
  }

  function release(shouldCoast) {
    const activePress = press;
    if (activePress) clearTimeout(activePress.timer);
    press = null;
    pad.classList.remove("pressing", "longpress");
    delete pad.dataset.axis;
    if (lastTiltState.active) pushTilt(0, 0, false, true);
    if (shouldCoast && activePress && activePress.moved && !activePress.held && activePress.lockedAxis) {
      const now = performance.now();
      const vel = computeVelocity(activePress.samples, now);
      const axisVel = activePress.lockedAxis === "x" ? vel.vx : vel.vy;
      if (now - activePress.lastMoveAt <= 75 && Math.abs(axisVel) >= 0.78) {
        const dir = activePress.lockedAxis === "x"
          ? (axisVel > 0 ? "right" : "left")
          : (axisVel > 0 ? "down" : "up");
        scheduleFlickCoast(dir, Math.abs(axisVel));
      }
    }
  }

  pad.addEventListener("pointerdown", (e) => {
    if (!e.isPrimary || e.button !== 0) return;
    cancelCoast();
    release(false);
    pad.setPointerCapture(e.pointerId);
    pad.classList.add("pressing");
    updateGlow(e.clientX, e.clientY);
    const now = performance.now();
    const button = e.target.closest("[data-direction]");
    press = {
      id: e.pointerId,
      startX: e.clientX,
      startY: e.clientY,
      lastX: e.clientX,
      lastY: e.clientY,
      accumX: 0,
      accumY: 0,
      orthoAccum: 0,
      lockedAxis: null,
      lastStepAt: 0,
      lastMoveAt: now,
      direction: button ? button.dataset.direction : "center",
      moved: false,
      held: false,
      samples: [{ x: e.clientX, y: e.clientY, t: now }],
    };
    press.timer = setTimeout(() => {
      if (!press || press.moved) return;
      press.held = true;
      pad.classList.add("longpress");
      key("long_center", 1);
    }, LONG_PRESS_MS);
  });

  pad.addEventListener("pointermove", (e) => {
    if (!press || press.id !== e.pointerId || press.held) return;
    const now = performance.now();
    const dx = e.clientX - press.lastX;
    const dy = e.clientY - press.lastY;
    press.lastX = e.clientX;
    press.lastY = e.clientY;
    press.lastMoveAt = now;
    if (dx === 0 && dy === 0) return;

    updateGlow(e.clientX, e.clientY);
    press.samples.push({ x: e.clientX, y: e.clientY, t: now });
    if (press.samples.length > 10) press.samples.shift();

    const totalDx = e.clientX - press.startX;
    const totalDy = e.clientY - press.startY;
    const totalDist = Math.hypot(totalDx, totalDy);

    if (press.lockedAxis) {
      const vel = computeVelocity(press.samples, now);
      const nx = press.lockedAxis === "x" ? Math.max(-1, Math.min(1, vel.vx * 0.9)) : (press.orthoAccum / ORTHO_UNLOCK_PX) * 0.3;
      const ny = press.lockedAxis === "y" ? Math.max(-1, Math.min(1, vel.vy * 0.9)) : (press.orthoAccum / ORTHO_UNLOCK_PX) * 0.3;
      pushTilt(nx, ny, true, false);
    } else {
      pushTilt(totalDx / TILT_RADIUS_PX, totalDy / TILT_RADIUS_PX, true, false);
    }

    if (!press.moved && totalDist >= DEADZONE_PX) {
      clearTimeout(press.timer);
      press.moved = true;
    }

    if (press.accumX !== 0 && dx !== 0 && (press.accumX > 0) !== (dx > 0)) press.accumX = 0;
    if (press.accumY !== 0 && dy !== 0 && (press.accumY > 0) !== (dy > 0)) press.accumY = 0;
    press.accumX += dx;
    press.accumY += dy;

    if (!press.lockedAxis) {
      if (Math.hypot(press.accumX, press.accumY) < LOCK_PX) return;
      press.lockedAxis = Math.abs(press.accumX) >= Math.abs(press.accumY) ? "x" : "y";
      press.orthoAccum = 0;
      pad.dataset.axis = press.lockedAxis;
    } else {
      const orthoDelta = press.lockedAxis === "x" ? dy : dx;
      const primaryDelta = press.lockedAxis === "x" ? dx : dy;
      if (press.orthoAccum !== 0 && orthoDelta !== 0 && (press.orthoAccum > 0) !== (orthoDelta > 0)) {
        press.orthoAccum = 0;
      }
      press.orthoAccum += orthoDelta;
      const orthogonalDominates = Math.abs(press.orthoAccum) >= ORTHO_UNLOCK_PX &&
        (Math.abs(press.orthoAccum) > Math.abs(primaryDelta) * 1.75 || now - press.lastStepAt > 150);
      if (orthogonalDominates) {
        press.lockedAxis = press.lockedAxis === "x" ? "y" : "x";
        if (press.lockedAxis === "x") {
          press.accumX = press.orthoAccum;
          press.accumY = 0;
        } else {
          press.accumY = press.orthoAccum;
          press.accumX = 0;
        }
        press.orthoAccum = 0;
        pad.dataset.axis = press.lockedAxis;
      }
    }

    const vel = computeVelocity(press.samples, now);
    const threshold = stepThresholdForSpeed(vel.speed);
    const activeAccum = press.lockedAxis === "x" ? press.accumX : press.accumY;
    if (Math.abs(activeAccum) < threshold) return;

    const sign = activeAccum > 0 ? 1 : -1;
    let steps = 0;
    let remainder = activeAccum;
    while (Math.abs(remainder) >= threshold && steps < 4) {
      remainder -= sign * threshold;
      steps++;
    }
    if (press.lockedAxis === "x") {
      press.accumX = remainder;
      press.accumY = 0;
    } else {
      press.accumY = remainder;
      press.accumX = 0;
    }
    press.orthoAccum = 0;
    press.lastStepAt = now;
    const dir = press.lockedAxis === "x"
      ? (sign > 0 ? "right" : "left")
      : (sign > 0 ? "down" : "up");
    key(dir, steps);
  });

  pad.addEventListener("pointerup", (event) => {
    if (!press || press.id !== event.pointerId) return;
    const isTap = !press.held && !press.moved;
    const tapDirection = press.direction;
    release(!isTap);
    if (isTap) key(tapDirection, 1);
  });
  pad.addEventListener("lostpointercapture", () => release(false));
  pad.addEventListener("pointercancel", () => release(false));
  window.addEventListener("blur", () => { cancelCoast(); release(false); });
  pad.addEventListener("contextmenu", e => e.preventDefault());
  pad.addEventListener("click", (event) => {
    const button = event.target.closest("[data-direction]");
    if (!event.detail && button) key(button.dataset.direction, 1);
  });

  let wheelAccumX = 0;
  let wheelAccumY = 0;
  let wheelAxis = null;
  let wheelResetTimer = null;
  pad.addEventListener("wheel", (e) => {
    if (Math.abs(e.deltaX) < 1 && Math.abs(e.deltaY) < 1) return;
    e.preventDefault();
    cancelCoast();
    clearTimeout(wheelResetTimer);
    wheelResetTimer = setTimeout(() => {
      wheelAccumX = 0;
      wheelAccumY = 0;
      wheelAxis = null;
    }, 220);
    const scale = e.deltaMode === 1 ? 28 : 1;
    const dx = e.deltaX * scale;
    const dy = e.deltaY * scale;
    if (wheelAccumX !== 0 && dx !== 0 && (wheelAccumX > 0) !== (dx > 0)) wheelAccumX = 0;
    if (wheelAccumY !== 0 && dy !== 0 && (wheelAccumY > 0) !== (dy > 0)) wheelAccumY = 0;
    wheelAccumX += dx;
    wheelAccumY += dy;
    if (!wheelAxis) {
      if (Math.hypot(wheelAccumX, wheelAccumY) < 18) return;
      wheelAxis = Math.abs(wheelAccumX) >= Math.abs(wheelAccumY) ? "x" : "y";
    }
    const threshold = 54;
    const val = wheelAxis === "x" ? wheelAccumX : wheelAccumY;
    if (Math.abs(val) < threshold) return;
    const sign = val > 0 ? 1 : -1;
    let steps = 0;
    let rem = val;
    while (Math.abs(rem) >= threshold && steps < 3) {
      rem -= sign * threshold;
      steps++;
    }
    if (wheelAxis === "x") {
      wheelAccumX = rem;
      wheelAccumY = 0;
      key(sign > 0 ? "right" : "left", steps);
    } else {
      wheelAccumY = rem;
      wheelAccumX = 0;
      key(sign > 0 ? "down" : "up", steps);
    }
  }, { passive: false });

  function tick(data) {
    const changed = data.playing !== undefined && playback.playing !== data.playing;
    Object.assign(playback, data);
    if (changed) updatePlay();
    if (data.durationMs !== undefined) seek.disabled = !playback.durationMs;
    if (dragging !== seek) progress(playback.positionMs);
    highlight(false);
  }

  function render(data, previous) {
    const old = playback;
    playback = data.playback || {};
    const track = playback.track;
    const newSong = track?.id !== old.track?.id;
    if (newSong) clearDragging();
    const title = track ? track.title || "未知曲目" : "暂未播放";
    const artist = track ? track.artist || track.album || track.provider || "Coda TV" : data.tvName || "Coda TV";

    setArt(cover, track?.artwork, $("np-cover-empty"), (loaded, url) => {
      if (loaded && url) {
        background.src = url;
        background.hidden = false;
        background.parentElement.classList.add("has-art");
        if (windowAmbient) {
          windowAmbient.src = url;
          windowAmbient.hidden = false;
        }
      } else {
        background.hidden = true;
        background.parentElement.classList.remove("has-art");
        if (windowAmbient) windowAmbient.hidden = true;
      }
    });
    setArt(miniNpCover, track?.artwork, $("np-mini-empty"));
    setArt(mini, track?.artwork);

    $("np-title").title = $("np-title").textContent = $("mini-title").textContent = title;
    $("np-artist").textContent = $("mini-artist").textContent = artist;
    $("np-artist").title = track ? [track.artist, track.album, track.provider].filter(Boolean).join(" · ") : artist;
    $("np-device-label").textContent = data.tvName || "Coda TV";
    $("player-bar").classList.toggle("is-empty", !track);
    $("np-quality").textContent = playback.quality || "音质";
    $("btn-output").title = data.tvName || "Coda TV";
    $("btn-play").classList.toggle("loading", !!playback.buffering);
    $("mini-play").classList.toggle("loading", !!playback.buffering);
    updatePlay();

    const controls = [
      "btn-prev", "mini-prev", "btn-next", "mini-next",
      "btn-shuffle", "bar-shuffle", "btn-repeat", "bar-repeat",
      "btn-favorite", "bar-favorite", "btn-tv-comments", "np-btn-comments"
    ];
    for (const id of controls) {
      const el = $(id);
      if (!el) continue;
      el.disabled = !track || (!!playback.personalFm && !["btn-next", "mini-next", "btn-favorite", "bar-favorite", "btn-tv-comments", "np-btn-comments"].includes(id));
    }

    pressed("btn-shuffle", playback.shuffle);
    pressed("bar-shuffle", playback.shuffle);
    const repeat = Number(playback.repeatMode) || 0;
    const repeatLabel = ["循环关闭", "单曲循环", "列表循环"][repeat] || "循环模式";
    for (const id of ["btn-repeat", "bar-repeat"]) {
      const el = $(id);
      if (!el) continue;
      el.setAttribute("aria-pressed", String(repeat !== 0));
      el.classList.toggle("single", repeat === 1);
      el.setAttribute("aria-label", repeatLabel);
    }

    $("btn-quick-player").disabled = !track;
    $("btn-quick-player").title = data.playerExpanded ? "收起电视播放器" : "在电视上打开播放器";
    pressed("btn-quick-player", data.playerExpanded);
    pressed("btn-tv-player", data.playerExpanded);
    pressed("btn-tv-pure-lyrics", data.pureLyrics);
    pressed("btn-tv-coverflow", data.coverFlow);

    seek.disabled = !playback.durationMs;
    if (dragging !== seek) progress(playback.positionMs);
    const level = Math.round(100 * (playback.volume || 0));
    setVolume(level);

    if (!previous || newSong || JSON.stringify(previous.lyrics) !== JSON.stringify(data.lyrics) ||
        previous.settings?.showLyricsTranslation !== data.settings?.showLyricsTranslation ||
        previous.settings?.showLyricsRomanization !== data.settings?.showLyricsRomanization) {
      renderLines(data.lyrics || [], data.settings);
    } else highlight(false);
  }

  return { cancelPad() { cancelCoast(); release(false); }, render, tick, viewChanged, indicate, focusLyrics, isFocusLyrics: focused };
};
