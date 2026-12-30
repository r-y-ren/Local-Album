"use strict";

const VIEW_META = {
  dashboard: {
    title: "概览与进度",
    subtitle: "实时查看便携库扫描与手机局域网 / USB 离线 AI 升级进度",
  },
  libraries: {
    title: "便携库目录",
    subtitle: "可视化添加 USB 移动硬盘或 SMB 挂载目录，自动跳过嵌套路径",
  },
  models: {
    title: "离线 AI 模型",
    subtitle: "100% 本地 ONNX Runtime 推理，支持 5 槽位切换与免重启热重载",
  },
  scan: {
    title: "识别参数",
    subtitle: "按这台电脑的显存和内存调整图片批大小，下一次扫描和手机升级即生效",
  },
  ignore: {
    title: "忽略规则",
    subtitle: "默认对齐并自动跟随手机端 LocalAlbum 正则与 .nomedia 规则",
  },
  connect: {
    title: "手机连接",
    subtitle: "支持 Wi-Fi 局域网与 USB 有线 ADB 一键转发，零命令行操作",
  },
};

const MODE_LABELS = {
  incremental: "增量扫描",
  full: "全量扫描",
  "stage-upgrade": "阶段升级",
  compact: "压缩快照",
};

const STATUS_LABELS = {
  idle: "空闲",
  running: "运行中",
  paused: "已暂停",
  completed: "已完成",
  failed: "失败",
  cancelled: "已取消",
};

let lastScanSettings = null;

const STAGE_LABELS = {
  discover: "发现文件与过滤",
  fingerprint: "元数据与指纹",
  sync_companion: "下发伴侣词表包",
  images: "图片 AI 处理",
  "core:semantic": "语义向量",
  "core:scene": "场景 / 多标签",
  "core:face": "人脸检测",
  "core:ocr": "文字识别 OCR",
  "core:quality": "画质评分",
  video: "视频深度分析",
  publish: "原子发布快照",
  compact: "快照压缩",
  prepare: "准备临时区",
};

const DEFAULT_STAGE_SKELETON = [
  { id: "discover", label: "发现文件与规则过滤", status: "pending", completed: 0, total: 0, durationMs: 0, modelName: "" },
  { id: "fingerprint", label: "读取元数据与指纹", status: "pending", completed: 0, total: 0, durationMs: 0, modelName: "" },
  { id: "core:semantic", label: "语义向量", status: "pending", completed: 0, total: 0, durationMs: 0, modelName: "" },
  { id: "core:scene", label: "场景 / 多标签", status: "pending", completed: 0, total: 0, durationMs: 0, modelName: "" },
  { id: "core:face", label: "人脸检测", status: "pending", completed: 0, total: 0, durationMs: 0, modelName: "" },
  { id: "core:ocr", label: "文字识别 OCR", status: "pending", completed: 0, total: 0, durationMs: 0, modelName: "" },
  { id: "video", label: "视频深度分析", status: "pending", completed: 0, total: 0, durationMs: 0, modelName: "" },
  { id: "publish", label: "原子发布快照", status: "pending", completed: 0, total: 0, durationMs: 0, modelName: "" },
];

const state = {
  activeView: "dashboard",
  libraries: [],
  ignoreDirs: [],
  ignorePatterns: [],
  defaultIgnoreDirs: [],
  ignoreMeta: {},
  modelsConfig: null,
  lastProgressRunning: false,
  lastLanActive: false,
  lastLanStatus: "idle",
  progressSource: "auto",
  lastProgressSnap: null,
  pollTimer: null,
  serviceShuttingDown: false,
  serviceStopped: false,
  shutdownForceTimer: null,
  shutdownCanForce: false,
  fsModal: {
    targetId: "",
    mode: "dir",
    currentPath: "",
    parentPath: null,
    selectedFile: "",
  },
};

function el(id) {
  return document.getElementById(id);
}

function labelForMode(mode) {
  return MODE_LABELS[mode] || mode || "扫描";
}

function labelForStage(stage) {
  return STAGE_LABELS[stage] || stage || "处理中";
}

function formatDurationMs(ms) {
  const n = Math.max(0, Number(ms || 0));
  if (n < 1000) return `${Math.round(n)} ms`;
  const sec = n / 1000;
  if (sec < 60) return `${sec.toFixed(1)}s`;
  const m = Math.floor(sec / 60);
  const s = Math.floor(sec % 60);
  if (m < 60) return `${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
  const h = Math.floor(m / 60);
  return `${h}:${String(m % 60).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
}

function formatRate(val) {
  const n = Math.max(0, Number(val || 0));
  if (n >= 10) return n.toFixed(1);
  if (n >= 0.1) return n.toFixed(2);
  return n.toFixed(3);
}

function rateUnitLabel(unit) {
  if (unit === "video") return "视/秒";
  if (unit === "image") return "图/秒";
  return "项/秒";
}

function formatClock(ms) {
  if (!ms) return "--:--:--";
  const d = new Date(Number(ms));
  return d.toTimeString().slice(0, 8);
}

function formatBytesMb(bytes) {
  const n = Number(bytes || 0);
  if (!n) return "";
  if (n >= 1024 * 1024 * 1024) return `${(n / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  return `${Math.max(1, Math.round(n / (1024 * 1024)))} MB`;
}

function formatDeviceShort(dev) {
  return { cuda: "CUDA GPU", directml: "DirectML", mps: "Apple MPS", cpu: "CPU" }[dev] || (dev || "CPU").toUpperCase();
}

async function apiJson(url, options = {}) {
  const resp = await fetch(url, {
    cache: "no-store",
    ...options,
    headers: { "Content-Type": "application/json", ...(options.headers || {}) },
  });
  const data = await resp.json().catch(() => ({}));
  if (!resp.ok) {
    throw new Error(data.detail || `请求失败（HTTP ${resp.status}）`);
  }
  return data;
}

function showError(node, msg) {
  if (!node) return;
  if (!msg) {
    node.hidden = true;
    node.textContent = "";
    return;
  }
  node.hidden = false;
  node.textContent = msg;
}

function showToast(msg, isError = false) {
  const region = el("toast-region");
  if (!region) return;
  const node = document.createElement("div");
  node.className = `toast ${isError ? "toast-err" : "toast-ok"}`;
  node.textContent = msg;
  region.appendChild(node);
  setTimeout(() => {
    node.style.opacity = "0";
    node.style.transform = "translateY(6px)";
    setTimeout(() => node.remove(), 240);
  }, 2600);
}

async function copyText(text) {
  if (navigator.clipboard && navigator.clipboard.writeText) {
    await navigator.clipboard.writeText(text);
    return;
  }
  const area = document.createElement("textarea");
  area.value = text;
  area.style.position = "fixed";
  area.style.opacity = "0";
  document.body.appendChild(area);
  area.select();
  document.execCommand("copy");
  area.remove();
}

/* ---- Theme ---- */
function applyTheme(theme) {
  const root = document.documentElement;
  if (theme === "dark" || theme === "light") {
    root.setAttribute("data-theme", theme);
    localStorage.setItem("la_console_theme", theme);
  } else {
    root.removeAttribute("data-theme");
    localStorage.removeItem("la_console_theme");
  }
  const isDark =
    theme === "dark" ||
    (!theme && window.matchMedia && window.matchMedia("(prefers-color-scheme: dark)").matches);
  const sun = el("theme-icon-sun");
  const moon = el("theme-icon-moon");
  if (sun && moon) {
    sun.hidden = !isDark;
    moon.hidden = isDark;
  }
}

function initTheme() {
  const saved = localStorage.getItem("la_console_theme") || "";
  applyTheme(saved);
  el("theme-toggle-btn")?.addEventListener("click", () => {
    const cur = document.documentElement.getAttribute("data-theme");
    const sysDark = window.matchMedia && window.matchMedia("(prefers-color-scheme: dark)").matches;
    const nowDark = cur ? cur === "dark" : sysDark;
    applyTheme(nowDark ? "light" : "dark");
  });
}

/* ---- Navigation ---- */
function switchView(viewId) {
  if (!VIEW_META[viewId]) return;
  state.activeView = viewId;
  document.querySelectorAll(".nav-item").forEach((btn) => {
    btn.classList.toggle("is-active", btn.dataset.nav === viewId);
  });
  document.querySelectorAll(".view-panel").forEach((panel) => {
    panel.classList.toggle("is-active", panel.id === `view-${viewId}`);
  });
  const meta = VIEW_META[viewId];
  el("page-title").textContent = meta.title;
  el("page-subtitle").textContent = meta.subtitle;
  if (state.lastProgressSnap) {
    syncProgressUi(state.lastProgressSnap);
  }
  if (viewId === "connect") {
    refreshAdbStatus().catch(() => {});
  }
  if (viewId === "scan") {
    refreshScanSettings().catch((err) => showToast(err.message, true));
  }
}

function initNavigation() {
  document.querySelectorAll(".nav-item").forEach((btn) => {
    btn.addEventListener("click", () => switchView(btn.dataset.nav));
  });
  document.querySelectorAll("[data-jump]").forEach((card) => {
    const go = () => switchView(card.dataset.jump);
    card.addEventListener("click", go);
    card.addEventListener("keydown", (e) => {
      if (e.key === "Enter" || e.key === " ") {
        e.preventDefault();
        go();
      }
    });
  });
  el("mini-progress-pill")?.addEventListener("click", () => switchView("dashboard"));
}

/* ---- Network & Capabilities ---- */
async function refreshNetworkAndCapabilities() {
  const topSel = el("lan-url-select");
  const conSel = el("connect-lan-url-select");
  const metaEl = el("lan-meta");
  const candidates = [];

  try {
    const net = await apiJson("/api/console/network");
    for (const u of net.urls || []) {
      if (!candidates.includes(u)) candidates.push(u);
    }
    if (net.port) {
      el("usb-phone-url").value = `http://127.0.0.1:${net.port}`;
    }
  } catch (_) {}

  const origin = window.location.origin;
  if (origin && origin.startsWith("http") && !candidates.includes(origin)) {
    candidates.push(origin);
  }

  for (const sel of [topSel, conSel]) {
    if (!sel) continue;
    const prev = sel.value;
    sel.innerHTML = "";
    for (const url of candidates) {
      const opt = document.createElement("option");
      opt.value = url;
      opt.textContent = url;
      sel.appendChild(opt);
    }
    if (prev && candidates.includes(prev)) sel.value = prev;
  }

  try {
    const caps = await apiJson("/api/lan/v1/capabilities");
    const slots = caps.slots || {};
    const readyNames = Object.entries(slots)
      .filter(([, v]) => v && v.available)
      .map(([k]) => labelForStage(k));
    const totalSlots = Object.keys(slots).length || 5;
    const asrText = caps.asrAvailable ? " · 视频 ASR 已就绪" : "";
    const tcText = caps.textPackageAvailable ? " · 文本伴侣包可下发" : "";
    metaEl.textContent = `${caps.deviceName || "LocalAlbum-PC"} · 已就绪 ${readyNames.length}/${totalSlots} 槽位${asrText}${tcText}`;
  } catch (_) {
    metaEl.textContent = "仅控制台模式（未挂载 LAN 升级接口）";
  }
}

