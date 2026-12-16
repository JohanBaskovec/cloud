// Todo app: lists of todos with due dates, reminders and drag-and-drop
// ordering. Works offline: the todos live in IndexedDB and sync with the
// server (store.js), and a service worker keeps the app itself (sw.js).
// Everything is end-to-end encrypted; the server only sees reminder times.

import * as auth from "/auth.js";
import * as store from "/store.js";
import * as dates from "/dates.js";
import { makeSortable, dragging } from "/drag.js";
import { appLinks, closeOnBack, afterBack, afterPress } from "/apps.js";

const $ = (sel) => document.querySelector(sel);
const { DEFAULT_LIST } = store;
const DEFAULT_LIST_NAME = "Todo";

const state = {
  user: null,
  todos: [], // decrypted: { id, title, done, list, position, due, due_time, reminder, remind_at, unreadable? }
  lists: [], // { id, name, created }, the default list first
  listId: DEFAULT_LIST,
  sort: localStorage.getItem("sort") === "due" ? "due" : "manual",
};

// ---- Messages ----

function showError(err) {
  $("#error").textContent = err ? err.message : "";
}

// Show unexpected JavaScript errors on the page (phones have no visible console).
window.addEventListener("error", (e) => showError(new Error(`Script error: ${e.message}`)));
window.addEventListener("unhandledrejection", (e) =>
  showError(new Error(`Script error: ${e.reason?.message ?? e.reason}`)));

function toast(message) {
  const el = $("#toast");
  el.textContent = message;
  el.classList.add("show");
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => el.classList.remove("show"), 4000);
}

// Runs an async action and shows any error message.
async function run(action) {
  showError(null);
  try {
    await action();
  } catch (err) {
    showError(err);
  }
}

// For the push endpoints; todos and lists go through store.sync().
async function api(method, path, body) {
  let res;
  try {
    res = await fetch("/api" + path, {
      method,
      headers: body ? { "Content-Type": "application/json" } : {},
      body: body ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw Object.assign(new Error("You're offline."), { offline: true });
  }
  const data = res.status === 204 ? null : await res.json().catch(() => null);
  if (!res.ok) throw Object.assign(new Error(data?.error ?? `Request failed (${res.status})`), { status: res.status });
  return data;
}

/// Small DOM builder. Text goes in as text nodes, never as HTML, so user
/// input can't inject markup.
function h(tag, attrs = {}, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k.startsWith("on")) el.addEventListener(k.slice(2), v);
    else if (v !== false && v != null) el.setAttribute(k, v === true ? "" : v);
  }
  el.append(...children.flat().filter((c) => c != null && c !== false));
  return el;
}

// ---- Lists ----

/// The default list exists even before it has a record (it gets one when renamed).
function listsInOrder(stored) {
  const def = stored.find((l) => l.id === DEFAULT_LIST) ?? { id: DEFAULT_LIST, name: DEFAULT_LIST_NAME, created: 0 };
  const others = stored
    .filter((l) => l.id !== DEFAULT_LIST)
    .sort((a, b) => a.created - b.created || (a.id < b.id ? -1 : 1));
  return [def, ...others];
}

const currentList = () => state.lists.find((l) => l.id === state.listId) ?? state.lists[0];

/// The todos of a list. A todo whose list was deleted on another device while
/// this one was offline shows up in the default list rather than vanishing.
function todosIn(listId) {
  const known = new Set(state.lists.map((l) => l.id));
  return state.todos.filter((t) => t.list === listId || (listId === DEFAULT_LIST && !known.has(t.list)));
}

