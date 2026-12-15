// Service worker: makes the app open offline, and shows reminder notifications.
// The server replaces __VERSION__ with a hash of the frontend files, so every
// change produces a new service worker and browsers update automatically.

const CACHE = "todo-__VERSION__";
const FILES = [
  "/", "/style.css", "/app.js", "/store.js", "/dates.js", "/drag.js", "/auth.js", "/e2ee.js", "/apps.js", "/apps.css",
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

// The server can't read todos (end-to-end encryption). A reminder carries the
// todo's encrypted data, which is decrypted here with the key this device
// unlocked (see e2ee.js); if it was too big to send, or doesn't decrypt, the
// todo comes from this device's own copy (store.js keeps it decrypted).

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
async function decryptTodo(text, id) {
  const session = await idbGet("keys", "keys", "session");
  if (!session || !text?.startsWith("v1.")) return null;
  const b64 = text.slice(3).replace(/-/g, "+").replace(/_/g, "/");
  const bytes = Uint8Array.from(atob(b64 + "=".repeat((4 - (b64.length % 4)) % 4)), (c) => c.charCodeAt(0));
  const plain = await crypto.subtle.decrypt(
    { name: "AES-GCM", iv: bytes.slice(0, 12), additionalData: new TextEncoder().encode(`todo:${id}`) },
    session.key, bytes.slice(12));
  return JSON.parse(new TextDecoder().decode(plain));
}

async function findTodo(data) {
  if (!data.id) return null;
  try {
    return (await decryptTodo(data.data, data.id)) ?? (await idbGet("todo", "todos", data.id));
  } catch {
    return idbGet("todo", "todos", data.id);
  }
}

// "Due today at 14:00", "Due tomorrow", "Due Mon 21 Dec"... in the phone's
// language and time zone (the same words as dates.js, kept short here).
function describeDue(todo) {
  if (!todo?.due) return "Reminder";
  const pad = (n) => String(n).padStart(2, "0");
  const now = new Date();
  const ymd = (d) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
  const [y, m, d] = todo.due.split("-").map(Number);
  const day = new Date(y, m - 1, d);
  const tomorrow = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1);
  const dayText = todo.due === ymd(now) ? "today"
    : todo.due === ymd(tomorrow) ? "tomorrow"
    : new Intl.DateTimeFormat(undefined, { weekday: "short", day: "numeric", month: "short" }).format(day);
  if (!todo.due_time) return `Due ${dayText}`;
  const [hh, mm] = todo.due_time.split(":").map(Number);
  const time = new Intl.DateTimeFormat(undefined, { hour: "numeric", minute: "2-digit" }).format(new Date(y, m - 1, d, hh, mm));
  return `Due ${dayText} at ${time}`;
}

self.addEventListener("push", (event) => {
  const data = event.data?.json() ?? {};
  event.waitUntil(
    findTodo(data).then((todo) =>
      self.registration.showNotification(data.title ?? todo?.title ?? "Todo reminder", {
        body: data.body ?? describeDue(todo),
        tag: data.id, // a re-sent reminder replaces the old one
        icon: "/icon-192.png",
        data: { url: todo?.list ? `/#list/${todo.list}` : "/" },
      })),
  );
});

// Tapping the notification opens the app on the todo's list.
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