/* ---- Libraries ---- */
async function refreshLibraries() {
  const data = await apiJson("/api/console/libraries");
  const libs = data.libraries || [];
  state.libraries = libs;

  const listEl = el("library-list");
  const emptyEl = el("library-empty");
  const countEl = el("library-count");
  const navBadge = el("nav-badge-libs");
  const targetSel = el("scan-target-library");

  countEl.textContent = `${libs.length} 个库`;
  navBadge.textContent = String(libs.length);
  emptyEl.hidden = libs.length > 0;

  const onlineCount = libs.filter((l) => l.exists !== false).length;
  el("kpi-libs-val").textContent = String(libs.length);
  el("kpi-libs-tag").textContent = libs.length > 0 ? `${onlineCount} 在线` : "未添加";
  el("kpi-libs-tag").className = `kpi-tag ${libs.length > 0 && onlineCount === libs.length ? "is-ok" : ""}`;
  el("kpi-libs-sub").textContent =
    libs.length > 0
      ? libs.map((l) => l.alias || l.path).slice(0, 2).join(" · ")
      : "仅给手机本机照片升级时无需添加";

  const prevTarget = targetSel.value;
  targetSel.innerHTML = "";
  const allOpt = document.createElement("option");
  allOpt.value = "";
  allOpt.textContent = libs.length > 0 ? `全部便携库（${libs.length} 个）` : "尚未添加便携库";
  targetSel.appendChild(allOpt);
  for (const lib of libs) {
    const opt = document.createElement("option");
    opt.value = lib.id;
    opt.textContent = `${lib.alias || lib.path}${lib.exists === false ? "（未挂载）" : ""}`;
    targetSel.appendChild(opt);
  }
  if (prevTarget && libs.some((l) => l.id === prevTarget)) {
    targetSel.value = prevTarget;
  }

  listEl.innerHTML = "";
  const libErr = el("lib-error");
  for (const lib of libs) {
    const li = document.createElement("li");
    li.className = "lib-row";

    const main = document.createElement("div");
    main.className = "lib-main";
    const titleRow = document.createElement("div");
    titleRow.className = "lib-title-row";
    const aliasEl = document.createElement("span");
    aliasEl.className = "lib-alias";
    aliasEl.textContent = lib.alias || lib.path.split(/[\\/]/).filter(Boolean).pop() || "未命名库";
    titleRow.appendChild(aliasEl);

    const mountPill = document.createElement("span");
    mountPill.className = `pill ${lib.exists === false ? "pill-warn" : "pill-ok"}`;
    mountPill.textContent = lib.isRemote
      ? "SMB 远程"
      : (lib.exists === false ? "未挂载" : "已挂载");
    titleRow.appendChild(mountPill);

    if (lib.hasLocalAlbum) {
      const metaPill = document.createElement("span");
      metaPill.className = "pill pill-accent";
      metaPill.textContent = ".localalbum";
      titleRow.appendChild(metaPill);
    }

    const pathEl = document.createElement("span");
    pathEl.className = "lib-path";
    const shownPath = lib.displayPath || lib.path;
    pathEl.textContent = shownPath;
    pathEl.title = shownPath;
    main.appendChild(titleRow);
    main.appendChild(pathEl);

    const actions = document.createElement("div");
    actions.className = "lib-actions";

    const incBtn = document.createElement("button");
    incBtn.type = "button";
    incBtn.className = "btn btn-tonal btn-sm";
    incBtn.textContent = "增量扫描";
    incBtn.disabled = lib.exists === false;
    incBtn.addEventListener("click", () => {
      switchView("dashboard");
      triggerScan("incremental", lib.id);
    });

    const cmpBtn = document.createElement("button");
    cmpBtn.type = "button";
    cmpBtn.className = "btn btn-outline btn-sm";
    cmpBtn.textContent = "压缩快照";
    cmpBtn.disabled = lib.exists === false;
    cmpBtn.addEventListener("click", () => {
      switchView("dashboard");
      triggerScan("compact", lib.id);
    });

    const delBtn = document.createElement("button");
    delBtn.type = "button";
    delBtn.className = "btn btn-danger btn-sm";
    delBtn.textContent = "移除";
    delBtn.addEventListener("click", async () => {
      showError(libErr, "");
      delBtn.disabled = true;
      try {
        await apiJson(`/api/console/libraries/${encodeURIComponent(lib.id)}`, { method: "DELETE" });
        await refreshLibraries();
        showToast(`已移除「${aliasEl.textContent}」（不删除原文件）`);
      } catch (err) {
        delBtn.disabled = false;
        showError(libErr, err.message);
        showToast(err.message, true);
      }
    });

    actions.appendChild(incBtn);
    actions.appendChild(cmpBtn);
    actions.appendChild(delBtn);
    li.appendChild(main);
    li.appendChild(actions);
    listEl.appendChild(li);
  }
}

/* ---- Ignore Rules (Aligned with Android Phone) ---- */
function renderIgnoreChips() {
  const dirWrap = el("ignore-dirs-chips");
  const patWrap = el("ignore-patterns-chips");
  dirWrap.innerHTML = "";
  patWrap.innerHTML = "";

  if (state.ignoreDirs.length === 0) {
    const empty = document.createElement("span");
    empty.className = "chip-empty";
    empty.textContent = "暂无目录名规则（仍会自动跳过以 . 开头的隐藏目录）";
    dirWrap.appendChild(empty);
  } else {
    state.ignoreDirs.forEach((name, idx) => {
      const chip = document.createElement("span");
      chip.className = "rule-chip";
      const txt = document.createElement("span");
      txt.textContent = name;
      const rm = document.createElement("button");
      rm.type = "button";
      rm.setAttribute("aria-label", `删除目录规则 ${name}`);
      rm.textContent = "×";
      rm.addEventListener("click", () => {
        state.ignoreDirs.splice(idx, 1);
        renderIgnoreChips();
      });
      chip.appendChild(txt);
      chip.appendChild(rm);
      dirWrap.appendChild(chip);
    });
  }

  if (state.ignorePatterns.length === 0) {
    const empty = document.createElement("span");
    empty.className = "chip-empty";
    empty.textContent = "暂无正则规则（手机端添加正则并在连接升级后会自动同步至此）";
    patWrap.appendChild(empty);
  } else {
    state.ignorePatterns.forEach((pat, idx) => {
      const chip = document.createElement("span");
      chip.className = "rule-chip is-regex";
      const txt = document.createElement("span");
      txt.textContent = pat;
      const rm = document.createElement("button");
      rm.type = "button";
      rm.setAttribute("aria-label", `删除正则规则 ${pat}`);
      rm.textContent = "×";
      rm.addEventListener("click", () => {
        state.ignorePatterns.splice(idx, 1);
        renderIgnoreChips();
      });
      chip.appendChild(txt);
      chip.appendChild(rm);
      patWrap.appendChild(chip);
    });
  }

  el("ignore-dirs").value = state.ignoreDirs.join(", ");
  el("ignore-patterns").value = state.ignorePatterns.join("\n");
}

function updateIgnoreBadges(data) {
  const source = data.source || "phone_default";
  const dev = data.phoneDeviceName || "";
  const syncedAt = data.syncedAtMs ? formatClock(data.syncedAtMs) : "";
  const nm = data.respectNomedia !== false;
  const countText = `${(data.ignoreDirNames || []).length} 目录 · ${(data.ignorePatterns || []).length} 正则`;

  const pill = el("ignore-source-pill");
  const desc = el("ignore-source-desc");
  const navPill = el("nav-badge-ignore");

  if (source === "phone_sync") {
    pill.className = "pill pill-ok";
    pill.textContent = `已同步自手机 ${dev || "Android"}`;
    desc.textContent = `最近同步时间 ${syncedAt || "刚刚"}；当前遵循手机端忽略策略（${countText}）。`;
    el("kpi-ignore-val").textContent = "已同步";
    el("kpi-ignore-sub").textContent = `${dev || "Android"} · ${countText}`;
    navPill.textContent = "同步";
    navPill.className = "nav-pill is-accent";
  } else if (source === "custom") {
    pill.className = "pill pill-warn";
    pill.textContent = "电脑端已微调";
    desc.textContent = data.followPhoneRules
      ? `当前为手动调整规则（${countText}）；下次手机连接升级时将自动重新同步手机规则。`
      : `当前为电脑端独立规则（${countText}），已关闭自动跟随手机。`;
    el("kpi-ignore-val").textContent = "自定义";
    el("kpi-ignore-sub").textContent = countText;
    navPill.textContent = "自定";
    navPill.className = "nav-pill";
  } else {
    pill.className = "pill pill-ok";
    pill.textContent = "手机内置默认";
    desc.textContent = `与手机端 LocalAlbum 默认规则完全一致（${countText}）；手机连接升级时会自动同步你的自定义正则。`;
    el("kpi-ignore-val").textContent = "手机默认";
    el("kpi-ignore-sub").textContent = countText;
    navPill.textContent = "手机";
    navPill.className = "nav-pill is-accent";
  }

  const nmTag = el("kpi-ignore-tag");
  nmTag.textContent = nm ? "跳过 .nomedia" : "含 .nomedia";
  nmTag.className = `kpi-tag ${nm ? "is-ok" : "is-warn"}`;
}

async function refreshIgnoreRules() {
  const data = await apiJson("/api/console/ignore-rules");
  state.ignoreMeta = data;
  state.ignoreDirs = [...(data.ignoreDirNames || [])];
  state.ignorePatterns = [...(data.ignorePatterns || [])];
  state.defaultIgnoreDirs = [...(data.defaultIgnoreDirNames || [])];
  el("ignore-follow-phone").checked = data.followPhoneRules !== false;
  el("ignore-respect-nomedia").checked = data.respectNomedia !== false;
  renderIgnoreChips();
  updateIgnoreBadges(data);
}

/* ---- Offline ONNX Models ---- */
function populateSlotSelect(selectEl, packages, slotId, currentModelId, enabled) {
  if (!selectEl) return;
  selectEl.innerHTML = "";
  const supported = (packages || []).filter((p) => p.slotId === slotId && p.supported);

  const autoOpt = document.createElement("option");
  autoOpt.value = "";
  autoOpt.textContent =
    supported.length > 0 ? `自动选择（已发现 ${supported.length} 个可用包）` : "自动选择（当前目录暂无可用包）";
  selectEl.appendChild(autoOpt);

  for (const pkg of supported) {
    const opt = document.createElement("option");
    opt.value = pkg.modelId;
    const extras = [];
    if (pkg.embeddingDim) extras.push(`${pkg.embeddingDim}d`);
    if (pkg.sizeBytes) extras.push(formatBytesMb(pkg.sizeBytes));
    opt.textContent = extras.length > 0 ? `${pkg.displayName} (${extras.join(" · ")})` : pkg.displayName;
    selectEl.appendChild(opt);
  }

  const offOpt = document.createElement("option");
  offOpt.value = "__off__";
  offOpt.textContent = "关闭此槽位";
  selectEl.appendChild(offOpt);

  if (enabled === false) {
    selectEl.value = "__off__";
  } else if (currentModelId && supported.some((p) => p.modelId === currentModelId)) {
    selectEl.value = currentModelId;
  } else {
    selectEl.value = "";
  }
}