// The URL says which list is open (#list/<id>), so a notification can open it.
function readHash() {
  const [, id] = location.hash.match(/^#list\/([0-9a-f-]{36})$/) ?? [];
  state.listId = id ?? localStorage.getItem("list") ?? DEFAULT_LIST;
}
function openList(id) {
  state.listId = id;
  render();
  afterBack(() => (location.hash = `#list/${id}`)); // after closing the list dialog
}
window.addEventListener("hashchange", () => {
  readHash();
  render();
});

// ---- Order ----

const byPosition = (a, b) => a.position - b.position || (a.id < b.id ? -1 : 1);

/// Overdue first, then by due date and time; todos without a date last.
function byDue(a, b) {
  const ka = dates.dueKey(a);
  const kb = dates.dueKey(b);
  if (ka === kb) return byPosition(a, b);
  if (!ka || !kb) return ka ? -1 : 1;
  return ka < kb ? -1 : 1;
}

/// Open todos first, in the chosen order, then the done ones.
function sortTodos(todos) {
  const order = state.sort === "due" ? byDue : byPosition;
  return [...todos].sort((a, b) => a.done - b.done || order(a, b));
}

/// A position between two others (either may be missing), or null when
/// floating-point numbers can't split the gap any more.
function between(above, below) {
  if (above == null && below == null) return 0;
  if (above == null) return below - 1;
  if (below == null) return above + 1;
  const middle = (above + below) / 2;
  return middle > above && middle < below ? middle : null;
}

/// New and moved-in todos go on top of the list.
function topPosition(listId) {
  const positions = todosIn(listId).map((t) => t.position);
  return positions.length ? Math.min(...positions) - 1 : 0;
}

/// After a drag: give the moved todo a position between its new neighbours'.
/// Only that todo changes (so only it syncs), except when there's no room
/// left between them (many moves to the same spot, or two devices adding a
/// todo at the same time): then the whole list is renumbered.
async function moveTodo(orderedIds, movedId) {
  const byId = new Map(state.todos.map((t) => [t.id, t]));
  const i = orderedIds.indexOf(movedId);
  const position = between(byId.get(orderedIds[i - 1])?.position, byId.get(orderedIds[i + 1])?.position);
  let changes;
  if (position !== null) {
    changes = [{ ...byId.get(movedId), position }];
  } else {
    const rest = sortTodos(todosIn(currentList().id)).filter((t) => !orderedIds.includes(t.id));
    changes = [...orderedIds.map((id) => byId.get(id)), ...rest]
      .map((t, n) => ({ ...t, position: n }))
      .filter((t) => t.position !== byId.get(t.id).position);
  }
  // Show the new order at once; the save re-renders from the database after.
  for (const c of changes) byId.get(c.id).position = c.position;
  render();
  await store.save({ todos: changes });
}

makeSortable($("#todos"), {
  onMove: (ids, movedId) => run(() => moveTodo(ids, movedId)),
  onEnd: () => render(),
});

// ---- Rendering ----

let inlineEditing = false;

function render() {
  if (!state.user || !state.lists.length) return; // not loaded yet
  // Re-rendering would cancel a drag or a rename in progress; they render when done.
  if (dragging() || inlineEditing) return;
  // The open list, or the default one if it's gone (deleted on another device)
  // or not loaded yet (just created): state.listId is kept for the latter.
  const list = currentList();
  if (list.id === state.listId) localStorage.setItem("list", list.id);
  $("#list-title").textContent = list.name;
  $("#sort").value = state.sort;
  renderListTabs();

  // Keep the keyboard focus on a reordered todo's handle.
  const focused = document.activeElement?.matches?.("#todos .handle")
    ? document.activeElement.closest("li").dataset.id : null;
  const todos = sortTodos(todosIn(list.id));
  $("#todos").replaceChildren(...todos.map(todoItem));
  $("#empty").hidden = todos.length > 0;
  if (focused) $(`#todos li[data-id="${focused}"] .handle`)?.focus();
}

function renderListTabs() {
  const now = new Date();
  const tabs = state.lists.map((list) => {
    const open = todosIn(list.id).filter((t) => !t.done);
    const overdue = open.some((t) => dates.dueLabel(t, now)?.state === "overdue");
    return h("button", {
      type: "button",
      class: "list-tab",
      "aria-current": list.id === currentList().id ? "page" : null,
      title: list.id === currentList().id ? "Tap again to rename" : null,
      // Tapping the open list's tab renames it.
      onclick: () => (list.id === currentList().id ? openListDialog(list) : openList(list.id)),
    },
    h("span", { class: "list-name" }, list.name),
    open.length > 0 && h("span", { class: overdue ? "count overdue" : "count" },
      String(open.length), overdue && h("span", { class: "visually-hidden" }, ", some overdue")));
  });
  tabs.push(h("button", { type: "button", id: "new-list", class: "list-tab add", onclick: () => openListDialog(null) },
    "+ New list"));
  $("#lists").replaceChildren(...tabs);
}

function todoItem(todo) {
  const li = h("li", { class: "todo", "data-id": todo.id });
  li.classList.toggle("done", todo.done);
  li.classList.toggle("unreadable", !!todo.unreadable);

  const movable = state.sort === "manual" && !todo.done && !todo.unreadable;
  const handle = movable
    ? h("button", { type: "button", class: "handle", "aria-label": `Move: ${todo.title}`,
      title: "Drag to reorder, or use the arrow keys" }, "⠿")
    : h("span", { class: "handle-space" });

  const checkbox = h("input", { type: "checkbox", "aria-label": `Done: ${todo.title}` });
  checkbox.checked = todo.done;
  checkbox.disabled = !!todo.unreadable;
  checkbox.onchange = () => run(() => saveTodo({ ...todo, done: checkbox.checked }));

  const title = h("span", { class: "title" }, todo.title);
  if (!todo.unreadable) title.ondblclick = () => editTitle(title, todo);

  const label = dates.dueLabel(todo);
  const due = label && h("span", { class: `due ${label.state}` }, label.text,
    todo.reminder != null && !todo.done && [
      h("span", { "aria-hidden": "true" }, " 🔔"),
      h("span", { class: "visually-hidden" }, ", reminder set"),
    ]);

  const edit = h("button", { type: "button", class: "icon edit", "aria-label": "Edit",
    title: "Edit: due date, reminder, list", onclick: () => openEditor(todo) }, "✎");
  edit.hidden = !!todo.unreadable;
  const del = h("button", { type: "button", class: "icon delete", "aria-label": "Delete", title: "Delete",
    onclick: () => run(() => store.deleteTodo(todo.id)) }, "✕");

  li.append(handle, checkbox, h("div", { class: "text" }, title, due), edit, del);
  return li;
}

async function reload() {
  const [todos, lists] = await Promise.all([store.allTodos(), store.allLists()]);
  state.todos = todos;
  state.lists = listsInOrder(lists);
  render();
}
store.bus.addEventListener("change", () => afterPress(reload));
setInterval(() => afterPress(render), 60_000); // "Today 14:00" becomes overdue as time passes

// ---- Editing ----

/// Save a todo, working out when to send its reminder (the server only gets that time).
function saveTodo(todo) {
  const old = state.todos.find((t) => t.id === todo.id);
  return store.saveTodo({ ...todo, remind_at: dates.remindAt(todo, old?.remind_at ?? null) });
}

$("#new-todo").onsubmit = (e) => {
  e.preventDefault();
  const input = e.target.elements.title;
  run(async () => {
    const title = input.value.trim();
    if (!title) throw new Error("Type something to add first.");
    input.value = "";
    const listId = currentList().id;
    await saveTodo({
      id: crypto.randomUUID(), title, done: false, list: listId, position: topPosition(listId),
      due: null, due_time: null, reminder: null,
    });
  });
};

// Double-click (or double-tap) a title to rename it in place.
function editTitle(title, todo) {
  const input = h("input", { type: "text", maxlength: "500", "aria-label": "Title" });
  input.value = todo.title;
  title.replaceWith(input);
  input.focus();
  inlineEditing = true;

  let finished = false;
  const finish = (keep) => run(async () => {
    if (finished) return;
    finished = true;
    inlineEditing = false;
    if (reloadAfterEdit) setTimeout(() => location.reload(), 500); // a new version, after saving
    const value = input.value.trim();
    if (keep && value && value !== todo.title) {
      title.textContent = value;
      input.replaceWith(title);
      await saveTodo({ ...todo, title: value });
    } else {
      input.replaceWith(title);
      render(); // anything that changed meanwhile
    }
  });
  input.onkeydown = (e) => {
    if (e.key === "Enter") finish(true);
    if (e.key === "Escape") finish(false);
  };
  input.onblur = () => finish(true);
}

// The editor dialog: title, due date and time, reminder, list.
const editor = $("#editor");
closeOnBack(editor);
const form = $("#editor-form");
const field = (name) => form.elements[name];
field("reminder").append(...dates.REMINDERS.map(([value, label]) => new Option(label, value)));
let editing = null;
let reloadAfterEdit = false;

function openEditor(todo) {
  editing = todo;
  field("title").value = todo.title;
  field("due").value = todo.due ?? "";
  field("due_time").value = todo.due_time ?? "";
  field("reminder").value = todo.reminder ?? "";
  field("list").replaceChildren(...state.lists.map((l) => new Option(l.name, l.id)));
  field("list").value = state.lists.some((l) => l.id === todo.list) ? todo.list : DEFAULT_LIST;
  $("#editor-error").textContent = "";
  updateDueFields();
  editor.showModal();
}

// A time and a reminder only make sense with a due date.
function updateDueFields() {
  const hasDue = !!field("due").value;
  field("due_time").disabled = field("reminder").disabled = !hasDue;
  $("#clear-due").hidden = !hasDue;
  $("#reminder-hint").textContent = hasDue && !field("due_time").value && field("reminder").value !== ""
    ? "Without a time, reminders count from 9:00 on the due day." : "";
}
for (const name of ["due", "due_time", "reminder"]) {
  field(name).addEventListener("input", updateDueFields);
  field(name).addEventListener("change", updateDueFields);
}
$("#clear-due").onclick = () => {
  field("due").value = field("due_time").value = field("reminder").value = "";
  updateDueFields();
};

form.addEventListener("submit", async (e) => {
  e.preventDefault();
  const title = field("title").value.trim();
  if (!title) return void ($("#editor-error").textContent = "Please enter a title.");
  const due = field("due").value || null;
  const reminder = due && field("reminder").value !== "" ? Number(field("reminder").value) : null;
  const todo = {
    ...editing, title, due, due_time: (due && field("due_time").value) || null, reminder, list: field("list").value,
  };
  if (todo.list !== editing.list) todo.position = topPosition(todo.list);
  editor.close();
  await run(() => saveTodo(todo));
  if (reminder !== null && !(await pushEnabledHere())) {
    toast("To get this reminder, turn on notifications in the ⋮ menu.");
  }
});

$("#delete-todo").onclick = () => {
  const { id } = editing;
  editor.close();
  run(() => store.deleteTodo(id));
};
$("#cancel-todo").onclick = () => editor.close();
editor.addEventListener("close", () => reloadAfterEdit && afterBack(() => location.reload()));

// The list dialog: new list, rename, delete.
const listDialog = $("#list-dialog");
closeOnBack(listDialog);
const listForm = $("#list-form");
let editingList = null;

function openListDialog(list) {
  editingList = list;
  $("#list-heading").textContent = list ? "Rename list" : "New list";
  listForm.elements.name.value = list?.name ?? "";
  $("#delete-list").hidden = !list || list.id === DEFAULT_LIST; // the default list stays
  $("#list-error").textContent = "";
  listDialog.showModal();
}
$("#list-edit").onclick = () => openListDialog(currentList());
$("#cancel-list").onclick = () => listDialog.close();

listForm.addEventListener("submit", async (e) => {
  e.preventDefault();
  const name = listForm.elements.name.value.trim();
  if (!name) return void ($("#list-error").textContent = "Please enter a name.");
  const isNew = !editingList;
  const list = isNew ? { id: crypto.randomUUID(), name, created: Date.now() } : { ...editingList, name };
  listDialog.close();
  if (isNew) {
    // Open it at once: what's typed next goes in it, even before it's saved.
    state.lists = listsInOrder([...state.lists, list]);
    openList(list.id);
  }
  await run(() => store.save({ lists: [list] }));
});

$("#delete-list").onclick = () => {
  const list = editingList;
  const todos = state.todos.filter((t) => t.list === list.id);
  const what = todos.length ? ` and its ${todos.length} todo${todos.length > 1 ? "s" : ""}` : "";
  if (!confirm(`Delete the list “${list.name}”${what}?`)) return;
  listDialog.close();
  openList(DEFAULT_LIST);
  run(() => store.deleteList(list, todos));
};

$("#sort").onchange = () => {
  state.sort = $("#sort").value;
  localStorage.setItem("sort", state.sort);
  render();
};

// ---- Sync status ----

function formatTime(d) {
  return new Intl.DateTimeFormat(undefined, { hour: "numeric", minute: "2-digit" }).format(d);
}

function showSyncStatus() {
  const { state: s, pending, lastSync } = store.status;
  const text = {
    offline: pending ? `Offline · ${pending} to sync` : "Offline",
    syncing: "Syncing…",
    pending: `${pending} to sync`,
    error: "Sync error",
    auth: "Logged out",
  }[s] ?? "";
  const el = $("#sync-status");
  el.textContent = text;
  el.className = s;
  el.title = s === "error" ? store.status.error : "";
  $("#menu-sync").textContent = lastSync
    ? `Last synced ${formatTime(lastSync)}`
    : s === "offline" ? "Offline: changes are saved on this device." : "";
}
store.bus.addEventListener("status", showSyncStatus);

// ---- Menu: sync, notifications, install, logout ----

const menu = $("#menu");
closeOnBack(menu);
$("#menu-apps").append(appLinks("todo"));
$("#menu-button").onclick = () => {
  showSyncStatus();
  showNotificationStatus();
  showInstallHint();
  menu.showModal();
};
$("#menu-close").onclick = () => menu.close();
$("#sync-now").onclick = () => store.sync();

const pushSupported = () => "serviceWorker" in navigator && "PushManager" in window && "Notification" in window;

// null if unsupported, or if the browser's push service can't be reached.
async function currentSubscription() {
  try {
    if (!pushSupported()) return null;
    const reg = await navigator.serviceWorker.getRegistration();
    return (await reg?.pushManager.getSubscription()) ?? null;
  } catch (err) {
    console.warn("push subscription unavailable:", err);
    return null;
  }
}

async function pushEnabledHere() {
  return pushSupported() && Notification.permission === "granted" && !!(await currentSubscription());
}

async function showNotificationStatus() {
  const status = $("#notif-status");
  const enable = $("#notif-enable");
  const test = $("#notif-test");
  enable.hidden = test.hidden = true;
  if (!pushSupported()) {
    status.textContent = "This browser can't show notifications. On iPhone, install the app to the home screen first.";
  } else if (Notification.permission === "denied") {
    status.textContent = "Notifications are blocked for this site. Allow them in the browser's site settings.";
  } else if (await pushEnabledHere()) {
    status.textContent = "Notifications are on for this device.";
    test.hidden = false;
  } else {
    status.textContent = "Reminders are sent as notifications to each device where you turn them on.";
    enable.hidden = false;
  }
}

function base64UrlToBytes(s) {
  const bin = atob(s.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat((4 - (s.length % 4)) % 4));
  return Uint8Array.from(bin, (c) => c.charCodeAt(0));
}

$("#notif-enable").onclick = async () => {
  try {
    if ((await Notification.requestPermission()) !== "granted") {
      toast("Notifications weren't allowed.");
    } else {
      const reg = await navigator.serviceWorker.ready;
      const { key } = await api("GET", "/push/key");
      const sub = (await reg.pushManager.getSubscription())
        ?? (await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: base64UrlToBytes(key) }));
      await api("POST", "/push/subscribe", sub.toJSON());
      toast("Notifications are on.");
    }
  } catch (err) {
    toast(`Couldn't turn on notifications: ${err.message}`);
  }
  showNotificationStatus();
};

