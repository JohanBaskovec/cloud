// The notes on this device (IndexedDB) and their sync with the server.
//
// The app only reads and writes this local copy, so it opens, searches and
// edits offline. Every local change also goes in the "outbox"; sync() sends
// it with the REST API (each save carries the version it's based on, and the
// server refuses outdated ones), then asks for the list to pick up what
// changed on other devices.
//
// End-to-end encryption: {body, pinned, tags} is encrypted on the way to the
// server and decrypted on the way back. The copy on this device is decrypted.
//
// A note on this device: {id, body, pinned, tags, version, created_at,
// updated_at, generation} and sometimes:
//   version     the server version this copy is based on; 0 = never sent
//   generation  +1 each time the text is replaced by something not typed in
//               the editor (another device's version, a merge, a conflict
//               choice). An edit typed into an older generation is a conflict.
//   base        while queued: the content of `version`, for merging (3-way)
//   conflict    the other device's version {body, pinned, tags, version,
//               updated_at}, until the user picks "Keep both" or "Discard"
//   unreadable  can't be decrypted (shown, read-only)
// The outbox: {id, stamp, at} (stamp +1 per edit, at = when), or
// {id, delete: true, version, at}.

import { encryptJson, decryptJson } from "/e2ee.js";
import { content, sameContent, mergeEdits, isEmpty } from "/model.js";

/// Events: "change" (detail: {put: [notes], removed: [ids]}), "status",
/// "auth-required", "notice" (detail: message for the user).
export const bus = new EventTarget();

let key = null; // the user's data key (CryptoKey); set before syncing
export const setKey = (k) => (key = k);

// ---- IndexedDB ----

