// The websites were installed as offline apps (service workers). This page
// replaces them: remove any that is still registered, so it shows up.
if ("serviceWorker" in navigator) {
  navigator.serviceWorker.getRegistrations().then((all) => all.forEach((r) => r.unregister()));
}
