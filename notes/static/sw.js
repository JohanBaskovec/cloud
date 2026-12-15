// Service worker: makes the app open offline. The server stamps CACHE below
// with a hash of the frontend files (src/main.rs), so every change produces a
// new service worker and browsers update automatically.

const CACHE = "notes-__VERSION__";
const FILES = [
  "/", "/style.css", "/app.js", "/store.js", "/model.js", "/editor.js",
  "/vendor/marked.esm.js", "/vendor/purify.es.mjs", "/auth.js", "/e2ee.js", "/apps.js", "/apps.css",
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
// the app keeps the notes in IndexedDB and syncs them itself (store.js).
self.addEventListener("fetch", (event) => {
  const url = new URL(event.request.url);
  if (event.request.method !== "GET" || url.origin !== location.origin || url.pathname.startsWith("/api/")) return;
  const key = event.request.mode === "navigate" ? "/" : event.request;
  event.respondWith(caches.match(key).then((hit) => hit ?? fetch(event.request)));
});