function renderRuntimeModelStatus(pkgData, activeDevice) {
  const listEl = el("models-runtime-list");
  const badgeEl = el("models-loaded-badge");
  const provEl = el("model-providers-note");
  const loaded = pkgData.loaded || [];
  const skipped = pkgData.skipped || [];
  const availProvs = pkgData.availableProviders || [];
  const devShort = formatDeviceShort(activeDevice || el("model-device")?.value || "cpu");

  const dlRow = el("text-companion-download-row");
  const dlBtn = el("download-text-companion-btn");
  const semLoaded = loaded.find((x) => x.slot === "core:semantic" && x.textCompanion && x.spaceId);
  if (dlRow && dlBtn) {
    if (semLoaded) {
      dlBtn.href = `/api/lan/v1/models/${encodeURIComponent(semLoaded.spaceId)}/text_package.zip`;
      const safeName = (semLoaded.modelId || "semantic").replace(/[^A-Za-z0-9._-]/g, "_");
      dlBtn.setAttribute("download", `${safeName}_text_package.zip`);
      dlRow.hidden = false;
    } else {
      dlRow.hidden = true;
      dlBtn.removeAttribute("href");
    }
  }

  badgeEl.textContent = loaded.length > 0 ? `已加载 ${loaded.length} 项 · 纯离线` : "纯离线 · 未加载";
  badgeEl.className = `pill ${loaded.length > 0 ? "pill-ok" : "pill-warn"}`;
  el("nav-badge-models").textContent = String(loaded.length);
  el("sidebar-device-chip").textContent = devShort;
  el("kpi-models-val").textContent = `${loaded.length} / 5`;
  el("kpi-models-tag").textContent = devShort;
  el("kpi-models-tag").className = `kpi-tag ${loaded.length > 0 ? "is-ok" : "is-warn"}`;
  el("kpi-models-sub").textContent =
    loaded.length > 0
      ? loaded.map((x) => x.modelId || x.slot).join(" · ")
      : "请在「离线 AI 模型」选择模型包目录并加载";

  provEl.innerHTML = "";
  if (availProvs.length > 0) {
    const lbl = document.createElement("span");
    lbl.textContent = "检测到 ONNX Runtime 加速后端：";
    provEl.appendChild(lbl);
    for (const p of availProvs) {
      const chip = document.createElement("span");
      chip.className = "tiny-chip";
      chip.textContent = p.replace("ExecutionProvider", "");
      provEl.appendChild(chip);
    }
  } else {
    provEl.textContent = "提示：未检测到 onnxruntime（或尚未加载模型），仅界面可用。";
  }

  listEl.innerHTML = "";
  if (!pkgData.exists && pkgData.modelDir) {
    const row = document.createElement("div");
    row.className = "runtime-row is-muted";
    row.textContent = `目录不存在：${pkgData.modelDir}（可点击上方「浏览…」重新指定）`;
    listEl.appendChild(row);
  }
  for (const item of loaded) {
    const row = document.createElement("div");
    row.className = "runtime-row is-ok";
    const left = document.createElement("span");
    left.textContent = `已加载 · ${labelForStage(item.slot)} → ${item.modelId || item.displayName || ""}`;
    const right = document.createElement("span");
    right.className = "tiny-chip";
    right.textContent = (item.providers || []).map((p) => p.replace("ExecutionProvider", "")).join(" / ") || devShort;
    row.appendChild(left);
    row.appendChild(right);
    listEl.appendChild(row);
  }
  for (const item of skipped) {
    const row = document.createElement("div");
    row.className = "runtime-row is-muted";
    row.textContent = `已跳过 · ${item.package || item.modelId || ""}：${item.reason || "格式不兼容"}`;
    listEl.appendChild(row);
  }
  if (listEl.children.length === 0) {
    const row = document.createElement("div");
    row.className = "runtime-row is-muted";
    row.textContent = "当前尚未加载本地 ONNX 模型包。将 .zip 模型包放入目录后点击「保存并热重载模型」。";
    listEl.appendChild(row);
  }
}

async function refreshModelPackages(dirOverride = "") {
  const qs = dirOverride ? `?dir=${encodeURIComponent(dirOverride)}` : "";
  const pkgData = await apiJson(`/api/console/model-packages${qs}`);
  const cfg = state.modelsConfig || {};
  const slots = cfg.slots || {};
  const asr = cfg.asr || {};
  const pkgs = pkgData.packages || [];

  populateSlotSelect(el("slot-semantic"), pkgs, "semantic", slots["core:semantic"]?.modelId, slots["core:semantic"]?.enabled);
  populateSlotSelect(el("slot-scene"), pkgs, "scene", slots["core:scene"]?.modelId, slots["core:scene"]?.enabled);
  populateSlotSelect(el("slot-face"), pkgs, "face", slots["core:face"]?.modelId, slots["core:face"]?.enabled);
  populateSlotSelect(el("slot-ocr"), pkgs, "ocr", slots["core:ocr"]?.modelId, slots["core:ocr"]?.enabled);
  populateSlotSelect(el("slot-asr"), pkgs, "asr", asr.model, asr.enabled);
  renderRuntimeModelStatus(pkgData, cfg.device);
  return pkgData;
}

async function refreshModels() {
  const cfg = await apiJson("/api/console/models");
  state.modelsConfig = cfg;
  el("model-device").value = cfg.device || "cpu";
  el("model-dir").value = cfg.modelDir || "";
  el("tag-translations-csv").value = cfg.tagTranslationsCsv || "";
  await refreshModelPackages(cfg.modelDir || "");
}

/* ---- Watch ---- */
async function refreshWatch() {
  const data = await apiJson("/api/console/watch");
  el("watch-enabled").checked = Boolean(data.autoWatch);
  el("watch-interval").value = Number(data.pollIntervalSeconds || 15);
}

const SCAN_TUNING_FIELDS = [
  { id: "scan-embedding-codec", key: "embeddingCodec", type: "str", fallback: "sq8-v1" },
  { id: "scan-image-batch", key: "imageBatchSize", type: "int", fallback: 4, defaultKey: "imageBatchSize" },
  { id: "scan-ocr-batch", key: "ocrBatchSize", type: "int", fallback: 4, defaultKey: "ocrBatchSize" },
  { id: "scan-decode-workers", key: "decodeWorkers", type: "int", fallback: 4 },
  { id: "scan-thumb-workers", key: "thumbWorkers", type: "int", fallback: 4 },
  { id: "scan-video-prefetch-workers", key: "videoPrefetchWorkers", type: "int", fallback: 2 },
  { id: "scan-video-max-frames", key: "videoMaxFrames", type: "int", fallback: 12 },
  { id: "scan-video-frame-mode", key: "videoFrameMode", type: "str", fallback: "adaptive" },
  { id: "scan-video-interval-seconds", key: "videoIntervalSeconds", type: "float", fallback: 2.0 },
  { id: "scan-video-scene-threshold", key: "videoSceneThreshold", type: "float", fallback: 0.35 },
  { id: "scan-video-ocr-mode", key: "videoOcrMode", type: "str", fallback: "sampled" },
  { id: "scan-video-hwaccel", key: "videoHwaccel", type: "str", fallback: "auto" },
  { id: "scan-video-timeout-seconds", key: "videoTimeoutSeconds", type: "int", fallback: 120 },
  { id: "scan-face-conf-threshold", key: "faceConfThreshold", type: "float", fallback: 0.50 },
  { id: "scan-max-faces", key: "maxFacesPerImage", type: "int", fallback: 8 },
  { id: "scan-face-dedup-cosine", key: "faceDedupCosine", type: "float", fallback: 0.65 },
  { id: "scan-tag-general-threshold", key: "tagGeneralThreshold", type: "float", fallback: 0.35 },
  { id: "scan-tag-character-threshold", key: "tagCharacterThreshold", type: "float", fallback: 0.85 },
  { id: "scan-max-tags", key: "maxTags", type: "int", fallback: 32 },
  { id: "scan-include-rating-tags", key: "includeRatingTags", type: "bool", fallback: true },
  { id: "scan-ocr-det-limit", key: "ocrDetLimitSide", type: "int", fallback: 960 },
  { id: "scan-ocr-min-confidence", key: "ocrMinConfidence", type: "float", fallback: 0.35 },
  { id: "scan-ocr-max-regions", key: "ocrMaxRegions", type: "int", fallback: 64 },
  { id: "scan-vad-threshold", key: "vadThreshold", type: "float", fallback: 0.50 },
  { id: "scan-vad-min-speech-ms", key: "vadMinSpeechMs", type: "int", fallback: 250 },
  { id: "scan-generate-thumbnails", key: "generateThumbnails", type: "bool", fallback: true },
  { id: "scan-thumb-grid-quality", key: "thumbGridQuality", type: "int", fallback: 82 },
  { id: "scan-thumb-preview-quality", key: "thumbPreviewQuality", type: "int", fallback: 85 },
  { id: "scan-thumb-face-quality", key: "thumbFaceQuality", type: "int", fallback: 82 },
  { id: "scan-thumbnail-fsync", key: "thumbnailFsync", type: "bool", fallback: false },
  { id: "scan-checkpoint-interval", key: "checkpointInterval", type: "int", fallback: 500 },
  { id: "scan-keep-previous-snapshots", key: "keepPreviousSnapshots", type: "int", fallback: 2 },
  { id: "scan-max-shard-mb", key: "maxShardMb", type: "int", fallback: 64 },
  { id: "scan-rgb-cache-max-mb", key: "rgbCacheMaxMb", type: "int", fallback: 512 },
  { id: "scan-decode-max-dim", key: "decodeMaxDim", type: "int", fallback: 3072 },
];

function applyScanPresetUi(presetKey, values, deviceDefaults) {
  const hiddenPreset = el("scan-preset-value");
  if (hiddenPreset) hiddenPreset.value = presetKey || "balanced";
  document.querySelectorAll("[data-scan-preset]").forEach((btn) => {
    btn.classList.toggle("is-active", btn.getAttribute("data-scan-preset") === presetKey);
  });
  if (!values) return;
  for (const field of SCAN_TUNING_FIELDS) {
    const node = el(field.id);
    if (!node) continue;
    const devFallback = field.defaultKey && deviceDefaults ? deviceDefaults[field.defaultKey] : undefined;
    const raw = values[field.key] ?? devFallback ?? field.fallback;
    if (field.type === "bool") {
      node.checked = Boolean(raw);
    } else {
      node.value = String(raw);
    }
  }
}

function collectScanTuningPayload() {
  const payload = { preset: el("scan-preset-value")?.value || "balanced" };
  for (const field of SCAN_TUNING_FIELDS) {
    const node = el(field.id);
    if (!node) continue;
    if (field.type === "bool") {
      payload[field.key] = Boolean(node.checked);
    } else if (field.type === "str") {
      payload[field.key] = String(node.value || field.fallback);
    } else {
      const parsed = Number(node.value);
      payload[field.key] = Number.isFinite(parsed) ? parsed : field.fallback;
    }
  }
  return payload;
}

async function refreshScanSettings() {
  const data = await apiJson("/api/console/scan-settings");
  lastScanSettings = data;
  const pill = el("scan-device-pill");
  if (pill) pill.textContent = String(data.device || "cpu").toUpperCase();
  const imageInput = el("scan-image-batch");
  const ocrInput = el("scan-ocr-batch");
  if (imageInput) imageInput.max = String(data.limits?.imageBatchMax || 64);
  if (ocrInput) ocrInput.max = String(data.limits?.ocrBatchMax || 32);
  applyScanPresetUi(data.preset || "balanced", data, data.deviceDefaults);
  const note = el("scan-default-note");
  if (note && data.deviceDefaults) {
    const custom = data.imageBatchSizeOverride != null || data.ocrBatchSizeOverride != null || data.preset === "custom";
    note.textContent = custom
      ? `当前档位：${data.preset || "custom"}。此设备（${data.device}）默认批大小为图片 ${data.deviceDefaults.imageBatchSize}、OCR ${data.deviceDefaults.ocrBatchSize}，向量编码 ${data.embeddingCodec || "sq8-v1"}。`
      : `当前档位：${data.preset || "balanced"}（${data.device} 默认图片 ${data.deviceDefaults.imageBatchSize}、OCR ${data.deviceDefaults.ocrBatchSize}，向量 ${data.embeddingCodec || "sq8-v1"}）。`;
  }
  return data;
}

