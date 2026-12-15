// Login, registration, unlock and password recovery, shared by all apps.
//
//   const { me, key } = await ensureSession(container, "Todo");
//
// resolves once the user is logged in AND this device has their data key.
// `key` encrypts/decrypts their data (see e2ee.js).

import * as e2ee from "/e2ee.js";

async function api(method, path, body) {
  let res;
  try {
    res = await fetch("/api" + path, {
      method,
      headers: body ? { "Content-Type": "application/json" } : {},
      body: body ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw Object.assign(new Error("You're offline. Connect to the internet and try again."), { offline: true });
  }
  const data = res.status === 204 ? null : await res.json().catch(() => null);
  if (!res.ok) throw Object.assign(new Error(data?.error ?? `Request failed (${res.status})`), { status: res.status });
  return data;
}

// ---- Flows ----

export async function login(username, password) {
  const { salt, kdf } = await api("POST", "/prelogin", { username });
  const { authKey, unlockKey } = await e2ee.passwordKeys(password, salt, kdf);
  const me = await api("POST", "/login", { username, auth_key: authKey });
  const key = await e2ee.unwrapDataKey(unlockKey, me.wrapped_key);
  await e2ee.saveSession(me, key);
  if (me.kdf !== e2ee.KDF) await upgradeKdf(me, password, authKey, unlockKey);
  return { me, key };
}

/// Accounts made before Argon2: same password and data key, keys derived the
/// new way. If it fails (offline...), it's simply tried again next time.
async function upgradeKdf(me, password, authKey, unlockKey) {
  try {
    const dataKey = await e2ee.unwrapDataKey(unlockKey, me.wrapped_key, true);
    const salt = e2ee.newSalt();
    const fresh = await e2ee.passwordKeys(password, salt, e2ee.KDF);
    await api("POST", "/kdf-upgrade", {
      auth_key: authKey,
      salt,
      kdf: e2ee.KDF,
      new_auth_key: fresh.authKey,
      wrapped_key: await e2ee.wrapDataKey(fresh.unlockKey, dataKey),
    });
  } catch (err) {
    console.warn("Switching to Argon2 failed, will retry at the next login:", err.message);
  }
}

// ---- Password strength ----

let zxcvbnLoaded = null;
function loadZxcvbn() {
  zxcvbnLoaded ??= new Promise((resolve, reject) => {
    const script = document.createElement("script");
    script.src = "/zxcvbn.js"; // big (800 KB): only loaded when choosing a password
    script.onload = () => resolve(self.zxcvbn);
    script.onerror = () => {
      zxcvbnLoaded = null;
      script.remove();
      reject(new Error("Couldn't load the password checker. Check your connection and try again."));
    };
    document.head.append(script);
  });
  return zxcvbnLoaded;
}

/// The password protects the encrypted data even if the database is stolen,
/// so it must resist offline guessing: at least 12 characters, and an
/// estimated 10^10 guesses or more (zxcvbn score 4).
export async function checkNewPassword(password, username) {
  if (password.length < 12) {
    throw new Error("Please use at least 12 characters: the password also protects your encrypted data.");
  }
  const zxcvbn = await loadZxcvbn();
  const result = zxcvbn(password, [username, "johanbaskovec", "todo", "calendar", "notes"]);
  if (result.score < 4) {
    const advice = [result.feedback.warning, ...result.feedback.suggestions]
      .filter(Boolean).map((s) => (/[.!?]$/.test(s) ? s : s + ".")).join(" ");
    throw new Error(`This password is too easy to guess. ${advice || "Add more words or characters."} ` +
      "A few random words make a strong password that's easy to remember.");
  }
}

export async function register(username, password) {
  const salt = e2ee.newSalt();
  const { authKey, unlockKey } = await e2ee.passwordKeys(password, salt, e2ee.KDF);
  const dataKey = await e2ee.newDataKey();
  const recovery = e2ee.newRecoveryKey();
  const rec = await e2ee.recoveryKeys(recovery.bytes);
  const me = await api("POST", "/register", {
    username,
    salt,
    kdf: e2ee.KDF,
    auth_key: authKey,
    wrapped_key: await e2ee.wrapDataKey(unlockKey, dataKey),
    recovery_auth: rec.authKey,
    recovery_wrapped_key: await e2ee.wrapDataKey(rec.unlockKey, dataKey),
  });
  const key = await e2ee.unwrapDataKey(unlockKey, me.wrapped_key); // non-extractable copy to keep
  await e2ee.saveSession(me, key);
  return { me, key, recoveryKey: recovery.text };
}

/// Logged in (e.g. via another app) but this device doesn't have the key yet.
export async function unlock(me, password) {
  const { authKey, unlockKey } = await e2ee.passwordKeys(password, me.salt, me.kdf);
  let key;
  try {
    key = await e2ee.unwrapDataKey(unlockKey, me.wrapped_key);
  } catch {
    throw new Error("Wrong password.");
  }
  await e2ee.saveSession(me, key);
  if (me.kdf !== e2ee.KDF) await upgradeKdf(me, password, authKey, unlockKey);
  return { me, key };
}

/// Forgotten password: the recovery key unlocks the data key, which is then
/// locked with the new password. The data itself is unchanged.
export async function recover(username, recoveryText, newPassword) {
  const bytes = e2ee.parseRecoveryKey(recoveryText);
  if (!bytes) throw new Error("That doesn't look like a recovery key (26 letters and digits).");
  const rec = await e2ee.recoveryKeys(bytes);
  const { recovery_wrapped_key } = await api("POST", "/recover/start", { username, recovery_auth: rec.authKey });
  const dataKey = await e2ee.unwrapDataKey(rec.unlockKey, recovery_wrapped_key, true);
  const salt = e2ee.newSalt();
  const { authKey, unlockKey } = await e2ee.passwordKeys(newPassword, salt, e2ee.KDF);
  const me = await api("POST", "/recover/finish", {
    username,
    recovery_auth: rec.authKey,
    salt,
    kdf: e2ee.KDF,
    auth_key: authKey,
    wrapped_key: await e2ee.wrapDataKey(unlockKey, dataKey),
  });
  const key = await e2ee.unwrapDataKey(unlockKey, me.wrapped_key);
  await e2ee.saveSession(me, key);
  return { me, key };
}

/// Ends the session for all apps and forgets the key on this device.
export async function logout() {
  await api("POST", "/logout").catch(() => {}); // offline: the session stays valid on the server
  await e2ee.clearSession();
}

/// The user unlocked on this device, without asking the server (works offline).
export const cachedSession = e2ee.loadSession;

/// Is `cached` (from cachedSession) still logged in on the server? true or
/// false (logged out, e.g. in another app, or another account), or null when
/// the server can't be reached: then the cached session is all there is.
export async function sessionStillValid(cached, timeoutMs = 4000) {
  try {
    // no-store: offline, Firefox would otherwise answer from its HTTP cache.
    const res = await fetch("/api/me", { cache: "no-store", signal: AbortSignal.timeout(timeoutMs) });
    if (res.status === 401) return false;
    if (!res.ok) return null;
    return (await res.json()).id === cached.me.id;
  } catch {
    return null;
  }
}

// ---- Screens ----

function h(tag, attrs = {}, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k.startsWith("on")) el.addEventListener(k.slice(2), v);
    else if (v !== false && v != null) el.setAttribute(k, v === true ? "" : v);
  }
  el.append(...children.flat().filter((c) => c != null));
  return el;
}

