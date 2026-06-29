"use strict";

const $ = (id) => document.getElementById(id);
const pathInput = $("pathInput");
const goBtn = $("goBtn");
const upBtn = $("upBtn");
const refreshBtn = $("refreshBtn");
const uploadInput = $("uploadInput");
const listEl = $("list");
const viewer = $("viewer");
const toastEl = $("toast");

const TEXT_EXT = new Set(["txt","md","log","py","js","ts","java","kt","kts","json","yaml","yml","ini","csv","tsv","xml","html","htm","css","sh","c","cpp","h","hpp","rs","go","sql"]);
const IMAGE_EXT = new Set(["png","jpg","jpeg","gif","webp","bmp","svg"]);
const VIDEO_EXT = new Set(["mp4","webm","mkv","mov","avi"]);
const AUDIO_EXT = new Set(["mp3","wav","ogg","flac","m4a","aac"]);

let currentDir = "/sdcard";       // overwritten on init by /api/roots
let defaultRoot = "/sdcard";
let currentItems = [];
let openMenu = null;  // single floating menu element

function toast(msg, ms = 2200) {
  toastEl.textContent = msg;
  toastEl.classList.add("show");
  if (ms > 0) setTimeout(() => toastEl.classList.remove("show"), ms);
}
function hideToast() { toastEl.classList.remove("show"); }

function fmtSize(b) {
  if (!b) return "";
  const k = 1024;
  if (b < k) return b + " B";
  if (b < k*k) return (b/k).toFixed(1) + " KB";
  if (b < k*k*k) return (b/k/k).toFixed(1) + " MB";
  return (b/k/k/k).toFixed(2) + " GB";
}

function ext(name) {
  const i = name.lastIndexOf(".");
  return i < 0 ? "" : name.slice(i + 1).toLowerCase();
}

async function load(path) {
  try {
    const r = await fetch("/api/directory?path=" + encodeURIComponent(path));
    if (!r.ok) { showError(`HTTP ${r.status}: ${await r.text()}`); return; }
    const data = await r.json();
    currentDir = data.path;
    pathInput.value = data.path;
    renderList(data.items);
    viewer.innerHTML = `<div class="crumbs">${data.path}</div><div class="hint">${data.items.length} entries</div>`;
  } catch (e) {
    showError(e.message);
  }
}

function renderList(items) {
  currentItems = items;
  listEl.innerHTML = "";
  for (const it of items) {
    const row = document.createElement("div");
    row.className = "row";
    const icon = it.is_dir ? "📁" : iconFor(it.name);
    row.innerHTML = `<span class="icon">${icon}</span>
      <span class="name">${escapeHtml(it.name)}</span>
      <span class="meta">${it.is_dir ? "" : fmtSize(it.size)}</span>
      <button class="menu-btn" title="Actions">⋮</button>`;

    const fullPath = joinPath(currentDir, it.name);

    row.querySelector(".name").onclick = (e) => {
      e.stopPropagation();
      activate(row);
      if (it.is_dir) load(fullPath);
      else viewFile(fullPath, it.name);
    };
    row.querySelector(".icon").onclick = row.querySelector(".name").onclick;
    row.querySelector(".menu-btn").onclick = (e) => {
      e.stopPropagation();
      openRowMenu(e.currentTarget, it, fullPath);
    };
    // Long-press / right-click opens menu too
    row.oncontextmenu = (e) => { e.preventDefault(); openRowMenu(e.currentTarget.querySelector(".menu-btn"), it, fullPath); };
    listEl.appendChild(row);
  }
}

function activate(row) {
  [...listEl.querySelectorAll(".row.active")].forEach(r => r.classList.remove("active"));
  row.classList.add("active");
}

