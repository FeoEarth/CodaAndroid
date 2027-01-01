// SPDX-License-Identifier: AGPL-3.0-or-later
"use strict";
// Coda SettingsView (1e8deb6): accounts first, then grouped preference destinations.
window.createCodaSettings = function ({ api, secureApi, icon, onOpen }) {
  const $ = id => document.getElementById(id);
  const nav = $("pref-nav"), detail = $("pref-detail");
  const controls = new Map(), dirtyNetwork = new Set();
  const quality = {
    standard: "标准 · 128 kbps", higher: "高品质 · 192 kbps", exhigh: "高品质 · 320 kbps",
    lossless: "无损", hires: "高解析度无损", jyeffect: "高清臻音", sky: "沉浸环绕声", jymaster: "超清母带"
  };
  const range = (min, max, step, label) => Object.fromEntries(
    Array.from({length: (max - min) / step + 1}, (_, i) => {
      const n = min + step * i;
      return [n, label(n)];
    })
  );
  const pages = [
    ["accounts", "登录账号", "account"],
    ["import", "从剪贴板导入登录数据", "import"],
    ["general", "通用", "settings", [
      ["外观", ["appearance", "主题", {System: "跟随系统", Light: "浅色", Dark: "深色"}],
        ["glassMode", "Liquid Glass", {Auto: "自动", On: "开启", Off: "关闭"}],
        ["reduceTransparency", "减少透明度"]],
      ["电视显示", ["tvCoverFlow", "默认使用封面流视图"],
        ["tvOverscanPreset", "安全边距", {Auto: "自动", Compact: "紧凑", Standard: "标准", Safe: "宽松"}],
        ["stayAwake", "播放页常亮"], ["mixAudio", "允许与其他应用同时播放"]]
    ]],
    ["playback", "播放与音质", "sound", [
      ["播放", ["sleepTimer", "睡眠定时", {0: "关闭", 15: "15 分钟", 30: "30 分钟", 45: "45 分钟", 60: "60 分钟", 90: "90 分钟", "-1": "本曲结束"}],
        ["automix.normalize", "响度均衡"]],
      ["期望音质", ["wifiQuality", "Wi-Fi / 有线", quality], ["wifiHighest", "总是最高"], ["preferSpatialAudio", "优先全景声"]],
      ["音源", ["sourceMode", "播放来源", {automatic: "自动", official: "官方", "third-party": "自定义"}],
        ["alternates", "允许跨平台播放"]]
    ]],
    ["mix", "AutoMix", "wave", [
      ["AutoMix", ["automix.enabled", "歌曲之间平滑过渡"], ["automix.method", "混音方式", {Smart: "智能混音", Crossfade: "固定交叉淡化"}],
        ["automix.curve", "淡化曲线", {Power: "等功率", Smooth: "平滑", Linear: "线性"}],
        ["automix.preload", "提前准备", range(30, 180, 10, n => "结束前 " + n + " 秒")]],
      ["智能混音", ["automix.bars", "过渡长度", {4: "4 小节", 8: "8 小节", 16: "16 小节"}],
        ["automix.early", "提前结束", {0: "播放到结尾", 2: "2 小节", 4: "4 小节", 8: "8 小节"}],
        ["automix.speed", "速度匹配"], ["automix.halfPercent", "最大速度调整", range(2, 16, 1, n => n / 2 + "%")],
        ["automix.skip", "跳过安静的开头"], ["automix.online", "分析在线歌曲"],
        ["automix.confidence", "最低分析置信度", range(20, 80, 2, n => n + "%")],
        ["automix.fallback", "分析失败时", {Crossfade: "固定交叉淡化", Short: "短交叉淡化", Gapless: "普通切歌"}]],
      ["交叉淡化", ["automix.duration", "交叉淡化时长", range(3, 20, 1, n => n + " 秒")]]
    ]],
    ["lyrics", "歌词", "lyrics", [
      ["歌词显示", ["tvPureLyricsScale", "全屏歌词字号", {Standard: "标准", Large: "放大", Cinema: "超大"}],
        ["showLyricsTranslation", "显示歌词翻译"], ["showLyricsRomanization", "显示罗马音"],
        ["localLyrics", "联网匹配本地歌曲歌词"]]
    ]],
    ["plugins", "插件与自定义源", "plugins"],
    ["storage", "存储空间", "drive", [
      ["下载", ["downloadQuality", "默认下载音质", {follow: "跟随播放音质", highest: "总是最高", ...quality}],
        ["downloadCount", "同时下载数", range(1, 4, 1, n => n + " 首")]],
      ["缓存", ["audioCache", "缓存在线歌曲"], ["cacheLimitMb", "歌曲缓存上限",
        {0: "自动", 500: "500 MB", 1000: "1 GB", 2000: "2 GB", 5000: "5 GB", 10000: "10 GB"}]]
    ]],
    ["sync", "同步与导入", "refresh"],
    ["network", "网络访问", "wifi", [
      ["访问策略", ["network.http", "HTTP 明文策略", {Strict: "仅 HTTPS", Granted: "仅已授权来源", Compatible: "兼容模式"}],
        ["network.audio", "允许 HTTP 音频流"], ["network.local", "允许访问局域网来源"]],
      ["连接方式", ["network.direct", "直连模式（绕过系统代理）"], ["network.systemDns", "使用系统 DNS"],
        ["network.fakeIp", "Fake-IP 兼容"]]
    ]],
    ["devices", "电视与设备", "tv"], ["diagnostics", "运行日志", "logs"]
  ];

  let latest = {};
  // Keep feedback with the affected form instead of piling notifications over the player bar.
  function feedback(node, message, error = false) {
    const host = node.closest("form, .glass-card, section");
    let line = host.querySelector(":scope > .pref-feedback");
    if (!line) {
      line = document.createElement("div");
      line.className = "pref-feedback";
      line.setAttribute("role", "status");
      host.append(line);
    }
    line.classList.toggle("failed", error);
    line.textContent = message;
    clearTimeout(line.timeout);
    line.timeout = setTimeout(() => { line.textContent = ""; }, 3600);
  }
  const title = $("pref-title"), backButton = $("pref-back");
  const names = new Map(pages.map(([id, name]) => [id, name]));
  const status = new Map();
  let active = "home", previousFocus = null, homeY = 0;
  function show(id, restore = false) {
    if (id === "settings") id = "home";
    const target = $("pref-" + id);
    for (const pane of document.querySelectorAll("#panel-manage > .manage-pane")) {
      pane.hidden = pane.id !== (target ? "panel-settings" : "panel-" + id);
    }
    for (const page of detail.children) page.hidden = page !== target;
    if (id !== "import") $("login-transfer").reset();
    if (id !== "sync") {
      $("account-import-form").reset();
      $("bundle-import-form").reset();
    }
    active = id;
    const root = id === "home";
    backButton.hidden = root;
    title.textContent = root ? "设置" : names.get(id);
    $("panel-manage").classList.toggle("pref-root", root);
    onOpen(id);
    if (restore) previousFocus?.focus({preventScroll: true});
    else if (!root) title.focus({preventScroll: true});
    window.scrollTo(0, restore ? homeY : 0);
  }
  function enter(id, button) {
    previousFocus = button;
    homeY = window.scrollY;
    history.pushState({codaPreference: id}, "");
    show(id);
  }
  function back() {
    if (active === "home") return false;
    if (history.state?.codaPreference) history.back();
    else show("home", true);
    return true;
  }
  function leave() {
    if (history.state?.codaPreference) history.replaceState(null, "");
    $("login-transfer").reset();
    $("account-import-form").reset();
    $("bundle-import-form").reset();
    active = "home";
    previousFocus = null;
    homeY = 0;
  }
  backButton.onclick = back;
  window.addEventListener("popstate", event => {
    if (document.body.dataset.section !== "manage") return;
    const id = event.state?.codaPreference;
    show(names.has(id) ? id : "home", !id);
  });

  function accounts(items) {
    const host = $("account-cards");
    host.replaceChildren();
    if (!items.length) {
      const empty = document.createElement("button");
      empty.type = "button";
      empty.className = "pref-empty";
      empty.append(icon("plugins"), "添加音乐平台插件", icon("right"));
      empty.onclick = () => enter("plugins", empty);
      host.append(empty);
    }
    for (const account of items) {
      const card = document.createElement("button");
      card.type = "button";
      card.className = "pref-account" + (account.signedIn ? "" : " guest");
      const palette = account.palette;
      if (Array.isArray(palette) && palette.length === 4 && palette.every(c => /^#[0-9a-f]{6}$/i.test(c))) {
        palette.forEach((c, i) => card.style.setProperty("--tone" + i, c));
      }
      const label = document.createElement("span"), sub = document.createElement("small");
      label.textContent = account.signedIn ? account.nickname || account.userId || account.label : account.label;
      sub.textContent = account.signedIn ? account.label : "游客";
      label.append(sub);
      const mark = document.createElement("span");
      mark.className = "pref-mark";
      if (account.signedIn) mark.append(icon("done"));
      else mark.textContent = "−";
      card.append(icon("person"), label, mark);
      card.onclick = () => enter("accounts", card);
      host.append(card);
    }
  }
  function summary(state) {
    const count = state.plugins?.plugins?.length || 0;
    status.get("plugins").textContent = count ? count + " 个" : "";
    status.get("devices").textContent = state.tvName || "";
  }

  function field([key, title, options]) {
    const row = document.createElement("label");
    row.className = "setting-row";
    const label = document.createElement("span");
    label.className = "setting-title";
    label.textContent = title;
    const control = document.createElement(options ? "select" : "input");
    if (options) {
      for (const [value, text] of Object.entries(options)) control.add(new Option(text, value));
    } else {
      control.type = "checkbox";
      control.setAttribute("role", "switch");
    }
    control.dataset.setting = key;
    controls.set(key, control);
    control.onchange = async () => {
      if (key.startsWith("network.")) {
        dirtyNetwork.add(key);
        return;
      }
      const value = !options ? control.checked : typeof latest[key] === "number" ? Number(control.value) : control.value;
      updateGroups();
      control.disabled = true;
      try {
        await api("POST", "/api/settings", {[key]: value});
        feedback(control, "已发送到电视");
      } catch (error) {
        control.disabled = false;
        render(latest);
        feedback(control, error.message, true);
      } finally {
        control.disabled = false;
      }
    };
    row.append(label, control);
    return row;
  }

  let group;
  for (const [id, name, symbol, groups] of pages) {
    if (["accounts", "general", "plugins", "storage", "network"].includes(id)) {
      group = document.createElement("div");
      group.className = "pref-group" + (id === "accounts" ? " actions" : "");
      nav.append(group);
    }
    const button = document.createElement("button");
    button.type = "button";
    button.dataset.pref = id;
    const value = document.createElement("span");
    value.className = "pref-value";
    status.set(id, value);
    button.append(icon(symbol), name, value);
    if (id === "devices") {
      const badge = document.createElement("span");
      badge.id = "manage-pending-badge";
      badge.className = "inline-badge";
      badge.hidden = true;
      button.append(badge);
    }
    if (!group.classList.contains("actions")) button.append(icon("right"));
    button.onclick = () => enter(id, button);
    group.append(button);
    if (!groups) continue;
    const section = document.createElement("section");
    section.id = "pref-" + id;
    section.hidden = true;
    for (const [heading, ...fields] of groups) {
      const card = document.createElement("div");
      card.className = "glass-card";
      const title = document.createElement("h2");
      title.textContent = heading;
      const rows = document.createElement("div");
      rows.className = "pref-group";
      rows.append(...fields.map(field));
      card.append(title, rows);
      section.append(card);
    }
    detail.append(section);
  }
  show("home");
  const submit = document.createElement("button");
  submit.type = "button";
  submit.className = "primary-btn full-width";
  submit.textContent = "提交网络变更到电视确认";
  submit.onclick = async () => {
    if (!dirtyNetwork.size) return feedback(submit, "尚未修改网络策略");
    const network = {};
    for (const key of dirtyNetwork) {
      const input = controls.get(key);
      network[key.slice(8)] = input.type === "checkbox" ? input.checked : input.value;
    }
    submit.disabled = true;
    try {
      const result = await api("POST", "/api/settings", {network});
      dirtyNetwork.clear();
      render(latest);
      feedback(submit, result.approvalId ? "请在电视端确认网络策略" : "已提交");
    } catch (error) { feedback(submit, error.message, true); }
    finally { submit.disabled = false; }
  };
  $("pref-network").append(submit);

  function updateGroups() {
    const show = (key, visible) => {
      controls.get(key).closest("label").hidden = latest[key] == null || !visible;
    };
    const mix = controls.get("automix.enabled").checked;
    const smart = controls.get("automix.method").value === "Smart";
    for (const key of ["method", "curve", "preload"]) show("automix." + key, mix);
    for (const key of ["bars", "early", "speed", "skip", "online", "confidence", "fallback"]) {
      show("automix." + key, mix && smart);
    }
    show("automix.halfPercent", mix && smart && controls.get("automix.speed").checked);
    show("automix.duration", mix && !smart);
    show("cacheLimitMb", controls.get("audioCache").checked);
    show("wifiQuality", !controls.get("wifiHighest").checked);
    for (const card of detail.querySelectorAll(":scope > section:not(#pref-import, #pref-sync) > .glass-card")) {
      card.hidden = !card.querySelector("label:not([hidden])");
    }
  }

  function render(settings) {
    latest = settings;
    status.get("mix").textContent = settings["automix.enabled"] ? "已开启" : "已关闭";
    status.get("playback").textContent = settings.wifiHighest ? "总是最高" : quality[settings.wifiQuality] || "";
    for (const [key, control] of controls) {
      if (dirtyNetwork.has(key)) continue;
      const value = key.startsWith("network.") ? settings.network?.[key.slice(8)] : settings[key];
      control.closest("label").hidden = value == null;
      if (value == null || control.disabled) continue;
      if (control.type === "checkbox") control.checked = value;
      else {
        if (key === "sleepTimer") {
          control.querySelector("[data-remaining]")?.remove();
          if (![0, -1, 15, 30, 45, 60, 90].includes(value)) {
            const remaining = new Option("剩余 " + value + " 分钟", value);
            remaining.disabled = true;
            remaining.dataset.remaining = "";
            control.add(remaining);
          }
        }
        control.value = String(value);
      }
    }
    updateGroups();
  }

  const form = $("login-transfer"), input = $("login-export");
  form.onsubmit = async event => {
    event.preventDefault();
    const text = input.value;
    form.reset();
    try {
      if (text.length > 5000000 || new TextEncoder().encode(text).length > 5000000) throw new Error();
      const doc = JSON.parse(text);
      if (doc.format !== "coda-login" || doc.version !== 1 || !Array.isArray(doc.accounts) ||
          !doc.accounts.length || doc.accounts.length > 100) throw new Error();
    } catch {
      return feedback(form, "请粘贴完整的 Coda 登录数据（版本 1）", true);
    }
    const send = form.querySelector("[type=submit]");
    send.disabled = true;
    try {
      const result = await secureApi("/api/secure/login/import", "login-import", {text});
      feedback(form, result.message || "请在电视端确认导入");
    } catch (error) { feedback(form, error.message, true); }
    finally { send.disabled = false; }
  };
  window.addEventListener("pagehide", () => form.reset());
  form.addEventListener("reset", () => {
    const line = form.querySelector(".pref-feedback");
    if (line) line.textContent = "";
  });
  return {
    render, accounts, summary, back, leave,
    open(id) { leave(); show(id); },
    reset() { leave(); dirtyNetwork.clear(); latest = {}; show("home"); }
  };
};