$("#notif-test").onclick = async () => {
  try {
    const { delivered } = await api("POST", "/push/test");
    toast(delivered ? "Test sent. It should arrive in a few seconds." : "No device accepted the notification.");
  } catch (err) {
    toast(err.message);
  }
};

// Re-register this device's subscription on every start, in case the server
// lost it or another user logged in on this device.
async function refreshPushSubscription() {
  try {
    if (pushSupported() && Notification.permission === "granted") {
      const sub = await currentSubscription();
      if (sub) await api("POST", "/push/subscribe", sub.toJSON());
    }
  } catch { /* offline: next start */ }
}

let installPrompt = null;
window.addEventListener("beforeinstallprompt", (e) => {
  e.preventDefault(); // show our own button instead of the browser's banner
  installPrompt = e;
});
function showInstallHint() {
  const installed = matchMedia("(display-mode: standalone)").matches;
  $("#install").hidden = installed || !installPrompt;
  $("#install-hint").textContent = installed
    ? "Installed. Works offline; changes sync when you're online."
    : installPrompt ? "" : "To install: browser menu → Install / Add to home screen.";
}
$("#install").onclick = async () => {
  await installPrompt?.prompt();
  installPrompt = null;
  showInstallHint();
};

$("#logout").onclick = async () => {
  const pending = await store.pendingCount();
  if (pending && !confirm(`${pending} change(s) haven't reached the server yet and will be lost. Log out anyway?`)) return;
  // Each step separately: a failing one must not skip the others.
  const sub = await currentSubscription();
  if (sub) {
    await api("POST", "/push/unsubscribe", { endpoint: sub.endpoint }).catch(() => {});
    await sub.unsubscribe().catch(() => {});
  }
  await auth.logout(); // ends the session for all apps, forgets the key here
  await store.clearAll();
  state.user = null;
  state.todos = state.lists = [];
  $("#todos").replaceChildren();
  menu.close();
  showLogin();
};

