// Local storage (IndexedDB) and sync with the server.
//
// The app only ever reads and writes the local database, so it works offline.
// Every local change is also put in the "outbox"; sync() sends the outbox to
// the server and fetches what changed elsewhere since the last sync.
//
// End-to-end encryption: the title, notes, reminder setting and repeat rule
// are encrypted on the way to the server and decrypted on the way back. The
// server only sees the times (and which changed occurrence belongs to which
// series). The copy on this device is kept decrypted.
//
// Repeating events: the server can't expand repeat rules, so with each sync
// the device also sends the reminder times of the series' coming occurrences
// ("schedules", see dueSchedules).

import { encryptJson, decryptJson } from "/e2ee.js";
import { isSeries, upcomingReminders } from "/recurrence.js";

const DB_NAME = "calendar";
export const bus = new EventTarget(); // events: "change", "status", "auth-required"

let key = null; // the user's data key (CryptoKey); set before syncing
export const setKey = (k) => (key = k);

let dbPromise;
function db() {
  dbPromise ??= new Promise((resolve, reject) => {
    const req = indexedDB.open(DB_NAME, 1);
    req.onupgradeneeded = () => {
      req.result.createObjectStore("events", { keyPath: "id" }); // local copy of the calendar
      req.result.createObjectStore("outbox", { keyPath: "id" }); // changes not yet on the server
      req.result.createObjectStore("meta"); // sync cursor, logged-in user
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
  return dbPromise;
}

// Run `fn(stores...)` in one transaction; resolves with fn's result once committed.
async function transaction(names, mode, fn) {
  const tx = (await db()).transaction(names, mode);
  const result = fn(...names.map((n) => tx.objectStore(n)));
  return new Promise((resolve, reject) => {
    tx.oncomplete = () => resolve(result?.value);
    tx.onerror = tx.onabort = () => reject(tx.error);
  });
}

// Read helper: resolves with the request's result.
function read(name, method, ...args) {
  return transaction([name], "readonly", (store) => {
    const out = {};
    store[method](...args).onsuccess = (e) => (out.value = e.target.result);
    return out;
  });
}

export const getMeta = (key) => read("meta", "get", key);
export const setMeta = (key, value) =>
  transaction(["meta"], "readwrite", (meta) => void meta.put(value, key));

export async function allEvents() {
  return (await read("events", "getAll")).filter((e) => !e.deleted);
}

export const pendingCount = () => read("outbox", "count");

/// Create or update events locally and queue them for the server. Several
/// at once (e.g. a series and its changed occurrence) are saved together.
export async function saveEvents(list) {
  await transaction(["events", "outbox"], "readwrite", (events, outbox) => {
    for (const event of list) {
      events.get(event.id).onsuccess = (e) => {
        // Newest edit wins on the server, so make sure this one counts as newer.
        event.updated_at = Math.max(Date.now(), (e.target.result?.updated_at ?? 0) + 1);
        events.put(event);
        outbox.put(event);
      };
    }
  });
  changed();
}

export const saveEvent = (event) => saveEvents([event]);

export async function deleteEvent(id) {
  const event = await read("events", "get", id);
  if (event) await saveEvent({ ...event, deleted: true });
}

/// Forget everything (logout, or another user logs in on this device).
export function clearAll() {
  return transaction(["events", "outbox", "meta"], "readwrite", (...stores) =>
    stores.forEach((s) => s.clear()),
  );
}

// ---- Sync ----

export let status = { state: "idle", pending: 0, lastSync: null };
let syncing = false;
let again = false;
let timer;

function setStatus(state) {
  pendingCount().then((pending) => {
    status = { ...status, state, pending };
    if (state === "synced") status.lastSync = new Date();
    bus.dispatchEvent(new Event("status"));
  });
}

function changed() {
  bus.dispatchEvent(new Event("change"));
  setStatus(status.state === "offline" ? "offline" : "pending");
  clearTimeout(timer);
  timer = setTimeout(sync, 300); // batch quick successive edits
}

export async function sync() {
  if (syncing) {
    again = true; // a change happened mid-sync: run once more afterwards
    return;
  }
  syncing = true;
  setStatus("syncing");
  try {
    do {
      again = false;
      const cursor = (await getMeta("cursor")) ?? 0;
      const sent = await read("outbox", "getAll");
      const schedules = await dueSchedules();
      const res = await fetch("/api/sync", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ cursor, changes: await Promise.all(sent.map(encrypt)), schedules }),
      });
      if (res.status === 401) {
        setStatus("auth");
        bus.dispatchEvent(new Event("auth-required"));
        return;
      }
      if (!res.ok) throw new Error((await res.json().catch(() => null))?.error ?? `HTTP ${res.status}`);
      const { cursor: next, events } = await res.json();
      const incoming = await decryptAll(events);
      await applyServerChanges(next, incoming, sent);
      await schedulesSent(schedules);
      // A series changed elsewhere: send its new reminders right away.
      if (incoming.some(isSeries) && (await dueSchedules()).length) again = true;
    } while (again);
    setStatus("synced");
  } catch (err) {
    console.warn("sync failed:", err);
    status.error = err.message;
    setStatus(navigator.onLine === false || err instanceof TypeError ? "offline" : "error");
  } finally {
    syncing = false;
  }
}

