// SPDX-License-Identifier: AGPL-3.0-or-later
"use strict";
// DeviceMotion stays on the phone. The TV receives only bounded cursor deltas and gestures.
window.createCodaPointer = function ({send, available, system, cancelPad, toast}) {
  const $ = id => document.getElementById(id);
  const surface = $("pointer-surface"), pad = $("pointer-pad"), rail = $("pointer-scroll");
  const center = $("pointer-center"), hint = $("pointer-hint"), help = $("pointer-help");
  const controls = [...document.querySelectorAll("[data-pointer-mode]")];
  const speed = $("pointer-speed"), dead = $("pointer-dead"), smooth = $("pointer-smooth");
  let mode = "pad", generation = 0, watchdog = 0;
  let pendingX = 0, pendingY = 0, pendingAction = "", frame = 0, lastFrame = 0;
  const points = new Map();
  let moved = false, scrolling = false, holdTimer = 0;
  let calibration = null, lastMotion = 0, biasX = 0, biasY = 0;
  const clamp = (value, limit) => Math.min(limit, Math.max(-limit, value));

  for (const field of [speed, dead, smooth]) {
    const name = "coda_tv_" + field.id;
    try { field.value = localStorage.getItem(name) || field.defaultValue; } catch {}
    field.oninput = () => {
      const v = +field.value;
      field.style.setProperty("--fill", (v - field.min) / (field.max - field.min) * 100 + "%");
      field.previousElementSibling.value = field === speed ? v + "%" : field === dead ? v.toFixed(1) + "°/秒" : v + " ms";
      try { localStorage.setItem(name, field.value); } catch {}
    };
    field.oninput();
  }
  $("pointer-reset").onclick = () => {
    for (const field of [speed, dead, smooth]) { field.value = field.defaultValue; field.oninput(); }
  };
  $("pointer-options").onclick = () => $("pointer-settings").showModal();

  function clearMotion() {
    cancelAnimationFrame(frame);
    frame = lastFrame = pendingX = pendingY = 0;
    pendingAction = "";
  }
  function flush() {
    cancelAnimationFrame(frame);
    frame = 0;
    if (!pendingAction) return;
    const limit = pendingAction === "move" ? 5000 : 800;
    const dx = clamp(Math.round(pendingX), limit), dy = clamp(Math.round(pendingY), limit);
    if (dx || dy) send(pendingAction, dx, dy, +smooth.value);
    pendingX = pendingY = 0;
    pendingAction = "";
  }
  function tick(time) {
    if (time - lastFrame < 15) { frame = requestAnimationFrame(tick); return; }
    lastFrame = time;
    flush();
  }
  function queue(action, x, y) {
    if (!Number.isFinite(x) || !Number.isFinite(y) || (!x && !y)) return;
    if (pendingAction && action !== pendingAction) flush();
    pendingAction = action;
    const factor = action === "move" ? +speed.value / 100 : 1;
    pendingX += x * factor;
    pendingY += y * factor;
    if (!frame) frame = requestAnimationFrame(tick);
  }
  function command(action) {
    if (mode === "pad" || calibration) return false;
    flush();
    send(action, 0, 0, 0);
    return true;
  }
  function cancelGesture() {
    points.clear();
    clearTimeout(holdTimer);
    surface.classList.remove("pressing");
  }
  function change(next) {
    ++generation;
    window.removeEventListener("devicemotion", motion);
    clearTimeout(watchdog);
    clearMotion();
    cancelGesture();
    calibration = null;
    lastMotion = biasX = biasY = 0;
    if (mode !== "pad" && next === "pad") send("hide", 0, 0, 0);
    mode = next;
    for (const b of controls) b.setAttribute("aria-pressed", String(b.dataset.pointerMode === mode));
    $("tv-touchpad").hidden = mode !== "pad";
    surface.hidden = mode === "pad";
    surface.dataset.mode = mode;
    center.lastElementChild.textContent = mode === "air" ? "校准" : "居中";
    if (mode === "pad") return;
    cancelPad();
    hint.textContent = "滑动移动 · 轻点选取";
    if (mode === "touch") command("center");
    else {
      calibrate();
      window.addEventListener("devicemotion", motion);
    }
  }

  function explain(title, message, tip, httpsPort) {
    change("pad");
    $("pointer-help-title").textContent = title;
    $("pointer-message").textContent = message;
    $("pointer-tip").textContent = tip;
    const link = $("pointer-https");
    link.removeAttribute("href");
    link.hidden = true;
    if (location.protocol === "http:" && Number.isInteger(httpsPort) && httpsPort > 0 && httpsPort <= 65535) {
      const target = new URL("/", location.origin);
      target.protocol = "https:";
      target.port = String(httpsPort);
      link.href = target.href;
      link.textContent = "打开 " + target.origin;
      link.hidden = false;
    }
    const touch = available() && title === "空中指针";
    const fallback = $("pointer-fallback");
    fallback.textContent = touch ? "使用触控指针" : "使用触控板";
    fallback.onclick = () => { help.close(); if (touch) select("touch"); };
    if (!help.open) help.showModal();
  }
  function unavailable(message) {
    explain("空中指针", message, "可在浏览器设置中允许「运动与方向」后重试，或继续使用触控指针。");
  }
  async function select(next) {
    if (next === "pad") return change("pad");
    if (next === "air" && location.protocol !== "https:") {
      const port = system()?.httpsPort;
      return explain("空中指针", "转动手机控制电视游标，需要通过本机 HTTPS 连接。",
        port ? "首次访问请对照电视「空中指针 · HTTPS」中的地址与证书指纹，核对无误后再确认浏览器警告，输入电视配对码。无需安装 CA。"
          : "请在电视的连接页查看 HTTPS 地址。若电视暂不支持安全连接，仍可使用触控板和方向键。", port);
    }
    if (!available()) return explain("指针连接", "当前未建立实时指针连接。",
      "请检查局域网连接。若浏览器拒绝 WebSocket，可继续使用触控板和方向键。");
    if (next === "touch") return change(next);
    if (!window.isSecureContext || !window.DeviceMotionEvent) return unavailable("此浏览器未提供安全的运动传感器接口。");
    // The native permission sheet can blur the tab. Pause the previous pointer first.
    if (mode !== "pad") change("pad");
    const request = ++generation;
    try {
      if (typeof DeviceMotionEvent.requestPermission === "function") {
        const permission = await DeviceMotionEvent.requestPermission();
        if (generation !== request) return;
        if (permission !== "granted") return unavailable("未获得运动传感器权限。");
      }
    } catch {
      if (generation === request) unavailable("浏览器未允许运动传感器访问。");
      return;
    }
    if (generation === request && available() && !document.hidden) change("air");
  }
  for (const control of controls) control.onclick = () => select(control.dataset.pointerMode);

  function expectMotion() {
    clearTimeout(watchdog);
    function check() {
      const remaining = lastMotion && 3000 - (performance.now() - lastMotion);
      if (remaining <= 0) return unavailable("没有收到有效的陀螺仪数据。");
      if (calibration) return explain("空中指针", "校准时手机移动幅度较大。", "握稳手机后重新选择「空中指针」，并保持静止约一秒。");
      watchdog = setTimeout(check, remaining);
    }
    watchdog = setTimeout(check, 3000);
  }
  function calibrate() {
    clearMotion();
    lastMotion = 0;
    calibration = {start: 0, count: 0, x: 0, y: 0};
    hint.textContent = "请握稳手机，正在校准…";
    expectMotion();
  }
  center.onclick = () => mode === "air" ? calibrate() : command("center");
  function motion(event) {
    const rate = event.rotationRate;
    if (mode !== "air" || !rate || !Number.isFinite(rate.alpha) ||
        !Number.isFinite(rate.beta) || !Number.isFinite(rate.gamma)) return;
    const now = performance.now();
    const dt = lastMotion ? Math.min(.05, (now - lastMotion) / 1000) : 0;
    lastMotion = now;
    if (points.size || document.querySelector("dialog[open]")) {
      if (calibration) calibration.count = calibration.x = calibration.y = 0;
      return;
    }
    // Rotate the phone axes into the display orientation. Project yaw onto gravity so a
    // phone held nearly upright and a flat remote both support a natural sideways turn.
    const angle = (screen.orientation?.angle ?? window.orientation ?? 0) * Math.PI / 180;
    const sin = Math.sin(angle), cos = Math.cos(angle);
    const g = event.accelerationIncludingGravity;
    const rise = g ? Math.abs(g.y * cos + g.x * sin) : 0;
    const normal = Math.abs(g?.z || 0);
    const magnitude = Math.hypot(rise, normal);
    const yaw = magnitude > 3 ? (rate.alpha * normal + (rate.gamma * cos + rate.beta * sin) * rise) / magnitude : rate.alpha;
    const pitch = rate.beta * cos - rate.gamma * sin;
    if (calibration) {
      const c = calibration;
      if (Math.hypot(yaw, pitch) > 4) {
        c.start = c.count = c.x = c.y = 0;
        return;
      }
      if (!c.count) c.start = now;
      c.count++;
      c.x += yaw;
      c.y += pitch;
      if (now - c.start < 520 || c.count < 5) return;
      biasX = c.x / c.count;
      biasY = c.y / c.count;
      calibration = null;
      command("center");
      hint.textContent = "转动手机 · 轻点选取";
      expectMotion();
      return;
    }
    const x = biasX - yaw, y = biasY - pitch;
    const rateSize = Math.hypot(x, y);
    if (rateSize <= +dead.value) return;
    const gain = (1 - dead.value / rateSize) * dt * 210;
    queue("move", x * gain, y * gain * 1.65);
  }
  function reorient() { if (mode === "air") calibrate(); }
  if (screen.orientation?.addEventListener) screen.orientation.addEventListener("change", reorient);
  else window.addEventListener("orientationchange", reorient);

  function press(e) {
    if (e.button !== 0 || mode === "pad" || calibration || points.size >= 2) return;
    e.preventDefault();
    e.currentTarget.setPointerCapture(e.pointerId);
    points.set(e.pointerId, {x: e.clientX, y: e.clientY, startX: e.clientX, startY: e.clientY});
    surface.classList.add("pressing");
    clearTimeout(holdTimer);
    if (points.size === 1) scrolling = e.currentTarget === rail;
    else scrolling = true;
    moved = scrolling;
    if (!scrolling) holdTimer = setTimeout(() => { moved = true; command("hold"); }, 520);
  }
  function drag(e) {
    const p = points.get(e.pointerId);
    if (!p) return;
    if (!moved && Math.hypot(e.clientX - p.startX, e.clientY - p.startY) < 4) return;
    moved = true;
    clearTimeout(holdTimer);
    const dx = e.clientX - p.x, dy = e.clientY - p.y;
    p.x = e.clientX;
    p.y = e.clientY;
    if (scrolling || mode === "air") {
      const scale = (e.currentTarget === rail ? 3 : -3) / points.size;
      queue("scroll", dx * scale, dy * scale);
    } else {
      const scale = 10000 / Math.max(240, Math.min(pad.clientWidth, 440));
      queue("move", dx * scale, dy * scale * 1.4);
    }
  }
  function release(e) {
    if (!points.delete(e.pointerId)) return;
    clearTimeout(holdTimer);
    if (points.size) return;
    surface.classList.remove("pressing");
    if (e.type !== "pointerup") clearMotion();
    else if (!moved) command("click");
    else flush();
  }
  for (const target of [pad, rail]) {
    target.onpointerdown = press;
    target.onpointermove = drag;
    target.onpointerup = target.onpointercancel = target.onlostpointercapture = release;
    target.oncontextmenu = e => e.preventDefault();
  }
  pad.onclick = event => { if (!event.detail) command("click"); };
  surface.addEventListener("wheel", e => {
    e.preventDefault();
    const multiplier = e.deltaMode === 0 ? 1.5 : 100;
    queue("scroll", e.deltaX * multiplier, e.deltaY * multiplier);
  }, {passive: false});

  function stop() { change("pad"); }
  window.addEventListener("pagehide", stop);
  document.addEventListener("visibilitychange", () => { if (document.hidden) stop(); });
  window.addEventListener("blur", () => { if (mode !== "pad") stop(); });
  return {
    stop,
    key(key) {
      if (mode === "pad") return false;
      if (key === "center" || key === "long_center") { command(key === "center" ? "click" : "hold"); return true; }
      stop();
      return false;
    },
    pause() { if (mode !== "pad") { stop(); toast("已切换到方向键"); } }
  };
};