/* ---- USB ADB Reverse ---- */
async function refreshAdbStatus() {
  const errEl = el("adb-error");
  const msgEl = el("adb-message");
  const listEl = el("adb-device-list");
  const pill = el("usb-status-pill");
  const navPill = el("nav-badge-usb");
  showError(errEl, "");

  try {
    const data = await apiJson("/api/console/adb/status");
    if (data.phoneUrl) el("usb-phone-url").value = data.phoneUrl;
    const devices = data.devices || [];
    const activeCount = devices.filter((d) => d.reverseActive).length;

    if (!data.available) {
      pill.className = "pill pill-warn";
      pill.textContent = "未安装 adb";
      navPill.hidden = true;
    } else if (activeCount > 0) {
      pill.className = "pill pill-ok";
      pill.textContent = `已转发 ${activeCount} 台`;
      navPill.hidden = false;
      navPill.textContent = "USB";
      navPill.className = "nav-pill is-accent";
    } else if (devices.length > 0) {
      pill.className = "pill pill-accent";
      pill.textContent = `已连接 ${devices.length} 台`;
      navPill.hidden = false;
      navPill.textContent = "1";
      navPill.className = "nav-pill";
    } else {
      pill.className = "pill pill-muted";
      pill.textContent = "未连接手机";
      navPill.hidden = true;
    }

    if (data.message) {
      msgEl.hidden = false;
      msgEl.textContent = data.message;
    } else {
      msgEl.hidden = true;
    }

    listEl.innerHTML = "";
    for (const dev of devices) {
      const li = document.createElement("li");
      li.className = "device-row";

      const info = document.createElement("div");
      info.className = "lib-main";
      const tRow = document.createElement("div");
      tRow.className = "lib-title-row";
      const name = document.createElement("span");
      name.className = "lib-alias";
      name.textContent = dev.model || dev.serial;
      tRow.appendChild(name);

      const stPill = document.createElement("span");
      stPill.className = `pill ${dev.state === "device" ? (dev.reverseActive ? "pill-ok" : "pill-accent") : "pill-warn"}`;
      stPill.textContent =
        dev.state !== "device"
          ? dev.state === "unauthorized"
            ? "请在手机点允许授权"
            : dev.state
          : dev.reverseActive
          ? "USB 转发已开启"
          : "已连接 · 未转发";
      tRow.appendChild(stPill);

      const ser = document.createElement("span");
      ser.className = "lib-path";
      ser.textContent = `序列号：${dev.serial}`;
      info.appendChild(tRow);
      info.appendChild(ser);

      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = `btn btn-sm ${dev.reverseActive ? "btn-outline" : "btn-primary"}`;
      btn.textContent = dev.reverseActive ? "断开转发" : "一键开启 USB 转发";
      btn.disabled = dev.state !== "device";
      btn.addEventListener("click", async () => {
        showError(errEl, "");
        btn.disabled = true;
        try {
          const action = dev.reverseActive ? "disable" : "enable";
          const res = await apiJson("/api/console/adb/reverse", {
            method: "POST",
            body: JSON.stringify({ action, serial: dev.serial, port: data.port }),
          });
          showToast(
            action === "enable"
              ? `已为 ${dev.model} 开启 USB 转发，手机端填写 ${res.phoneUrl}`
              : `已断开 ${dev.model} 的 USB 转发`
          );
          await refreshAdbStatus();
        } catch (err) {
          btn.disabled = false;
          showError(errEl, err.message);
          showToast(err.message, true);
        }
      });

      li.appendChild(info);
      li.appendChild(btn);
      listEl.appendChild(li);
    }
  } catch (err) {
    showError(errEl, err.message);
  }
}

/* ---- Rich Detailed Progress Rendering ---- */
function renderEventList(ulEl, countEl, events) {
  const list = events || [];
  countEl.textContent = String(list.length);
  ulEl.innerHTML = "";
  if (list.length === 0) {
    const li = document.createElement("li");
    li.textContent = "暂无记录。";
    ulEl.appendChild(li);
    return;
  }
  for (const ev of [...list].reverse()) {
    const li = document.createElement("li");
    const t = document.createElement("span");
    t.className = "event-time mono-num";
    t.textContent = formatClock(ev.atMs);
    const body = document.createElement("span");
    body.textContent = ev.text || "";
    li.appendChild(t);
    li.appendChild(body);
    ulEl.appendChild(li);
  }
}

function renderStages(stages, emptyNote = "启动扫描后将按阶段实时点亮进度与耗时") {
  const grid = el("stage-grid");
  const rows = stages && stages.length > 0 ? stages : DEFAULT_STAGE_SKELETON;
  const doneCnt = rows.filter((r) => r.status === "done").length;
  const activeCnt = rows.filter((r) => r.status === "active").length;
  const enabledCnt = rows.filter((r) => r.status !== "skipped").length;

  el("stage-summary-note").textContent =
    stages && stages.length > 0
      ? `已完成 ${doneCnt}/${enabledCnt} 个阶段${activeCnt > 0 ? " · 推理推进中" : ""}`
      : emptyNote;

  grid.innerHTML = "";
  for (const st of rows) {
    const tile = document.createElement("div");
    tile.className = `stage-tile is-${st.status || "pending"}`;

    const top = document.createElement("div");
    top.className = "stage-tile-top";
    const name = document.createElement("span");
    name.className = "stage-name";
    name.textContent = st.label || labelForStage(st.id);
    const icon = document.createElement("span");
    icon.className = "stage-state-icon";
    icon.textContent =
      st.status === "done" ? "✓" : st.status === "active" ? "…" : st.status === "skipped" ? "–" : "·";
    top.appendChild(name);
    top.appendChild(icon);

    const meta = document.createElement("div");
    meta.className = "stage-meta mono-num";
    const progTxt = document.createElement("span");
    if (st.status === "skipped") {
      progTxt.textContent = "已跳过";
    } else if (st.total > 0) {
      progTxt.textContent = `${st.completed || 0} / ${st.total}`;
    } else {
      progTxt.textContent = st.status === "done" ? "完成" : st.status === "active" ? "进行中" : "待执行";
    }
    const durTxt = document.createElement("span");
    durTxt.textContent = st.durationMs > 0 ? formatDurationMs(st.durationMs) : "";
    meta.appendChild(progTxt);
    meta.appendChild(durTxt);

    tile.appendChild(top);
    tile.appendChild(meta);
    if (st.modelName) {
      const mEl = document.createElement("div");
      mEl.className = "stage-model";
      mEl.textContent = st.modelName;
      mEl.title = st.modelName;
      tile.appendChild(mEl);
    }
    grid.appendChild(tile);
  }
}

function renderLanActivity(lan) {
  const pill = el("lan-live-pill");
  const tmpBadge = el("lan-tmp-badge");
  const barsEl = el("lan-stage-bars");
  if (!lan) {
    pill.className = "pill pill-muted";
    pill.textContent = "未挂载";
    return;
  }
  const active = Boolean(lan.active);
  const doneTotal = (lan.imagesCompleted || 0) + (lan.videosCompleted || 0);
  const failTotal = (lan.imagesFailed || 0) + (lan.videosFailed || 0);

  if (active) {
    pill.className = "pill pill-live";
    const kind = lan.currentTaskType === "video" ? "视频" : "图片";
    pill.textContent = `识别中 · ${kind} (${labelForStage(lan.currentStage)})`;
  } else if (doneTotal > 0) {
    pill.className = "pill pill-ok";
    pill.textContent = `已处理 ${doneTotal} 项 · 待机`;
  } else {
    pill.className = "pill pill-muted";
    pill.textContent = "等待手机连接";
  }

  const tmpCnt = Number(lan.activeUploadSessions || 0);
  tmpBadge.textContent = `临时会话 ${tmpCnt}`;
  tmpBadge.className = `pill mono-num ${tmpCnt === 0 ? "pill-ok" : "pill-accent"}`;

  el("lan-img-done").textContent = String(lan.imagesCompleted || 0);
  el("lan-vid-done").textContent = String(lan.videosCompleted || 0);
  el("lan-faces").textContent = String(lan.facesDetected || 0);
  el("lan-ocr").textContent = String(lan.ocrExtracted || 0);
  el("lan-avg-ms").textContent =
    lan.avgItemMs > 0
      ? `${formatDurationMs(lan.avgItemMs)} · ${formatRate(lan.itemsPerSecond)}/s`
      : "-";
  el("lan-fail-pkg").textContent = `${failTotal} / ${lan.textCompanionDownloads || 0}`;

  el("kpi-lan-val").textContent = String(doneTotal);
  el("kpi-lan-tag").textContent = active ? "实时识别中" : doneTotal > 0 ? "已就绪" : "待机";
  el("kpi-lan-tag").className = `kpi-tag ${active ? "is-warn" : doneTotal > 0 ? "is-ok" : ""}`;
  el("kpi-lan-sub").textContent =
    doneTotal > 0
      ? `图 ${lan.imagesCompleted || 0} · 视 ${lan.videosCompleted || 0} · 均耗 ${formatDurationMs(lan.avgItemMs)}`
      : `临时上传会话 ${tmpCnt} · 阅后即焚`;

  const timings = lan.stageTimings || {};
  const entries = Object.entries(timings);
  barsEl.innerHTML = "";
  if (entries.length > 0) {
    const maxAvg = Math.max(...entries.map(([, v]) => Number(v.avgMs || 0)), 1);
    for (const [sid, info] of entries) {
      const box = document.createElement("div");
      box.className = "lat-item";
      const top = document.createElement("div");
      top.className = "lat-top";
      const n = document.createElement("span");
      n.textContent = `${labelForStage(sid)} (${info.count})`;
      const v = document.createElement("span");
      v.className = "mono-num";
      v.textContent = `均 ${formatDurationMs(info.avgMs)}`;
      top.appendChild(n);
      top.appendChild(v);
      const track = document.createElement("div");
      track.className = "lat-track";
      const fill = document.createElement("div");
      fill.className = "lat-fill";
      fill.style.width = `${Math.max(8, Math.round((Number(info.avgMs || 0) / maxAvg) * 100))}%`;
      track.appendChild(fill);
      box.appendChild(top);
      box.appendChild(track);
      barsEl.appendChild(box);
    }
  }

  renderEventList(el("lan-log-list"), el("lan-log-count"), lan.recentEvents || []);

  // Phone connected & synced rules — gently refresh ignore-rule badge when activity changes
  if (active && !state.lastLanActive) {
    refreshIgnoreRules().catch(() => {});
  }
  state.lastLanActive = active;
}

