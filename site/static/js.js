// Loaded before the page is shown. With JavaScript, the terminal (commands.js)
// replaces the page's HTML version: hide that version until it does, so it
// doesn't flash. If the terminal doesn't start, show the HTML version anyway.
const root = document.documentElement;
root.classList.add("js");
setTimeout(() => root.classList.contains("ready") || root.classList.remove("js"), 4000);
