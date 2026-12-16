// Notes: Markdown with live preview, end-to-end encrypted, offline-first.
// The notes live on this device (store.js: IndexedDB, synced with the
// server); the server only stores each note as an encrypted blob of
// {body, pinned, tags}. Titles, search, tags and rendering all happen here.

import * as auth from "/auth.js";
import * as store from "/store.js";
import { appLinks, afterPress } from "/apps.js";
import { renderMarkdown, toggleTask, wrap, toggleLinePrefix, continueList, summary } from "/editor.js";
import { isEmpty, normalizeTag, hasTag, uniqueTags, allTags, matches, byPinnedThenRecent } from "/model.js";

const $ = (sel) => document.querySelector(sel);
const editor = $("#editor");
const preview = $("#preview");

// Show unexpected JavaScript errors on the page (phones have no visible console).
window.addEventListener("error", (e) => showError(`Script error: ${e.message}`));
window.addEventListener("unhandledrejection", (e) => showError(`Error: ${e.reason?.message ?? e.reason}`));

function showError(message = "") {
  flash($("#error"), message);
}
function toast(message) {
  flash($("#toast"), message);
}
function flash(el, message) {
  el.textContent = message;
  clearTimeout(el.timer);
  if (message) el.timer = setTimeout(() => (el.textContent = ""), 8000);
}

const notes = new Map();  // id → note: this device's copy (see store.js), plus new notes not yet stored
let currentId = null;     // the note being shown
let activeTag = null;     // list filtered by this tag

const current = () => (currentId ? notes.get(currentId) : null);

function newNote() {
  const now = new Date().toISOString();
  const note = { id: crypto.randomUUID(), body: "", pinned: false, tags: [], version: 0, generation: 0, created_at: now, updated_at: now };
  notes.set(note.id, note);
  return note;
}

// ---- Editing: every change goes straight to this device's database ----

const unsaved = new Map(); // id → {count, patch}: edits still being written to the database

/// Apply `patch` (body, pinned or tags) to `note` and store it; store.js
/// sends it to the server shortly after.
function edit(note, patch) {
  if (note.unreadable) return;
  Object.assign(note, patch, { updated_at: new Date().toISOString() });
  const writing = unsaved.get(note.id) ?? { count: 0, patch: {} };
  writing.count += 1;
  Object.assign(writing.patch, patch);
  unsaved.set(note.id, writing);
  store.saveNote(note, patch).finally(() => {
    if (--writing.count === 0) unsaved.delete(note.id);
  });
  if (note.id === currentId) showSaveStatus(note);
  renderListSoon();
}

// The database tells what changed: edits saved here, other devices' changes,
// conflicts, merges.
store.bus.addEventListener("change", (e) => {
  const { put, removed } = e.detail;
  for (const record of put) {
    const shown = notes.get(record.id);
    const replaced = !shown || shown.generation !== record.generation;
    // While typing, the editor is ahead of the database: keep what's typed.
    if (record.id === currentId && !replaced) record.body = editor.value;
    // Same for the pin and tags: this may be the result of an earlier edit,
    // without the ones still being written.
    const { body: _, ...newer } = unsaved.get(record.id)?.patch ?? {};
    Object.assign(record, newer);
    notes.set(record.id, record);
    if (record.id === currentId) showNote(record, { keepCursor: true, refill: replaced });
  }
  for (const id of removed) {
    notes.delete(id);
    if (id === currentId) location.hash = "";
  }
  renderListSoon();
});

store.bus.addEventListener("status", () => {
  showSyncStatus();
  if (current()) showSaveStatus(current());
});
store.bus.addEventListener("notice", (e) => toast(e.detail));

function showSyncStatus() {
  const { state, pending } = store.status;
  const text = {
    offline: pending ? `Offline · ${pending} to sync` : "Offline",
    syncing: pending ? "Syncing…" : "",
    pending: `${pending} to sync`,
    error: "Sync error",
    auth: "Logged out",
  }[state] ?? "";
  const el = $("#sync-status");
  el.textContent = text;
  el.className = state;
  el.title = state === "error" ? store.status.error : "";
}

