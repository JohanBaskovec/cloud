// The site itself: the login sequence and the commands. Every command works
// in English and in French, whatever the current language.

import * as term from "/terminal.js";
import { TEXT, EMAIL } from "/text.js";
import { BANNERS } from "/banner.js";

// Pre-rendering: the server's HTML version is this page, run once with no
// animation (see prerender/prerender.py).
const PRERENDER = new URLSearchParams(location.search).has("prerender");

// ---- Pages: every menu command has its own address, in each language ----

const ROUTES = {
  help: { en: "help", fr: "aide" },
  resume: { en: "resume", fr: "cv" },
  contact: { en: "contact", fr: "contact" },
  projects: { en: "projects", fr: "projets" },
  legal: { en: "legal", fr: "mentions_legales" },
  privacy: { en: "privacy", fr: "confidentialite" },
};
const other = (l) => (l === "en" ? "fr" : "en");
const pathFor = (route, l) => `/${l}/${route ? ROUTES[route][l] : ""}`;

// /fr/cv: French, resume. /cv: resume, in the visitor's language.
const [, prefix, segment] = location.pathname.match(/^\/(?:(en|fr)(?:\/|$))?([^/]*)/) ?? [];
const initialRoute = Object.keys(ROUTES).find((r) => Object.values(ROUTES[r]).includes(segment)) ?? null;
let route = null; // the page we're on, for the address bar

// /run?cmd=whoami&lang=fr: the HTML version's prompt (a form) and links.
const query = new URLSearchParams(location.search);
const runCommand = location.pathname === "/run" ? query.get("cmd") : null;
const queryLang = ["en", "fr"].includes(query.get("lang")) ? query.get("lang") : null;

let lang = prefix ?? queryLang ?? localStorage.getItem("lang") ?? (navigator.language?.toLowerCase().startsWith("fr") ? "fr" : "en");
const t = () => TEXT[lang];

function setLanguage(value, { save = true } = {}) {
  lang = value;
  if (save && !PRERENDER) localStorage.setItem("lang", value);
  document.documentElement.lang = value;
  document.querySelector("#prompt-lang").value = value;
  setMeta();
}

/// Title, description and links for search engines and link previews.
function setMeta() {
  const m = t().meta;
  document.title = route ? `${m.titles[route]} - Johan Baskovec` : m.title;
  const url = `https://johanbaskovec.fr${pathFor(route, lang)}`;
  const set = (selector, attr, value) => document.querySelector(selector)?.setAttribute(attr, value);
  set('meta[name="description"]', "content", m.description);
  set('link[rel="canonical"]', "href", url);
  set('link[hreflang="en"]', "href", `https://johanbaskovec.fr${pathFor(route, "en")}`);
  set('link[hreflang="fr"]', "href", `https://johanbaskovec.fr${pathFor(route, "fr")}`);
  set('link[hreflang="x-default"]', "href", `https://johanbaskovec.fr${pathFor(route, "en")}`);
  set('meta[property="og:title"]', "content", document.title);
  set('meta[property="og:description"]', "content", m.description);
  set('meta[property="og:url"]', "content", url);
  set('meta[property="og:locale"]', "content", lang === "fr" ? "fr_FR" : "en_US");
}

/// Show the page's own address (shareable), without reloading anything.
function setRoute(value) {
  route = value;
  setMeta();
  if (!PRERENDER && location.pathname !== pathFor(route, lang)) history.replaceState(null, "", pathFor(route, lang));
}

/// Where a [[command]] link goes without JavaScript.
function linkFor(cmd) {
  const command = find(cmd);
  if (command?.menu === "change_language") return pathFor(route, other(lang));
  const page = command?.route ?? command?.menu;
  if (page in ROUTES) return pathFor(page, lang);
  return `/run?cmd=${encodeURIComponent(cmd)}&lang=${lang}`;
}

// ---- Commands ----

