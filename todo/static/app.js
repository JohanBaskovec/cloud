// Todos are end-to-end encrypted: each one is stored on the server as an
// encrypted blob holding {title, done}, which only the user's devices can read.

import * as auth from "/auth.js";
import { encryptJson, decryptJson } from "/e2ee.js";

const $ = (sel) => document.querySelector(sel);

// Show unexpected JavaScript errors on the page (phones have no visible console).
window.addEventListener("error", (e) => showError(new Error(`Script error: ${e.message}`)));
window.addEventListener("unhandledrejection", (e) =>
  showError(new Error(`Script error: ${e.reason?.message ?? e.reason}`)));

let session = null; // { me, key }
let todos = [];     // decrypted: { id, created_at, title, done, unreadable? }

// Small wrapper around fetch: sends/receives JSON and throws on errors.
// The session cookie is sent automatically by the browser.
async function api(method, path, body) {
  const res = await fetch("/api" + path, {
    method,
    headers: body ? { "Content-Type": "application/json" } : {},
    body: body ? JSON.stringify(body) : undefined,
  });
  if (res.status === 401) {
    start(); // session expired: log in again
    throw new Error("Please log in.");
  }
  const data = res.status === 204 ? null : await res.json().catch(() => null);
  if (!res.ok) throw new Error(data?.error ?? `Request failed (${res.status})`);
  return data;
}

const context = (id) => `todo:${id}`;
const seal = (todo) => encryptJson(session.key, { title: todo.title, done: todo.done }, context(todo.id));

async function open(row) {
  try {
    const { title, done } = await decryptJson(session.key, row.data, context(row.id));
    return { id: row.id, created_at: row.created_at, title, done: !!done };
  } catch {
    return { id: row.id, created_at: row.created_at, title: "Can't decrypt this todo", done: false, unreadable: true };
  }
}

function showError(err) {
  $("#error").textContent = err ? err.message : "";
}

let starting = null;
function start() {
  starting ??= showApp().finally(() => (starting = null));
  return starting;
}

async function showApp() {
  $("#todo-view").hidden = true;
  $("#loading").hidden = true;
  session = await auth.ensureSession($("#auth-view"), "Todo");
  $("#username").textContent = session.me.username;
  $("#todo-view").hidden = false;
  showError(null);
  await run(refresh);
}

async function refresh() {
  todos = await Promise.all((await api("GET", "/todos")).map(open));
  render();
}

function render() {
  // Not done first, newest first.
  const sorted = [...todos].sort((a, b) => a.done - b.done || b.created_at.localeCompare(a.created_at));
  $("#todos").replaceChildren(...sorted.map(todoItem));
}

async function save(todo) {
  await api("PATCH", `/todos/${todo.id}`, { data: await seal(todo) });
}

function todoItem(todo) {
  const li = document.createElement("li");
  li.classList.toggle("done", todo.done);
  li.classList.toggle("unreadable", !!todo.unreadable);

  const checkbox = document.createElement("input");
  checkbox.type = "checkbox";
  checkbox.checked = todo.done;
  checkbox.disabled = !!todo.unreadable;
  checkbox.onchange = () => run(async () => {
    todo.done = checkbox.checked;
    try {
      await save(todo);
    } finally {
      render();
    }
  });

  // textContent (never innerHTML) so user input can't inject HTML.
  const title = document.createElement("span");
  title.textContent = todo.title;
  if (!todo.unreadable) title.ondblclick = () => editTitle(title, todo);

  const del = document.createElement("button");
  del.textContent = "✕";
  del.title = "Delete";
  del.onclick = () => run(async () => {
    await api("DELETE", `/todos/${todo.id}`);
    todos = todos.filter((t) => t !== todo);
    render();
  });

  li.append(checkbox, title, del);
  return li;
}

function editTitle(title, todo) {
  const input = document.createElement("input");
  input.type = "text";
  input.value = todo.title;
  input.maxLength = 500;
  title.replaceWith(input);
  input.focus();

  let finished = false;
  const finish = (keep) => run(async () => {
    if (finished) return;
    finished = true;
    const value = input.value.trim();
    if (keep && value && value !== todo.title) {
      await save({ ...todo, title: value });
      todo.title = value;
      title.textContent = value;
    }
    input.replaceWith(title);
  });
  input.onkeydown = (e) => {
    if (e.key === "Enter") finish(true);
    if (e.key === "Escape") finish(false);
  };
  input.onblur = () => finish(true);
}

// Runs an async action and shows any error message.
async function run(action) {
  showError(null);
  try {
    await action();
  } catch (err) {
    showError(err);
  }
}

$("#new-todo").onsubmit = (e) => {
  e.preventDefault();
  const input = e.target.elements.title;
  run(async () => {
    const title = input.value.trim();
    if (!title) throw new Error("Type something to add first.");
    const todo = { id: crypto.randomUUID(), title, done: false };
    const row = await api("POST", "/todos", { id: todo.id, data: await seal(todo) });
    todos.push({ ...todo, created_at: row.created_at });
    input.value = "";
    render();
  });
};

$("#logout").onclick = () => run(async () => {
  await auth.logout();
  todos = [];
  $("#todos").replaceChildren();
  start();
});

start().catch(showError);
