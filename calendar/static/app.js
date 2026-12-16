import * as auth from "/auth.js";
import * as store from "/store.js";
import * as v from "/views.js";
import { expandAll } from "/recurrence.js";
import * as series from "/series.js";
import { appLinks, closeOnBack, afterBack, afterPress } from "/apps.js";

const $ = (sel) => document.querySelector(sel);
const viewRoot = $("#view");
const editor = $("#editor");
const form = $("#editor-form");
const menu = $("#menu");
$("#menu-apps").append(appLinks("calendar")); // switch to the other apps
const scopeDialog = $("#scope");
for (const dialog of [editor, menu, scopeDialog]) closeOnBack(dialog);

const state = { view: "week", date: new Date(), events: [], user: null };

function toast(message) {
  const el = $("#toast");
  el.textContent = message;
  el.classList.add("show");
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => el.classList.remove("show"), 4000);
}
window.addEventListener("error", (e) => toast(`Script error: ${e.message}`));
window.addEventListener("unhandledrejection", (e) => toast(`Error: ${e.reason?.message ?? e.reason}`));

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

// ---- Navigation: the URL hash is the current screen, e.g. #week/2026-12-14 ----

function readHash() {
  const [, name, date] = location.hash.match(/^#(month|week|day)\/(\d{4}-\d{2}-\d{2})$/) ?? [];
  state.view = name ?? localStorage.getItem("view") ?? "week";
  state.date = date ? v.parseYmd(date) : new Date();
}
const go = (view, date) => afterBack(() => (location.hash = `#${view}/${v.ymd(date)}`));
window.addEventListener("hashchange", () => {
  readHash();
  render();
});

function shift(direction) {
  const d = new Date(state.date);
  if (state.view === "month") {
    d.setDate(1);
    d.setMonth(d.getMonth() + direction);
  } else {
    d.setDate(d.getDate() + (state.view === "week" ? 7 : 1) * direction);
  }
  go(state.view, d);
}

$("#prev").onclick = () => shift(-1);
$("#next").onclick = () => shift(1);
$("#today").onclick = () => go(state.view, new Date());
document.querySelectorAll("[data-view]").forEach((b) => (b.onclick = () => go(b.dataset.view, state.date)));
$("#add").onclick = () => openEditor(null, defaultStart());

// Swipe left/right to change period.
let touch = null;
viewRoot.addEventListener("touchstart", (e) => {
  const t = e.touches[0];
  touch = e.touches.length === 1 ? { x: t.clientX, y: t.clientY, at: Date.now() } : null;
}, { passive: true });
viewRoot.addEventListener("touchend", (e) => {
  if (!touch) return;
  const t = e.changedTouches[0];
  const dx = t.clientX - touch.x;
  const dy = t.clientY - touch.y;
  if (Math.abs(dx) > 70 && Math.abs(dy) < 50 && Date.now() - touch.at < 600) shift(dx < 0 ? 1 : -1);
  touch = null;
});

// ---- Rendering ----

let lastScreen = null;

function render() {
  if (!state.user) return;
  localStorage.setItem("view", state.view);
  $("#title").textContent = v.title(state.view, state.date);
  document.querySelectorAll("[data-view]").forEach((b) => b.classList.toggle("active", b.dataset.view === state.view));

  const periodStart = state.view === "week" ? v.startOfWeek(state.date) : state.date;
  const screen = `${state.view}/${v.ymd(periodStart)}`;
  const scroll = v.scrollPosition(viewRoot);
  const ctx = {
    date: state.date,
    events: expandAll(state.events, ...visibleRange()), // repeating events: their occurrences
    onOpenDay: (d) => go("day", d),
    onOpenEvent: (ev) => openEditor(ev),
    onNewAt: (at) => openEditor(null, at),
  };
  ({ month: v.renderMonth, week: v.renderWeek, day: v.renderDay })[state.view](viewRoot, ctx);

  if (state.view !== "month") {
    if (screen === lastScreen && scroll != null) {
      v.restoreScroll(viewRoot, scroll); // re-render of the same screen: don't jump
    } else {
      const now = new Date();
      const showsToday = state.view === "day" ? v.sameDay(state.date, now) : v.sameDay(v.startOfWeek(now), periodStart);
      v.scrollToMinutes(viewRoot, showsToday ? now.getHours() * 60 + now.getMinutes() : 7 * 60);
    }
  }
  lastScreen = screen;
}

/// [from, to) of the days on screen (the month view shows 6 whole weeks).
function visibleRange() {
  const from = {
    month: () => v.startOfWeek(new Date(state.date.getFullYear(), state.date.getMonth(), 1)),
    week: () => v.startOfWeek(state.date),
    day: () => v.startOfDay(state.date),
  }[state.view]();
  return [from, v.addDays(from, { month: 42, week: 7, day: 1 }[state.view])];
}

async function reload() {
  state.events = await store.allEvents();
  render();
}
store.bus.addEventListener("change", () => afterPress(reload));
setInterval(() => state.view !== "month" && afterPress(render), 60_000); // move the "now" line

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
    ? `Last synced ${v.formatTime(lastSync)}`
    : s === "offline" ? "Offline: changes are saved on this device." : "";
}
store.bus.addEventListener("status", showSyncStatus);