function formatMegabytes(bytes) {
  const n = Math.max(0, Number(bytes || 0));
  if (n >= 1024 * 1024 * 1024) return `${(n / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  return `${Math.round(n / (1024 * 1024))} MB`;
}

function resolveProgressSource(data) {
  const lan = data?.lanActivity || null;
  if (state.progressSource === "scan" || state.progressSource === "lan") {
    return state.progressSource;
  }
  if (data?.running) return "scan";
  if (lan && (lan.active || lan.status === "running")) return "lan";
  const lanCount =
    Number(lan?.imagesCompleted || 0) +
    Number(lan?.videosCompleted || 0) +
    Number(lan?.clientTotal || 0);
  if (lan && (lanCount > 0 || lan.status === "completed" || lan.status === "failed") && (data?.status || "idle") === "idle") {
    return "lan";
  }
  return "scan";
}

function syncProgressUi(data) {
  const scanStatus = data.status || "idle";
  const scanRunning = Boolean(data.running);
  const scanPct = Math.round(Math.max(0, Math.min(1, Number(data.progress || 0))) * 100);
  const lan = data.lanActivity || null;
  const lanActive = Boolean(lan && lan.active);
  const lanStatus = (lan && lan.status) || (lanActive ? "running" : "idle");
  const lanPct = Math.round(Math.max(0, Math.min(1, Number((lan && lan.progress) || 0))) * 100);
  const source = resolveProgressSource(data);

  document.querySelectorAll("[data-progress-source]").forEach((btn) => {
    btn.classList.toggle("is-active", btn.dataset.progressSource === state.progressSource);
  });

  const badge = el("status-badge");
  const scanPill = el("scan-state-pill");
  const fill = el("progress-bar-fill");
  const navProg = el("nav-badge-progress");
  const miniPill = el("mini-progress-pill");
  const miniFill = el("mini-progress-fill");
  const titleEl = el("hero-progress-title");
  const hintEl = el("scan-lib-hint");
  const extra1Label = el("m-extra1-label");
  const extra2Label = el("m-extra2-label");

  const activePct = source === "lan" ? lanPct : scanPct;
  const activeStatus = source === "lan" ? lanStatus : scanStatus;
  const activeRunning = source === "lan" ? lanActive : scanRunning;
  const activeMiniTitle =
    source === "lan"
      ? (lan && lan.phaseLabel) || `手机 AI：${labelForStage(lan && lan.currentStage)}`
      : data.phaseLabel || `${labelForMode(data.mode)}中…`;

  badge.className = "badge";
  fill.className = "progress-fill";
  if (miniFill) miniFill.className = "progress-fill";

  if (data.shuttingDown || state.serviceShuttingDown) {
    badge.classList.add("badge-idle");
    badge.textContent = "正在关闭…";
    navProg.hidden = true;
  } else if (activeRunning) {
    badge.classList.add("badge-running");
    badge.textContent = source === "lan" ? `手机升级 ${activePct}%` : `扫描中 ${activePct}%`;
    navProg.hidden = false;
    navProg.className = "nav-pill is-live";
    navProg.textContent = `${activePct}%`;
  } else if (scanRunning) {
    badge.classList.add("badge-running");
    badge.textContent = `扫描中 ${scanPct}%`;
    navProg.hidden = false;
    navProg.className = "nav-pill is-live";
    navProg.textContent = `${scanPct}%`;
  } else if (lanActive) {
    badge.classList.add("badge-running");
    badge.textContent = `手机升级 ${lanPct}%`;
    navProg.hidden = false;
    navProg.className = "nav-pill is-live";
    navProg.textContent = `${lanPct}%`;
  } else if (activeStatus === "failed") {
    badge.classList.add("badge-error");
    badge.textContent = "任务失败";
    navProg.hidden = true;
  } else if (activeStatus === "paused") {
    badge.classList.add("badge-idle");
    badge.textContent = `已暂停 ${activePct}%`;
    navProg.hidden = true;
  } else if (activeStatus === "completed") {
    badge.classList.add("badge-idle");
    badge.textContent = "已完成";
    navProg.hidden = true;
  } else {
    badge.classList.add("badge-idle");
    badge.textContent = "空闲";
    navProg.hidden = true;
  }

  const phaseEl = el("progress-phase");
  const timingEl = el("progress-timing");

  if (source === "lan") {
    const l = lan || {};
    const devSuffix = l.deviceName ? ` · ${l.deviceName}` : "";
    if (titleEl) titleEl.textContent = `手机实时 AI 升级进度${devSuffix}`;
    if (hintEl) {
      hintEl.textContent = "手机通过 Wi-Fi / USB / 私网直连本机 ONNX，实时同步下发词表包、各推理阶段完成度与耗时（零原图留存）。";
    }
    if (extra1Label) extra1Label.textContent = "人脸 / OCR";
    if (extra2Label) extra2Label.textContent = l.jobPhase === "sync_companion" ? "词表下载" : "伴侣包 / 均耗";

    if (lanActive || lanStatus === "running") {
      scanPill.className = "pill pill-live";
      scanPill.textContent = l.jobPhase === "sync_companion" ? "下发词表中" : "手机识别中";
      fill.classList.add("is-running");
    } else if (lanStatus === "failed") {
      scanPill.className = "pill pill-danger";
      scanPill.textContent = "升级失败";
      fill.classList.add("is-error");
    } else if (lanStatus === "completed") {
      scanPill.className = "pill pill-ok";
      scanPill.textContent = "手机升级完成";
      fill.classList.add("is-done");
    } else {
      scanPill.className = "pill pill-muted";
      scanPill.textContent = "待机";
    }

    fill.style.width = `${lanPct}%`;
    el("progress-pct").textContent = `${lanPct}%`;

    const doneCount = Number(l.processedCount || 0);
    const totalCount = Number(l.totalCount || 0);
    if (lanStatus === "idle" && doneCount === 0 && Number(l.companionBytesTotal || 0) === 0) {
      phaseEl.textContent = "等待手机发起局域网 / USB / 私网 AI 升级";
      timingEl.textContent = "手机连接后自动展示进度";
    } else {
      phaseEl.textContent = l.phaseLabel || `正在识别手机媒体 · ${labelForStage(l.currentStage)}`;
      const parts = [];
      if (l.elapsedMs > 0) parts.push(`已耗时 ${formatDurationMs(l.elapsedMs)}`);
      if (l.itemsPerSecond > 0) parts.push(`${formatRate(l.itemsPerSecond)} ${rateUnitLabel(l.rateUnit)}`);
      if (lanActive && l.etaSeconds != null) {
        const etaPrefix = l.etaScope === "stage" ? "本阶段剩余约" : "剩余约";
        parts.push(`${etaPrefix} ${formatDurationMs(l.etaSeconds * 1000)}`);
      }
      timingEl.textContent = parts.join(" · ") || STATUS_LABELS[lanStatus] || "";
    }

    el("m-total").textContent = totalCount > 0 ? `${doneCount} / ${totalCount}` : `${doneCount} 项`;
    const imgFail = l.imagesFailed > 0 ? ` (败${l.imagesFailed})` : "";
    el("m-images").textContent =
      Number(l.imageTotal || 0) > 0
        ? `${l.imageProcessed || 0} / ${l.imageTotal}${imgFail}`
        : `${l.imageProcessed || 0} 项${imgFail}`;
    const vidFail = l.videosFailed > 0 ? ` (败${l.videosFailed})` : "";
    el("m-videos").textContent =
      Number(l.videoTotal || 0) > 0
        ? `${l.videoProcessed || 0} / ${l.videoTotal}${vidFail}`
        : `${l.videoProcessed || 0} 项${vidFail}`;
    el("m-ignored").textContent = `${l.facesDetected || 0} / ${l.ocrExtracted || 0}`;
    if (l.jobPhase === "sync_companion" && Number(l.companionBytesTotal || 0) > 0) {
      el("m-batch").textContent = `${formatMegabytes(l.companionBytesRead)} / ${formatMegabytes(l.companionBytesTotal)}`;
    } else {
      el("m-batch").textContent =
        l.avgItemMs > 0
          ? `${l.textCompanionDownloads || 0}次 · 均${formatDurationMs(l.avgItemMs)}`
          : `${l.textCompanionDownloads || 0} 次下发`;
    }
    el("m-speed").textContent =
      l.itemsPerSecond > 0
        ? `${formatRate(l.itemsPerSecond)}/s${lanActive && l.etaSeconds != null ? ` · ${formatDurationMs(l.etaSeconds * 1000)}` : ""}`
        : "-";

    showError(el("scan-error"), "");
    renderStages(l.stages || [], "手机端发起 AI 升级后将实时点亮各 ONNX 阶段进度与耗时");
    renderEventList(el("scan-log-list"), el("scan-log-count"), l.recentEvents || []);
  } else {
    if (titleEl) titleEl.textContent = "便携库扫描与快照进度";
    if (hintEl) hintEl.textContent = "选择目标库并启动扫描，实时展示每个 AI 阶段完成度、速率、ETA 与忽略统计。";
    if (extra1Label) extra1Label.textContent = "按规则忽略";
    if (extra2Label) extra2Label.textContent = "批次 / 缩略图";

    if (scanRunning) {
      scanPill.className = "pill pill-live";
      scanPill.textContent = data.pauseRequested ? "正在暂停保存…" : `${labelForMode(data.mode)}中`;
      fill.classList.add("is-running");
    } else if (scanStatus === "failed") {
      scanPill.className = "pill pill-danger";
      scanPill.textContent = "失败";
      fill.classList.add("is-error");
    } else if (scanStatus === "paused") {
      scanPill.className = "pill pill-warn";
      scanPill.textContent = "已暂停（可增量续扫）";
    } else if (scanStatus === "completed") {
      scanPill.className = "pill pill-ok";
      scanPill.textContent = `${labelForMode(data.mode)}完成`;
      fill.classList.add("is-done");
    } else {
      scanPill.className = "pill pill-muted";
      scanPill.textContent = "空闲";
    }

    fill.style.width = `${scanPct}%`;
    el("progress-pct").textContent = `${scanPct}%`;

    if (scanStatus === "idle") {
      phaseEl.textContent = "当前无运行中的便携库扫描任务";
      timingEl.textContent = "等待开始";
    } else {
      const libPrefix = data.currentLibraryAlias
        ? `[${data.currentLibraryAlias}${data.totalLibraries > 1 ? ` ${data.currentLibraryIndex}/${data.totalLibraries}` : ""}] `
        : "";
      phaseEl.textContent = `${libPrefix}${data.phaseLabel || labelForStage(data.currentStage)}`;
      const parts = [];
      if (data.elapsedMs > 0) parts.push(`已耗时 ${formatDurationMs(data.elapsedMs)}`);
      if (data.itemsPerSecond > 0) parts.push(`${formatRate(data.itemsPerSecond)} ${rateUnitLabel(data.rateUnit)}`);
      if (scanRunning && data.etaSeconds != null) {
        const etaPrefix = data.etaScope === "stage" ? "本阶段剩余约" : "剩余约";
        parts.push(`${etaPrefix} ${formatDurationMs(data.etaSeconds * 1000)}`);
      }
      timingEl.textContent = parts.join(" · ") || STATUS_LABELS[scanStatus] || "";
    }

    el("m-total").textContent = `${data.processedCount || 0} / ${data.totalCount || 0}`;
    const imgNotes = [];
    if (data.imageSkipped > 0) imgNotes.push(`略${data.imageSkipped}`);
    if (data.imageFailed > 0) imgNotes.push(`败${data.imageFailed}`);
    const imgNoteStr = imgNotes.length > 0 ? ` (${imgNotes.join(" · ")})` : "";
    el("m-images").textContent = `${data.imageProcessed || 0} / ${data.imageTotal || 0}${imgNoteStr}`;
    const vidNotes = [];
    if (data.videoSkipped > 0) vidNotes.push(`略${data.videoSkipped}`);
    if (data.videoFailed > 0) vidNotes.push(`败${data.videoFailed}`);
    const vidNoteStr = vidNotes.length > 0 ? ` (${vidNotes.join(" · ")})` : "";
    const vidDenom =
      data.videoSkipped > 0 && data.videoTargetTotal != null ? data.videoTargetTotal : (data.videoTotal || 0);
    el("m-videos").textContent = `${data.videoProcessed || 0} / ${vidDenom}${vidNoteStr}`;
    const ign = Number(data.ignoredCount || 0);
    el("m-ignored").textContent =
      ign > 0 ? `${ign} (.nm ${data.ignoredByNomedia || 0})` : "0";
    el("m-batch").textContent =
      data.totalBatches > 0
        ? `${data.batchIndex || 0}/${data.totalBatches} · 缩${data.thumbnailsGenerated || 0}`
        : data.thumbnailsGenerated > 0
        ? `缩略图 ${data.thumbnailsGenerated}`
        : "-";
    el("m-speed").textContent =
      data.itemsPerSecond > 0
        ? `${formatRate(data.itemsPerSecond)}/s${scanRunning && data.etaSeconds != null ? ` · ${formatDurationMs(data.etaSeconds * 1000)}` : ""}`
        : "-";

    showError(el("scan-error"), scanStatus === "failed" ? data.lastError || "扫描失败" : "");
    renderStages(data.stages);
    renderEventList(el("scan-log-list"), el("scan-log-count"), data.recentEvents || []);
    const failDetails = el("scan-failures-details");
    const failCount = el("scan-failure-count");
    const failList = el("scan-failures-list");
    const failures = Array.isArray(data.recentFailures) ? data.recentFailures : [];
    if (failDetails && failCount && failList) {
      failDetails.hidden = failures.length === 0;
      failCount.textContent = String(failures.length);
      failList.innerHTML = "";
      for (const f of failures) {
        const li = document.createElement("li");
        const mk = f.mediaKey || "-";
        const st = f.stage || "scan";
        const err = f.error || "";
        li.textContent = `[${st}] #${mk} · ${err}`;
        failList.appendChild(li);
      }
    }
  }

  document.querySelectorAll(".scan-btn").forEach((btn) => {
    btn.disabled = scanRunning;
  });
  const stopBtn = el("scan-stop-btn");
  if (stopBtn) {
    stopBtn.hidden = !scanRunning;
    stopBtn.disabled = !scanRunning || Boolean(data.pauseRequested);
    stopBtn.textContent = data.pauseRequested ? "正在保存已扫进度…" : "暂停并保存进度";
  }

  renderLanActivity(lan);

  // Sidebar floating mini progress pill mirrors the selected/active Hero progress state 1:1
  const miniRunning = activeRunning || scanRunning || lanActive;
  if (miniRunning && state.activeView !== "dashboard") {
    const miniPct = activeRunning ? activePct : scanRunning ? scanPct : lanPct;
    const miniTitle = activeRunning
      ? activeMiniTitle
      : scanRunning
      ? data.phaseLabel || `${labelForMode(data.mode)}中…`
      : (lan && lan.phaseLabel) || `手机 AI：${labelForStage(lan && lan.currentStage)}`;
    miniPill.hidden = false;
    el("mini-progress-title").textContent = miniTitle;
    el("mini-progress-pct").textContent = `${miniPct}%`;
    if (miniFill) {
      miniFill.classList.add("is-running");
      miniFill.style.width = `${miniPct}%`;
    }
  } else {
    miniPill.hidden = true;
  }
}

