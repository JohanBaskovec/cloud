// A small terminal emulator: prints lines one by one, reads commands with a
// blinking block cursor, history and Tab completion. Works with a keyboard,
// a mouse (click a command to run it) and touch.

const $ = (sel) => document.querySelector(sel);
const screen = $("#screen");
const output = $("#output");
const promptLine = $("#prompt");
const input = $("#input");
const [before, cursor, after] = ["#before", "#cursor", "#after"].map($);

let busy = 0;          // > 0 while something is printing
let skipping = false;  // a key or tap asked to finish printing now
let waiting = [];      // resolvers of the current delays, for skipping
const history = JSON.parse(sessionStorage.getItem("history") ?? "[]");
let historyPos = history.length;
let handler = () => {};
let completions = () => [];
let instant = false;   // no delays at all (pre-rendering the HTML version)
let linkFor = (cmd) => `#${encodeURIComponent(cmd)}`;

/// No animation: everything appears at once.
export function setInstant(value) {
  instant = value;
}

/// Where a [[command]] link points without JavaScript.
export function setLinker(fn) {
  linkFor = fn;
}

// ---- Printing ----

function wait(ms) {
  if (skipping || instant || ms <= 0) return Promise.resolve();
  return new Promise((resolve) => {
    const timer = setTimeout(resolve, ms);
    waiting.push(() => (clearTimeout(timer), resolve()));
  });
}

/// Pause inside a sequence (skippable like printing).
export const pause = wait;

/// Finish the current printing immediately.
export function skip() {
  if (!busy || !waiting.length) return;
  skipping = true;
  waiting.splice(0).forEach((resolve) => resolve());
}

/// Run `fn` with the prompt hidden (the "program" is running).
export async function run(fn) {
  busy++;
  promptLine.hidden = true;
  try {
    return await fn();
  } finally {
    if (--busy === 0) {
      skipping = false;
      promptLine.hidden = false;
      renderInput();
      scrollDown();
      // Back to the prompt, unless the visitor is somewhere else on purpose.
      const active = document.activeElement;
      if (!active || active === document.body || output.contains(active)) focusPrompt();
    }
  }
}

export const isBusy = () => busy > 0;

function scrollDown() {
  screen.scrollTop = screen.scrollHeight;
}

// Markup: [[cmd]] / [[cmd|label]] command links, <<url|label>> links,
// ~~strike~~, **bold**. Everything else is plain text (never HTML).
const MARKUP = /\[\[([^\]|]+)(?:\|([^\]]+))?\]\]|<<((?:https?:\/\/|mailto:)[^|>]+)\|([^>]+)>>|~~(.+?)~~|\*\*(.+?)\*\*/g;

export function parse(text) {
  const nodes = [];
  let last = 0;
  for (const m of text.matchAll(MARKUP)) {
    if (m.index > last) nodes.push(document.createTextNode(text.slice(last, m.index)));
    let el;
    if (m[1]) {
      el = document.createElement("a");
      el.href = linkFor(m[1]);
      el.className = "cmd";
      el.dataset.cmd = m[1];
      el.textContent = m[2] ?? m[1];
    } else if (m[3]) {
      el = document.createElement("a");
      el.href = m[3];
      el.className = "ext";
      if (m[3].startsWith("http")) Object.assign(el, { target: "_blank", rel: "noopener noreferrer" });
      el.textContent = m[4];
    } else if (m[5]) {
      el = document.createElement("s");
      el.textContent = m[5];
    } else {
      el = document.createElement("strong");
      el.textContent = m[6];
    }
    nodes.push(el);
    last = m.index + m[0].length;
  }
  if (last < text.length) nodes.push(document.createTextNode(text.slice(last)));
  return nodes;
}

function lineElement(text, className, plain = false, indent = true) {
  const div = document.createElement("div");
  div.className = className ? `line ${className}` : "line";
  // Indented lines keep their indent when they wrap (narrow screens), and
  // "- " bullets hang: wrapped text lines up after the dash. Classes, not
  // inline styles: the pre-rendered HTML has a strict CSP.
  const spaces = indent ? Math.min(text.match(/^ */)[0].length, 8) : 0;
  if (spaces && spaces < text.length) {
    div.classList.add(`indent-${spaces}`);
    if (text.startsWith("- ", spaces)) div.classList.add("bullet");
    text = text.slice(spaces);
  }
  // "name<TAB>description": two columns, stacked on narrow screens (CSS).
  const tab = plain ? -1 : text.indexOf("\t");
  if (tab >= 0) {
    div.classList.add("cols");
    const [a, b] = [document.createElement("span"), document.createElement("span")];
    a.className = "col1";
    b.className = "col2";
    a.append(...parse(text.slice(0, tab)));
    b.append(...parse(text.slice(tab + 1)));
    div.append(a, b);
    return div;
  }
  if (text === "") div.append(" ");
  else if (plain) div.append(text);
  else div.append(...parse(text));
  return div;
}

