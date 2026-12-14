const $ = (sel) => document.querySelector(sel);

// Show unexpected JavaScript errors on the page (phones have no visible console).
window.addEventListener("error", (e) => showError(new Error(`Script error: ${e.message}`)));
window.addEventListener("unhandledrejection", (e) =>
  showError(new Error(`Script error: ${e.reason?.message ?? e.reason}`)));

// Small wrapper around fetch: sends/receives JSON and throws on errors.
// The session cookie is sent automatically by the browser.
async function api(method, path, body) {
  const res = await fetch("/api" + path, {
    method,
    headers: body ? { "Content-Type": "application/json" } : {},
    body: body ? JSON.stringify(body) : undefined,
  });
  if (res.status === 401 && path !== "/login") {
    showAuth();
    throw new Error("Please log in.");
  }
  const data = res.status === 204 ? null : await res.json().catch(() => null);
  if (!res.ok) throw new Error(data?.error ?? `Request failed (${res.status})`);
  return data;
}

function showError(err) {
  $("#error").textContent = err ? err.message : "";
}

function showAuth() {
  $("#todo-view").hidden = true;
  $("#auth-view").hidden = false;
}

async function showTodos(username) {
  $("#username").textContent = username;
  $("#auth-view").hidden = true;
  $("#todo-view").hidden = false;
  render(await api("GET", "/todos"));
}

function render(todos) {
  const list = $("#todos");
  list.replaceChildren(...todos.map(todoItem));
}

function todoItem(todo) {
  const li = document.createElement("li");
  li.classList.toggle("done", todo.done);

  const checkbox = document.createElement("input");
  checkbox.type = "checkbox";
  checkbox.checked = todo.done;
  checkbox.onchange = () => run(async () => {
    await api("PATCH", `/todos/${todo.id}`, { done: checkbox.checked });
    await refresh();
  });

  // textContent (never innerHTML) so user input can't inject HTML.
  const title = document.createElement("span");
  title.textContent = todo.title;
  title.ondblclick = () => editTitle(li, title, todo);

  const del = document.createElement("button");
  del.textContent = "✕";
  del.title = "Delete";
  del.onclick = () => run(async () => {
    await api("DELETE", `/todos/${todo.id}`);
    li.remove();
  });

  li.append(checkbox, title, del);
  return li;
}

function editTitle(li, title, todo) {
  const input = document.createElement("input");
  input.type = "text";
  input.value = todo.title;
  input.maxLength = 500;
  title.replaceWith(input);
  input.focus();

  let finished = false;
  const finish = (save) => run(async () => {
    if (finished) return;
    finished = true;
    if (save && input.value.trim() && input.value.trim() !== todo.title) {
      const updated = await api("PATCH", `/todos/${todo.id}`, { title: input.value });
      todo.title = updated.title;
      title.textContent = updated.title;
    }
    input.replaceWith(title);
  });
  input.onkeydown = (e) => {
    if (e.key === "Enter") finish(true);
    if (e.key === "Escape") finish(false);
  };
  input.onblur = () => finish(true);
}

async function refresh() {
  render(await api("GET", "/todos"));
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

$("#auth-form").onsubmit = (e) => {
  e.preventDefault();
  // Which button was pressed; pressing Enter in a field counts as "Log in".
  const action = e.submitter?.dataset.action ?? "login";
  const form = new FormData(e.target);
  const username = form.get("username").trim();
  const password = form.get("password");
  run(async () => {
    if (!username || !password) throw new Error("Please enter a username and a password.");
    const me = await api("POST", "/" + action, { username, password });
    e.target.reset();
    await showTodos(me.username);
  });
};

$("#new-todo").onsubmit = (e) => {
  e.preventDefault();
  const input = e.target.elements.title;
  run(async () => {
    if (!input.value.trim()) throw new Error("Type something to add first.");
    await api("POST", "/todos", { title: input.value });
    input.value = "";
    await refresh();
  });
};

$("#logout").onclick = () => run(async () => {
  await api("POST", "/logout");
  showAuth();
});

// On page load: if we already have a valid session, go straight to the list.
fetch("/api/me")
  .then((res) => (res.ok ? res.json() : null))
  .then((me) => (me ? showTodos(me.username) : showAuth()))
  .catch(() => showAuth());