const context = (id) => `calendar-event:${id}`;

// What the server gets: times (and the series link) in the clear, everything
// else encrypted.
async function encrypt(e) {
  const { title, notes, reminder, repeat, exdates, ...clear } = e;
  if (e.deleted) return { ...clear, remind_at: null, data: "" };
  const secret = repeat ? { title, notes, reminder, repeat, exdates } : { title, notes, reminder };
  return { ...clear, data: await encryptJson(key, secret, context(e.id)) };
}

async function decryptAll(events) {
  const out = [];
  for (const { data, ...e } of events) {
    if (e.deleted) {
      out.push(e);
      continue;
    }
    try {
      const { title, notes = "", reminder = null, repeat = null, exdates = [] } =
        await decryptJson(key, data, context(e.id));
      out.push({ ...e, title, notes, reminder, repeat, exdates });
    } catch (err) {
      console.warn(`event ${e.id} can't be decrypted, skipped:`, err);
    }
  }
  return out;
}

// Decrypted first: an IndexedDB transaction can't wait for anything else.
function applyServerChanges(cursor, incoming, sent) {
  return transaction(["events", "outbox", "meta"], "readwrite", (events, outbox, meta) => {
    for (const server of incoming) {
      outbox.get(server.id).onsuccess = (e) => {
        const local = e.target.result;
        // Edited again on this device while syncing: keep that, it goes next time.
        if (local && local.updated_at > server.updated_at) return;
        if (server.deleted) events.delete(server.id);
        else events.put(server);
      };
    }
    // Sent changes are done, unless they were edited again in the meantime.
    for (const s of sent) {
      outbox.get(s.id).onsuccess = (e) => {
        if (e.target.result?.updated_at === s.updated_at) outbox.delete(s.id);
      };
    }
    meta.put(cursor, "cursor");
  }).then(() => {
    if (incoming.length) bus.dispatchEvent(new Event("change"));
  });
}

// ---- Reminders of repeating events ----

/// Re-send a series' reminders at least this often, so the server always
/// knows about two months ahead (REMINDER_HORIZON_DAYS).
const SCHEDULE_REFRESH_MS = 12 * 3600_000;
const timeZone = () => Intl.DateTimeFormat().resolvedOptions().timeZone;

/// Series whose upcoming reminders the server needs (again): the series
/// changed since they were last sent from here, the time zone changed, or
/// they are getting old. meta "schedules": {id: {updated_at, tz, at}}.
async function dueSchedules() {
  const last = (await getMeta("schedules")) ?? {};
  const now = Date.now();
  const tz = timeZone();
  return (await allEvents())
    .filter((ev) => {
      if (!isSeries(ev)) return false;
      const prev = last[ev.id];
      return !prev || prev.updated_at !== ev.updated_at || prev.tz !== tz
        || (ev.reminder != null && now - prev.at > SCHEDULE_REFRESH_MS);
    })
    .map((ev) => ({ id: ev.id, updated_at: ev.updated_at, reminders: upcomingReminders(ev, now) }));
}

/// Remember what was sent. (If the server had a newer version of a series,
/// it ignored the schedule; that version arrives in the same sync, so the
/// schedule is due again.)
async function schedulesSent(schedules) {
  if (!schedules.length) return;
  const last = (await getMeta("schedules")) ?? {};
  const series = new Set((await allEvents()).filter(isSeries).map((ev) => ev.id));
  for (const id of Object.keys(last)) if (!series.has(id)) delete last[id]; // deleted series
  for (const { id, updated_at } of schedules) last[id] = { updated_at, tz: timeZone(), at: Date.now() };
  await setMeta("schedules", last);
}

/// Sync now, when the connection comes back, when the app is reopened, and every minute.
export function startAutoSync() {
  sync();
  window.addEventListener("online", sync);
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "visible") sync();
  });
  setInterval(() => {
    if (document.visibilityState === "visible") sync();
  }, 60_000);
}
