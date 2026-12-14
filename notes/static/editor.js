// Markdown rendering and small editing helpers for the textarea.

import { Marked } from "/vendor/marked.esm.js";
import DOMPurify from "/vendor/purify.es.mjs";

// GitHub-flavoured Markdown (tables, task lists, ~~strike~~, autolinks);
// a single line break is a line break, as people expect in notes.
const marked = new Marked({ gfm: true, breaks: true });

// Links open in a new tab, without telling the other site where they came from.
DOMPurify.addHook("afterSanitizeAttributes", (node) => {
  if (node.tagName === "A" && node.getAttribute("href")) {
    node.setAttribute("target", "_blank");
    node.setAttribute("rel", "noopener noreferrer");
  }
});

/// Markdown → safe HTML. Raw HTML in a note is allowed, but DOMPurify
/// removes anything that could run code (scripts, event handlers, ...).
export function renderMarkdown(text) {
  return DOMPurify.sanitize(marked.parse(text), {
    ADD_ATTR: ["target"],
    FORBID_TAGS: ["style", "form", "button", "textarea", "select"],
  });
}

// ---- Task list checkboxes: clicking one in the preview edits the text ----

const TASK = /^(\s*(?:[-*+]|\d+[.)])\s+)\[([ xX])\]/;

/// Toggle the n-th "- [ ]" item of the text (fenced code blocks don't count,
/// as in the rendered preview).
export function toggleTask(text, n) {
  const lines = text.split("\n");
  let fence = null;
  let count = 0;
  for (let i = 0; i < lines.length; i++) {
    const f = lines[i].match(/^\s*(`{3,}|~{3,})/);
    if (f) {
      if (!fence) fence = f[1][0];
      else if (f[1][0] === fence) fence = null;
      continue;
    }
    if (fence) continue;
    const m = lines[i].match(TASK);
    if (m && count++ === n) {
      const mark = m[2] === " " ? "x" : " ";
      lines[i] = m[1] + `[${mark}]` + lines[i].slice(m[0].length);
      return lines.join("\n");
    }
  }
  return text;
}

// ---- Editing the textarea ----

/// Replace the selection, keeping the browser's undo history when possible.
function insert(ta, text, selectStart, selectEnd) {
  ta.focus();
  const start = ta.selectionStart;
  if (!document.execCommand?.("insertText", false, text)) {
    ta.setRangeText(text, start, ta.selectionEnd, "end");
    ta.dispatchEvent(new Event("input", { bubbles: true }));
  }
  if (selectStart !== undefined) ta.setSelectionRange(start + selectStart, start + selectEnd);
}

/// **bold**, *italic*, `code`, [link](url): wrap the selection (or a placeholder).
export function wrap(ta, before, after, placeholder) {
  const selected = ta.value.slice(ta.selectionStart, ta.selectionEnd) || placeholder;
  insert(ta, before + selected + after, before.length, before.length + selected.length);
}

/// Add (or remove, if every line has it) a prefix such as "# ", "- ", "> "
/// on each selected line.
export function toggleLinePrefix(ta, prefix) {
  const value = ta.value;
  const start = value.lastIndexOf("\n", ta.selectionStart - 1) + 1;
  let end = value.indexOf("\n", ta.selectionEnd - (ta.selectionEnd > ta.selectionStart ? 1 : 0));
  if (end === -1) end = value.length;
  const lines = value.slice(start, end).split("\n");
  const all = lines.every((l) => l.startsWith(prefix));
  const changed = lines.map((l) => (all ? l.slice(prefix.length) : prefix + l)).join("\n");
  ta.setSelectionRange(start, end);
  insert(ta, changed, 0, changed.length);
}

/// Enter in a list continues it ("- ", "1. ", "- [ ] "); Enter on an empty
/// item ends the list. Returns true if it handled the key.
export function continueList(ta) {
  if (ta.selectionStart !== ta.selectionEnd) return false;
  const pos = ta.selectionStart;
  const lineStart = ta.value.lastIndexOf("\n", pos - 1) + 1;
  const line = ta.value.slice(lineStart, pos);
  const m = line.match(/^(\s*)([-*+]|(\d+)([.)]))\s+(\[[ xX]\]\s+)?/);
  if (!m) return false;
  if (line.length === m[0].length) {
    // Empty item: remove the marker instead of adding another one. (Not via
    // insert(): inserting "" leaves Chromium's cursor one character off.)
    ta.setRangeText("", lineStart, pos, "start");
    ta.dispatchEvent(new Event("input", { bubbles: true }));
    return true;
  }
  const marker = m[3] ? `${Number(m[3]) + 1}${m[4]}` : m[2];
  insert(ta, `\n${m[1]}${marker} ${m[5] ? "[ ] " : ""}`);
  return true;
}

// ---- Note titles for the list ----

/// First non-empty line without Markdown markers, and a snippet of what follows.
export function summary(text) {
  const clean = (l) =>
    l.replace(/^\s*(#{1,6}\s+|>\s*|[-*+]\s+(\[[ xX]\]\s+)?|\d+[.)]\s+)/, "")
      .replace(/[*_`~]/g, "")
      .replace(/\[([^\]]*)\]\([^)]*\)/g, "$1")
      .trim();
  const lines = text.split("\n").map(clean).filter(Boolean);
  return { title: lines[0] ?? "", snippet: lines.slice(1, 3).join(" ") };
}