function openRowMenu(anchor, item, fullPath) {
  closeOpenMenu();
  const m = document.createElement("div");
  m.className = "row-menu";
  const opts = [];
  if (!item.is_dir) opts.push({ label: "Preview", action: () => { viewFile(fullPath, item.name); }});
  if (!item.is_dir) opts.push({ label: "Download", action: () => downloadFile(fullPath, item.name) });
  opts.push({ label: "Rename…", action: () => renameItem(fullPath, item.name) });
  opts.push({ label: "Copy path", action: () => copyText(fullPath, "Path copied") });
  opts.push({ label: "Show full path", action: () => showPath(fullPath) });

  for (const o of opts) {
    const li = document.createElement("div");
    li.className = "row-menu-item";
    li.textContent = o.label;
    li.onclick = (e) => { e.stopPropagation(); closeOpenMenu(); o.action(); };
    m.appendChild(li);
  }
  document.body.appendChild(m);
  const r = anchor.getBoundingClientRect();
  m.style.top = (r.bottom + 4) + "px";
  m.style.left = Math.max(8, Math.min(r.right - 160, window.innerWidth - 168)) + "px";
  openMenu = m;
  setTimeout(() => document.addEventListener("click", closeOpenMenu, { once: true }), 0);
}

function closeOpenMenu() {
  if (openMenu) { openMenu.remove(); openMenu = null; }
}

function downloadFile(path, name) {
  const a = document.createElement("a");
  a.href = "/api/file?download=1&path=" + encodeURIComponent(path);
  a.download = name;
  document.body.appendChild(a);
  a.click();
  a.remove();
}

async function renameItem(path, oldName) {
  const newName = window.prompt("New name:", oldName);
  if (!newName || newName === oldName) return;
  try {
    const r = await fetch("/api/rename", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ path, new_name: newName }),
    });
    if (!r.ok) {
      const txt = await r.text();
      toast(`Rename failed: ${r.status} ${txt.slice(0,120)}`); return;
    }
    toast("Renamed");
    load(currentDir);
  } catch (e) { toast("Rename error: " + e.message); }
}

async function copyText(text, msg) {
  try {
    await navigator.clipboard.writeText(text);
    toast(msg || "Copied");
  } catch {
    // Fallback when clipboard API unavailable (older Android browsers)
    const ta = document.createElement("textarea");
    ta.value = text; document.body.appendChild(ta);
    ta.select(); document.execCommand("copy"); ta.remove();
    toast(msg || "Copied");
  }
}

function showPath(path) {
  viewer.innerHTML = `<div class="crumbs">${escapeHtml(path)}</div>
    <pre style="user-select:all;cursor:text">${escapeHtml(path)}</pre>
    <button id="cpBtn">Copy</button>`;
  $("cpBtn").onclick = () => copyText(path, "Path copied");
}

function iconFor(name) {
  const e = ext(name);
  if (IMAGE_EXT.has(e)) return "🖼";
  if (VIDEO_EXT.has(e)) return "🎬";
  if (AUDIO_EXT.has(e)) return "🎵";
  if (e === "json") return "{ }";
  if (TEXT_EXT.has(e)) return "📄";
  return "•";
}

function joinPath(a, b) {
  if (a.endsWith("/")) return a + b;
  return a + "/" + b;
}

function parentPath(p) {
  if (!p || p === defaultRoot || p === "/sdcard" || p === "/storage" || p === "/") return p || defaultRoot;
  const idx = p.lastIndexOf("/");
  if (idx <= 0) return defaultRoot;
  const parent = p.slice(0, idx);
  return parent.startsWith("/sdcard") || parent.startsWith("/storage") || parent.startsWith("/mnt") ? parent : defaultRoot;
}

function showError(msg) {
  viewer.innerHTML = `<div class="err">${escapeHtml(msg)}</div>`;
}

function escapeHtml(s) {
  return s.replace(/[&<>"']/g, c => ({"&":"&amp;","<":"&lt;",">":"&gt;","\"":"&quot;","'":"&#39;"})[c]);
}

