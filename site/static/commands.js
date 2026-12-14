// The site itself: the login sequence and the commands. Every command works
// in English and in French, whatever the current language.

import * as term from "/terminal.js";
import { TEXT, EMAIL } from "/text.js";
import { BANNERS } from "/banner.js";

let lang = localStorage.getItem("lang") ?? (navigator.language?.toLowerCase().startsWith("fr") ? "fr" : "en");
const t = () => TEXT[lang];

function setLanguage(value) {
  lang = value;
  localStorage.setItem("lang", value);
  document.documentElement.lang = value;
}
setLanguage(lang);

// ---- Commands ----

const COMMANDS = [
  // Shown in the list, in this order.
  { names: ["help", "aide"], menu: "help", run: help },
  { names: ["resume", "cv"], menu: "resume", run: () => term.print(t().resume, { delay: 40 }) },
  { names: ["contact"], menu: "contact", run: contact },
  { names: ["change_language", "changer_langue"], menu: "change_language", run: changeLanguage },
  { names: ["projects", "projets"], menu: "projects", run: projects },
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

async function help() {
  // The menu shows each command's name in the current language only (names
  // are [english, french]); typing either one always works.
  const entries = COMMANDS.filter((c) => c.menu).map((c) => ({
    name: (lang === "fr" && c.names[1]) || c.names[0],
    description: t().commands[c.menu],
  }));
  const width = Math.max(...entries.map((e) => e.name.length)) + 4;
  const wide = term.columns() >= 2 + width + Math.max(...entries.map((e) => e.description.length));
  const lines = [t().commandsTitle];
  for (const { name, description } of entries) {
    if (wide) lines.push(`  [[${name}]]${" ".repeat(width - name.length)}${description}`);
    else lines.push(`  [[${name}]]`, `      ${description}`);
  }
  lines.push("", t().hint);
  await term.print(lines, { delay: 60 });
}

// ---- change_language / changer_langue ----

async function changeLanguage(args) {
  const wanted = (args[0] ?? "").toLowerCase();
  if (["en", "english", "anglais"].includes(wanted)) setLanguage("en");
  else if (["fr", "french", "francais", "français"].includes(wanted)) setLanguage("fr");
  else setLanguage(lang === "en" ? "fr" : "en");
  await term.print(t().languageSet);
}

// ---- projects / projets ----

async function projects() {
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
  await term.print(t().contactIntro(EMAIL));
  const f = t().form;
  const fields = [
    ["name", f.name, "input", { autocomplete: "name", maxLength: 100 }],
    ["email", f.email, "input", { type: "email", autocomplete: "email", inputMode: "email", maxLength: 254 }],
    ["message", f.message, "textarea", { rows: 4, maxLength: 5000 }],
  ];
  const width = Math.max(...fields.map(([, label]) => label.length));
  const rule = (title) => title + "-".repeat(Math.max(4, Math.min(56, term.columns() - 2) - title.length));

  const form = document.createElement("form");
  form.className = "contact form-active";
  form.noValidate = true;
  const line = (text, className = "") => {
    const div = document.createElement("div");
    div.className = `line ${className}`.trim();
    div.textContent = text;
    return div;
  };
  form.append(line(""), line(rule(f.title)));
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
  form.append(trap);

  const buttons = document.createElement("div");
  buttons.className = "line buttons";
  const send = Object.assign(document.createElement("button"), { type: "submit", textContent: `[ ${f.send} ]` });
  const cancel = Object.assign(document.createElement("button"), { type: "button", textContent: `[ ${f.cancel} ]` });
  buttons.append(send, " ", cancel);
  const status = document.createElement("div");
  form.append(buttons, line(f.help, "dim"), line(rule("")), status);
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
    const last = localStorage.getItem("lastLogin");
    lines.push(last ? `Last login: ${ctime(new Date(Number(last)))} from ${system?.ip ?? "127.0.0.1"}` : t().firstLogin);
    localStorage.setItem("lastLogin", Date.now());
    await term.print(lines, { delay: 70 });
    await term.print("");
    await term.printBanner(BANNERS);
    await term.print(["", t().welcome, ""], { delay: 70 });
    await help();
  });
  term.focusPrompt();
}

// ---- tmux status bar (shown on phones) ----

function setWindow(name) {
  document.querySelector("#tmux-window").textContent = `0:${name.slice(0, 16)}*`;
}

function clock() {
  const d = new Date();
  const month = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"][d.getMonth()];
  document.querySelector("#tmux-clock").textContent =
    `"johanbaskovec.fr" ${pad(d.getHours())}:${pad(d.getMinutes())} ${pad(d.getDate())}-${month}-${String(d.getFullYear()).slice(2)}`;
}
clock();
setInterval(clock, 10_000);

// ---- Start ----

term.onCommand(execute, allNames);
login({ typeSsh: true });