function renderProgress(data) {
  state.lastProgressSnap = data;
  syncProgressUi(data);

  const scanStatus = data.status || "idle";
  const scanRunning = Boolean(data.running);
  const lan = data.lanActivity || null;
  const lanActive = Boolean(lan && lan.active);
  const lanStatus = (lan && lan.status) || (lanActive ? "running" : "idle");

  if (state.lastProgressRunning && !scanRunning) {
    if (scanStatus === "completed") showToast(`${labelForMode(data.mode)}已完成`);
    else if (scanStatus === "failed") showToast("扫描任务失败，请查看详情", true);
    refreshLibraries().catch(() => {});
  }
  state.lastProgressRunning = scanRunning;

  if (state.lastLanStatus === "running" && lanStatus === "completed") {
    showToast("手机实时 AI 升级已完成");
  }
  state.lastLanStatus = lanStatus;

  scheduleNextPoll(scanRunning || lanActive);
}

function scheduleNextPoll(fast) {
  if (state.pollTimer) clearTimeout(state.pollTimer);
  const delay = state.serviceShuttingDown ? 400 : fast ? 700 : 2400;
  state.pollTimer = setTimeout(pollProgress, delay);
}

async function pollProgress() {
  if (state.serviceStopped) return;
  const dot = el("sse-indicator");
  let controller = null;
  let timeoutId = null;
  try {
    const fetchOpts = {};
    if (state.serviceShuttingDown && typeof AbortController === "function") {
      controller = new AbortController();
      fetchOpts.signal = controller.signal;
      timeoutId = setTimeout(() => controller.abort(), 2500);
    }
    const data = await apiJson("/api/console/progress", fetchOpts);
    if (timeoutId) clearTimeout(timeoutId);
    if (state.serviceStopped) return;
    if (dot) {
      dot.textContent = data.shuttingDown ? "正在关闭…" : "服务在线";
      dot.className = data.shuttingDown ? "status-dot is-offline" : "status-dot is-online";
    }
    if (data.shuttingDown && !state.serviceShuttingDown) {
      state.serviceShuttingDown = true;
      const btn = el("shutdown-service-btn");
      const lbl = el("shutdown-btn-label");
      if (btn) btn.disabled = true;
      if (lbl) lbl.textContent = "正在关闭…";
    }
    renderProgress(data);
  } catch (_) {
    if (timeoutId) clearTimeout(timeoutId);
    if (state.serviceShuttingDown) {
      markServiceStopped();
      return;
    }
    if (dot) {
      dot.textContent = "重连中…";
      dot.className = "status-dot is-offline";
    }
    scheduleNextPoll(false);
  }
}

function openShutdownModal() {
  const modal = el("shutdown-modal");
  const titleEl = el("shutdown-modal-title");
  const subEl = el("shutdown-modal-sub");
  const msgEl = el("shutdown-modal-msg");
  const warnEl = el("shutdown-modal-warn");
  const closeBtn = el("shutdown-close-btn");
  const confirmFoot = el("shutdown-foot-confirm");
  const doneFoot = el("shutdown-foot-done");
  const confirmBtn = el("shutdown-confirm-btn");
  if (!modal) return;

  if (state.serviceStopped) {
    markServiceStopped();
    return;
  }

  const snap = state.lastProgressSnap || {};
  const scanRunning = Boolean(snap.running);
  const lanActive = Boolean(snap.lanActivity && snap.lanActivity.active);

  if (titleEl) titleEl.textContent = "确认关闭电脑伴侣服务";
  if (subEl) subEl.textContent = "将安全停止本机控制台与局域网升级服务";
  if (msgEl) {
    msgEl.textContent = scanRunning
      ? "当前有扫描任务正在运行：确认后将先安全暂停扫描并保存已完成部分的快照，再退出电脑伴侣。"
      : "关闭后将停止本机 Web 控制台与手机 Wi-Fi / USB 升级服务，并释放显存与端口。";
  }
  if (warnEl) {
    const warnings = [];
    if (scanRunning) warnings.push("有便携库扫描正在进行，将自动保存检查点快照后再退出（下次增量扫描可续扫）。");
    if (lanActive) warnings.push("有手机正在进行局域网 / USB 识别，关闭会中断当前手机升级请求。");
    if (warnings.length > 0) {
      warnEl.textContent = warnings.join(" ");
      warnEl.hidden = false;
    } else {
      warnEl.textContent = "";
      warnEl.hidden = true;
    }
  }
  if (closeBtn) closeBtn.hidden = false;
  if (confirmFoot) confirmFoot.hidden = false;
  if (doneFoot) doneFoot.hidden = true;
  if (confirmBtn) {
    if (state.serviceShuttingDown && state.shutdownCanForce) {
      confirmBtn.disabled = false;
      confirmBtn.textContent = "强制立即关闭";
    } else {
      confirmBtn.disabled = Boolean(state.serviceShuttingDown);
      confirmBtn.textContent = state.serviceShuttingDown ? "正在关闭…" : "确认关闭服务";
    }
  }
  modal.hidden = false;
}

function closeShutdownModal() {
  if (state.serviceStopped) return;
  const modal = el("shutdown-modal");
  if (modal) modal.hidden = true;
}

function markServiceStopped() {
  state.serviceStopped = true;
  state.serviceShuttingDown = false;
  state.shutdownCanForce = false;
  if (state.pollTimer) {
    clearTimeout(state.pollTimer);
    state.pollTimer = null;
  }
  if (state.shutdownForceTimer) {
    clearTimeout(state.shutdownForceTimer);
    state.shutdownForceTimer = null;
  }

  const dot = el("sse-indicator");
  if (dot) {
    dot.textContent = "服务已关闭";
    dot.className = "status-dot is-offline";
  }
  const badge = el("status-badge");
  if (badge) {
    badge.className = "badge badge-idle";
    badge.textContent = "已关闭";
  }
  const navProg = el("nav-badge-progress");
  if (navProg) navProg.hidden = true;
  const btn = el("shutdown-service-btn");
  const lbl = el("shutdown-btn-label");
  if (btn) btn.disabled = true;
  if (lbl) lbl.textContent = "已关闭";

  const modal = el("shutdown-modal");
  const titleEl = el("shutdown-modal-title");
  const subEl = el("shutdown-modal-sub");
  const msgEl = el("shutdown-modal-msg");
  const warnEl = el("shutdown-modal-warn");
  const closeBtn = el("shutdown-close-btn");
  const confirmFoot = el("shutdown-foot-confirm");
  const doneFoot = el("shutdown-foot-done");
  if (titleEl) titleEl.textContent = "服务已安全关闭";
  if (subEl) subEl.textContent = "端口与推理资源已释放";
  if (msgEl) {
    msgEl.textContent =
      "电脑伴侣已停止并释放端口与显存。后续如需继续使用，请重新运行 LocalAlbum.py 后点击下方按钮或刷新页面。";
  }
  if (warnEl) {
    warnEl.textContent = "";
    warnEl.hidden = true;
  }
  if (closeBtn) closeBtn.hidden = true;
  if (confirmFoot) confirmFoot.hidden = true;
  if (doneFoot) doneFoot.hidden = false;
  if (modal) modal.hidden = false;
}

async function confirmShutdownService() {
  const confirmBtn = el("shutdown-confirm-btn");
  const cancelBtn = el("shutdown-cancel-btn");
  const shutBtn = el("shutdown-service-btn");
  const shutLbl = el("shutdown-btn-label");
  const msgEl = el("shutdown-modal-msg");
  const force = Boolean(state.serviceShuttingDown && state.shutdownCanForce);
  if (confirmBtn) {
    confirmBtn.disabled = true;
    confirmBtn.textContent = force ? "正在强制关闭…" : "正在关闭…";
  }
  if (cancelBtn) cancelBtn.disabled = true;

  try {
    const res = await apiJson("/api/console/shutdown", {
      method: "POST",
      body: JSON.stringify(force ? { force: true, delaySeconds: 0.05 } : {}),
    });
    if (res && res.handlerConfigured === false) {
      if (confirmBtn) {
        confirmBtn.disabled = false;
        confirmBtn.textContent = "确认关闭服务";
      }
      if (cancelBtn) cancelBtn.disabled = false;
      const warnMsg = "当前运行模式未挂载关闭回调，请在启动终端按 Ctrl+C 停止服务。";
      if (msgEl) msgEl.textContent = warnMsg;
      showToast(warnMsg, true);
      return;
    }
    state.serviceShuttingDown = true;
    if (cancelBtn) cancelBtn.disabled = false;
    if (shutBtn) shutBtn.disabled = true;
    if (shutLbl) shutLbl.textContent = "正在关闭…";
    const badge = el("status-badge");
    if (badge) {
      badge.className = "badge badge-idle";
      badge.textContent = "正在关闭…";
    }
    if (force) {
      if (msgEl) msgEl.textContent = "已发送强制关闭指令，正在立即退出进程…";
      showToast("正在强制关闭电脑伴侣服务…");
    } else if (res.waitingForScanSave) {
      if (msgEl) msgEl.textContent = "已请求关闭，正在等待当前扫描保存快照并安全退出，请稍候…";
      showToast("已请求关闭，正在暂停扫描并保存快照…");
    } else {
      if (msgEl) msgEl.textContent = "正在安全退出服务并释放端口…";
      showToast("正在安全关闭电脑伴侣服务…");
    }
    if (state.shutdownForceTimer) {
      clearTimeout(state.shutdownForceTimer);
      state.shutdownForceTimer = null;
    }
    if (!force) {
      state.shutdownCanForce = false;
      state.shutdownForceTimer = setTimeout(() => {
        if (state.serviceStopped || !state.serviceShuttingDown) return;
        state.shutdownCanForce = true;
        if (confirmBtn) {
          confirmBtn.disabled = false;
          confirmBtn.textContent = "强制立即关闭";
        }
        if (msgEl) {
          msgEl.textContent = "关闭耗时较长（可能仍在等待任务保存或释放资源），可继续等待或点击「强制立即关闭」。";
        }
      }, 4000);
    }
    if (state.pollTimer) {
      clearTimeout(state.pollTimer);
      state.pollTimer = null;
    }
    state.pollTimer = setTimeout(pollProgress, 350);
  } catch (err) {
    if (confirmBtn) {
      confirmBtn.disabled = false;
      confirmBtn.textContent = force ? "强制立即关闭" : "确认关闭服务";
    }
    if (cancelBtn) cancelBtn.disabled = false;
    showToast(err.message, true);
  }
}

