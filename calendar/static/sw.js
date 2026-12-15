// Service worker: makes the app open offline, and shows reminder notifications.
// The server replaces __VERSION__ with a hash of the frontend files, so every
// change produces a new service worker and browsers update automatically.

const CACHE = "calendar-__VERSION__";
const FILES = [
  "/", "/style.css", "/app.js", "/store.js", "/views.js", "/recurrence.js", "/series.js", "/auth.js", "/e2ee.js", "/apps.js", "/apps.css",
  "/manifest.webmanifest", "/icon.svg", "/icon-192.png", "/icon-512.png",
];

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches.open(CACHE)
      .then((cache) => cache.addAll(FILES.map((f) => new Request(f, { cache: "reload" }))))
      .then(() => self.skipWaiting()),
  );
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k))))
      .then(() => self.clients.claim()),
  );
});

// App files come from the cache (works offline). The API is never cached:
// the app keeps its data in IndexedDB and syncs it itself.
self.addEventListener("fetch", (event) => {
  const url = new URL(event.request.url);
  if (event.request.method !== "GET" || url.origin !== location.origin || url.pathname.startsWith("/api/")) return;
  const key = event.request.mode === "navigate" ? "/" : event.request;
  event.respondWith(caches.match(key).then((hit) => hit ?? fetch(event.request)));
});

// ---- Notifications ----

const pad = (n) => String(n).padStart(2, "0");
const ymd = (d) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;

function localStart(data) {
  if (!data.all_day) return new Date(data.start);
  const [y, m, d] = data.start.split("-").map(Number);
  return new Date(y, m - 1, d);
}

function describe(data) {
  const start = localStart(data);
  const today = ymd(new Date()) === ymd(start);
  const day = today ? "" : new Intl.DateTimeFormat(undefined, { weekday: "short", day: "numeric", month: "short" }).format(start) + ", ";
  if (data.all_day) return `${day}all day`;
  const time = new Intl.DateTimeFormat(undefined, { hour: "2-digit", minute: "2-digit" });
  return `${day}${time.format(start)} – ${time.format(new Date(data.end))}`;
}

// For a repeating event, start/end are those of the occurrence the reminder
// is for (the device computed them, see recurrence.js upcomingReminders).
//
// The server can't read event titles (end-to-end encryption). The reminder
// carries the encrypted data, which is decrypted here with the key this
// device unlocked (see e2ee.js); if it was too big to send, the title comes
// from this device's own copy of the calendar.

function idbGet(dbName, store, key) {
  return new Promise((resolve) => {
    const req = indexedDB.open(dbName);
    req.onupgradeneeded = () => req.transaction.abort(); // doesn't exist: don't create it
    req.onerror = () => resolve(undefined);
    req.onsuccess = () => {
      const db = req.result;
      try {
        const get = db.transaction(store).objectStore(store).get(key);
        get.onsuccess = () => resolve(get.result);
        get.onerror = () => resolve(undefined);
      } catch {
        resolve(undefined);
      } finally {
        db.close();
      }
    };
  });
}

// Same format as e2ee.js decryptJson: "v1." + base64url(iv | ciphertext).
async function decryptTitle(text, id) {
  const session = await idbGet("keys", "keys", "session");
  if (!session || !text?.startsWith("v1.")) return null;
  const b64 = text.slice(3).replace(/-/g, "+").replace(/_/g, "/");
  const bytes = Uint8Array.from(atob(b64 + "=".repeat((4 - (b64.length % 4)) % 4)), (c) => c.charCodeAt(0));
  const plain = await crypto.subtle.decrypt(
    { name: "AES-GCM", iv: bytes.slice(0, 12), additionalData: new TextEncoder().encode(`calendar-event:${id}`) },
    session.key, bytes.slice(12));
  return JSON.parse(new TextDecoder().decode(plain)).title;
}

async function reminderTitle(data) {
  if (!data.id) return null;
  try {
    return (await decryptTitle(data.data, data.id)) ?? (await idbGet("calendar", "events", data.id))?.title;
  } catch {
    return (await idbGet("calendar", "events", data.id))?.title;
  }
}

self.addEventListener("push", (event) => {
  const data = event.data?.json() ?? {};
  const url = data.id ? `/#day/${ymd(localStart(data))}` : "/";
  event.waitUntil(
    reminderTitle(data).then((title) =>
      self.registration.showNotification(data.title ?? title ?? "Calendar reminder", {
        body: data.body ?? describe(data),
        tag: data.id, // a re-sent reminder replaces the old one
        icon: "/icon-192.png",
        data: { url },
      })),
  );
});

// Tapping the notification opens the app on that day.
self.addEventListener("notificationclick", (event) => {
  event.notification.close();
  const url = event.notification.data?.url ?? "/";
  event.waitUntil(
    self.clients.matchAll({ type: "window", includeUncontrolled: true }).then((windows) => {
      const open = windows[0];
      if (open) return open.navigate(url).then((w) => (w ?? open).focus());
      return self.clients.openWindow(url);
    }),
  );
});