const COMMANDS = [
  // Shown in the list, in this order.
  { names: ["help", "aide"], menu: "help", run: help },
  { names: ["resume", "cv"], menu: "resume", run: resume },
  { names: ["contact"], menu: "contact", run: contact },
  { names: ["change_language", "changer_langue"], menu: "change_language", run: changeLanguage },
  { names: ["projects", "projets"], menu: "projects", run: projects },
  // Not in the list, but with their own page (linked under the list).
  { names: ["legal", "mentions_legales", "mentions", "mentions-legales"], route: "legal", run: () => page("legal") },
  { names: ["privacy", "confidentialite", "confidentialité", "rgpd", "gdpr"], route: "privacy", run: () => page("privacy") },
  // Not in the list.
  { names: ["?", "h", "man"], run: help },
  { names: ["language", "langue", "lang"], run: changeLanguage },
  { names: ["clear", "effacer", "cls"], run: () => term.clear() },
  { names: ["whoami"], run: () => term.print(t().whoami) },
  { names: ["ls", "dir"], run: () => term.print(t().ls) },
  { names: ["cat", "less", "more"], run: cat },
  { names: ["pwd"], run: () => term.print("/home/user") },
  { names: ["date"], run: () => term.print(new Date().toString(), { plain: true }) },
  { names: ["uname"], run: uname },
  { names: ["echo"], run: (args) => term.print(args.join(" "), { plain: true }) },
  { names: ["history", "historique"], run: showHistory },
  { names: ["sudo", "su"], run: () => term.print(t().sudo) },
  { names: ["rm"], run: (args) => term.print(args.some((a) => a.startsWith("-") && a.includes("r")) ? t().rmrf : "rm: Permission denied") },
  { names: ["vim", "vi", "nano", "emacs", "ed"], run: (_, name) => term.print(t().editor(name)) },
  { names: ["hello", "hi", "bonjour", "salut"], run: () => term.print(t().hello) },
  { names: ["exit", "logout", "quit"], run: logout },
  { names: ["ssh", "reconnect"], run: reconnect },
];

const find = (name) => COMMANDS.find((c) => c.names.includes(name));
const allNames = () => COMMANDS.flatMap((c) => c.names).filter((n) => n.length > 1);

let connected = true;

async function execute(line) {
  if (!line) return;
  const [name, ...args] = line.split(/\s+/);
  const command = find(name.toLowerCase());
  setWindow(command ? command.names[0] : name);
  try {
    if (!connected && !["ssh", "reconnect", "clear", "effacer", "cls"].includes(name.toLowerCase())) {
      return await term.print([`bash: ${name}: command not found`, t().reconnect], { plain: false });
    }
    if (command) return await command.run(args, name.toLowerCase());
    await notFound(name);
  } finally {
    setWindow("bash");
  }
}

async function notFound(name) {
  const lines = [{ text: t().notFound(name), plain: true }];
  const close = closest(name.toLowerCase());
  lines.push(close ? t().didYouMean(close) : t().tryHelp);
  await term.print(lines[0].text, { plain: true, className: "error" });
  await term.print(lines[1]);
}

/// The command name closest to a typo (at most 2 letters off).
function closest(word) {
  let best = null;
  let bestDistance = 3;
  for (const name of allNames()) {
    const d = distance(word, name);
    if (d < bestDistance) [best, bestDistance] = [name, d];
  }
  return best;
}

function distance(a, b) {
  const row = Array.from({ length: b.length + 1 }, (_, i) => i);
  for (let i = 1; i <= a.length; i++) {
    let prev = row[0];
    row[0] = i;
    for (let j = 1; j <= b.length; j++) {
      const tmp = row[j];
      row[j] = Math.min(row[j] + 1, row[j - 1] + 1, prev + (a[i - 1] === b[j - 1] ? 0 : 1));
      prev = tmp;
    }
  }
  return row[b.length];
}

// ---- help / aide ----

async function help({ asCommand = true } = {}) {
  if (asCommand) setRoute("help");
  // The menu shows each command's name in the current language only (names
  // are [english, french]); typing either one always works. Two columns,
  // stacked by CSS when the screen is narrow.
  const lines = [t().commandsTitle];
  for (const c of COMMANDS.filter((c) => c.menu)) {
    const name = (lang === "fr" && c.names[1]) || c.names[0];
    lines.push(`  [[${name}]]\t${t().commands[c.menu]}`);
  }
  lines.push("", t().hint);
  await term.print(lines, { delay: 60 });
  await term.print(t().footer, { className: "dim" });
}

async function page(name) {
  setRoute(name);
  await term.print(t()[name], { delay: 15 });
}

async function resume() {
  setRoute("resume");
  await term.print(t().resume, { delay: 20 });
}

// ---- change_language / changer_langue ----

async function changeLanguage(args) {
  const wanted = (args[0] ?? "").toLowerCase();
  if (["en", "english", "anglais"].includes(wanted)) setLanguage("en");
  else if (["fr", "french", "francais", "français"].includes(wanted)) setLanguage("fr");
  else setLanguage(other(lang));
  setRoute(route);
  await term.print(t().languageSet);
}

// ---- projects / projets ----

async function projects() {
  setRoute("projects");
  await term.print(t().projects, { delay: 350 });
}

// ---- Small hidden commands ----

let system = null; // from /api/info

async function uname(args) {
  const s = system ?? { kernel: "", version: "", machine: "" };
  const all = args.includes("-a") || args.includes("--all");
  await term.print(all ? `Linux johanbaskovec.fr ${s.kernel} ${s.version} ${s.machine} GNU/Linux` : "Linux", { plain: true });
}