async function retryReconnectAfterShutdown() {
  const btn = el("shutdown-reconnect-btn");
  if (btn) {
    btn.disabled = true;
    btn.textContent = "检测中…";
  }
  try {
    const data = await apiJson("/api/console/progress");
    state.serviceStopped = false;
    state.serviceShuttingDown = Boolean(data.shuttingDown);
    const shutBtn = el("shutdown-service-btn");
    const shutLbl = el("shutdown-btn-label");
    if (shutBtn) shutBtn.disabled = Boolean(data.shuttingDown);
    if (shutLbl) shutLbl.textContent = data.shuttingDown ? "正在关闭…" : "关闭服务";
    const cancelBtn = el("shutdown-cancel-btn");
    if (cancelBtn) cancelBtn.disabled = false;
    const modal = el("shutdown-modal");
    if (modal) modal.hidden = true;
    renderProgress(data);
    await Promise.allSettled([refreshNetworkAndCapabilities(), refreshLibraries(), refreshModels()]);
    showToast("已重新连接到电脑伴侣服务");
  } catch (_) {
    showToast("尚未检测到服务运行，请先重新启动 LocalAlbum.py", true);
  } finally {
    if (btn) {
      btn.disabled = false;
      btn.textContent = "重新检测连接";
    }
  }
}

async function triggerScan(mode, libraryIdOverride = null) {
  const errEl = el("scan-error");
  showError(errEl, "");
  const libId = libraryIdOverride !== null ? libraryIdOverride : el("scan-target-library").value || "";
  if (state.libraries.length === 0) {
    const msg = "请先在「便携库目录」添加至少一个外置硬盘或 SMB 目录。";
    showError(errEl, msg);
    showToast(msg, true);
    return;
  }
  try {
    const payload = libId ? { mode, libraryId: libId } : { mode };
    const snap = await apiJson("/api/console/scans", {
      method: "POST",
      body: JSON.stringify(payload),
    });
    renderProgress(snap);
    showToast(`已启动${labelForMode(mode)}`);
  } catch (err) {
    showError(errEl, err.message);
    showToast(err.message, true);
  }
}

/* ---- Built-in Visual Folder / CSV Picker Modal ---- */
async function loadFsRoots() {
  const wrap = el("fs-roots");
  const data = await apiJson("/api/console/fs/roots");
  wrap.innerHTML = "";
  for (const r of data.roots || []) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "fs-root-btn";
    btn.textContent = r.label;
    btn.title = r.path;
    btn.addEventListener("click", () => loadFsDir(r.path));
    wrap.appendChild(btn);
  }
  return data.home || "";
}

async function loadFsDir(path) {
  const errEl = el("fs-error");
  const listEl = el("fs-entries");
  showError(errEl, "");
  const includeCsv = state.fsModal.mode === "csv" ? "1" : "0";
  const showHidden = el("fs-show-hidden").checked ? "1" : "0";
  try {
    const qs = new URLSearchParams({ path: path || "", includeCsv, showHidden });
    const data = await apiJson(`/api/console/fs/dirs?${qs.toString()}`);
    state.fsModal.currentPath = data.currentPath;
    state.fsModal.parentPath = data.parentPath;
    state.fsModal.selectedFile = "";
    el("fs-path-input").value = data.currentPath;
    el("fs-up-btn").disabled = !data.parentPath;
    el("fs-selected-preview").textContent = data.currentPath;
    el("fs-confirm-btn").textContent =
      state.fsModal.mode === "csv" ? "请先点选 .csv 文件" : "选择当前目录";
    el("fs-confirm-btn").disabled = state.fsModal.mode === "csv";

    listEl.innerHTML = "";
    const entries = data.entries || [];
    if (entries.length === 0) {
      const li = document.createElement("li");
      li.className = "chip-empty";
      li.style.padding = "14px";
      li.textContent =
        state.fsModal.mode === "csv"
          ? "此目录下无子文件夹或 .csv 文件。"
          : "此目录下无子文件夹（可直接点击右下角「选择当前目录」）。";
      listEl.appendChild(li);
      return;
    }

    for (const item of entries) {
      const li = document.createElement("li");
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "fs-entry-btn";

      const icon = document.createElement("span");
      icon.setAttribute("aria-hidden", "true");
      icon.innerHTML = item.isDir
        ? '<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z"/></svg>'
        : '<svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/></svg>';
      const name = document.createElement("span");
      name.className = "fs-entry-name";
      name.textContent = item.name;
      btn.appendChild(icon);
      btn.appendChild(name);

      if (item.hasLocalAlbum) {
        const tag = document.createElement("span");
        tag.className = "pill pill-ok";
        tag.textContent = "便携库";
        btn.appendChild(tag);
      } else if (item.hasModelManifest) {
        const tag = document.createElement("span");
        tag.className = "pill pill-accent";
        tag.textContent = "模型包";
        btn.appendChild(tag);
      }

      if (item.isDir) {
        btn.addEventListener("click", () => loadFsDir(item.path));
      } else {
        btn.addEventListener("click", () => {
          listEl.querySelectorAll(".fs-entry-btn").forEach((b) => b.classList.remove("is-selected"));
          btn.classList.add("is-selected");
          state.fsModal.selectedFile = item.path;
          el("fs-selected-preview").textContent = item.path;
          el("fs-confirm-btn").textContent = "选择此 CSV 文件";
          el("fs-confirm-btn").disabled = false;
        });
      }
      li.appendChild(btn);
      listEl.appendChild(li);
    }
  } catch (err) {
    showError(errEl, err.message);
  }
}

async function openFsModal(targetId, mode = "dir", initialOverride = "") {
  state.fsModal.targetId = targetId;
  state.fsModal.mode = mode;
  el("fs-modal-title").textContent = mode === "csv" ? "选择本地标签中英对照 CSV" : "选择本地或 SMB 共享目录";
  el("fs-modal").hidden = false;
  const home = await loadFsRoots().catch(() => "");
  const initialVal = (initialOverride || el(targetId)?.value || "").trim();
  try {
    await loadFsDir(initialVal || home);
  } catch (_) {
    if (initialVal && initialVal.toLowerCase().startsWith("smb://")) {
      showError(el("fs-error"), `无法打开 ${initialVal}，请检查 IP / 共享名 / 账号密码。`);
      return;
    }
    await loadFsDir(home);
  }
}

function buildSmbUriFromPanel() {
  const host = (el("smb-host")?.value || "").trim();
  const share = (el("smb-share")?.value || "").trim().replace(/^[/\\]+|[/\\]+$/g, "");
  if (!host || !share) {
    throw new Error("请填写 SMB 服务器 IP（例如 192.168.8.1）和共享名（例如 Renyxin7）。");
  }
  const port = Number(el("smb-port")?.value || 445);
  const user = (el("smb-user")?.value || "").trim();
  const pass = el("smb-pass")?.value || "";
  const subdirRaw = (el("smb-subdir")?.value || "").trim().replace(/\\/g, "/").replace(/^\/+|\/+$/g, "");

  let auth = "";
  if (user) {
    auth = pass ? `${encodeURIComponent(user)}:${encodeURIComponent(pass)}@` : `${encodeURIComponent(user)}@`;
  }
  const hostPort = port && port !== 445 ? `${host}:${port}` : host;
  const encShare = encodeURIComponent(share);
  const encSub = subdirRaw
    ? subdirRaw.split("/").filter(Boolean).map((s) => encodeURIComponent(s)).join("/")
    : "";
  return encSub ? `smb://${auth}${hostPort}/${encShare}/${encSub}` : `smb://${auth}${hostPort}/${encShare}`;
}

function closeFsModal() {
  el("fs-modal").hidden = true;
}

function initFsModal() {
  document.querySelectorAll(".browse-trigger").forEach((btn) => {
    btn.addEventListener("click", () => {
      openFsModal(btn.dataset.browseTarget, btn.dataset.browseMode || "dir");
    });
  });
  el("fs-close-btn")?.addEventListener("click", closeFsModal);
  el("fs-cancel-btn")?.addEventListener("click", closeFsModal);
  el("fs-modal")?.addEventListener("click", (e) => {
    if (e.target === el("fs-modal")) closeFsModal();
  });
  el("fs-up-btn")?.addEventListener("click", () => {
    if (state.fsModal.parentPath) loadFsDir(state.fsModal.parentPath);
  });
  el("fs-go-btn")?.addEventListener("click", () => loadFsDir(el("fs-path-input").value.trim()));
  el("fs-path-input")?.addEventListener("keydown", (e) => {
    if (e.key === "Enter") {
      e.preventDefault();
      loadFsDir(el("fs-path-input").value.trim());
    }
  });
  el("fs-show-hidden")?.addEventListener("change", () => loadFsDir(state.fsModal.currentPath));
  el("fs-confirm-btn")?.addEventListener("click", () => {
    const chosen =
      state.fsModal.mode === "csv" ? state.fsModal.selectedFile : state.fsModal.currentPath;
    if (!chosen) return;
    const input = el(state.fsModal.targetId);
    if (input) {
      input.value = chosen;
      if (state.fsModal.targetId === "model-dir") {
        refreshModelPackages(chosen).catch(() => {});
      }
    }
    closeFsModal();
  });
}