// ---- Event editor ----

const REMINDERS = [
  ["", "No reminder"], [0, "At start time"], [5, "5 minutes before"], [10, "10 minutes before"],
  [15, "15 minutes before"], [30, "30 minutes before"], [60, "1 hour before"], [120, "2 hours before"],
  [1440, "1 day before"], [2880, "2 days before"], [10080, "1 week before"],
];
form.elements.reminder.append(...REMINDERS.map(([value, label]) => new Option(label, value)));

let editing = null;
let lastStart = null;
let reloadAfterEdit = false;

const hhmm = (d) => `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
const field = (name) => form.elements[name];

// Repeat: the labels follow the start date ("Monthly on day 15").
const fmtLong = (opts) => new Intl.DateTimeFormat(undefined, opts);
function repeatOptions(start) {
  return [
    ["", "Does not repeat"],
    ["daily", "Daily"],
    ["weekly", "Weekly"],
    ["monthly", `Monthly on day ${start.getDate()}`],
    ["yearly", `Yearly on ${fmtLong({ day: "numeric", month: "long" }).format(start)}`],
  ];
}
const UNITS = { daily: ["day", "days"], weekly: ["week", "weeks"], monthly: ["month", "months"], yearly: ["year", "years"] };

// Weekday toggles for weekly repeats, Monday first.
$("#repeat-days").append(...[1, 2, 3, 4, 5, 6, 0].map((day) => {
  const date = new Date(2024, 0, day || 7); // 1 Jan 2024 was a Monday
  const input = Object.assign(document.createElement("input"), { type: "checkbox", name: "day", value: day });
  input.setAttribute("aria-label", fmtLong({ weekday: "long" }).format(date));
  const letter = Object.assign(document.createElement("span"), { textContent: fmtLong({ weekday: "narrow" }).format(date) });
  const label = Object.assign(document.createElement("label"), { className: "day" });
  label.append(input, letter);
  return label;
}));
const dayBoxes = () => [...form.querySelectorAll("[name=day]")];
const checkedDays = () => dayBoxes().filter((b) => b.checked).map((b) => Number(b.value));
const setDays = (days) => dayBoxes().forEach((b) => (b.checked = days.includes(Number(b.value))));

function fillRepeat(rule, start) {
  field("repeat").replaceChildren(...repeatOptions(start).map(([value, label]) => new Option(label, value)));
  field("repeat").value = rule?.freq ?? "";
  field("interval").value = rule?.interval ?? 1;
  setDays(rule?.freq === "weekly" ? rule.days : [start.getDay()]);
  field("ends").value = rule?.until ? "until" : rule?.count ? "count" : "never";
  field("until").value = rule?.until ?? "";
  field("count").value = rule?.count ?? 10;
  showRepeatFields();
}

function showRepeatFields() {
  const freq = field("repeat").value;
  const ends = field("ends").value;
  $("#repeat-details").hidden = !freq;
  $("#repeat-days").hidden = freq !== "weekly";
  field("until").hidden = ends !== "until";
  $("#count-input").hidden = ends !== "count";
  const units = UNITS[freq];
  if (units) $("#interval-unit").textContent = units[Number(field("interval").value) === 1 ? 0 : 1];
}

field("repeat").onchange = field("interval").oninput = showRepeatFields;
field("ends").onchange = () => {
  // A sensible first guess: three months after the start.
  if (field("ends").value === "until" && !field("until").value) {
    const start = readDateTime("start") ?? new Date();
    field("until").value = v.ymd(new Date(start.getFullYear(), start.getMonth() + 3, start.getDate()));
  }
  showRepeatFields();
};

/// The start date moved: the repeat labels follow, and so does a weekly
/// repeat's day if it was just the start's weekday.
function startDateChanged(oldStart, newStart) {
  const freq = field("repeat").value;
  if (oldStart && checkedDays().join() === String(oldStart.getDay())) setDays([newStart.getDay()]);
  field("repeat").replaceChildren(...repeatOptions(newStart).map(([value, label]) => new Option(label, value)));
  field("repeat").value = freq;
}

/// The repeat rule in the form (null: doesn't repeat), or an error message.
function readRule(startDate) {
  const freq = field("repeat").value;
  if (!freq || $("#repeat-section").hidden) return { rule: null };
  const int = (name, max) => Math.min(max, Math.max(1, Math.round(Number(field(name).value)) || 1));
  const rule = { freq, interval: int("interval", 99) };
  if (freq === "weekly") {
    rule.days = checkedDays();
    if (!rule.days.length) return { error: "Pick the days it repeats on." };
  }
  if (field("ends").value === "until") {
    rule.until = field("until").value;
    if (!rule.until) return { error: "Pick the date it repeats until." };
    if (rule.until < startDate) return { error: "The repeat can't end before the start." };
  }
  if (field("ends").value === "count") rule.count = int("count", 999);
  return { rule };
}

function defaultStart() {
  const now = new Date();
  const d = v.sameDay(state.date, now) ? now : new Date(state.date);
  if (v.sameDay(d, now)) d.setHours(now.getHours() + 1, 0, 0, 0);
  else d.setHours(9, 0, 0, 0);
  return d;
}

function setRange(start, end) {
  field("start_date").value = v.ymd(start);
  field("start_time").value = hhmm(start);
  field("end_date").value = v.ymd(end);
  field("end_time").value = hhmm(end);
  lastStart = readDateTime("start");
}

function readDateTime(which) {
  const date = field(`${which}_date`).value;
  const time = field(`${which}_time`).value || "00:00";
  return date ? new Date(`${date}T${time}`) : null; // no offset: local time
}

/// `ev`: an event, or an occurrence of a repeating one (then it has `occurrence`).
function openEditor(ev, at) {
  editing = ev;
  if (ev) {
    const [s, e] = v.eventRange(ev);
    field("title").value = ev.title;
    field("all_day").checked = ev.all_day;
    field("notes").value = ev.notes ?? "";
    field("reminder").value = ev.reminder ?? "";
    setRange(s, ev.all_day ? v.addDays(e, -1) : e); // all-day end is shown inclusive
    fillRepeat(ev.repeat, s);
  } else {
    const start = at ?? defaultStart();
    field("title").value = "";
    field("all_day").checked = false;
    field("notes").value = "";
    field("reminder").value = "";
    setRange(start, new Date(start.getTime() + 3600_000));
    fillRepeat(null, start);
  }
  // A changed occurrence of a series is one event: it doesn't repeat itself.
  $("#repeat-section").hidden = !!ev?.series_id;
  $("#editor-title").textContent = ev ? "Edit event" : "New event";
  $("#delete-event").hidden = !ev;
  $("#editor-error").textContent = "";
  form.classList.toggle("all-day", field("all_day").checked);
  editor.showModal();
  if (!ev) field("title").focus();
}

field("all_day").onchange = () => form.classList.toggle("all-day", field("all_day").checked);

// Moving the start moves the end too, keeping the duration.
for (const name of ["start_date", "start_time"]) {
  field(name).addEventListener("change", () => {
    const start = readDateTime("start");
    const end = readDateTime("end");
    if (start && end && lastStart) {
      const newEnd = new Date(end.getTime() + (start - lastStart));
      field("end_date").value = v.ymd(newEnd);
      field("end_time").value = hhmm(newEnd);
    }
    if (start) startDateChanged(lastStart, start);
    lastStart = start;
  });
}

/// The form as a draft {title, notes, all_day, start, end, reminder, repeat},
/// or null after showing what's wrong.
function readDraft() {
  const fail = (msg) => void ($("#editor-error").textContent = msg);
  const title = field("title").value.trim();
  if (!title) return fail("Please enter a title.");

  const allDay = field("all_day").checked;
  const startDate = field("start_date").value;
  const endDate = field("end_date").value;
  let startStr, endStr;
  if (allDay) {
    if (!startDate || !endDate) return fail("Please pick the dates.");
    if (endDate < startDate) return fail("The end can't be before the start.");
    startStr = startDate;
    endStr = v.ymd(v.addDays(v.parseYmd(endDate), 1)); // stored exclusive
  } else {
    const start = readDateTime("start");
    const end = readDateTime("end");
    if (!start || !end || !field("start_time").value || !field("end_time").value) {
      return fail("Please pick the dates and times.");
    }
    if (end < start) return fail("The end can't be before the start.");
    startStr = start.toISOString();
    endStr = end.toISOString();
  }
  const { rule, error } = readRule(startDate);
  if (error) return fail(error);

  return {
    title,
    notes: field("notes").value,
    all_day: allDay,
    start: startStr,
    end: endStr,
    reminder: field("reminder").value === "" ? null : Number(field("reminder").value),
    repeat: rule,
  };
}

/// "This event", "This and following events" or "All events"; "" if cancelled.
function askScope(title, { one = true } = {}) {
  $("#scope-title").textContent = title;
  scopeDialog.querySelector("[value=one]").hidden = !one;
  scopeDialog.returnValue = "";
  scopeDialog.showModal();
  return new Promise((resolve) =>
    scopeDialog.addEventListener("close", () => resolve(scopeDialog.returnValue), { once: true }));
}

/// The current version of the series an occurrence belongs to, and its
/// changed occurrences.
function seriesOf(occ) {
  const s = state.events.find((e) => e.id === occ.id && series.isSeries(e));
  if (!s) $("#editor-error").textContent = "This event was deleted on another device.";
  return s && [s, state.events.filter((e) => e.series_id === s.id)];
}

/// What saving the draft changes: [events to save], or null if cancelled.
async function changesFor(draft) {
  if (!editing?.occurrence) return [series.fromDraft(editing ?? { id: crypto.randomUUID() }, draft)];
  const found = seriesOf(editing);
  if (!found) return null;
  const [s, overrides] = found;
  // A different rule can't apply to just one event.
  const scope = await askScope("Change repeating event", { one: series.sameRule(draft.repeat, s.repeat) });
  if (scope === "one") return series.editThis(s, editing, draft);
  if (scope === "following") return series.editFollowing(s, editing, draft, overrides);
  if (scope === "all") return series.editAll(s, editing, draft);
  return null;
}

form.addEventListener("submit", async (e) => {
  e.preventDefault();
  const draft = readDraft();
  if (!draft) return;
  const changes = await changesFor(draft);
  if (!changes) return;
  await store.saveEvents(changes);
  editor.close();
  if (draft.reminder !== null && !(await pushEnabledHere())) {
    toast("To get this reminder, turn on notifications in the ⋮ menu.");
  }
});

$("#delete-event").onclick = async () => {
  if (!editing.occurrence) {
    if (!confirm(`Delete "${editing.title}"?`)) return;
    await store.deleteEvent(editing.id);
    return editor.close();
  }
  const found = seriesOf(editing);
  if (!found) return;
  const [s, overrides] = found;
  const scope = await askScope("Delete repeating event");
  const changes = {
    one: () => series.deleteThis(s, editing),
    following: () => series.deleteFollowing(s, editing, overrides),
    all: () => series.deleteAll(s, overrides),
  }[scope]?.();
  if (!changes) return;
  await store.saveEvents(changes);
  editor.close();
};
$("#cancel-event").onclick = () => editor.close();
editor.addEventListener("close", () => reloadAfterEdit && afterBack(() => location.reload()));

// ---- Menu: sync, notifications, install, logout ----

$("#menu-button").onclick = () => {
  $("#menu-user").textContent = state.user.username;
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
  menu.close();
  showLogin();
};

// ---- Login (shared with the other apps, see /auth.js) ----

let loggingIn = null;
function showLogin() {
  loggingIn ??= (async () => {
    $("#app").hidden = true;
    await loggedIn(await auth.ensureSession($("#login-view"), "Calendar"));
  })().finally(() => (loggingIn = null));
  return loggingIn;
}

store.bus.addEventListener("auth-required", sessionEnded);

/// No longer logged in (logged out in another app, or the session expired):
/// hide the calendar and forget this device's copy of it, like logging out.
/// Except changes not yet on the server: those stay until the same account
/// logs in again (another account's login clears them, see loggedIn).
async function sessionEnded() {
  $("#app").hidden = true;
  state.user = null;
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
  $("#login-view").hidden = true;
  $("#app").hidden = false;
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
    if (editor.open) reloadAfterEdit = true;
    else location.reload();
  });
}

async function boot() {
  registerServiceWorker();
  readHash();
  // Unlocked before on this device. If the server can be reached, first make
  // sure the session is still valid (logging out in another app ends it);
  // offline, the cached session is used, and sync checks later.
  const session = await auth.cachedSession();
  if (!session) return showLogin();
  if ((await auth.sessionStillValid(session)) === false) return sessionEnded();
  return loggedIn(session);
}
boot();
