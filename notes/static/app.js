// Notes: Markdown with live preview, end-to-end encrypted. Each note is
// stored on the server as an encrypted blob holding {body}; titles, search
// and rendering all happen here, on the device.

import * as auth from "/auth.js";
import { encryptJson, decryptJson } from "/e2ee.js";
import { renderMarkdown, toggleTask, wrap, toggleLinePrefix, continueList, summary } from "/editor.js";

const $ = (sel) => document.querySelector(sel);
const editor = $("#editor");
const preview = $("#preview");

// Show unexpected JavaScript errors on the page (phones have no visible console).
window.addEventListener("error", (e) => showError(`Script error: ${e.message}`));
window.addEventListener("unhandledrejection", (e) => showError(`Error: ${e.reason?.message ?? e.reason}`));

function showError(message = "") {
  $("#error").textContent = message;
  clearTimeout(showError.timer);
  if (message) showError.timer = setTimeout(() => ($("#error").textContent = ""), 8000);
}

let session = null;      // { me, key }
const notes = new Map(); // id → note (decrypted), see open()
let current = null;      // the note being shown

// ---- Server ----

/// fetch wrapper: resolves with {ok, status, data}; throws only when offline.
async function request(method, path, body, { keepalive = false } = {}) {
  let res;
  try {
    res = await fetch("/api" + path, {
      method,
      keepalive,
      headers: body ? { "Content-Type": "application/json" } : {},
      body: body ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw Object.assign(new Error("You're offline."), { offline: true });
  }
  if (res.status === 401) {
    start(); // session expired: log in again
    throw new Error("Please log in.");
  }
  const data = res.status === 204 ? null : await res.json().catch(() => null);
  return { ok: res.ok, status: res.status, data };
}

async function api(method, path, body) {
  const res = await request(method, path, body);
  if (!res.ok) throw new Error(res.data?.error ?? `Request failed (${res.status})`);
  return res.data;
}

// ---- Encryption: the body is bound to the note's id ----

const context = (id) => `note:${id}`;

async function open(row) {
  const note = {
    id: row.id, version: row.version, created_at: row.created_at, updated_at: row.updated_at,
    saved: true, dirty: false,
  };
  try {
    note.body = (await decryptJson(session.key, row.data, context(row.id))).body;
  } catch {
    Object.assign(note, { body: "", unreadable: true });
  }
  return note;
}

function newNote(body = "") {
  const now = new Date().toISOString();
  const note = { id: crypto.randomUUID(), body, version: 0, created_at: now, updated_at: now, saved: false, dirty: !!body };
  notes.set(note.id, note);
  return note;
}

/// Fetch the list and merge it with what's here (edits from other devices).
async function loadNotes() {
  const rows = await api("GET", "/notes");
  const seen = new Set();
  for (const row of rows) {
    seen.add(row.id);
    const local = notes.get(row.id);
    if (local && (local.version === row.version || local.dirty)) continue; // up to date, or being edited
    const fresh = await open(row);
    if (local) Object.assign(local, fresh);
    else notes.set(row.id, fresh);
    if (local && local === current) showNote(current, { keepCursor: true });
  }
  // Deleted on another device.
  for (const [id, note] of notes) if (note.saved && !seen.has(id) && !note.dirty) notes.delete(id);
  if (current && !notes.has(current.id)) location.hash = "";
  renderList();
}

// ---- Saving: automatically, shortly after typing stops ----

let saveTimer;
function scheduleSave() {
  clearTimeout(saveTimer);
  saveTimer = setTimeout(() => save(current), 800);
}

function save(note, opts = {}) {
  if (!note?.dirty || note.unreadable || note.conflict) return Promise.resolve();
  if (note.saving) {
    note.again = true; // typed during the save: save once more afterwards
    return note.saving;
  }
  note.saving = (async () => {
    do {
      note.again = false;
      const body = note.body;
      if (!note.saved && !body.trim()) {
        note.dirty = false; // an empty new note isn't worth storing
        break;
      }
      setStatus(note, "Saving…");
      const data = await encryptJson(session.key, { body }, context(note.id));
      let res;
      try {
        res = note.saved
          ? await request("PUT", `/notes/${note.id}`, { data, version: note.version }, opts)
          : await request("POST", "/notes", { id: note.id, data }, opts);
      } catch (err) {
        setStatus(note, err.offline ? "Offline, not saved yet" : "Not saved", "error");
        return;
      }
      if (res.status === 409 && res.data?.note) return showConflict(note, res.data.note);
      if (res.status === 404 && note.saved) {
        note.saved = false; // deleted on another device: create it again
        note.again = true;
        continue;
      }
      if (!res.ok) {
        setStatus(note, "Not saved", "error");
        showError(res.data?.error ?? `Save failed (${res.status})`);
        return;
      }
      Object.assign(note, {
        saved: true, version: res.data.version, created_at: res.data.created_at, updated_at: res.data.updated_at,
      });
      if (note.body === body) note.dirty = false;
      else note.again = true;
    } while (note.again);
    setStatus(note, note.saved ? "Saved" : "");
    renderListSoon();
  })().finally(() => (note.saving = null));
  return note.saving;
}

function setStatus(note, text, kind = "") {
  if (note !== current) return;
  const el = $("#save-status");
  el.textContent = text;
  el.className = kind;
}

// Retry unsaved changes when the connection comes back, and every 15 s.
const saveAll = () => Promise.all([...notes.values()].map((n) => save(n)));
window.addEventListener("online", saveAll);
setInterval(saveAll, 15_000);

// Leaving the app (switching apps on a phone, closing the tab): save now.
document.addEventListener("visibilitychange", () => {
  if (!session) return;
  if (document.visibilityState === "hidden") {
    clearTimeout(saveTimer);
    for (const n of notes.values()) save(n, { keepalive: true });
  } else {
    loadNotes().catch(() => {}); // pick up edits made on other devices
  }
});
window.addEventListener("beforeunload", (e) => {
  if ([...notes.values()].some((n) => n.dirty && (n.saved || n.body.trim()))) e.preventDefault();
});

// ---- Edited on two devices at once ----

async function showConflict(note, row) {
  note.conflict = row;
  setStatus(note, "Not saved", "error");
  if (note === current) $("#conflict").hidden = false;
}

$("#conflict-both").onclick = async () => {
  const note = current;
  const mine = note.body;
  Object.assign(note, await open(note.conflict), { conflict: null });
  const copy = newNote(mine);
  showNote(note);
  await save(copy);
  renderList();
  showError("");
  setStatus(note, "Your version was saved as a separate note");
};

$("#conflict-theirs").onclick = async () => {
  if (!confirm("Discard your changes to this note and show the other version?")) return;
  Object.assign(current, await open(current.conflict), { conflict: null });
  showNote(current);
  renderList();
};

// ---- The list ----

const dateFormat = new Intl.DateTimeFormat(undefined, { day: "numeric", month: "short", year: "numeric" });
const timeFormat = new Intl.DateTimeFormat(undefined, { hour: "2-digit", minute: "2-digit" });
function shortDate(iso) {
  const d = new Date(iso);
  return d.toDateString() === new Date().toDateString() ? timeFormat.format(d) : dateFormat.format(d);
}

function renderList() {
  const query = $("#search").value.trim().toLowerCase();
  const shown = [...notes.values()]
    .filter((n) => n.saved || n === current)
    .filter((n) => !query || n.body.toLowerCase().includes(query))
    .sort((a, b) => b.updated_at.localeCompare(a.updated_at));

  $("#note-list").replaceChildren(...shown.map((note) => {
    const { title, snippet } = note.unreadable
      ? { title: "Can't decrypt this note", snippet: "" }
      : summary(note.body);
    const a = document.createElement("a");
    a.href = `#/${note.id}`;
    if (note === current) a.setAttribute("aria-current", "true");
    if (note.unreadable) a.classList.add("unreadable");
    const strong = document.createElement("strong");
    strong.textContent = title || "New note";
    const small = document.createElement("small");
    small.textContent = shortDate(note.updated_at) + (snippet ? "  " + snippet : "");
    a.append(strong, small);
    const li = document.createElement("li");
    li.append(a);
    return li;
  }));

  const empty = $("#list-empty");
  empty.hidden = shown.length > 0;
  empty.textContent = query ? "No matching notes." : "No notes yet.";
}

let listTimer;
function renderListSoon() {
  clearTimeout(listTimer);
  listTimer = setTimeout(renderList, 300);
}

$("#search").addEventListener("input", renderList);

// ---- Showing and editing a note ----

// The URL says which note is open (#/<id>), so Back works on phones.
window.addEventListener("hashchange", route);

function route() {
  const id = location.hash.match(/^#\/(.+)$/)?.[1];
  const next = id ? notes.get(id) : null;
  if (next && next === current) return; // already shown
  if (current && current !== next) {
    const previous = current;
    save(previous); // in the background
    if (!previous.saved && !previous.body.trim()) notes.delete(previous.id);
  }
  current = next ?? null;
  document.body.classList.toggle("show-note", !!current);
  $("#no-note").hidden = !!current;
  $("#note").hidden = !current;
  if (current) showNote(current);
  else if (id) location.hash = ""; // unknown note
  renderList();
}

function showNote(note, { keepCursor = false } = {}) {
  const { selectionStart, selectionEnd } = editor;
  editor.value = note.body;
  if (keepCursor) editor.setSelectionRange(selectionStart, selectionEnd);
  editor.readOnly = !!note.unreadable;
  $("#conflict").hidden = !note.conflict;
  setStatus(note, note.unreadable ? "Can't decrypt this note" : note.dirty ? "Not saved yet" : "");
  renderPreview();
}

editor.addEventListener("input", () => {
  if (!current || current.unreadable) return;
  current.body = editor.value;
  current.dirty = true;
  current.updated_at = new Date().toISOString();
  setStatus(current, "");
  schedulePreview();
  scheduleSave();
  renderListSoon();
});

let previewFrame;
function schedulePreview() {
  cancelAnimationFrame(previewFrame);
  previewFrame = requestAnimationFrame(renderPreview);
}

function renderPreview() {
  if (!current || mode() === "edit") return;
  preview.innerHTML = current.unreadable
    ? "<p><em>This note can't be decrypted.</em></p>"
    : renderMarkdown(current.body);
  // Checklist boxes can be ticked right in the preview.
  for (const box of preview.querySelectorAll("li > input[type=checkbox]")) box.disabled = !!current.unreadable;
}

preview.addEventListener("click", (e) => {
  const box = e.target.closest("input[type=checkbox]");
  if (!box || !current) return;
  const index = [...preview.querySelectorAll("li > input[type=checkbox]")].indexOf(box);
  const text = toggleTask(current.body, index);
  if (text === current.body) return;
  editor.value = text;
  editor.dispatchEvent(new Event("input"));
});

// Split view: scroll the preview along with the editor.
editor.addEventListener("scroll", () => {
  if (mode() !== "split") return;
  const ratio = editor.scrollTop / Math.max(1, editor.scrollHeight - editor.clientHeight);
  preview.scrollTop = ratio * (preview.scrollHeight - preview.clientHeight);
});

// ---- Edit / Split / Preview ----

const narrow = matchMedia("(max-width: 800px)");
function mode() {
  const saved = localStorage.getItem("mode") ?? (narrow.matches ? "edit" : "split");
  return saved === "split" && narrow.matches ? "edit" : saved; // no room for split on a phone
}
function applyMode() {
  const m = mode();
  $("#note").dataset.mode = m;
  for (const b of document.querySelectorAll("[data-mode]")) b.setAttribute("aria-pressed", b.dataset.mode === m);
  renderPreview();
}
for (const b of document.querySelectorAll("[data-mode]")) {
  b.onclick = () => {
    localStorage.setItem("mode", b.dataset.mode);
    applyMode();
    if (b.dataset.mode !== "preview") editor.focus();
  };
}
narrow.addEventListener("change", applyMode);

// ---- Formatting toolbar and keyboard shortcuts ----

const actions = {
  bold: () => wrap(editor, "**", "**", "bold text"),
  italic: () => wrap(editor, "*", "*", "italic text"),
  heading: () => toggleLinePrefix(editor, "## "),
  list: () => toggleLinePrefix(editor, "- "),
  task: () => toggleLinePrefix(editor, "- [ ] "),
  quote: () => toggleLinePrefix(editor, "> "),
  code: () => editor.value.slice(editor.selectionStart, editor.selectionEnd).includes("\n")
    ? wrap(editor, "```\n", "\n```", "code")
    : wrap(editor, "`", "`", "code"),
  link: () => wrap(editor, "[", "](https://)", "link text"),
};
for (const b of document.querySelectorAll("[data-md]")) {
  b.addEventListener("pointerdown", (e) => e.preventDefault()); // keep the text selection
  b.onclick = () => !editor.readOnly && actions[b.dataset.md]();
}

editor.addEventListener("keydown", (e) => {
  const mod = e.ctrlKey || e.metaKey;
  if (e.key === "Enter" && !e.shiftKey && !mod && !e.isComposing && continueList(editor)) e.preventDefault();
  else if (mod && e.key === "b") (e.preventDefault(), actions.bold());
  else if (mod && e.key === "i") (e.preventDefault(), actions.italic());
  else if (mod && e.key === "s") (e.preventDefault(), save(current));
});

// ---- Buttons ----

$("#new-note").onclick = () => {
  if (mode() === "preview") localStorage.setItem("mode", narrow.matches ? "edit" : "split");
  applyMode();
  const note = newNote();
  location.hash = `#/${note.id}`;
  route(); // now, not on "hashchange": the editor must be visible to get focus
  editor.focus();
};

$("#back").onclick = () => (location.hash = "");

$("#delete-note").onclick = async () => {
  const note = current;
  const { title } = summary(note.body);
  if (!confirm(`Delete "${title || "this note"}"?`)) return;
  try {
    if (note.saved) await api("DELETE", `/notes/${note.id}`);
  } catch (err) {
    return showError(err.message);
  }
  note.dirty = false;
  notes.delete(note.id);
  location.hash = "";
};

$("#logout").onclick = async () => {
  await saveAll();
  const unsaved = [...notes.values()].filter((n) => n.dirty && (n.saved || n.body.trim())).length;
  if (unsaved && !confirm(`${unsaved} note(s) couldn't be saved and will be lost. Log out anyway?`)) return;
  await auth.logout();
  notes.clear();
  current = null;
  history.replaceState(null, "", "/");
  start();
};

// ---- Start ----

let starting = null;
function start() {
  starting ??= showApp().finally(() => (starting = null));
  return starting;
}

async function showApp() {
  $("#app").hidden = true;
  $("#loading").hidden = true;
  session = await auth.ensureSession($("#auth-view"), "Notes");
  $("#username").textContent = session.me.username;
  notes.clear();
  await loadNotes().catch((err) => showError(err.message));
  $("#app").hidden = false;
  applyMode();
  route();
}

start().catch((err) => showError(err.message));