async function viewFile(path, name) {
  const e = ext(name);
  const url = "/api/file?path=" + encodeURIComponent(path);
  viewer.innerHTML = `<div class="crumbs">${escapeHtml(path)}</div>`;
  const wrap = document.createElement("div");
  viewer.appendChild(wrap);

  if (IMAGE_EXT.has(e)) {
    const img = document.createElement("img");
    img.src = url;
    wrap.appendChild(img);
  } else if (VIDEO_EXT.has(e)) {
    const v = document.createElement("video");
    v.src = "/api/video?path=" + encodeURIComponent(path);
    v.controls = true;
    wrap.appendChild(v);
  } else if (AUDIO_EXT.has(e)) {
    const a = document.createElement("audio");
    a.src = url; a.controls = true;
    wrap.appendChild(a);
  } else if (e === "json") {
    try {
      const r = await fetch(url);
      const txt = await r.text();
      try {
        const obj = JSON.parse(txt);
        wrap.innerHTML = `<pre>${escapeHtml(JSON.stringify(obj, null, 2))}</pre>`;
      } catch {
        wrap.innerHTML = `<pre>${escapeHtml(txt)}</pre>`;
      }
    } catch (err) { showError(err.message); }
  } else if (TEXT_EXT.has(e) || e === "") {
    try {
      const r = await fetch(url);
      const txt = await r.text();
      wrap.innerHTML = `<pre>${escapeHtml(txt)}</pre>`;
    } catch (err) { showError(err.message); }
  } else {
    wrap.innerHTML = `<div class="hint">Binary file (${e || "no extension"}) — <a href="${url}&download=1" download="${name}" style="color:#6fb1ff">download</a></div>`;
  }
}

// ---- Sequential upload with per-file progress -------------------------------
// Big multi-file uploads are bad as a single multipart POST: the server has to
// buffer everything into temp first. Posting one file at a time keeps the
// server-side temp usage bounded to the current file's size.
function uploadOne(file) {
  return new Promise((resolve) => {
    const fd = new FormData();
    fd.append("dir", currentDir);
    fd.append("overwrite", "false");
    fd.append("files", file, file.name);
    fd.append("paths", file.name);
    const xhr = new XMLHttpRequest();
    xhr.open("POST", "/api/upload");
    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable) {
        const pct = Math.round(e.loaded * 100 / e.total);
        toast(`${file.name}: ${pct}% (${fmtSize(e.loaded)} / ${fmtSize(e.total)})`, 0);
      }
    };
    xhr.onload = () => {
      let detail = xhr.responseText || "";
      try { const j = JSON.parse(detail); detail = j.skipped?.length ? `skipped: ${JSON.stringify(j.skipped)}` : "ok"; } catch {}
      resolve({ ok: xhr.status >= 200 && xhr.status < 300, status: xhr.status, detail, name: file.name });
    };
    xhr.onerror = () => resolve({ ok: false, status: 0, detail: "network error", name: file.name });
    xhr.send(fd);
  });
}

async function uploadFiles(files) {
  if (!files || !files.length) return;
  const ok = []; const failed = [];
  for (let i = 0; i < files.length; i++) {
    const f = files[i];
    toast(`Uploading ${i+1}/${files.length}: ${f.name}…`, 0);
    const res = await uploadOne(f);
    if (res.ok) ok.push(res.name); else failed.push(`${res.name}: HTTP ${res.status} ${res.detail.slice(0,80)}`);
  }
  hideToast();
  if (failed.length === 0) {
    toast(`Uploaded ${ok.length} file(s)`);
  } else {
    toast(`Done. ${ok.length} ok, ${failed.length} failed: ${failed.join(" | ")}`, 8000);
  }
  load(currentDir);
}

goBtn.onclick = () => load(pathInput.value.trim() || defaultRoot);
refreshBtn.onclick = () => load(currentDir);
upBtn.onclick = () => load(parentPath(currentDir));
pathInput.addEventListener("keydown", (e) => { if (e.key === "Enter") goBtn.click(); });
uploadInput.onchange = () => { const files = [...uploadInput.files]; uploadInput.value = ""; uploadFiles(files); };

async function init() {
  // Ask the server for the device's actual storage root so we land in the right
  // place across phone variants (/sdcard, /storage/emulated/0, /storage/self/primary, …).
  try {
    const r = await fetch("/api/roots");
    if (r.ok) {
      const data = await r.json();
      defaultRoot = data.default || "/sdcard";
    }
  } catch {}
  currentDir = defaultRoot;
  load(currentDir);
}
init();