// ---- Login (shared with the other apps, see /auth.js) ----

let loggingIn = null;
function showLogin() {
  loggingIn ??= (async () => {
    $("#todo-view").hidden = true;
    $("#loading").hidden = true;
    await loggedIn(await auth.ensureSession($("#auth-view"), "Todo"));
  })().finally(() => (loggingIn = null));
  return loggingIn;
}

store.bus.addEventListener("auth-required", sessionEnded);

/// No longer logged in (logged out in another app, or the session expired):
/// hide the todos and forget this device's copy, like logging out. Except
/// changes not yet on the server: those stay until the same account logs in
/// again (another account's login clears them, see loggedIn).
async function sessionEnded() {
  $("#todo-view").hidden = true;
  state.user = null;
  state.todos = state.lists = [];
  if (!(await store.pendingCount())) await store.clearAll();
  return showLogin(); // also forgets the key (auth.ensureSession)
}

async function loggedIn({ me, key }) {
  const previous = await store.getMeta("user");
  if (previous && previous.id !== me.id) await store.clearAll(); // another account's data
  await store.setMeta("user", { id: me.id, username: me.username });
  start(me, key);
}

let started = false;
function start(user, key) {
  state.user = user;
  store.setKey(key);
  $("#loading").hidden = true;
  $("#auth-view").hidden = true;
  $("#todo-view").hidden = false;
  $("#username").textContent = user.username;
  showError(null);
  readHash();
  reload();
  if (started) return void store.sync();
  started = true;
  store.startAutoSync();
  refreshPushSubscription();
}

// ---- Start-up ----

function registerServiceWorker() {
  if (!("serviceWorker" in navigator)) return;
  navigator.serviceWorker.register("/sw.js");
  // A new version was installed: reload to use it (after any edit in progress).
  const hadController = !!navigator.serviceWorker.controller;
  navigator.serviceWorker.addEventListener("controllerchange", () => {
    if (!hadController) return;
    if (editor.open || inlineEditing) reloadAfterEdit = true;
    else location.reload();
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
boot().catch(showError);
