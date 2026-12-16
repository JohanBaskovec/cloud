// End-to-end encryption, shared by all apps. Uses only the browser's built-in
// WebCrypto. Nothing secret ever leaves the device:
//
//   password ──Argon2id(salt)──> master ──HKDF──> login key   (sent to the server)
//                                         └─HKDF──> unlock key  (never sent)
//
//   Argon2id needs a lot of memory (64 MiB), which makes guessing passwords
//   slow even on graphics cards. It runs in argon2-worker.js (WebAssembly).
//   The server tells the parameters an account uses ("kdf").
//
//   data key: random AES-256 key that encrypts the user's data. The server
//   stores it only locked ("wrapped") by the unlock key, and by the recovery
//   key, so any device with the password (or recovery key) can open it.
//
// Encrypted values look like "v1.<base64url(iv | ciphertext)>"; the version
// prefix lets the format change later.

const enc = new TextEncoder();
const dec = new TextDecoder();

/// Key derivation for new passwords: Argon2id, 64 MiB, 3 passes, 1 lane.
export const KDF = "argon2id-65536-3-1";

// ---- Encoding ----

export function toB64url(bytes) {
  let bin = "";
  for (const b of new Uint8Array(bytes)) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export function fromB64url(s) {
  const bin = atob(s.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat((4 - (s.length % 4)) % 4));
  return Uint8Array.from(bin, (c) => c.charCodeAt(0));
}

const random = (n) => crypto.getRandomValues(new Uint8Array(n));
const concat = (a, b) => {
  const out = new Uint8Array(a.length + b.length);
  out.set(a);
  out.set(b, a.length);
  return out;
};

// ---- Key derivation ----

async function hkdf(ikm) {
  return crypto.subtle.importKey("raw", ikm, "HKDF", false, ["deriveBits", "deriveKey"]);
}
async function hkdfBytes(base, info) {
  const params = { name: "HKDF", hash: "SHA-256", salt: new Uint8Array(), info: enc.encode(info) };
  return new Uint8Array(await crypto.subtle.deriveBits(params, base, 256));
}
async function hkdfAesKey(base, info) {
  const params = { name: "HKDF", hash: "SHA-256", salt: new Uint8Array(), info: enc.encode(info) };
  return crypto.subtle.deriveKey(params, base, { name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
}

export const newSalt = () => toB64url(random(16));

/// Run Argon2id in a worker (keeps the page responsive) → 32 bytes.
function argon2id(password, salt, m, t, p) {
  return new Promise((resolve, reject) => {
    const worker = new Worker("/argon2-worker.js");
    const finish = (fn, value) => {
      worker.terminate(); // also frees its 64 MiB
      fn(value);
    };
    worker.onmessage = ({ data }) =>
      data.error ? finish(reject, new Error(data.error)) : finish(resolve, data.result);
    worker.onerror = () => finish(reject, new Error("Couldn't derive the keys. Check your connection and try again."));
    worker.postMessage({ password, salt, m, t, p }, [password.buffer]);
  });
}

/// The least Argon2 work accepted: the account's parameters come from the
/// server, and a server taken over could ask for almost none, to then guess the
/// password quickly from the login key. (A server taken over could also change
/// this page; the Android app, whose code doesn't come from the server, has the
/// same check.) 64 MiB, 3 passes.
const MIN_MEMORY_KB = 65536;
const MIN_PASSES = 3;

/// Argon2 parameters [memory in KiB, passes, lanes] from the server's
/// "argon2id-m-t-p", checked before anything is computed.
export function argon2Params(kdf) {
  const match = /^argon2id-(\d+)-(\d+)-(\d+)$/.exec(kdf);
  if (!match) throw new Error("This page is out of date. Please reload it.");
  const [m, t, p] = match.slice(1).map(Number);
  if (m < MIN_MEMORY_KB || t < MIN_PASSES || p < 1) {
    throw new Error("The server asked for a weaker protection of your password than this page allows. Your password wasn't sent.");
  }
  return [m, t, p];
}

async function masterKey(password, salt, kdf) {
  const [m, t, p] = argon2Params(kdf);
  return argon2id(enc.encode(password.normalize("NFC")), salt, m, t, p);
}

/// Login key (base64url, for the server) and unlock key (CryptoKey, stays here).
/// Deliberately slow (about a second on a phone) to make password guessing expensive.
export async function passwordKeys(password, salt, kdf) {
  const master = await masterKey(password, fromB64url(salt), kdf);
  const base = await hkdf(master);
  return {
    authKey: toB64url(await hkdfBytes(base, "jb-apps login v1")),
    unlockKey: await hkdfAesKey(base, "jb-apps unlock v1"),
  };
}

/// Same idea for the recovery key (already random, so no slow Argon2 needed).
export async function recoveryKeys(recoveryBytes) {
  const base = await hkdf(recoveryBytes);
  return {
    authKey: toB64url(await hkdfBytes(base, "jb-apps recovery login v1")),
    unlockKey: await hkdfAesKey(base, "jb-apps recovery unlock v1"),
  };
}

// ---- The data key ----

/// Extractable only so it can be locked; the copies kept on the device aren't.
export const newDataKey = () =>
  crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, true, ["encrypt", "decrypt"]);

const KEY_AAD = enc.encode("jb-apps data key v1");

/// Lock the data key with an unlock key → base64url(iv | encrypted key).
export async function wrapDataKey(unlockKey, dataKey) {
  const raw = await crypto.subtle.exportKey("raw", dataKey);
  const iv = random(12);
  const ct = await crypto.subtle.encrypt({ name: "AES-GCM", iv, additionalData: KEY_AAD }, unlockKey, raw);
  return toB64url(concat(iv, new Uint8Array(ct)));
}

/// Unlock the data key. Throws if the unlock key is wrong (wrong password).
export async function unwrapDataKey(unlockKey, wrapped, extractable = false) {
  const bytes = fromB64url(wrapped);
  const raw = await crypto.subtle.decrypt(
    { name: "AES-GCM", iv: bytes.slice(0, 12), additionalData: KEY_AAD }, unlockKey, bytes.slice(12));
  return crypto.subtle.importKey("raw", raw, "AES-GCM", extractable, ["encrypt", "decrypt"]);
}

// ---- Encrypting data ----

/// Encrypt a JSON value. `context` (e.g. "todo:<id>") is authenticated but
/// not stored: a value copied to another record fails to decrypt.
export async function encryptJson(key, value, context) {
  const iv = random(12);
  const ct = await crypto.subtle.encrypt(
    { name: "AES-GCM", iv, additionalData: enc.encode(context) }, key, enc.encode(JSON.stringify(value)));
  return "v1." + toB64url(concat(iv, new Uint8Array(ct)));
}

export async function decryptJson(key, text, context) {
  if (!text?.startsWith("v1.")) throw new Error("unknown encryption format");
  const bytes = fromB64url(text.slice(3));
  const plain = await crypto.subtle.decrypt(
    { name: "AES-GCM", iv: bytes.slice(0, 12), additionalData: enc.encode(context) }, key, bytes.slice(12));
  return JSON.parse(dec.decode(plain));
}

// ---- Recovery key: 128 random bits, written as 26 characters ----
// Crockford base32: no I, L, O or U, so it's hard to misread or mistype.

const BASE32 = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

export function newRecoveryKey() {
  const bytes = random(16);
  let bits = "";
  for (const b of bytes) bits += b.toString(2).padStart(8, "0");
  bits = bits.padEnd(130, "0");
  let text = "";
  for (let i = 0; i < 130; i += 5) text += BASE32[parseInt(bits.slice(i, i + 5), 2)];
  return { bytes, text: text.match(/.{1,4}/g).join("-") };
}

/// Parse a typed recovery key (case, spaces and dashes don't matter).
export function parseRecoveryKey(text) {
  const clean = text.toUpperCase().replace(/[\s-]/g, "").replace(/O/g, "0").replace(/[IL]/g, "1");
  if (clean.length !== 26 || [...clean].some((c) => !BASE32.includes(c))) return null;
  let bits = "";
  for (const c of clean) bits += BASE32.indexOf(c).toString(2).padStart(5, "0");
  return Uint8Array.from({ length: 16 }, (_, i) => parseInt(bits.slice(i * 8, i * 8 + 8), 2));
}

// ---- Keeping the unlocked key on this device ----
// A CryptoKey can be stored in IndexedDB without exposing its bytes.

function keysDb() {
  return new Promise((resolve, reject) => {
    const req = indexedDB.open("keys", 1);
    req.onupgradeneeded = () => req.result.createObjectStore("keys");
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}

async function keysStore(mode, fn) {
  const db = await keysDb();
  return new Promise((resolve, reject) => {
    const tx = db.transaction("keys", mode);
    const req = fn(tx.objectStore("keys"));
    tx.oncomplete = () => resolve(req?.result);
    tx.onerror = () => reject(tx.error);
  });
}

/// { me: {id, username}, key } of the user unlocked on this device, or null.
export const loadSession = async () => (await keysStore("readonly", (s) => s.get("session"))) ?? null;
export const saveSession = (me, key) =>
  keysStore("readwrite", (s) => s.put({ me: { id: me.id, username: me.username }, key }, "session"));
export const clearSession = () => keysStore("readwrite", (s) => s.delete("session"));
