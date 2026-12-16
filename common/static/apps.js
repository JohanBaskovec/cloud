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

/// Address of an app. Live: its subdomain (todo.…); from a dev copy
/// (todo-dev.…) to the other dev copies. Local tests (localhost:<port>) have no
/// subdomains, so the links stay on the current page.
function urlOf(id) {
  const { protocol, hostname } = location;
  const [, dev, root] = hostname.match(/^[a-z]+(-dev)?\.(johanbaskovec\.fr)$/) ?? [];
  return root ? `${protocol}//${id}${dev ?? ""}.${root}/` : "#";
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

// ---- The back button closes dialogs ----
//
// On Android, back should close what's open (an event, a form, the menu), as in
// any app. Chrome does that for modal <dialog>s by itself; Firefox instead goes
// back in history, and in an installed app on its first screen that shows a
// blank page. So each open dialog gets its own history entry, with the same
// URL: back removes it and closes the dialog; closing it any other way (Save,
// Close, Escape) removes the entry too.
//
//   closeOnBack(dialog);              // once, at start-up
//   dialog.close(); afterBack(() => location.hash = "#somewhere");
//
// Removing an entry finishes later (history.go is asynchronous), so code that
// changes the URL or reloads right after closing a dialog must use afterBack,
// or the pending "back" would undo that change.

const openDialogs = []; // dialogs that have a history entry, oldest first
let backSteps = 0;      // entries to remove at the end of this task
let traversing = false; // a history.go(-n) of ours hasn't finished yet
const waiting = [];

function removeEntries(n) {
  if (!backSteps) queueMicrotask(() => {
    const steps = backSteps;
    backSteps = 0;
    traversing = true;
    history.go(-steps);
    // Never stay stuck if the browser doesn't report the move.
    setTimeout(() => traversing && finishTraversal(), 1000);
  });
  backSteps += n;
}

function finishTraversal() {
  traversing = false;
  for (const fn of waiting.splice(0)) fn();
}

addEventListener("popstate", () => {
  if (traversing) return finishTraversal();
  // The user pressed back: close the dialogs whose entries are gone.
  const depth = history.state?.dialogs ?? 0;
  while (openDialogs.length > depth) openDialogs.pop().close();
});

/// Give `dialog` a history entry whenever it's opened with showModal().
export function closeOnBack(dialog) {
  const showModal = dialog.showModal.bind(dialog);
  dialog.showModal = () => {
    if (dialog.open) return;
    showModal();
    openDialogs.push(dialog);
    history.pushState({ dialogs: openDialogs.length }, "");
  };
  dialog.addEventListener("close", () => {
    const i = openDialogs.lastIndexOf(dialog);
    if (i < 0) return; // closed by the back button: its entry is already gone
    // Closing a dialog also drops those opened on top of it.
    removeEntries(openDialogs.length - i);
    openDialogs.length = i;
  });
}

/// Run `fn` once the history entries of closed dialogs are removed.
export function afterBack(fn) {
  if (backSteps || traversing) waiting.push(fn);
  else fn();
}

// ---- Redrawing without losing a click ----
//
// A click is a press and a release on the same element. If a sync redraws the
// list in between, the element is gone and nothing happens. So redraws that
// the user didn't cause wait for the release:
//
//   store.bus.addEventListener("change", () => afterPress(reload));

let pressed = false;
let pressTimer = 0;
const afterRelease = new Set();

function released() {
  clearTimeout(pressTimer);
  pressed = false;
  // After the click event, which follows the release.
  setTimeout(() => {
    if (pressed) return; // pressed again already: at the next release
    const fns = [...afterRelease];
    afterRelease.clear();
    for (const fn of fns) fn();
  });
}

addEventListener("pointerdown", () => {
  pressed = true;
  clearTimeout(pressTimer);
  pressTimer = setTimeout(released, 1000); // a long press, or the release was elsewhere
}, true);
for (const type of ["pointerup", "pointercancel"]) addEventListener(type, released, true);

/// Run `fn` now, or after the click if the mouse button is down (once, however often it's asked).
export function afterPress(fn) {
  if (pressed || afterRelease.has(fn)) afterRelease.add(fn);
  else fn();
}
