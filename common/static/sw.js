// Replaces the websites' old service worker, which served the app from its
// cache, even offline. Browsers fetch this file to look for an update: it
// takes over, deletes the cached website, removes itself and reloads the open
// tabs, which then show the page that links to the Android app.
self.addEventListener("install", () => self.skipWaiting());

self.addEventListener("activate", (event) => {
  event.waitUntil((async () => {
    for (const key of await caches.keys()) await caches.delete(key);
    await self.registration.unregister();
    for (const client of await self.clients.matchAll({ type: "window" })) client.navigate(client.url);
  })());
});