/// Print lines one by one, as if the machine was thinking a little.
export async function print(lines, { delay = 45, className = "", into = output, plain = false, indent = true } = {}) {
  for (const text of [].concat(lines)) {
    // Mostly quick, sometimes a short hesitation.
    await wait(delay && delay * (0.4 + Math.random()) + (Math.random() < 0.08 ? 160 : 0));
    into.append(lineElement(text, className, plain, indent));
    scrollDown();
  }
}

/// Append any element (e.g. a form) to the output.
export function show(element) {
  output.append(element);
  scrollDown();
  return element;
}

/// Type `text` character by character (for the opening ssh command).
export async function typeOut(prefixNodes, text, speed = 45) {
  const div = lineElement("");
  div.replaceChildren(...prefixNodes);
  output.append(div);
  for (const ch of text) {
    await wait(speed * (0.5 + Math.random()));
    div.append(ch);
  }
  await wait(250);
}

export function clear() {
  output.replaceChildren();
}

/// Show the remote prompt (user@johanbaskovec.fr:~$) or the visitor's own.
export function setRemote(remote) {
  $("#ps1-remote").hidden = !remote;
  $("#ps1-local").hidden = remote;
}

/// The prompt, as a copy for the output: user@johanbaskovec.fr:~$
export function promptNodes() {
  const ps1 = $("#ps1-remote").hidden ? $("#ps1-local") : $("#ps1-remote");
  const copy = ps1.cloneNode(true);
  copy.removeAttribute("id");
  copy.hidden = false;
  return [copy];
}

// ---- The ASCII-art banner: the widest version that fits ----

let banners = [];

/// Number of characters that fit on one line.
export function columns() {
  const probe = document.createElement("span");
  probe.className = "probe";
  probe.textContent = "0".repeat(100);
  output.append(probe);
  const width = probe.getBoundingClientRect().width / 100;
  probe.remove();
  return Math.max(20, Math.floor(output.clientWidth / width));
}

function fitBanner(element, variants) {
  const cols = columns();
  const variant = variants.find((v) => v.cols <= cols) ?? variants.at(-1);
  // Even the narrowest doesn't fit: make it smaller.
  element.style.fontSize = variant.cols > cols ? `${(cols / variant.cols) * 100}%` : "";
  return variant;
}

export async function printBanner(variants) {
  const element = show(document.createElement("div"));
  element.className = "banner";
  element.setAttribute("role", "img");
  element.setAttribute("aria-label", "JOHANBASKOVEC.FR");
  const variant = fitBanner(element, variants);
  element.dataset.cols = variant.cols;
  banners.push({ element, variants });
  await print(variant.lines, { delay: 18, into: element, plain: true, indent: false });
}

window.addEventListener("resize", () => {
  for (const { element, variants } of banners) {
    if (!element.isConnected) continue;
    const variant = fitBanner(element, variants);
    if (element.dataset.cols !== String(variant.cols)) {
      element.dataset.cols = variant.cols;
      element.replaceChildren(...variant.lines.map((l) => lineElement(l, "", true, false)));
    }
  }
  banners = banners.filter((b) => b.element.isConnected);
});

// ---- Reading commands ----

/// `fn(commandLine)` runs each command; `fnCompletions()` lists command names.
export function onCommand(fn, fnCompletions) {
  handler = fn;
  completions = fnCompletions;
}

function renderInput() {
  const value = input.value;
  const pos = input.selectionStart ?? value.length;
  before.textContent = value.slice(0, pos);
  cursor.textContent = value[pos] ?? " ";
  after.textContent = value.slice(pos + 1);
  // Restart the blink, so the cursor is visible while typing.
  cursor.classList.remove("blink");
  void cursor.offsetWidth;
  cursor.classList.add("blink");
}

