"use strict";

/* ==========================================================================
   Kestrel UI
   Talks to the local FastAPI server. State arrives over /ws; actions go out
   over /api. Every mutating call carries the x-kestrel header the server
   requires (a cross-site form cannot set it).
   ========================================================================== */

const HDR = { "x-kestrel": "1", "content-type": "application/json" };

const state = {
  jobs: [],
  files: [],
  stats: {},
  settings: {},
  health: null,
  view: "all",
  connected: false,
  pendingAdd: null,
  confirm: { quality: "best", audioOnly: false },
  speedHistory: [],
  seenJobIds: new Set(),
  filesLoaded: false,
};

const $ = (sel, root = document) => root.querySelector(sel);
const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));

/* ---------- small helpers ---------- */

const esc = (v) =>
  String(v ?? "").replace(/[&<>"']/g, (c) =>
    ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

function humanSpeed(bytes) {
  if (!bytes) return "—";
  const u = ["B", "KB", "MB", "GB", "TB"];
  let i = 0;
  let n = bytes;
  while (n >= 1024 && i < u.length - 1) {
    n /= 1024;
    i += 1;
  }
  return `${n < 10 ? n.toFixed(1) : Math.round(n)} ${u[i]}/s`;
}

function humanDuration(seconds) {
  if (!seconds || seconds <= 0) return "";
  const total = Math.round(seconds);
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  if (h) return `${h}h ${m}m`;
  if (m) return `${m}m ${s}s`;
  return `${s}s`;
}

function humanEta(seconds) {
  if (!seconds || seconds < 0) return "";
  if (seconds < 60) return `${Math.round(seconds)}s left`;
  if (seconds < 3600) return `${Math.round(seconds / 60)}m left`;
  return `${(seconds / 3600).toFixed(1)}h left`;
}

function kindTag(kind) {
  const k = String(kind || "").toLowerCase();
  if (k === "magnet" || k === "torrent") return ["torrent", "torrent"];
  if (k === "media" || k === "video" || k === "audio") return ["media", "media"];
  return ["direct", "direct"];
}

/* ---------- toasts ---------- */

function toast(message, tone = "ok") {
  const el = document.createElement("div");
  el.className = `toast ${tone}`;
  el.innerHTML = `<span class="dot"></span><span>${esc(message)}</span>`;
  $("#toasts").appendChild(el);
  setTimeout(() => {
    el.classList.add("out");
    setTimeout(() => el.remove(), 220);
  }, 2600);
}

/* ---------- data ---------- */

async function api(path, options = {}) {
  const res = await fetch(path, {
    ...options,
    headers: { ...HDR, ...(options.headers || {}) },
  });
  if (!res.ok) {
    let detail = `Request failed (${res.status})`;
    try {
      const body = await res.json();
      if (body && body.detail) detail = body.detail;
    } catch { /* non-JSON error body */ }
    throw new Error(detail);
  }
  return res.json();
}

function applySnapshot(payload) {
  if (!payload) return;
  state.jobs = payload.jobs || [];
  state.stats = payload.stats || {};
  if (payload.settings) state.settings = payload.settings;
  setConnected(true);
  render();
}

function setConnected(ok) {
  if (state.connected === ok) {
    renderEngine();
    return;
  }
  state.connected = ok;
  renderEngine();
}

/* ---------- websocket ---------- */

let ws = null;
let reconnectDelay = 600;

function connect() {
  const proto = location.protocol === "https:" ? "wss" : "ws";
  try {
    ws = new WebSocket(`${proto}://${location.host}/ws`);
  } catch {
    scheduleReconnect();
    return;
  }

  ws.addEventListener("open", () => {
    reconnectDelay = 600;
    setConnected(true);
  });

  ws.addEventListener("message", (event) => {
    try {
      applySnapshot(JSON.parse(event.data));
    } catch { /* ignore malformed frame */ }
  });

  ws.addEventListener("close", () => {
    setConnected(false);
    scheduleReconnect();
  });

  ws.addEventListener("error", () => ws && ws.close());
}

function scheduleReconnect() {
  setTimeout(connect, reconnectDelay);
  reconnectDelay = Math.min(reconnectDelay * 1.7, 8000);
}

/* ---------- rendering ---------- */

function render() {
  renderCounts();
  renderEngine();
  renderGauge();
  if (state.view === "files") {
    renderFiles();
  } else {
    renderJobs();
  }
  renderTitle();
}

function renderTitle() {
  const titles = {
    all: ["All downloads", "Paste a link, magnet or torrent"],
    active: ["Active", "Downloading right now"],
    complete: ["Completed", "Finished and ready to open"],
    files: ["Library", "Everything in your download folder"],
  };
  const [title, sub] = titles[state.view] || titles.all;
  $("#viewTitle").textContent = title;
  $("#viewSub").textContent =
    state.view === "files" && state.files.length
      ? `${state.files.length} file${state.files.length === 1 ? "" : "s"}`
      : sub;
}

function renderCounts() {
  const active = state.jobs.filter((j) => j.is_active).length;
  const complete = state.jobs.filter((j) => j.state === "complete").length;
  $("#countAll").textContent = state.jobs.length;
  $("#countActive").textContent = active;
  $("#countComplete").textContent = complete;
  $("#countFiles").textContent = state.filesLoaded ? state.files.length : "—";
  $$(".nav-item").forEach((btn) => {
    if (btn.dataset.view === state.view) btn.setAttribute("aria-current", "page");
    else btn.removeAttribute("aria-current");
  });
}

function renderEngine() {
  const dot = $("#engineDot");
  const label = $("#engineLabel");
  const health = state.health;
  let cls = "bad";
  let text = "engine offline";

  if (!state.connected) {
    cls = "warn";
    text = "reconnecting…";
  } else if (health) {
    const missing = health.missing || [];
    // A missing aria2c is a *degraded* state, not a crash — the server sets
    // startup_error for it, so judge by what is actually missing.
    if (missing.length) {
      cls = missing.includes("aria2c") ? "warn" : "warn";
      text = missing.includes("aria2c")
        ? "aria2 missing — direct + torrent off"
        : `missing: ${missing.join(", ")}`;
    } else if (health.startup_error) {
      cls = "bad";
      text = "engine error";
    } else {
      cls = "ok";
      text = "engine ready";
    }
  } else {
    cls = "ok";
    text = "connected";
  }

  if (dot) dot.className = `dot ${cls}`;
  if (label) label.textContent = text;
}

function renderGauge() {
  const down = state.stats.download_speed || 0;
  const up = state.stats.upload_speed || 0;
  $("#gaugeDown").textContent = humanSpeed(down);
  $("#gaugeUp").textContent = up ? humanSpeed(up) : "—";

  state.speedHistory.push(down);
  if (state.speedHistory.length > 40) state.speedHistory.shift();
  drawSpark();
}

function drawSpark() {
  const path = $("#sparkPath");
  if (!path) return;
  const data = state.speedHistory;
  const max = Math.max(...data, 1);
  const w = 200;
  const h = 34;
  if (data.length < 2) {
    path.setAttribute("d", "");
    return;
  }
  const step = w / (data.length - 1);
  const d = data
    .map((v, i) => {
      const x = i * step;
      const y = h - (v / max) * (h - 3) - 1.5;
      return `${i === 0 ? "M" : "L"}${x.toFixed(1)},${y.toFixed(1)}`;
    })
    .join(" ");
  path.setAttribute("d", d);
}

function jobMatchesView(job) {
  if (state.view === "active") return job.is_active || job.state === "paused";
  if (state.view === "complete") return job.state === "complete";
  return true;
}

function renderJobs() {
  const stage = $("#stage");
  const jobs = state.jobs.filter(jobMatchesView);

  if (!jobs.length) {
    stage.innerHTML = emptyState();
    return;
  }

  // Reuse existing nodes so progress animates instead of jumping on re-render.
  const existing = new Map(
    $$(".job", stage).map((node) => [node.dataset.id, node])
  );
  const frag = document.createDocumentFragment();

  for (const job of jobs) {
    let node = existing.get(job.id);
    const isNew = !existing.has(job.id) && !state.seenJobIds.has(job.id);
    if (!node) {
      node = document.createElement("article");
      node.className = "job";
      node.dataset.id = job.id;
      if (isNew) node.classList.add("is-new");
      state.seenJobIds.add(job.id);
    }
    paintJob(node, job);
    frag.appendChild(node);
    existing.delete(job.id);
  }

  existing.forEach((node) => node.remove());
  stage.replaceChildren(frag);
}

function paintJob(node, job) {
  node.dataset.state = job.state;
  const [tagCls, tagLabel] = kindTag(job.kind);
  const pct = Math.max(0, Math.min(100, job.progress || 0));
  const indeterminate = job.is_active && !job.total;
  const art = job.thumbnail
    ? `<img src="${esc(job.thumbnail)}" alt="" loading="lazy">`
    : `<svg class="icon" viewBox="0 0 24 24"><use href="#${job.kind === "media" ? "i-film" : "i-file"}"/></svg>`;

  const meta = [];
  if (job.total) {
    meta.push(`<b>${esc(job.completed_h || "0 B")}</b> / ${esc(job.total_h || "?")}`);
  } else if (job.completed) {
    meta.push(`<b>${esc(job.completed_h || "0 B")}</b>`);
  }
  if (job.is_active && job.speed) meta.push(`<b>${humanSpeed(job.speed)}</b>`);
  if (job.is_active && job.connections) meta.push(`${job.connections} conn`);
  if (job.is_active && job.eta) meta.push(humanEta(job.eta));
  if (job.state === "complete") meta.push("done");
  if (job.state === "paused") meta.push("paused");
  if (job.state === "queued") meta.push("queued");

  const actions = [];
  if (job.state === "active" || job.state === "queued") {
    actions.push(actBtn("pause", "Pause", "i-pause"));
  }
  if (job.state === "paused") actions.push(actBtn("resume", "Resume", "i-play"));
  if (job.state === "error") actions.push(actBtn("retry", "Retry", "i-retry"));
  if (job.state === "complete" && job.file_rel) {
    actions.push(
      `<button class="act" data-act="open" title="Preview" aria-label="Preview">
        <svg class="icon" viewBox="0 0 24 24"><use href="#i-play"/></svg></button>`
    );
    actions.push(
      `<button class="act" data-act="reveal" title="Show in folder" aria-label="Show in folder">
        <svg class="icon" viewBox="0 0 24 24"><use href="#i-folder"/></svg></button>`
    );
  }
  const canCancel = ["active", "queued", "paused", "error"].includes(job.state);
  if (canCancel) actions.push(actBtn("cancel", "Cancel", "i-x", "danger"));
  else actions.push(actBtn("forget", "Remove from list", "i-trash", "danger"));

  node.innerHTML = `
    <div class="job-art">${art}</div>
    <div class="job-body">
      <div class="job-title">
        <span title="${esc(job.title || job.target)}">${esc(job.title || job.target)}</span>
        <span class="tag ${tagCls}">${tagLabel}</span>
      </div>
      <div class="job-meta">${meta.join('<span class="sep">·</span>')}</div>
      <div class="bar ${indeterminate ? "indet" : ""}"><i style="width:${pct}%"></i></div>
      ${job.error ? `<div class="job-error" title="${esc(job.error)}">${esc(job.error)}</div>` : ""}
    </div>
    <div class="job-actions">${actions.join("")}</div>
  `;
}

function actBtn(act, label, icon, extra = "") {
  return `<button class="act ${extra}" data-act="${act}" title="${label}" aria-label="${label}">
    <svg class="icon" viewBox="0 0 24 24"><use href="#${icon}"/></svg></button>`;
}

function emptyState() {
  if (state.view === "active") {
    return `<div class="empty"><div class="empty-art">
      <svg class="icon" viewBox="0 0 24 24"><use href="#i-arrow-down"/></svg></div>
      <h2>Nothing downloading</h2>
      <p>Paste a link above and Kestrel will start it straight away.</p></div>`;
  }
  if (state.view === "complete") {
    return `<div class="empty"><div class="empty-art">
      <svg class="icon" viewBox="0 0 24 24"><use href="#i-check"/></svg></div>
      <h2>No finished downloads yet</h2>
      <p>Completed files show up here and stay available in your Library.</p></div>`;
  }
  return `<div class="empty"><div class="empty-art">
    <svg class="icon" viewBox="0 0 24 24"><use href="#i-download"/></svg></div>
    <h2>The queue is empty</h2>
    <p>Paste a video link, a direct file URL, or a magnet link into the box above.
    Press <kbd>Ctrl</kbd> + <kbd>L</kbd> to jump there from anywhere.</p></div>`;
}

/* ---------- files ---------- */

async function loadFiles(force = false) {
  if (state.filesLoaded && !force) return;
  try {
    const body = await api("/api/files");
    state.files = body.files || [];
    state.filesLoaded = true;
    renderCounts();
    if (state.view === "files") renderFiles();
  } catch (err) {
    toast(err.message, "err");
  }
}

function fileIcon(ext) {
  const video = [".mp4", ".mkv", ".webm", ".mov", ".avi", ".m4v"];
  const audio = [".mp3", ".m4a", ".opus", ".flac", ".wav", ".aac"];
  const image = [".jpg", ".jpeg", ".png", ".gif", ".webp", ".avif", ".svg"];
  if (video.includes(ext)) return "i-film";
  if (audio.includes(ext)) return "i-music";
  if (image.includes(ext)) return "i-image";
  return "i-file";
}

function renderFiles() {
  const stage = $("#stage");
  if (!state.files.length) {
    stage.innerHTML = `<div class="empty"><div class="empty-art">
      <svg class="icon" viewBox="0 0 24 24"><use href="#i-folder"/></svg></div>
      <h2>Your library is empty</h2>
      <p>Files land here when a download finishes. Change the folder in Settings.</p></div>`;
    return;
  }

  const cards = state.files
    .map((file) => {
      const isImage = [".jpg", ".jpeg", ".png", ".gif", ".webp", ".avif"].includes(file.ext);
      const thumb = isImage
        ? `<img src="/api/files/raw?path=${encodeURIComponent(file.rel)}" alt="" loading="lazy">`
        : `<svg class="icon" viewBox="0 0 24 24"><use href="#${fileIcon(file.ext)}"/></svg>`;
      return `<button class="file" data-path="${esc(file.rel)}" title="${esc(file.name)}">
        <div class="file-thumb">${thumb}</div>
        <div class="file-info">
          <div class="file-name">${esc(file.name)}</div>
          <div class="file-sub">${esc(file.size_h)} · ${esc(file.ext || "file")}</div>
        </div>
      </button>`;
    })
    .join("");

  stage.innerHTML = `
    <div class="files-head">
      <span class="files-dir" title="${esc(state.settings.download_dir || "")}">
        ${esc(state.settings.download_dir || "download folder")}
      </span>
      <button class="chip" id="filesRefresh">
        <svg class="icon" viewBox="0 0 24 24"><use href="#i-retry"/></svg> Refresh
      </button>
    </div>
    <div class="file-grid">${cards}</div>`;
}

/* ---------- confirm sheet ---------- */

function openSheet(id) {
  const el = $(id);
  el.dataset.open = "true";
  document.body.style.overflow = "hidden";
  const focusable = el.querySelector("input, button");
  if (focusable) setTimeout(() => focusable.focus(), 40);
}

function closeSheet(id) {
  const el = $(id);
  el.dataset.open = "false";
  document.body.style.overflow = "";
}

async function startConfirm(target) {
  state.pendingAdd = { target };
  state.confirm = { quality: "best", audioOnly: false };
  $("#confirmTitle").value = "";
  $("#confirmDir").value = "";
  $("#confirmStatus").textContent = "Fetching file info…";
  $("#confirmSub").textContent = "Checking name, size and resolution";
  $("#confirmThumb").innerHTML = `<svg class="icon" viewBox="0 0 24 24"><use href="#i-file"/></svg>`;
  $("#confirmAvail").className = "pill";
  $("#confirmAvail").textContent = "checking availability…";
  $("#confirmResume").className = "pill";
  $("#confirmResume").textContent = "checking resume…";
  setQuality("best");
  setMode("video");
  openSheet("#confirmModal");

  try {
    const info = await api(`/api/probe?target=${encodeURIComponent(target)}`);
    const title = info.title || target;
    $("#confirmTitle").value = info.filename || title;
    $("#confirmStatus").textContent = title;
    const bits = [];
    if (info.uploader) bits.push(info.uploader);
    if (info.size_h) bits.push(info.size_h);
    if (info.duration) bits.push(humanDuration(info.duration));
    bits.push(info.kind || "direct");
    $("#confirmSub").textContent = bits.join(" · ");

    if (info.thumbnail) {
      $("#confirmThumb").innerHTML =
        `<img src="${esc(info.thumbnail)}" alt="" referrerpolicy="no-referrer">`;
    }

    const avail = $("#confirmAvail");
    const label = info.availability_label || "available";
    avail.textContent = label;
    avail.className = `pill ${
      info.availability === "available" || info.availability === "swarm_ready"
        ? "ok"
        : info.availability === "login_required"
          ? "warn"
          : "bad"
    }`;

    const resume = $("#confirmResume");
    resume.textContent = info.resume_label || "resume supported";
    resume.className = `pill ${info.resumable === false ? "warn" : "ok"}`;

    if (info.available_heights) applyAvailableQualities(info.available_heights);
    if (info.download_dir) $("#confirmDir").placeholder = info.download_dir;
  } catch (err) {
    $("#confirmStatus").textContent = "Could not inspect the link";
    $("#confirmSub").textContent = err.message;
    $("#confirmTitle").value = target.slice(0, 120);
    $("#confirmAvail").textContent = "will try anyway";
    $("#confirmAvail").className = "pill warn";
    $("#confirmResume").textContent = "unknown";
    $("#confirmResume").className = "pill";
  }
}

function applyAvailableQualities(available) {
  const list = new Set((available || []).map(String));
  $$("#confirmQualityGrid .q").forEach((btn) => {
    const q = btn.dataset.q;
    const ok = q === "best" || list.has(q) || list.size === 0;
    btn.disabled = !ok;
    btn.style.opacity = ok ? "1" : "0.35";
    btn.title = ok ? "" : "not offered by this source";
  });
}

function setQuality(q) {
  state.confirm.quality = q;
  $$("#confirmQualityGrid .q").forEach((btn) => {
    btn.setAttribute("aria-pressed", btn.dataset.q === q ? "true" : "false");
  });
}

function setMode(mode) {
  const audio = mode === "audio";
  state.confirm.audioOnly = audio;
  $("#modeVideo").setAttribute("aria-pressed", audio ? "false" : "true");
  $("#modeAudio").setAttribute("aria-pressed", audio ? "true" : "false");
  $("#confirmQualityField").style.display = audio ? "none" : "";
}

async function submitConfirm() {
  const pending = state.pendingAdd;
  if (!pending) return;
  const btn = $("#confirmStart");
  btn.disabled = true;
  try {
    const body = {
      target: pending.target,
      title: $("#confirmTitle").value.trim() || null,
      audio_only: state.confirm.audioOnly,
      quality: state.confirm.audioOnly ? null : state.confirm.quality,
      download_dir: $("#confirmDir").value.trim() || null,
    };
    const job = await api("/api/jobs", { method: "POST", body: JSON.stringify(body) });
    closeSheet("#confirmModal");
    state.pendingAdd = null;
    toast(`Added “${job.title || "download"}”`);
    // Optimistically show it, then let the socket catch up.
    if (job && job.id) {
      state.jobs = [job, ...state.jobs.filter((j) => j.id !== job.id)];
      render();
    }
  } catch (err) {
    toast(err.message, "err");
  } finally {
    btn.disabled = false;
  }
}

/* ---------- actions ---------- */

async function jobAction(id, action) {
  try {
    await api(`/api/jobs/${encodeURIComponent(id)}/${action}`, { method: "POST" });
    if (action === "forget" || action === "cancel") {
      if (action === "forget") {
        state.jobs = state.jobs.filter((j) => j.id !== id);
        render();
      }
    }
    if (action === "cancel") toast("Cancelled");
  } catch (err) {
    toast(err.message, "err");
  }
}

async function clearFinished() {
  try {
    const body = await api("/api/jobs/clear", { method: "POST" });
    toast(body.removed ? `Cleared ${body.removed}` : "Nothing to clear");
  } catch (err) {
    toast(err.message, "err");
  }
}

async function pauseAll() {
  try {
    const body = await api("/api/jobs/pause-all", { method: "POST" });
    toast(body.paused ? `Paused ${body.paused}` : "Nothing active");
  } catch (err) {
    toast(err.message, "err");
  }
}

async function resumeAll() {
  try {
    const body = await api("/api/jobs/resume-all", { method: "POST" });
    toast(body.resumed ? `Resumed ${body.resumed}` : "Nothing paused");
  } catch (err) {
    toast(err.message, "err");
  }
}

/* ---------- player ---------- */

function openPlayer(rel, name) {
  const ext = (rel.match(/\.[a-z0-9]+$/i) || [""])[0].toLowerCase();
  const src = `/api/files/raw?path=${encodeURIComponent(rel)}`;
  const stage = $("#playerStage");
  const video = [".mp4", ".mkv", ".webm", ".mov", ".m4v"].includes(ext);
  const audio = [".mp3", ".m4a", ".opus", ".flac", ".wav", ".aac"].includes(ext);
  const image = [".jpg", ".jpeg", ".png", ".gif", ".webp", ".avif", ".svg"].includes(ext);

  if (video) stage.innerHTML = `<video src="${src}" controls autoplay playsinline></video>`;
  else if (audio) stage.innerHTML = `<audio src="${src}" controls autoplay></audio>`;
  else if (image) stage.innerHTML = `<img src="${src}" alt="">`;
  else stage.innerHTML = `<div style="padding:32px;text-align:center;color:var(--text-3)">
    No in-browser preview for ${esc(ext || "this file")}.<br>
    <a href="${src}" download style="color:var(--accent)">Download it instead</a></div>`;

  $("#playerTitle").textContent = name || rel;
  openSheet("#playerModal");
}

function closePlayer() {
  $("#playerStage").innerHTML = "";
  closeSheet("#playerModal");
}

/* ---------- settings ---------- */

async function openSettings() {
  try {
    const health = await api("/api/health");
    state.health = health;
    $("#setDir").value = health.download_dir || "";
    $("#setEngineHelp").textContent = health.missing && health.missing.length
      ? `Missing: ${health.missing.join(", ")} — related features are disabled.`
      : `yt-dlp ${health.yt_dlp || "?"} · Python ${health.python || "?"} · all tools found`;
  } catch (err) {
    $("#setEngineHelp").textContent = err.message;
  }
  const s = state.settings || {};
  $("#setSpeed").value = s.max_speed || "0";
  $("#setConcurrent").value = s.max_concurrent ?? 3;
  $("#setSplit").value = s.split ?? 8;
  $("#setCookies").value = s.cookies_from_browser || "";
  openSheet("#settingsModal");
}

async function saveSettings() {
  const btn = $("#settingsSave");
  btn.disabled = true;
  try {
    const body = {};
    const dir = $("#setDir").value.trim();
    if (dir) body.download_dir = dir;
    const speed = $("#setSpeed").value.trim();
    if (speed) body.max_speed = speed;
    const concurrent = parseInt($("#setConcurrent").value, 10);
    if (concurrent >= 1 && concurrent <= 20) body.max_concurrent = concurrent;
    const split = parseInt($("#setSplit").value, 10);
    if (split >= 1 && split <= 32) body.split = split;
    body.cookies_from_browser = $("#setCookies").value.trim();

    await api("/api/settings", { method: "PATCH", body: JSON.stringify(body) });
    closeSheet("#settingsModal");
    toast("Settings saved");
    state.filesLoaded = false;
  } catch (err) {
    toast(err.message, "err");
  } finally {
    btn.disabled = false;
  }
}

/* ---------- theme ---------- */

function applyTheme(theme) {
  document.documentElement.dataset.theme = theme;
  $("#btnTheme").innerHTML =
    `<svg class="icon" viewBox="0 0 24 24"><use href="#${theme === "dark" ? "i-sun" : "i-moon"}"/></svg>`;
  localStorage.setItem("kestrel-theme", theme);
}

function initTheme() {
  const saved = localStorage.getItem("kestrel-theme");
  const prefersLight = window.matchMedia("(prefers-color-scheme: light)").matches;
  applyTheme(saved || (prefersLight ? "light" : "dark"));
}

/* ---------- hint ---------- */

let hintTimer = null;
function scheduleHint() {
  clearTimeout(hintTimer);
  hintTimer = setTimeout(updateHint, 320);
}

async function updateHint() {
  const value = $("#target").value.trim();
  const hint = $("#hint");
  if (!value) {
    hint.innerHTML = "Paste anything — Kestrel routes it automatically.";
    return;
  }
  try {
    const info = await api(`/api/inspect?target=${encodeURIComponent(value)}`);
    const engine = info.engine || "auto";
    const kind = info.kind || "direct";
    hint.innerHTML = `<b>${esc(kind)}</b> → ${esc(engine)}`;
  } catch {
    hint.textContent = "Kestrel will try to work this out on add.";
  }
}

/* ---------- events ---------- */

function wireEvents() {
  $("#composer").addEventListener("submit", (event) => {
    event.preventDefault();
    const target = $("#target").value.trim();
    if (!target) {
      toast("Paste a link first", "err");
      return;
    }
    startConfirm(target);
  });

  $("#target").addEventListener("input", scheduleHint);

  $("#optAudio").addEventListener("click", (event) => {
    const on = event.currentTarget.getAttribute("aria-pressed") === "true";
    event.currentTarget.setAttribute("aria-pressed", on ? "false" : "true");
  });

  $("#optPlaylist").addEventListener("click", (event) => {
    const on = event.currentTarget.getAttribute("aria-pressed") === "true";
    event.currentTarget.setAttribute("aria-pressed", on ? "false" : "true");
  });

  $$(".nav-item").forEach((btn) => {
    btn.addEventListener("click", () => {
      state.view = btn.dataset.view;
      render();
      if (state.view === "files") loadFiles();
    });
  });

  $("#stage").addEventListener("click", (event) => {
    const actButton = event.target.closest("[data-act]");
    if (actButton) {
      const job = actButton.closest(".job");
      const id = job && job.dataset.id;
      if (!id) return;
      const act = actButton.dataset.act;
      const record = state.jobs.find((j) => j.id === id);
      if (act === "open" && record && record.file_rel) {
        openPlayer(record.file_rel, record.title);
      } else if (act === "reveal" && record && record.file_rel) {
        api(`/api/reveal?path=${encodeURIComponent(record.file_rel)}`, { method: "POST" })
          .catch((err) => toast(err.message, "err"));
      } else {
        jobAction(id, act);
      }
      return;
    }

    const fileCard = event.target.closest(".file");
    if (fileCard) openPlayer(fileCard.dataset.path, fileCard.querySelector(".file-name").textContent);

    if (event.target.closest("#filesRefresh")) loadFiles(true);
  });

  $("#btnSettings").addEventListener("click", openSettings);
  $("#settingsClose").addEventListener("click", () => closeSheet("#settingsModal"));
  $("#settingsCancel").addEventListener("click", () => closeSheet("#settingsModal"));
  $("#settingsSave").addEventListener("click", saveSettings);

  $("#btnProgram").addEventListener("click", () => {
    const health = state.health || {};
    toast(
      `Kestrel · yt-dlp ${health.yt_dlp || "?"} · ${health.python ? "Python " + health.python : "local"}`
    );
  });

  $("#btnTheme").addEventListener("click", () => {
    applyTheme(document.documentElement.dataset.theme === "dark" ? "light" : "dark");
  });

  $("#confirmClose").addEventListener("click", () => closeSheet("#confirmModal"));
  $("#confirmCancel").addEventListener("click", () => {
    closeSheet("#confirmModal");
    state.pendingAdd = null;
  });
  $("#confirmStart").addEventListener("click", submitConfirm);
  $("#modeVideo").addEventListener("click", () => setMode("video"));
  $("#modeAudio").addEventListener("click", () => setMode("audio"));
  $$("#confirmQualityGrid .q").forEach((btn) => {
    btn.addEventListener("click", () => {
      if (!btn.disabled) setQuality(btn.dataset.q);
    });
  });

  $("#playerClose").addEventListener("click", closePlayer);

  // Close sheets on backdrop click or Escape.
  $$(".modal").forEach((modal) => {
    modal.addEventListener("click", (event) => {
      if (event.target === modal) {
        if (modal.id === "playerModal") closePlayer();
        else closeSheet(`#${modal.id}`);
      }
    });
  });

  document.addEventListener("keydown", (event) => {
    if (event.key === "Escape") {
      const open = $('.modal[data-open="true"]');
      if (open) {
        if (open.id === "playerModal") closePlayer();
        else closeSheet(`#${open.id}`);
      }
    }
    if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === "l") {
      event.preventDefault();
      $("#target").focus();
      $("#target").select();
    }
  });

  // Bulk actions live on the topbar title area via context: keep simple.
  document.addEventListener("keydown", (event) => {
    if (event.target.matches("input, textarea, select")) return;
    if (event.key.toLowerCase() === "p" && event.shiftKey) pauseAll();
    if (event.key.toLowerCase() === "r" && event.shiftKey) resumeAll();
    if (event.key === "Delete" && event.shiftKey) clearFinished();
  });
}

/* ---------- boot ---------- */

let booted = false;

async function boot() {
  // Guard against a second DOMContentLoaded (some browsers fire it twice when
  // a cached page is restored); without this every listener would double up.
  if (booted) return;
  booted = true;

  initTheme();
  wireEvents();
  renderTitle();

  try {
    state.health = await api("/api/health");
  } catch {
    state.health = null;
  }
  renderEngine();

  try {
    const snapshot = await api("/api/state");
    applySnapshot(snapshot);
  } catch {
    /* the socket will deliver state when it connects */
  }

  connect();
  loadFiles();

  // Drag a .torrent file anywhere onto the window.
  window.addEventListener("dragover", (event) => event.preventDefault());
  window.addEventListener("drop", async (event) => {
    event.preventDefault();
    const file = event.dataTransfer && event.dataTransfer.files && event.dataTransfer.files[0];
    if (!file) return;
    if (!file.name.toLowerCase().endsWith(".torrent")) {
      toast("Only .torrent files can be dropped here", "err");
      return;
    }
    // Chunked: spreading a multi-megabyte array into fromCharCode() would
    // overflow the call stack on larger .torrent files.
    const bytes = new Uint8Array(await file.arrayBuffer());
    let binary = "";
    const CHUNK = 0x8000;
    for (let i = 0; i < bytes.length; i += CHUNK) {
      binary += String.fromCharCode.apply(null, bytes.subarray(i, i + CHUNK));
    }
    const b64 = btoa(binary);
    try {
      const job = await api("/api/jobs", {
        method: "POST",
        body: JSON.stringify({ target: file.name, torrent_b64: b64 }),
      });
      toast(`Added “${job.title || file.name}”`);
    } catch (err) {
      toast(err.message, "err");
    }
  });

  // Shared-target support: /?shared=<url> from the PWA share sheet.
  const shared = new URLSearchParams(location.search).get("shared");
  if (shared) {
    $("#target").value = shared;
    scheduleHint();
    startConfirm(shared);
    history.replaceState({}, "", "/");
  }
}

// The script is deferred, so the DOM is usually already parsed by now.
if (document.readyState === "loading") {
  document.addEventListener("DOMContentLoaded", boot, { once: true });
} else {
  boot();
}