/// "Saved" only once the server has it; otherwise it's on this device.
function showSaveStatus(note) {
  let text = "";
  let kind = "";
  if (note.unreadable) text = "Can't decrypt this note";
  else if (note.conflict) [text, kind] = ["Not saved", "error"];
  else if (store.isPending(note.id)) {
    text = {
      offline: "Offline: saved on this device",
      error: "Saved on this device only",
      auth: "Saved on this device only",
    }[store.status.state] ?? "Saving…";
    if (store.status.state === "error") kind = "error";
  } else if (note.version > 0) text = "Saved";
  const el = $("#save-status");
  el.textContent = text;
  el.className = kind;
}

// ---- Edited on two devices at once ----

$("#conflict-both").onclick = async () => {
  const result = await store.resolveConflict(currentId, true);
  if (result) toast("Your version was saved as a separate note.");
};

$("#conflict-theirs").onclick = async () => {
  if (!confirm("Discard your changes to this note and show the other version?")) return;
  await store.resolveConflict(currentId, false);
};

// ---- The list ----

const dateFormat = new Intl.DateTimeFormat(undefined, { day: "numeric", month: "short", year: "numeric" });
const timeFormat = new Intl.DateTimeFormat(undefined, { hour: "2-digit", minute: "2-digit" });
function shortDate(iso) {
  const d = new Date(iso);
  return d.toDateString() === new Date().toDateString() ? timeFormat.format(d) : dateFormat.format(d);
}

function h(tag, attrs = {}, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k.startsWith("on")) el.addEventListener(k.slice(2), v);
    else if (v !== false && v != null) el.setAttribute(k, v === true ? "" : v);
  }
  el.append(...children.flat().filter((c) => c != null && c !== false));
  return el;
}

/// An icon with a text for screen readers.
const badge = (icon, label, className) =>
  h("span", { class: className }, h("span", { "aria-hidden": "true" }, icon), h("span", { class: "visually-hidden" }, label));

function visibleNotes() {
  const query = $("#search").value.trim();
  return [...notes.values()]
    .filter((n) => !(n.version === 0 && isEmpty(n)) || n.id === currentId) // empty new notes aren't kept
    .filter((n) => !activeTag || hasTag(n.tags, activeTag))
    .filter((n) => !query || matches(n, query))
    .sort(byPinnedThenRecent);
}

function renderList() {
  const tags = allTags([...notes.values()]);
  if (activeTag && !hasTag(tags, activeTag)) activeTag = null; // its last note lost it
  const shown = visibleNotes();
  $("#note-list").replaceChildren(...shown.map(listItem));
  const empty = $("#list-empty");
  empty.hidden = shown.length > 0;
  empty.textContent = $("#search").value.trim() || activeTag ? "No matching notes." : "No notes yet.";
  renderTagFilter(tags);
}

function listItem(note) {
  const { title, snippet } = note.unreadable ? { title: "Can't decrypt this note", snippet: "" } : summary(note.body);
  const link = h("a", { href: `#/${note.id}`, class: note.unreadable ? "unreadable" : null, "aria-current": note.id === currentId ? "true" : null },
    h("span", { class: "title" },
      note.conflict && badge("⚠", "Conflict: ", "conflict-mark"),
      note.pinned && badge("📌", "Pinned: ", "pin-mark"),
      h("strong", {}, title || "New note")),
    h("small", {}, shortDate(note.updated_at) + (snippet ? "  " + snippet : "")));
  const tags = note.tags.length > 0 && h("div", { class: "tags" }, note.tags.map(tagButton));
  return h("li", { class: note.pinned ? "pinned" : null }, link, tags);
}

/// Tapping a tag (in the list or the filter row) shows only the notes with it.
function tagButton(tag) {
  const active = activeTag !== null && hasTag([activeTag], tag);
  return h("button", {
    class: "tag", "aria-pressed": String(active), title: active ? "Show all notes" : `Show only notes tagged #${tag}`,
    onclick: () => filterByTag(active ? null : tag),
  }, `#${tag}`);
}

function filterByTag(tag) {
  activeTag = tag;
  renderList();
}

function renderTagFilter(tags) {
  const row = $("#tag-filter");
  row.hidden = tags.length === 0;
  row.replaceChildren(...tags.map(tagButton));
  $("#all-tags").replaceChildren(...tags.map((t) => h("option", { value: t })));
}