async function cat(args) {
  const file = (args[0] ?? "").toLowerCase();
  if (["resume.txt", "cv.txt"].includes(file)) return find("resume").run([]);
  if (file === "contact.txt") return contact();
  await term.print(`${args[0] ?? "cat"}: No such file or directory`, { plain: true, className: "error" });
}

async function showHistory() {
  const history = JSON.parse(sessionStorage.getItem("history") ?? "[]");
  await term.print(history.map((h, i) => `${String(i + 1).padStart(5)}  ${h}`), { delay: 10, plain: true });
}

async function logout() {
  await term.print(t().logout, { delay: 250 });
  connected = false;
  term.setRemote(false);
  await term.print(["", t().reconnect]);
}

async function reconnect() {
  connected = true;
  term.setRemote(true);
  term.clear();
  await login({ typeSsh: false });
}

// ---- contact ----

async function contact() {
  setRoute("contact");
  await term.print(t().contactIntro(EMAIL));
  const f = t().form;
  const fields = [
    ["name", f.name, "input", { autocomplete: "name", maxLength: 100 }],
    ["email", f.email, "input", { type: "email", autocomplete: "email", inputMode: "email", maxLength: 254 }],
    ["message", f.message, "textarea", { rows: 4, maxLength: 5000 }],
  ];
  const width = Math.max(...fields.map(([, label]) => label.length));
  // Cut by CSS at the edge of the screen.
  const rule = (title) => title + "-".repeat(56 - title.length);

  // A real form, so it also works without JavaScript (the server answers
  // with a page); with JavaScript, it's sent with fetch.
  const form = document.createElement("form");
  form.className = "contact form-active";
  form.noValidate = true;
  form.method = "post";
  form.action = "/api/contact";
  const line = (text, className = "") => {
    const div = document.createElement("div");
    div.className = `line ${className}`.trim();
    div.textContent = text;
    return div;
  };
  form.append(line(""), line(rule(f.title), "rule"));
  for (const [name, label, tag, attrs] of fields) {
    const row = document.createElement("label");
    row.className = `field ${tag}`;
    const span = document.createElement("span");
    span.className = "label";
    span.textContent = `${label.padEnd(width)} > `;
    const el = Object.assign(document.createElement(tag), { name, ...attrs });
    el.spellcheck = tag === "textarea";
    if (tag === "textarea") {
      // Grows with the text, like lines in a terminal.
      el.addEventListener("input", () => (el.rows = Math.max(4, el.value.split("\n").length)));
    }
    row.append(span, el);
    form.append(row);
  }
  // Bots fill in every field; people never see this one.
  const trap = Object.assign(document.createElement("input"), { name: "website", tabIndex: -1, autocomplete: "off" });
  trap.className = "trap";
  trap.setAttribute("aria-hidden", "true");
  form.append(trap, Object.assign(document.createElement("input"), { type: "hidden", name: "lang", value: lang }));

  const buttons = document.createElement("div");
  buttons.className = "line buttons";
  const send = Object.assign(document.createElement("button"), { type: "submit", textContent: `[ ${f.send} ]` });
  const cancel = Object.assign(document.createElement("button"), { type: "button", textContent: `[ ${f.cancel} ]` });
  cancel.className = "js-only"; // the HTML version has no cancel: just leave the page
  buttons.append(send, " ", cancel);
  const status = document.createElement("div");
  status.className = "status";
  const privacy = line("", "dim");
  privacy.replaceChildren(...term.parse(f.privacy));
  form.append(buttons, line(f.help, "dim js-only"), privacy, line(rule(""), "rule"), status);
  term.show(form);
  form.elements.name.focus({ preventScroll: true });

  return new Promise((resolve) => {
    const finish = () => {
      form.classList.remove("form-active");
      for (const el of form.elements) el.disabled = true;
      resolve();
    };

    const report = async (lines, className = "") => {
      status.replaceChildren();
      await term.print(lines, { into: status, className, delay: 20 });
    };

    async function submit() {
      const data = Object.fromEntries(new FormData(form));
      data.lang = lang;
      const email = data.email.trim();
      const problem =
        !data.name.trim() ? "name" :
        !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email) ? "email" :
        !data.message.trim() ? "message" : null;
      if (problem) {
        await report(f.errors[problem], "error");
        form.elements[problem].focus();
        return;
      }
      for (const el of form.elements) el.disabled = true;
      status.replaceChildren();
      const spinner = term.show(document.createElement("div"));
      status.append(spinner);
      spinner.className = "line";
      const frames = ["|", "/", "-", "\\"];
      let frame = 0;
      const timer = setInterval(() => (spinner.textContent = `${f.sending} ${frames[frame++ % 4]}`), 90);
      spinner.textContent = `${f.sending} |`;

      let result;
      try {
        const [res] = await Promise.all([
          fetch("/api/contact", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ ...data, email, lang }),
          }),
          new Promise((r) => setTimeout(r, 700)), // let the spinner spin a little
        ]);
        const body = await res.json().catch(() => null);
        result = res.ok ? "ok" : res.status === 429 ? f.tooMany : body?.error ?? `HTTP ${res.status}`;
      } catch {
        result = f.offline;
      }
      clearInterval(timer);
      spinner.remove();

      if (result === "ok") {
        await report(f.sent, "ok");
        finish();
      } else {
        await report([f.failed(result), f.retry], "error");
        for (const el of form.elements) el.disabled = false;
        if (result === f.tooMany) finish();
      }
    }

    form.addEventListener("submit", (e) => {
      e.preventDefault();
      submit();
    });
    cancel.addEventListener("click", async () => {
      await report(["^C", f.cancelled]);
      finish();
    });
    form.addEventListener("keydown", (e) => {
      if (e.key === "Escape" || (e.ctrlKey && e.key === "c" && !getSelection().toString())) {
        e.preventDefault();
        cancel.click();
      } else if (e.key === "Enter" && (e.ctrlKey || e.metaKey)) {
        e.preventDefault();
        submit();
      } else if (e.key === "Enter" && e.target.tagName === "INPUT" && e.target.name !== "website") {
        // Enter in a one-line field: next field, like a terminal prompt.
        e.preventDefault();
        const next = { name: "email", email: "message" }[e.target.name];
        form.elements[next].focus();
      }
    });
  });
}