let dbPromise;
function db() {
  dbPromise ??= new Promise((resolve, reject) => {
    const req = indexedDB.open("notes", 1);
    req.onupgradeneeded = () => {
      req.result.createObjectStore("notes", { keyPath: "id" }); // local copy, decrypted
      req.result.createObjectStore("outbox", { keyPath: "id" }); // changes not yet on the server
      req.result.createObjectStore("meta"); // logged-in user
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
  return dbPromise;
}

const request = (req) =>
  new Promise((resolve, reject) => {
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });

/// Runs `fn(...stores)` in one transaction and resolves with its result once
/// committed. `fn` may await IndexedDB requests, but nothing else (no
/// network, no crypto): the transaction would close.
async function withStores(names, mode, fn) {
  const tx = (await db()).transaction(names, mode);
  const committed = new Promise((resolve, reject) => {
    tx.oncomplete = resolve;
    tx.onerror = tx.onabort = () => reject(tx.error ?? new Error("IndexedDB transaction aborted"));
  });
  let result;
  try {
    result = await fn(...names.map((n) => tx.objectStore(n)));
  } catch (err) {
    committed.catch(() => {}); // `err` is the one to report
    try { tx.abort(); } catch { /* already finished */ }
    throw err;
  }
  await committed;
  return result;
}

export const getMeta = (k) => withStores(["meta"], "readonly", (meta) => request(meta.get(k)));
export const setMeta = (k, value) => withStores(["meta"], "readwrite", (meta) => request(meta.put(value, k)));
export const allNotes = () => withStores(["notes"], "readonly", (notes) => request(notes.getAll()));

/// Forget everything (logout, or another user logs in on this device).
export async function clearAll() {
  await withStores(["notes", "outbox", "meta"], "readwrite", (...stores) =>
    Promise.all(stores.map((s) => request(s.clear()))));
  await refreshPending();
}

// Ids in the outbox, kept in memory for the "saved?" status of each note.
let pending = new Set();
export const isPending = (id) => pending.has(id);
/// How many changes haven't reached the server (from the database: right at start-up too).
export async function pendingCount() {
  await refreshPending();
  return pending.size;
}
async function refreshPending() {
  pending = new Set(await withStores(["outbox"], "readonly", (o) => request(o.getAllKeys())));
}

// ---- Changes made on this device ----

const newRecord = (id, now) => ({
  id, body: "", pinned: false, tags: [], version: 0, generation: 0, created_at: now, updated_at: now,
});

/// Save an edit of `note` (as the app shows it) made on this device; `patch`
/// holds the changed fields (body, pinned or tags). Returns the stored note.
export async function saveNote(note, patch) {
  const now = new Date().toISOString();
  pending.add(note.id); // at once, for the note's status (corrected after the write)
  const saved = await withStores(["notes", "outbox"], "readwrite", async (notes, outbox) => {
    const stored = await request(notes.get(note.id));
    const queued = await request(outbox.get(note.id));
    if (queued?.delete || stored?.unreadable) return null; // deleted meanwhile, or read-only
    const record = stored ?? newRecord(note.id, note.created_at ?? now);
    // First change since the last sync: remember what it's based on, for merging.
    if (!queued && record.version > 0) record.base = content(record);
    if ("body" in patch && stored && stored.generation !== note.generation &&
        patch.body !== stored.body && !stored.conflict) {
      // Typed into a text that was replaced meanwhile (by another device's
      // version): keep both and let the user choose, as for a 409.
      record.conflict = { ...content(stored), version: stored.version, updated_at: stored.updated_at, local: !!queued };
    }
    Object.assign(record, patch, { updated_at: now });
    await request(notes.put(record));
    // A new note that's still empty isn't worth sending (nor counting as unsaved).
    if (record.version === 0 && isEmpty(record)) await request(outbox.delete(record.id));
    else await request(outbox.put({ id: record.id, stamp: (queued?.stamp ?? 0) + 1, at: Date.now() }));
    return record;
  });
  if (saved) await changed([saved]);
  else await refreshPending();
  return saved;
}

export async function deleteNote(id) {
  await withStores(["notes", "outbox"], "readwrite", async (notes, outbox) => {
    const record = await request(notes.get(id));
    if (!record) return;
    await request(notes.delete(id));
    // With the version seen here: if it changed elsewhere meanwhile, the
    // server keeps it (409) and it comes back (see pushDelete).
    const version = record.conflict?.version ?? record.version;
    if (version > 0) await request(outbox.put({ id, delete: true, version, at: Date.now() }));
    else await request(outbox.delete(id)); // never reached the server
  });
  await changed([], [id]);
}

/// The user's answer to a conflict: keep their version as a separate note
/// (`keepMine`), or discard it. Either way the note becomes the other
/// device's version. Returns {note, copy}.
export async function resolveConflict(id, keepMine) {
  const now = new Date().toISOString();
  const result = await withStores(["notes", "outbox"], "readwrite", async (notes, outbox) => {
    const record = await request(notes.get(id));
    if (!record?.conflict) return null;
    const { version, updated_at, local, ...theirs } = record.conflict;
    const mine = content(record);
    const note = { ...record, ...content(theirs), version, updated_at, generation: record.generation + 1 };
    delete note.conflict;
    delete note.base;
    await request(notes.put(note));
    // Their version is on the server, unless the conflict was found here,
    // against changes of this device that haven't been sent yet.
    if (local) await request(outbox.put({ id, stamp: Date.now(), at: Date.now() }));
    else await request(outbox.delete(id));
    let copy = null;
    if (keepMine) {
      copy = { ...newRecord(crypto.randomUUID(), now), ...mine };
      await request(notes.put(copy));
      await request(outbox.put({ id: copy.id, stamp: 1, at: Date.now() }));
    }
    return { note, copy };
  });
  if (result) await changed([result.note, result.copy].filter(Boolean));
  return result;
}

let syncTimer;
async function changed(put, removed = []) {
  await refreshPending();
  bus.dispatchEvent(new CustomEvent("change", { detail: { put, removed } }));
  setStatus(status.state === "offline" ? "offline" : "pending");
  clearTimeout(syncTimer);
  syncTimer = setTimeout(sync, 800); // batch quick successive edits (typing)
}

// ---- Sync ----

export let status = { state: "idle", pending: 0, error: "" };

function setStatus(state) {
  status = { ...status, state, pending: pending.size };
  bus.dispatchEvent(new Event("status"));
}

let syncing = false;
let again = false;

export async function sync() {
  if (!key) return;
  if (syncing) {
    again = true; // a change happened mid-sync: run once more afterwards
    return;
  }
  syncing = true;
  clearTimeout(syncTimer);
  setStatus("syncing");
  try {
    // One device, several tabs: one sync at a time.
    await (navigator.locks ? navigator.locks.request("notes-sync", syncOnce) : syncOnce());
    setStatus(status.error ? "error" : "synced");
  } catch (err) {
    if (err.authRequired) {
      setStatus("auth");
      bus.dispatchEvent(new Event("auth-required"));
      return;
    }
    console.warn("sync failed:", err);
    status.error = err.message;
    setStatus(err.offline ? "offline" : "error");
  } finally {
    syncing = false;
    // Still more to do after several rounds (typing during sync): soon again.
    if (again && status.state === "synced") syncTimer = setTimeout(sync, 800);
  }
}

async function syncOnce() {
  status.error = "";
  let rounds = 0;
  do {
    again = false;
    await push();
    await pull();
    await refreshPending();
  } while (again && ++rounds < 5);
}

const context = (id) => `note:${id}`;

/// fetch wrapper: {ok, status, data}. Throws when offline or logged out.
async function call(method, path, body) {
  let res;
  try {
    res = await fetch("/api" + path, {
      method,
      cache: "no-store",
      headers: body ? { "Content-Type": "application/json" } : {},
      body: body ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw Object.assign(new Error("You're offline."), { offline: true });
  }
  if (res.status === 401) throw Object.assign(new Error("Please log in."), { authRequired: true });
  const data = res.status === 204 ? null : await res.json().catch(() => null);
  return { ok: res.ok, status: res.status, data };
}

/// A note from the server, decrypted.
async function open(row) {
  const meta = { id: row.id, version: row.version, created_at: row.created_at, updated_at: row.updated_at };
  try {
    return { ...meta, ...content(await decryptJson(key, row.data, context(row.id))) };
  } catch {
    return { ...meta, ...content(null), unreadable: true };
  }
}

// ---- Sending this device's changes ----

async function push() {
  const queue = await withStores(["outbox"], "readonly", (o) => request(o.getAll()));
  queue.sort((a, b) => (a.at ?? 0) - (b.at ?? 0)); // in the order they were made
  for (const entry of queue) {
    try {
      await (entry.delete ? pushDelete(entry) : pushSave(entry));
    } catch (err) {
      if (err.offline || err.authRequired) throw err;
      status.error = err.message; // this note only; try the others
    }
  }
}

async function pushSave(entry) {
  const note = await withStores(["notes"], "readonly", (notes) => request(notes.get(entry.id)));
  if (!note || note.conflict || note.unreadable) return; // a conflict waits for the user
  const isNew = note.version === 0;
  const data = await encryptJson(key, content(note), context(note.id));
  const res = isNew
    ? await call("POST", "/notes", { id: note.id, data })
    : await call("PUT", `/notes/${note.id}`, { data, version: note.version });
  if (res.ok) return sent(entry, note, res.data);
  if (res.status === 409 && res.data?.note) return outdated(note, await open(res.data.note), isNew);
  if (res.status === 404 && !isNew) return recreate(note.id); // deleted on another device
  throw new Error(res.data?.error ?? `Saving a note failed (${res.status})`);
}

/// Saved on the server: this device's copy is now based on the new version.
async function sent(entry, note, row) {
  const record = await withStores(["notes", "outbox"], "readwrite", async (notes, outbox) => {
    const current = await request(notes.get(note.id));
    const queued = await request(outbox.get(note.id));
    if (!current) {
      // Deleted here meanwhile: delete the version that was just saved.
      if (queued?.delete) await request(outbox.put({ ...queued, version: row.version }));
      return null;
    }
    Object.assign(current, { version: row.version, created_at: row.created_at });
    if (queued?.stamp === entry.stamp) {
      await request(outbox.delete(note.id));
      delete current.base;
      current.updated_at = row.updated_at;
    } else {
      current.base = content(note); // edited again meanwhile: goes next time
      again = true;
    }
    await request(notes.put(current));
    return current;
  });
  if (record) bus.dispatchEvent(new CustomEvent("change", { detail: { put: [record], removed: [] } }));
}

/// The server has a newer version (409): merge if possible, otherwise keep
/// both versions until the user chooses ("Keep both" / "Discard my changes").
async function outdated(note, theirs, isNew) {
  if (theirs.unreadable) throw new Error("A note changed on another device can't be decrypted.");
  // A new note that already exists: this device's earlier upload, whose
  // answer was lost (its id was made here). Merge with it as the base.
  const base = isNew ? (theirs.version === 1 ? theirs : null) : note.base;
  const record = await withStores(["notes", "outbox"], "readwrite", async (notes, outbox) => {
    const current = await request(notes.get(note.id));
    const queued = await request(outbox.get(note.id));
    if (!current || !queued || queued.delete) return null; // deleted here meanwhile: pushDelete handles it
    const merged = sameContent(current, theirs) ? content(theirs) : mergeEdits(base, current, theirs);
    if (!merged) {
      current.conflict = { ...content(theirs), version: theirs.version, updated_at: theirs.updated_at };
    } else {
      if (merged.body !== current.body) current.generation += 1;
      Object.assign(current, merged, { version: theirs.version, base: content(theirs) });
      if (sameContent(merged, theirs)) {
        await request(outbox.delete(note.id)); // nothing left to send
        delete current.base;
        current.updated_at = theirs.updated_at;
      } else {
        await request(outbox.put({ ...queued, stamp: queued.stamp + 1 }));
        again = true; // send the merged version
      }
    }
    await request(notes.put(current));
    return current;
  });
  if (record) bus.dispatchEvent(new CustomEvent("change", { detail: { put: [record], removed: [] } }));
}

/// Edited here, deleted on another device: the edit wins, the note is created again.
async function recreate(id) {
  const record = await withStores(["notes"], "readwrite", async (notes) => {
    const current = await request(notes.get(id));
    if (!current) return null;
    Object.assign(current, { version: 0 });
    delete current.base;
    await request(notes.put(current));
    return current;
  });
  again = true;
  if (record) bus.dispatchEvent(new CustomEvent("change", { detail: { put: [record], removed: [] } }));
}

async function pushDelete(entry) {
  const res = await call("DELETE", `/notes/${entry.id}?version=${entry.version}`);
  let restored = null;
  if (res.status === 409 && res.data?.note) {
    restored = await open(res.data.note); // changed on another device meanwhile: keep that
    restored.generation = 0;
  } else if (!res.ok && res.status !== 404) {
    throw new Error(res.data?.error ?? `Deleting a note failed (${res.status})`);
  }
  await withStores(["notes", "outbox"], "readwrite", async (notes, outbox) => {
    const queued = await request(outbox.get(entry.id));
    if (!queued?.delete) return; // created again meanwhile (another tab)
    await request(outbox.delete(entry.id));
    if (restored) await request(notes.put(restored));
  });
  if (restored) {
    bus.dispatchEvent(new CustomEvent("change", { detail: { put: [restored], removed: [] } }));
    bus.dispatchEvent(new CustomEvent("notice", {
      detail: "A note you deleted had been changed on another device, so it was kept.",
    }));
  }
}

// ---- Getting the other devices' changes ----

/// FNV-1a (64 bits) of "id:version\n" for every note, sorted by id: the
/// server computes the same over its copy (`versions_fingerprint` in
/// src/notes.rs) and answers 304 when they match.
function fingerprint(versions) {
  let hash = 0xcbf29ce484222325n;
  const text = versions.map(([id, version]) => `${id}:${version}\n`).join("");
  for (const byte of new TextEncoder().encode(text)) {
    hash = ((hash ^ BigInt(byte)) * 0x100000001b3n) & 0xffffffffffffffffn;
  }
  return `"${hash.toString(16).padStart(16, "0")}"`;
}

/// [id, version] of every note as this device believes the server has it.
function serverVersions() {
  return withStores(["notes", "outbox"], "readonly", async (notes, outbox) => {
    const versions = new Map();
    for (const n of await request(notes.getAll())) {
      const version = n.conflict?.version ?? n.version;
      if (version > 0) versions.set(n.id, version);
    }
    for (const e of await request(outbox.getAll())) if (e.delete) versions.set(e.id, e.version);
    return [...versions].sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0));
  });
}

async function pull() {
  const versions = await serverVersions();
  let res;
  try {
    res = await fetch("/api/notes", { cache: "no-store", headers: { "If-None-Match": fingerprint(versions) } });
  } catch {
    throw Object.assign(new Error("You're offline."), { offline: true });
  }
  if (res.status === 401) throw Object.assign(new Error("Please log in."), { authRequired: true });
  if (res.status === 304) return; // nothing changed
  if (!res.ok) throw new Error(`Loading the notes failed (${res.status})`);
  const rows = await res.json();
  // Decrypt first (only what changed): a transaction can't wait for anything else.
  const known = new Map(versions);
  const fresh = await Promise.all(rows.filter((r) => known.get(r.id) !== r.version).map(open));
  await applyServerChanges(fresh, new Set(rows.map((r) => r.id)));
}

function applyServerChanges(fresh, onServer) {
  return withStores(["notes", "outbox"], "readwrite", async (notes, outbox) => {
    const put = [];
    const removed = [];
    for (const theirs of fresh) {
      // Changed or deleted here too: its own request sorts it out (merge or conflict).
      if (await request(outbox.get(theirs.id))) continue;
      const local = await request(notes.get(theirs.id));
      const sameText = local && local.body === theirs.body;
      const record = { ...theirs, generation: (local?.generation ?? 0) + (sameText ? 0 : 1) };
      await request(notes.put(record));
      put.push(record);
    }
    for (const local of await request(notes.getAll())) {
      if (local.version === 0 || onServer.has(local.id)) continue;
      if (await request(outbox.get(local.id))) {
        // Deleted on another device, changed here: created again with this device's version.
        Object.assign(local, { version: 0 });
        delete local.base;
        delete local.conflict;
        await request(notes.put(local));
        put.push(local);
        again = true;
      } else {
        await request(notes.delete(local.id)); // deleted on another device
        removed.push(local.id);
      }
    }
    return { put, removed };
  }).then((detail) => {
    if (detail.put.length || detail.removed.length) bus.dispatchEvent(new CustomEvent("change", { detail }));
  });
}

/// Sync now, when the connection comes back, when the app is reopened or
/// left (sends what was just typed), and every minute while it's open.
export function startAutoSync() {
  sync();
  window.addEventListener("online", sync);
  document.addEventListener("visibilitychange", sync);
  setInterval(() => document.visibilityState === "visible" && sync(), 60_000);
}