const field = (label, attrs) => h("label", {}, label, h("input", attrs));

/// Ask for whatever is missing (login or unlock) and resolve with {me, key}.
export async function ensureSession(container, appName) {
  let me = null;
  try {
    me = await api("GET", "/me");
  } catch (err) {
    if (err.status !== 401) {
      return screens(container, appName, { message: err.message });
    }
  }
  const cached = await e2ee.loadSession();
  if (me && cached?.me.id === me.id) return cached;
  if (cached) await e2ee.clearSession(); // someone else's key
  return screens(container, appName, { me });
}

function screens(container, appName, { me = null, message = "" }) {
  return new Promise((resolve) => {
    const show = (form) => {
      container.replaceChildren(form);
      container.hidden = false;
      form.querySelector("input")?.focus();
    };
    const done = (session) => {
      container.hidden = true;
      container.replaceChildren();
      resolve(session);
    };

    // Run an async action with the buttons disabled and errors shown.
    async function busy(form, label, action) {
      const error = form.querySelector(".error");
      const buttons = [...form.querySelectorAll("button")];
      const submit = form.querySelector("button[type=submit]");
      const original = submit.textContent;
      error.textContent = "";
      buttons.forEach((b) => (b.disabled = true));
      submit.textContent = label;
      try {
        await action();
      } catch (err) {
        error.textContent = err.message;
      } finally {
        buttons.forEach((b) => (b.disabled = false));
        submit.textContent = original;
      }
    }

    function loginForm(note = message) {
      const form = h("form", { class: "card auth", novalidate: true },
        h("h1", {}, appName),
        field("Username", { name: "username", autocomplete: "username", autocapitalize: "none" }),
        field("Password", { name: "password", type: "password", autocomplete: "current-password" }),
        h("div", { class: "row" },
          h("button", { type: "submit", "data-action": "login" }, "Log in"),
          h("button", { type: "submit", "data-action": "register", class: "secondary" }, "Create account")),
        h("p", { class: "error", role: "alert" }, note),
        h("p", { class: "hint" }, "Same account for all apps. Your data is end-to-end encrypted: only your devices can read it."),
        h("p", {}, h("button", { type: "button", class: "link", onclick: () => show(recoverForm()) }, "Forgot your password?")));
      form.onsubmit = (e) => {
        e.preventDefault();
        const action = e.submitter?.dataset.action ?? "login";
        const username = form.elements.username.value.trim();
        const password = form.elements.password.value;
        busy(form, action === "login" ? "Logging in…" : "Creating…", async () => {
          if (!username || !password) throw new Error("Please enter a username and a password.");
          if (action === "login") return done(await login(username, password));
          await checkNewPassword(password, username);
          const result = await register(username, password);
          show(recoveryKeyScreen(result));
        });
      };
      return form;
    }

    function recoveryKeyScreen({ me, key, recoveryKey }) {
      const confirm = h("input", { type: "checkbox", name: "saved" });
      const next = h("button", { type: "submit", disabled: true }, "Continue");
      confirm.onchange = () => (next.disabled = !confirm.checked);
      const form = h("form", { class: "card auth", novalidate: true },
        h("h1", {}, "Your recovery key"),
        h("p", {}, "If you forget your password, this key is the only way to get your data back. Nobody else can reset it for you."),
        h("p", { class: "recovery-key" }, recoveryKey),
        h("p", { class: "row" },
          h("button", { type: "button", class: "secondary", onclick: async (e) => {
            try {
              await navigator.clipboard.writeText(recoveryKey);
              e.target.textContent = "Copied";
            } catch {
              getSelection().selectAllChildren(form.querySelector(".recovery-key")); // copy by hand
            }
          } }, "Copy")),
        h("p", { class: "hint" }, "Store it in a password manager or write it down. It won't be shown again."),
        h("label", { class: "check" }, confirm, "I have saved my recovery key"),
        h("p", { class: "row" }, next),
        h("p", { class: "error", role: "alert" }));
      form.onsubmit = (e) => {
        e.preventDefault();
        if (confirm.checked) done({ me, key });
      };
      return form;
    }

    function unlockForm() {
      const form = h("form", { class: "card auth", novalidate: true },
        h("h1", {}, appName),
        h("p", {}, "Logged in as ", h("strong", {}, me.username), ". Enter your password to unlock your data on this device."),
        field("Password", { name: "password", type: "password", autocomplete: "current-password" }),
        h("div", { class: "row" },
          h("button", { type: "submit" }, "Unlock"),
          h("button", { type: "button", class: "secondary", onclick: async () => {
            await logout();
            me = null;
            show(loginForm(""));
          } }, "Log out")),
        h("p", { class: "error", role: "alert" }));
      form.onsubmit = (e) => {
        e.preventDefault();
        busy(form, "Unlocking…", async () => {
          if (!form.elements.password.value) throw new Error("Please enter your password.");
          done(await unlock(me, form.elements.password.value));
        });
      };
      return form;
    }

    function recoverForm() {
      const form = h("form", { class: "card auth", novalidate: true },
        h("h1", {}, "Reset password"),
        h("p", { class: "hint" }, "Your recovery key was shown when you created your account."),
        field("Username", { name: "username", autocomplete: "username", autocapitalize: "none" }),
        field("Recovery key", { name: "recovery", autocomplete: "off", autocapitalize: "characters", spellcheck: "false" }),
        field("New password", { name: "password", type: "password", autocomplete: "new-password" }),
        h("div", { class: "row" },
          h("button", { type: "submit" }, "Set new password"),
          h("button", { type: "button", class: "secondary", onclick: () => show(loginForm("")) }, "Back")),
        h("p", { class: "error", role: "alert" }));
      form.onsubmit = (e) => {
        e.preventDefault();
        const { username, recovery, password } = form.elements;
        busy(form, "Resetting…", async () => {
          if (!username.value.trim() || !recovery.value || !password.value) throw new Error("Please fill in all fields.");
          await checkNewPassword(password.value, username.value.trim());
          done(await recover(username.value.trim(), recovery.value, password.value));
        });
      };
      return form;
    }

    show(me ? unlockForm() : loginForm());
  });
}