// ---- Login: what you see when you arrive ----

const pad = (n) => String(n).padStart(2, "0");
/// "Mon Dec 14 21:03:11 2026", like `last` and sshd.
function ctime(d) {
  const day = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"][d.getDay()];
  const month = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"][d.getMonth()];
  return `${day} ${month} ${String(d.getDate()).padStart(2)} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())} ${d.getFullYear()}`;
}

async function login({ typeSsh }) {
  const info = fetch("/api/info").then((r) => r.json()).catch(() => null);
  await term.run(async () => {
    if (typeSsh) {
      const local = document.querySelector("#ps1-local").cloneNode(true);
      local.removeAttribute("id");
      local.hidden = false;
      await term.typeOut([local], "ssh user@johanbaskovec.fr", 40);
      await term.pause(500); // connecting...
    }
    system = await info;
    const lines = [];
    if (system) {
      lines.push(`Linux johanbaskovec.fr ${system.kernel} ${system.version} ${system.machine}`, system.distro, "");
    }
    const last = PRERENDER ? null : localStorage.getItem("lastLogin");
    lines.push(last ? `Last login: ${ctime(new Date(Number(last)))} from ${system?.ip ?? "127.0.0.1"}` : t().firstLogin);
    if (!PRERENDER) localStorage.setItem("lastLogin", Date.now());
    await term.print(lines, { delay: 70 });
    await term.print("");
    await term.printBanner(BANNERS);
    await term.print(["", t().welcome, ""], { delay: 70 });
    await help({ asCommand: false });
  });
  term.focusPrompt();
}

// ---- tmux status bar (shown on phones) ----

function setWindow(name) {
  document.querySelector("#tmux-window").textContent = `0:${name.slice(0, 16)}*`;
}

function clock() {
  if (PRERENDER) return (document.querySelector("#tmux-clock").textContent = '"johanbaskovec.fr"');
  const d = new Date();
  const month = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"][d.getMonth()];
  document.querySelector("#tmux-clock").textContent =
    `"johanbaskovec.fr" ${pad(d.getHours())}:${pad(d.getMinutes())} ${pad(d.getDate())}-${month}-${String(d.getFullYear()).slice(2)}`;
}
clock();
setInterval(clock, 10_000);

// ---- Start ----

term.onCommand(execute, allNames);
term.setLinker(linkFor);
setLanguage(lang, { save: !prefix && !queryLang }); // an address in a language doesn't change the saved choice

async function start() {
  // The server's HTML version of the page is replaced by the live terminal.
  document.querySelector("#output").replaceChildren();
  document.documentElement.classList.add("js", "ready");
  if (PRERENDER) {
    term.setInstant(true);
    window.prerender = { term, TEXT, lang: () => lang, execute };
  }
  await login({ typeSsh: true });
  const command = initialRoute ? ROUTES[initialRoute][lang] : runCommand;
  if (command) {
    const running = term.typeCommand(command);
    // The contact form waits for the visitor: don't wait for it.
    if (initialRoute === "contact") await new Promise((r) => requestAnimationFrame(r));
    else await running;
  }
  document.documentElement.dataset.rendered = "1";
}
start();
