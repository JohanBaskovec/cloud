// Links between the apps. They share one account, so switching is one tap:
//
//   import { appLinks } from "/apps.js";
//   someMenu.append(appLinks("todo"));
//
// Styled by /apps.css (link it in the page). Offline apps must also cache both
// files in their service worker, or the import fails offline.

const APPS = [
  { id: "todo", name: "Todo" },
  { id: "calendar", name: "Calendar" },
  { id: "notes", name: "Notes" },
];

/// Address of an app. Live: its subdomain. Local tests (localhost:<port>)
/// have no subdomains, so the links stay on the current page.
function urlOf(id) {
  const { protocol, hostname } = location;
  const root = hostname.match(/(?:^|\.)(johanbaskovec\.fr)$/)?.[1];
  return root ? `${protocol}//${id}.${root}/` : "#";
}

/// A <nav> with a link to each app; `current` is marked as the current page.
export function appLinks(current) {
  const nav = document.createElement("nav");
  nav.className = "app-links";
  nav.setAttribute("aria-label", "Apps");
  for (const app of APPS) {
    const link = document.createElement("a");
    link.href = urlOf(app.id);
    link.dataset.app = app.id;
    link.textContent = app.name;
    if (app.id === current) link.setAttribute("aria-current", "page");
    nav.append(link);
  }
  return nav;
}
