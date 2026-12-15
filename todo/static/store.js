// Local storage (IndexedDB) and sync with the server, like the calendar's.
//
// The app only ever reads and writes the local database, so it works offline.
// Every local change is also put in the "outbox"; sync() sends the outbox to
// the server and fetches what changed elsewhere since the last sync.
//
// End-to-end encryption: everything about a todo (title, done, list, position,
// due date, reminder setting) and list names are encrypted on the way to the
// server and decrypted on the way back. The server only sees the reminder
// time. The copy on this device is kept decrypted.

import { encryptJson, decryptJson } from "/e2ee.js";

const DB_NAME = "todo";
/// Every account has this list; todos made before lists existed belong to it.
export const DEFAULT_LIST = "00000000-0000-0000-0000-000000000000";
/// Changes sent per request (the server takes at most 1000).
const BATCH = 500;

export const bus = new EventTarget(); // events: "change", "status", "auth-required"

let key = null; // the user's data key (CryptoKey); set before syncing
export const setKey = (k) => (key = k);

let dbPromise;
function db() {
  dbPromise ??= new Promise((resolve, reject) => {
    const req = indexedDB.open(DB_NAME, 1);
    req.onupgradeneeded = () => {
      req.result.createObjectStore("todos", { keyPath: "id" }); // local copy, decrypted
      req.result.createObjectStore("lists", { keyPath: "id" });
      req.result.createObjectStore("outbox", { keyPath: "key" }); // changes not yet on the server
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

export const getMeta = (k) => read("meta", "get", k);
export const setMeta = (k, value) => transaction(["meta"], "readwrite", (meta) => void meta.put(value, k));

export const allTodos = async () => (await read("todos", "getAll")).filter((t) => !t.deleted);
export const allLists = async () => (await read("lists", "getAll")).filter((l) => !l.deleted);
export const pendingCount = () => read("outbox", "count");

// The outbox holds todos and lists, told apart by their key ("todo:<id>").
const outboxKey = (kind, id) => `${kind}:${id}`;

/// Newest edit wins on the server, so make sure this one counts as newer.
const stamp = (record, old) => ({ ...record, updated_at: Math.max(Date.now(), (old?.updated_at ?? 0) + 1) });

/// Create or update todos (and lists) locally, in one go, and queue them for the server.
export async function save({ todos = [], lists = [] }) {
  const oldTodos = await Promise.all(todos.map((t) => read("todos", "get", t.id)));
  const oldLists = await Promise.all(lists.map((l) => read("lists", "get", l.id)));
  todos = todos.map((t, i) => stamp(t, oldTodos[i]));
  lists = lists.map((l, i) => stamp(l, oldLists[i]));
  await transaction(["todos", "lists", "outbox"], "readwrite", (todoStore, listStore, outbox) => {
    for (const t of todos) {
      todoStore.put(t);
      outbox.put({ ...t, key: outboxKey("todo", t.id), kind: "todo" });
    }
    for (const l of lists) {
      listStore.put(l);
      outbox.put({ ...l, key: outboxKey("list", l.id), kind: "list" });
    }
  });
  changed();
}

export const saveTodo = (todo) => save({ todos: [todo] });

export async function deleteTodo(id) {
  const todo = await read("todos", "get", id);
  if (todo) await saveTodo({ ...todo, deleted: true });
}

/// Delete a list and its todos.
export async function deleteList(list, todos) {
  await save({
    lists: [{ ...list, deleted: true }],
    todos: todos.map((t) => ({ ...t, deleted: true })),
  });
}

/// Forget everything (logout, or another user logs in on this device).
export function clearAll() {
  return transaction(["todos", "lists", "outbox", "meta"], "readwrite", (...stores) =>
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
      const outbox = await read("outbox", "getAll");
      const sent = outbox.slice(0, BATCH);
      if (outbox.length > BATCH) again = true;
      const res = await fetch("/api/sync", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          cursor,
          todos: await Promise.all(sent.filter((r) => r.kind === "todo").map(encryptTodo)),
          lists: await Promise.all(sent.filter((r) => r.kind === "list").map(encryptList)),
        }),
      });
      if (res.status === 401) {
        setStatus("auth");
        bus.dispatchEvent(new Event("auth-required"));
        return;
      }
      if (!res.ok) throw new Error((await res.json().catch(() => null))?.error ?? `HTTP ${res.status}`);
      const reply = await res.json();
      const todos = await Promise.all(reply.todos.map(decryptTodo));
      const lists = (await Promise.all(reply.lists.map(decryptList))).filter(Boolean);
      await applyServerChanges(reply.cursor, todos, lists, sent);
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

// ---- Encryption: what the server gets ----

// The same context as before lists existed, so old todos still decrypt.
const todoContext = (id) => `todo:${id}`;
const listContext = (id) => `todo-list:${id}`;

async function encryptTodo(t) {
  const clear = { id: t.id, updated_at: t.updated_at, deleted: !!t.deleted };
  if (t.deleted) return { ...clear, data: "", remind_at: null };
  const { title, done, list, position, due, due_time, reminder } = t;
  const data = await encryptJson(key, { title, done, list, position, due, due_time, reminder }, todoContext(t.id));
  return { ...clear, data, remind_at: t.remind_at ?? null };
}

async function encryptList(l) {
  const clear = { id: l.id, updated_at: l.updated_at, deleted: !!l.deleted };
  if (l.deleted) return { ...clear, data: "" };
  return { ...clear, data: await encryptJson(key, { name: l.name, created: l.created }, listContext(l.id)) };
}

async function decryptTodo({ data, ...t }) {
  if (t.deleted) return t;
  // Todos from before lists, due dates and ordering only have {title, done}:
  // default list, and newest first like the old app showed them.
  const defaults = { list: DEFAULT_LIST, position: -t.updated_at / 1000, due: null, due_time: null, reminder: null };
  try {
    const plain = await decryptJson(key, data, todoContext(t.id));
    return { ...t, ...defaults, ...plain, done: !!plain.done };
  } catch (err) {
    // Shown as unreadable (it can still be deleted) rather than silently dropped.
    console.warn(`todo ${t.id} can't be decrypted:`, err);
    return { ...t, ...defaults, title: "Can't decrypt this todo", done: false, unreadable: true };
  }
}

async function decryptList({ data, ...l }) {
  if (l.deleted) return l;
  try {
    return { ...l, ...(await decryptJson(key, data, listContext(l.id))) };
  } catch (err) {
    console.warn(`list ${l.id} can't be decrypted, skipped:`, err);
    return null;
  }
}

// Decrypted first: an IndexedDB transaction can't wait for anything else.
function applyServerChanges(cursor, todos, lists, sent) {
  return transaction(["todos", "lists", "outbox", "meta"], "readwrite", (todoStore, listStore, outbox, meta) => {
    const apply = (kind, store, server) => {
      outbox.get(outboxKey(kind, server.id)).onsuccess = (e) => {
        const local = e.target.result;
        // Edited again on this device while syncing: keep that, it goes next time.
        if (local && local.updated_at > server.updated_at) return;
        if (server.deleted) store.delete(server.id);
        else store.put(server);
      };
    };
    todos.forEach((t) => apply("todo", todoStore, t));
    lists.forEach((l) => apply("list", listStore, l));
    // Sent changes are done, unless they were edited again in the meantime.
    for (const s of sent) {
      outbox.get(s.key).onsuccess = (e) => {
        if (e.target.result?.updated_at === s.updated_at) outbox.delete(s.key);
      };
    }
    meta.put(cursor, "cursor");
  }).then(() => {
    if (todos.length || lists.length) bus.dispatchEvent(new Event("change"));
  });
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