/* ---- Forms & Actions ---- */
function initActions() {
  const bindCopy = (btnId, sourceId, label) => {
    el(btnId)?.addEventListener("click", async () => {
      const val = el(sourceId)?.value || "";
      if (!val) return;
      try {
        await copyText(val);
        showToast(`已复制${label}：${val}`);
      } catch (_) {
        showToast("复制失败，请手动选中复制", true);
      }
    });
  };
  bindCopy("copy-lan-url-btn", "lan-url-select", "局域网地址");
  bindCopy("connect-copy-lan-btn", "connect-lan-url-select", "局域网地址");
  bindCopy("copy-usb-url-btn", "usb-phone-url", "USB 转发地址");

  el("lan-url-select")?.addEventListener("change", (e) => {
    const other = el("connect-lan-url-select");
    if (other) other.value = e.target.value;
  });
  el("connect-lan-url-select")?.addEventListener("change", (e) => {
    const other = el("lan-url-select");
    if (other) other.value = e.target.value;
  });

  document.querySelectorAll("[data-progress-source]").forEach((btn) => {
    btn.addEventListener("click", () => {
      state.progressSource = btn.dataset.progressSource || "auto";
      if (state.lastProgressSnap) {
        syncProgressUi(state.lastProgressSnap);
      }
    });
  });

  document.querySelectorAll(".scan-btn").forEach((btn) => {
    btn.addEventListener("click", () => triggerScan(btn.dataset.scanMode));
  });

  el("reset-lan-stats-btn")?.addEventListener("click", async () => {
    try {
      const res = await apiJson("/api/console/lan-stats/reset", { method: "POST" });
      if (state.lastProgressSnap) {
        state.lastProgressSnap = { ...state.lastProgressSnap, lanActivity: res.lanActivity };
        syncProgressUi(state.lastProgressSnap);
      } else {
        renderLanActivity(res.lanActivity);
      }
      showToast("已清空本次会话统计");
    } catch (err) {
      showToast(err.message, true);
    }
  });

  el("library-form")?.addEventListener("submit", async (e) => {
    e.preventDefault();
    const errEl = el("lib-error");
    showError(errEl, "");
    const path = el("lib-path").value.trim();
    const alias = el("lib-alias").value.trim();
    if (!path) return;
    try {
      await apiJson("/api/console/libraries", {
        method: "POST",
        body: JSON.stringify({ path, alias }),
      });
      el("lib-path").value = "";
      el("lib-alias").value = "";
      await refreshLibraries();
      showToast("已添加便携库目录");
    } catch (err) {
      showError(errEl, err.message);
      showToast(err.message, true);
    }
  });

  el("smb-toggle-btn")?.addEventListener("click", () => {
    const panel = el("smb-connect-panel");
    if (!panel) return;
    panel.hidden = !panel.hidden;
  });

  el("smb-fill-btn")?.addEventListener("click", () => {
    const errEl = el("lib-error");
    showError(errEl, "");
    try {
      const uri = buildSmbUriFromPanel();
      el("lib-path").value = uri;
      if (!el("lib-alias").value.trim()) {
        const parts = uri.split("/").filter(Boolean);
        el("lib-alias").value = decodeURIComponent(parts[parts.length - 1] || "");
      }
      showToast("已填入 SMB 共享路径");
    } catch (err) {
      showError(errEl, err.message);
    }
  });

  el("smb-browse-btn")?.addEventListener("click", () => {
    const errEl = el("lib-error");
    showError(errEl, "");
    try {
      const uri = buildSmbUriFromPanel();
      openFsModal("lib-path", "dir", uri);
    } catch (err) {
      showError(errEl, err.message);
    }
  });

  el("save-watch-btn")?.addEventListener("click", async () => {
    const autoWatch = el("watch-enabled").checked;
    const pollIntervalSeconds = Number(el("watch-interval").value || 15);
    try {
      await apiJson("/api/console/watch", {
        method: "PUT",
        body: JSON.stringify({ autoWatch, pollIntervalSeconds }),
      });
      showToast("自动监听设置已保存");
    } catch (err) {
      showToast(err.message, true);
    }
  });

  // Ignore rules chip actions
  const addDirRule = () => {
    const input = el("ignore-dir-add");
    const raw = input.value.trim();
    if (!raw) return;
    for (const piece of raw.split(",")) {
      const cleaned = piece.trim();
      if (cleaned && !state.ignoreDirs.includes(cleaned)) {
        state.ignoreDirs.push(cleaned);
      }
    }
    input.value = "";
    renderIgnoreChips();
  };
  el("ignore-dir-add-btn")?.addEventListener("click", addDirRule);
  el("ignore-dir-add")?.addEventListener("keydown", (e) => {
    if (e.key === "Enter") {
      e.preventDefault();
      addDirRule();
    }
  });

  const addPatRule = () => {
    const input = el("ignore-pat-add");
    const errEl = el("ignore-error");
    showError(errEl, "");
    const raw = input.value.trim();
    if (!raw) return;
    try {
      new RegExp(raw);
    } catch (err) {
      showError(errEl, `正则表达式无效：${err.message}`);
      return;
    }
    if (!state.ignorePatterns.includes(raw)) {
      state.ignorePatterns.push(raw);
    }
    input.value = "";
    renderIgnoreChips();
  };
  el("ignore-pat-add-btn")?.addEventListener("click", addPatRule);
  el("ignore-pat-add")?.addEventListener("keydown", (e) => {
    if (e.key === "Enter") {
      e.preventDefault();
      addPatRule();
    }
  });

  el("ignore-form")?.addEventListener("submit", async (e) => {
    e.preventDefault();
    const errEl = el("ignore-error");
    const statusEl = el("ignore-status");
    showError(errEl, "");
    try {
      const saved = await apiJson("/api/console/ignore-rules", {
        method: "PUT",
        body: JSON.stringify({
          ignoreDirNames: state.ignoreDirs,
          ignorePatterns: state.ignorePatterns,
          respectNomedia: el("ignore-respect-nomedia").checked,
          followPhoneRules: el("ignore-follow-phone").checked,
        }),
      });
      state.ignoreDirs = [...(saved.ignoreDirNames || [])];
      state.ignorePatterns = [...(saved.ignorePatterns || [])];
      renderIgnoreChips();
      updateIgnoreBadges(saved);
      statusEl.textContent = `已保存（${formatClock(Date.now())}）`;
      showToast("忽略规则已保存");
    } catch (err) {
      showError(errEl, err.message);
      showToast(err.message, true);
    }
  });

  el("reset-ignore-btn")?.addEventListener("click", async () => {
    const errEl = el("ignore-error");
    showError(errEl, "");
    try {
      const saved = await apiJson("/api/console/ignore-rules/reset", {
        method: "POST",
        body: JSON.stringify({ preferSynced: true }),
      });
      state.ignoreDirs = [...(saved.ignoreDirNames || [])];
      state.ignorePatterns = [...(saved.ignorePatterns || [])];
      el("ignore-follow-phone").checked = saved.followPhoneRules !== false;
      el("ignore-respect-nomedia").checked = saved.respectNomedia !== false;
      renderIgnoreChips();
      updateIgnoreBadges(saved);
      showToast(saved.source === "phone_sync" ? "已恢复为最近同步的手机规则" : "已恢复为手机内置默认规则");
    } catch (err) {
      showError(errEl, err.message);
      showToast(err.message, true);
    }
  });

  // Models scan & hot reload
  el("scan-models-dir-btn")?.addEventListener("click", async () => {
    const errEl = el("models-error");
    showError(errEl, "");
    const dir = el("model-dir").value.trim();
    try {
      const res = await refreshModelPackages(dir);
      const okCnt = (res.packages || []).filter((p) => p.supported).length;
      showToast(`扫描完成：发现 ${okCnt} 个可用离线 ONNX 模型包`);
    } catch (err) {
      showError(errEl, err.message);
      showToast(err.message, true);
    }
  });

  el("models-form")?.addEventListener("submit", async (e) => {
    e.preventDefault();
    const errEl = el("models-error");
    const statusEl = el("models-status");
    const btn = el("reload-models-btn");
    showError(errEl, "");
    btn.disabled = true;
    statusEl.textContent = "正在加载本地 ONNX 模型，请稍候…";

    const slotPayload = (selectId) => {
      const val = el(selectId)?.value || "";
      if (val === "__off__") return { enabled: false, modelId: "" };
      return { enabled: true, modelId: val };
    };
    const asrVal = el("slot-asr")?.value || "";
    const payload = {
      device: el("model-device").value || "cpu",
      modelDir: el("model-dir").value.trim(),
      tagTranslationsCsv: el("tag-translations-csv").value.trim(),
      slots: {
        "core:semantic": slotPayload("slot-semantic"),
        "core:scene": slotPayload("slot-scene"),
        "core:face": slotPayload("slot-face"),
        "core:ocr": slotPayload("slot-ocr"),
      },
      asr: asrVal === "__off__" ? { enabled: false, model: "" } : { enabled: true, model: asrVal },
      textCompanion: { exportEnabled: true },
    };

    try {
      const res = await apiJson("/api/console/models/reload", {
        method: "POST",
        body: JSON.stringify(payload),
      });
      state.modelsConfig = res.models || state.modelsConfig;
      await refreshModelPackages(payload.modelDir);
      await refreshNetworkAndCapabilities();
      const loadedCnt = (res.loaded || []).length;
      statusEl.textContent = `热重载成功：已加载 ${loadedCnt} 项（${formatClock(Date.now())}）`;
      showToast(`离线模型已热重载（${loadedCnt} 项就绪）`);
    } catch (err) {
      statusEl.textContent = "";
      showError(errEl, err.message);
      showToast(err.message, true);
    } finally {
      btn.disabled = false;
    }
  });

  el("refresh-adb-btn")?.addEventListener("click", () => refreshAdbStatus());

  el("shutdown-service-btn")?.addEventListener("click", openShutdownModal);
  el("shutdown-close-btn")?.addEventListener("click", closeShutdownModal);
  el("shutdown-cancel-btn")?.addEventListener("click", closeShutdownModal);
  el("shutdown-confirm-btn")?.addEventListener("click", confirmShutdownService);
  el("shutdown-reconnect-btn")?.addEventListener("click", retryReconnectAfterShutdown);
  el("shutdown-modal")?.addEventListener("click", (e) => {
    if (e.target === el("shutdown-modal")) closeShutdownModal();
  });
  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape") {
      const m = el("shutdown-modal");
      if (m && !m.hidden) closeShutdownModal();
    }
  });

  el("scan-stop-btn")?.addEventListener("click", async () => {
    const stopBtn = el("scan-stop-btn");
    if (stopBtn) stopBtn.disabled = true;
    try {
      const updated = await apiJson("/api/console/scans/stop", { method: "POST", body: "{}" });
      renderProgress(updated);
      showToast("已发送暂停请求，正在保存当前进度并发布快照…");
    } catch (err) {
      showError(el("scan-error"), err.message);
      showToast(err.message, true);
      if (stopBtn) stopBtn.disabled = false;
    }
  });

  document.querySelectorAll("[data-scan-preset]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const preset = btn.getAttribute("data-scan-preset") || "balanced";
      const hiddenPreset = el("scan-preset-value");
      if (hiddenPreset) hiddenPreset.value = preset;
      document.querySelectorAll("[data-scan-preset]").forEach((b) => {
        b.classList.toggle("is-active", b === btn);
      });
      if (lastScanSettings && lastScanSettings.presets && lastScanSettings.presets[preset]) {
        applyScanPresetUi(preset, lastScanSettings.presets[preset], lastScanSettings.deviceDefaults);
      }
    });
  });

  document.querySelectorAll(".scan-custom-input").forEach((inp) => {
    inp.addEventListener("change", () => {
      const hiddenPreset = el("scan-preset-value");
      if (hiddenPreset) hiddenPreset.value = "custom";
      document.querySelectorAll("[data-scan-preset]").forEach((b) => {
        b.classList.toggle("is-active", b.getAttribute("data-scan-preset") === "custom");
      });
    });
  });

  el("scan-settings-form")?.addEventListener("submit", async (e) => {
    e.preventDefault();
    const errEl = el("scan-settings-error");
    showError(errEl, "");
    try {
      await apiJson("/api/console/scan-settings", {
        method: "PUT",
        body: JSON.stringify(collectScanTuningPayload()),
      });
      await refreshScanSettings();
      showToast("识别与加速参数已保存，下一次扫描会使用");
    } catch (err) {
      showError(errEl, err.message);
      showToast(err.message, true);
    }
  });

  el("scan-settings-reset")?.addEventListener("click", async () => {
    const errEl = el("scan-settings-error");
    showError(errEl, "");
    try {
      await apiJson("/api/console/scan-settings", {
        method: "PUT",
        body: JSON.stringify({ preset: "balanced", applyPreset: true, useDeviceDefaults: true }),
      });
      await refreshScanSettings();
      showToast("已恢复均衡档位与当前设备默认值");
    } catch (err) {
      showError(errEl, err.message);
      showToast(err.message, true);
    }
  });
}

function connectProgressSse() {
  if (typeof window.EventSource !== "function") return;
  try {
    const es = new EventSource("/api/console/events");
    const handleSse = (ev) => {
      try {
        const data = JSON.parse(ev.data);
        const dot = el("sse-indicator");
        if (dot) {
          dot.textContent = "服务在线";
          dot.className = "status-dot is-online";
        }
        renderProgress(data);
      } catch (_) {}
    };
    es.addEventListener("progress", handleSse);
    es.onmessage = handleSse;
    es.onerror = () => {
      // One-shot ServiceRouter SSE closes after emitting snapshot; adaptive poller handles updates.
      es.close();
    };
  } catch (_) {}
}

async function bootstrap() {
  initTheme();
  initNavigation();
  initFsModal();
  initActions();

  await Promise.allSettled([
    refreshNetworkAndCapabilities(),
    refreshLibraries(),
    refreshIgnoreRules(),
    refreshModels(),
    refreshScanSettings(),
    refreshWatch(),
    refreshAdbStatus(),
  ]);
  connectProgressSse();
  await pollProgress();
}

document.addEventListener("DOMContentLoaded", bootstrap);