function setInput(value) {
  input.value = value;
  input.setSelectionRange(value.length, value.length);
  renderInput();
}

async function submit() {
  const line = input.value;
  setInput("");
  const echo = lineElement("", "echo");
  echo.replaceChildren(...promptNodes(), document.createTextNode(line));
  output.append(echo);
  if (line.trim()) {
    if (history.at(-1) !== line) history.push(line);
    sessionStorage.setItem("history", JSON.stringify(history.slice(-100)));
  }
  historyPos = history.length;
  await run(() => handler(line.trim()));
}

function complete() {
  const value = input.value.trimStart();
  if (!value || value.includes(" ")) return;
  const matches = completions().filter((c) => c.startsWith(value.toLowerCase()));
  if (matches.length === 1) return setInput(matches[0] + " ");
  if (matches.length > 1) {
    // Longest common prefix, then list the choices like bash.
    let prefix = matches[0];
    for (const m of matches) while (!m.startsWith(prefix)) prefix = prefix.slice(0, -1);
    if (prefix.length > value.length) return setInput(prefix);
    const echo = lineElement("");
    echo.replaceChildren(...promptNodes(), document.createTextNode(input.value));
    output.append(echo, lineElement(matches.map((m) => `[[${m}]]`).join("  ")));
    scrollDown();
  }
}

promptLine.addEventListener("submit", (e) => e.preventDefault());
input.addEventListener("input", renderInput);
input.addEventListener("keyup", renderInput);
input.addEventListener("click", renderInput);
document.addEventListener("selectionchange", () => document.activeElement === input && renderInput());

input.addEventListener("keydown", (e) => {
  if (busy) {
    skip();
    if (e.key === "Enter") e.preventDefault();
    return;
  }
  const ctrl = e.ctrlKey && !e.altKey && !e.metaKey;
  if (e.key === "Enter" && !e.isComposing) {
    e.preventDefault();
    submit();
  } else if (e.key === "ArrowUp" || e.key === "ArrowDown") {
    e.preventDefault();
    historyPos = Math.max(0, Math.min(history.length, historyPos + (e.key === "ArrowUp" ? -1 : 1)));
    setInput(history[historyPos] ?? "");
  } else if (e.key === "Tab") {
    e.preventDefault();
    complete();
  } else if (ctrl && e.key === "l") {
    e.preventDefault();
    clear();
  } else if (ctrl && e.key === "c" && input.selectionStart === input.selectionEnd) {
    e.preventDefault();
    const echo = lineElement("");
    echo.replaceChildren(...promptNodes(), document.createTextNode(input.value + "^C"));
    output.append(echo);
    setInput("");
    scrollDown();
  } else if (ctrl && e.key === "u") {
    e.preventDefault();
    setInput("");
  }
});

/// Type a command into the prompt (quickly, so it's visible) and run it.
export async function typeCommand(command) {
  if (busy) return skip();
  setInput("");
  for (const ch of command) {
    input.value += ch;
    renderInput();
    if (!instant) await new Promise((r) => setTimeout(r, 18));
  }
  if (!instant) await new Promise((r) => setTimeout(r, 120));
  await submit();
}

// ---- Mouse and touch ----

const touch = matchMedia("(pointer: coarse)");

/// Focus the prompt, except where that would just pop up a phone keyboard.
export function focusPrompt({ evenOnTouch = false } = {}) {
  if (!busy && (evenOnTouch || !touch.matches) && !document.querySelector(".form-active")) {
    input.focus({ preventScroll: true });
  }
}

output.addEventListener("click", (e) => {
  const link = e.target.closest("a.cmd");
  if (link) {
    e.preventDefault();
    link.blur(); // or Enter would click it again later
    typeCommand(link.dataset.cmd);
  }
});

screen.addEventListener("click", (e) => {
  if (busy) return skip();
  // Not when selecting text to copy it, or clicking a link or form field.
  if (getSelection().toString() || e.target.closest("a, input, textarea, button")) return;
  focusPrompt({ evenOnTouch: true });
});

// Typing anywhere goes to the prompt.
document.addEventListener("keydown", (e) => {
  if (busy) return skip();
  const inField = e.target.closest?.("input, textarea, button");
  if (!inField && e.key.length === 1 && !e.ctrlKey && !e.metaKey && !e.altKey) focusPrompt({ evenOnTouch: true });
});

renderInput();