let listTimer;
function renderListSoon() {
  clearTimeout(listTimer);
  listTimer = setTimeout(() => afterPress(renderList), 300);
}

$("#search").addEventListener("input", renderList);

// ---- Showing and editing a note ----

// The URL says which note is open (#/<id>), so Back works on phones.
window.addEventListener("hashchange", route);

function route() {
  const id = location.hash.match(/^#\/(.+)$/)?.[1];
  const next = id && notes.has(id) ? id : null;
  if (next && next === currentId) return; // already shown
  if (currentId && currentId !== next) leave(current());
  currentId = next;
  document.body.classList.toggle("show-note", !!next);
  $("#no-note").hidden = !!next;
  $("#note").hidden = !next;
  if (next) showNote(current(), { refill: true });
  else if (id) location.hash = ""; // unknown note
  renderList();
}

/// A new note left empty isn't kept.
function leave(note) {
  if (note && note.version === 0 && isEmpty(note)) {
    notes.delete(note.id);
    store.deleteNote(note.id);
  }
}

/// Show `note`; `refill` replaces the editor's text (another note, or this
/// one changed elsewhere), otherwise only the rest is updated.
function showNote(note, { keepCursor = false, refill = true } = {}) {
  if (refill) {
    const { selectionStart, selectionEnd } = editor;
    editor.value = note.body;
    if (keepCursor) editor.setSelectionRange(selectionStart, selectionEnd);
    renderPreview();
  }
  editor.readOnly = !!note.unreadable;
  $("#conflict").hidden = !note.conflict;
  const pin = $("#pin-note");
  pin.setAttribute("aria-pressed", String(note.pinned));
  pin.disabled = $("#tag-input").disabled = !!note.unreadable;
  renderNoteTags(note);
  showSaveStatus(note);
}

editor.addEventListener("input", () => {
  const note = current();
  if (!note || note.unreadable) return;
  edit(note, { body: editor.value });
  schedulePreview();
});

let previewFrame;
function schedulePreview() {
  cancelAnimationFrame(previewFrame);
  previewFrame = requestAnimationFrame(renderPreview);
}

function renderPreview() {
  const note = current();
  if (!note || mode() === "edit") return;
  preview.innerHTML = note.unreadable
    ? "<p><em>This note can't be decrypted.</em></p>"
    : renderMarkdown(note.body);
  // Checklist boxes can be ticked right in the preview.
  for (const box of preview.querySelectorAll("li > input[type=checkbox]")) box.disabled = !!note.unreadable;
}

preview.addEventListener("click", (e) => {
  const box = e.target.closest("input[type=checkbox]");
  const note = current();
  if (!box || !note) return;
  const index = [...preview.querySelectorAll("li > input[type=checkbox]")].indexOf(box);
  const text = toggleTask(note.body, index);
  if (text === note.body) return;
  editor.value = text;
  editor.dispatchEvent(new Event("input"));
});

// Split view: scroll the preview along with the editor.
editor.addEventListener("scroll", () => {
  if (mode() !== "split") return;
  const ratio = editor.scrollTop / Math.max(1, editor.scrollHeight - editor.clientHeight);
  preview.scrollTop = ratio * (preview.scrollHeight - preview.clientHeight);
});

// ---- Pin and tags ----

$("#pin-note").onclick = () => {
  const note = current();
  if (!note) return;
  edit(note, { pinned: !note.pinned });
  showNote(note, { refill: false });
  renderList();
};

function renderNoteTags(note) {
  $("#note-tags").replaceChildren(...note.tags.map((tag) =>
    h("li", { class: "tag" }, `#${tag}`,
      !note.unreadable && h("button", {
        class: "remove", "aria-label": `Remove tag ${tag}`, title: "Remove tag",
        onclick: () => {
          edit(note, { tags: note.tags.filter((t) => t !== tag) });
          showNote(note, { refill: false });
          $("#tag-input").focus();
        },
      }, "×"))));
}

function addTags(text) {
  const note = current();
  if (!note) return;
  const added = text.split(",").map(normalizeTag).filter((t) => t && !hasTag(note.tags, t));
  if (added.length === 0) return;
  edit(note, { tags: uniqueTags([...note.tags, ...added]) });
  showNote(note, { refill: false });
}

const tagInput = $("#tag-input");
tagInput.addEventListener("keydown", (e) => {
  if (e.key !== "Enter" || e.isComposing) return;
  e.preventDefault();
  addTags(tagInput.value);
  tagInput.value = "";
});
// A comma ends a tag too (phone keyboards don't always send Enter as a key).
tagInput.addEventListener("input", () => {
  const i = tagInput.value.lastIndexOf(",");
  if (i === -1) return;
  addTags(tagInput.value.slice(0, i));
  tagInput.value = tagInput.value.slice(i + 1);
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
  else if (mod && e.key === "s") (e.preventDefault(), store.sync()); // already saved here: send now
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
  const note = current();
  const { title } = summary(note.body);
  if (!confirm(`Delete "${title || "this note"}"?`)) return;
  notes.delete(note.id);
  location.hash = "";
  await store.deleteNote(note.id); // works offline: sent with the next sync
};

$("#app-switch").append(appLinks("notes")); // switch to the other apps

$("#logout").onclick = async () => {
  await store.sync();
  const pending = await store.pendingCount();
  if (pending && !confirm(`${pending} note(s) haven't reached the server yet and will be lost. Log out anyway?`)) return;
  await auth.logout(); // ends the session for all apps, forgets the key here
  await store.clearAll();
  showLogin();
};

// ---- Login (shared with the other apps, see /auth.js) ----

let loggingIn = null;
function showLogin() {
  loggingIn ??= (async () => {
    store.setKey(null); // no syncing while logged out
    notes.clear();
    currentId = null;
    history.replaceState(null, "", "/");
    $("#app").hidden = true;
    $("#loading").hidden = true;
    await loggedIn(await auth.ensureSession($("#auth-view"), "Notes"));
  })().finally(() => (loggingIn = null));
  return loggingIn;
}

store.bus.addEventListener("auth-required", sessionEnded);

/// No longer logged in (logged out in another app, or the session expired):
/// hide the notes and forget this device's copy of them, like logging out.
/// Except changes not yet on the server: those stay until the same account
/// logs in again (another account's login clears them, see loggedIn).
async function sessionEnded() {
  $("#app").hidden = true;
  if (!(await store.pendingCount())) await store.clearAll();
  return showLogin(); // also forgets the key (auth.ensureSession)
}

async function loggedIn({ me, key }) {
  const previous = await store.getMeta("user");
  if (previous && previous.id !== me.id) await store.clearAll(); // another account's notes
  await store.setMeta("user", { id: me.id, username: me.username });
  await start(me, key);
}

let started = false;
async function start(me, key) {
  store.setKey(key);
  $("#username").textContent = me.username;
  notes.clear();
  for (const note of await store.allNotes()) notes.set(note.id, note);
  $("#loading").hidden = true;
  $("#app").hidden = false;
  applyMode();
  route();
  showSyncStatus();
  if (started) return void store.sync();
  started = true;
  store.startAutoSync();
}

// ---- Start-up ----

function registerServiceWorker() {
  if (!("serviceWorker" in navigator)) return;
  navigator.serviceWorker.register("/sw.js");
  // A new version was installed: reload to use it. Everything typed is
  // already stored, but don't pull the text away while a note is open:
  // wait until the app is in the background.
  const hadController = !!navigator.serviceWorker.controller;
  navigator.serviceWorker.addEventListener("controllerchange", () => {
    if (!hadController) return;
    if (!currentId || document.visibilityState === "hidden") return location.reload();
    document.addEventListener("visibilitychange", () => location.reload(), { once: true });
  });
}

async function boot() {
  registerServiceWorker();
  // Unlocked before on this device. If the server can be reached, first make
  // sure the session is still valid (logging out in another app ends it);
  // offline, the cached session is used, and sync checks later.
  const session = await auth.cachedSession();
  if (!session) return showLogin();
  if ((await auth.sessionStillValid(session)) === false) return sessionEnded();
  return loggedIn(session);
}
boot().catch((err) => showError(err.message));
