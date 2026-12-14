"""Pre-render the HTML version of the site (see src/pages.rs).

Runs the terminal (static/*.js) once per page in headless Chromium, with no
animation, and saves the result in prerendered/<lang>/: the pages, plus
pieces.json (what simple commands print, contact form errors) for /run and
the contact form without JavaScript. Also makes static/og.png, the link
preview image.

Run it after changing anything in static/, then rebuild (prerender/build.sh
does both). Usage: python prerender.py path/to/site-binary
"""
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

from playwright.sync_api import sync_playwright

SITE = Path(__file__).resolve().parent.parent
OUT = SITE / "prerendered"
PORT = 3989
BASE = f"http://127.0.0.1:{PORT}"

# The login banner shows this server's kernel: the server fills these in.
INFO = {"kernel": "%KERNEL%", "version": "%VERSION%", "machine": "%MACHINE%", "distro": "%DISTRO%", "ip": "127.0.0.1"}

ROUTES = {"help": {"en": "help", "fr": "aide"}, "resume": {"en": "resume", "fr": "cv"},
          "contact": {"en": "contact", "fr": "contact"}, "projects": {"en": "projects", "fr": "projets"},
          "legal": {"en": "legal", "fr": "mentions_legales"}, "privacy": {"en": "privacy", "fr": "confidentialite"}}

# Simple commands for /run (the prompt without JavaScript). Not here: the
# pages above, and what the server handles itself (echo, date, clear...).
# "XCMDX" gives the prompt line and "command not found". exit: last, it logs out.
COMMANDS = ["XCMDX", "whoami", "ls", "dir", "pwd", "uname", "uname -a", "sudo", "su", "rm", "rm -rf /",
            "vim", "vi", "nano", "emacs", "ed", "hello", "hi", "bonjour", "salut", "cat", "less", "more",
            "exit", "logout", "quit"]

# Turns the live page into its HTML version.
FINISH = """async (route) => {
  const { BANNERS } = await import("/banner.js");
  document.activeElement?.blur();
  const out = document.querySelector("#output");
  if (route === "blank") out.replaceChildren();
  else if (route !== "home") {
    // A command's page starts at the command, like after `clear`.
    const own = [...out.querySelectorAll(":scope > .echo")].at(-1);
    while (out.firstChild !== own) out.firstChild.remove();
  }
  // Every version of the banner: CSS shows the widest that fits.
  for (const banner of document.querySelectorAll(".banner")) {
    banner.removeAttribute("data-cols");
    banner.replaceChildren(...BANNERS.map((v) => {
      const variant = document.createElement("div");
      variant.className = `variant v${v.cols}`;
      for (const text of v.lines) {
        const line = document.createElement("div");
        line.className = "line";
        line.textContent = text || "\\u00a0";
        variant.append(line);
      }
      return variant;
    }));
  }
  // Contact form: the server fills in the visitor's text and the result.
  const form = document.querySelector("form.contact");
  if (form) {
    form.elements.name.setAttribute("value", "%NAME%");
    form.elements.email.setAttribute("value", "%EMAIL%");
    form.elements.message.textContent = "%MESSAGE%";
    if (route === "contact") form.querySelector(".status").replaceChildren(document.createComment("status"));
  }
  out.append(document.createComment("end"));
  // The prompt, empty and ready.
  document.querySelector("#prompt").hidden = false;
  document.querySelector("#input").value = "";
  document.querySelector("#before").textContent = "";
  document.querySelector("#after").textContent = "";
  document.querySelector("#tmux-window").textContent = "0:bash*";
  for (const el of document.querySelectorAll("[style]")) el.removeAttribute("style");
  // Cloudflare's "e-mail obfuscation" would replace every address (even the
  // prompt, user@johanbaskovec.fr) by "[email protected]" fixed by its own
  // script: wrong without JavaScript. These comments tell it to skip the page.
  document.body.prepend(document.createComment("email_off"));
  document.body.append(document.createComment("/email_off"));
  const root = document.documentElement;
  root.classList.remove("js", "ready");
  if (!root.classList.length) root.removeAttribute("class");
  delete root.dataset.rendered;
  return "<!doctype html>\\n" + root.outerHTML + "\\n";
}"""

PIECES = """async (commands) => {
  const { term, TEXT, lang } = window.prerender;
  const out = document.querySelector("#output");
  const pieces = { fragments: {}, contact_errors: {} };
  for (const line of commands) {
    out.replaceChildren();
    await term.typeCommand(line);
    const [echo, ...rest] = [...out.children];
    const html = rest.map((e) => e.outerHTML).join("");
    if (line === "XCMDX") Object.assign(pieces, { echo: echo.outerHTML, not_found: html });
    else pieces.fragments[line] = html;
  }
  const f = TEXT[lang()].form;
  const render = async (lines) => {
    const div = document.createElement("div");
    await term.print(lines, { into: div, className: "error", delay: 0 });
    return div.innerHTML;
  };
  for (const key of ["name", "email", "message"]) pieces.contact_errors[key] = await render(f.errors[key]);
  pieces.contact_errors.too_many = await render([f.failed(f.tooMany), f.retry]);
  pieces.contact_errors.failed = await render([f.failed(f.offline), f.retry]);
  return pieces;
}"""


def wait_for_port(port, timeout=10):
    deadline = time.time() + timeout
    while time.time() < deadline:
        with socket.socket() as s:
            if s.connect_ex(("127.0.0.1", port)) == 0:
                return
        time.sleep(0.1)
    raise SystemExit(f"the site didn't start on port {port}")


def rendered(page, url):
    page.goto(url)
    page.wait_for_function("document.documentElement.dataset.rendered === '1'", timeout=20_000)


def check(name, html):
    assert "style=" not in html, f"{name}: inline style (blocked by the CSP)"
    assert "%KERNEL%" in html or "blank" in name or "/home" not in name, f"{name}: no kernel placeholder"


def main():
    binary = sys.argv[1]
    tmp = tempfile.mkdtemp(prefix="prerender-")
    env = {**os.environ, "DATABASE_URL": f"sqlite://{tmp}/site.db?mode=rwc", "BIND": f"127.0.0.1:{PORT}",
           "RUST_LOG": "warn"}
    env.pop("SMTP_HOST", None)
    server = subprocess.Popen([binary], env=env)
    try:
        wait_for_port(PORT)
        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path="/usr/bin/chromium")
            # Playwright's waiting helpers use eval, which the CSP forbids. The checks
            # below (no inline styles) cover what the CSP would catch.
            context = browser.new_context(viewport={"width": 1100, "height": 800}, bypass_csp=True)
            context.route("**/api/info", lambda r: r.fulfill(json=INFO))
            errors = []
            for lang in ["en", "fr"]:
                pages = {}
                page = context.new_page()
                page.on("console", lambda m: m.type == "error" and errors.append(m.text))
                page.on("pageerror", lambda e: errors.append(str(e)))

                rendered(page, f"{BASE}/{lang}/?prerender")
                pages["home"] = page.evaluate(FINISH, "home")
                rendered(page, f"{BASE}/{lang}/?prerender")
                pages["blank"] = page.evaluate(FINISH, "blank")
                rendered(page, f"{BASE}/{lang}/?prerender")
                pieces = page.evaluate(PIECES, COMMANDS)

                for route in ["help", "resume", "projects", "legal", "privacy"]:
                    rendered(page, f"{BASE}/{lang}/{ROUTES[route][lang]}?prerender")
                    pages[route] = page.evaluate(FINISH, route)

                rendered(page, f"{BASE}/{lang}/contact?prerender")
                page.wait_for_selector("form.contact")
                pages["contact"] = page.evaluate(FINISH, "contact")
                # And once sent (the server isn't really asked).
                rendered(page, f"{BASE}/{lang}/contact?prerender")
                form = page.wait_for_selector("form.contact")
                page.route("**/api/contact", lambda r: r.fulfill(json={"ok": True}))
                page.fill("form.contact [name=name]", "Name")
                page.fill("form.contact [name=email]", "name@example.com")
                page.fill("form.contact [name=message]", "Message")
                page.click("form.contact button[type=submit]")
                page.wait_for_selector("form.contact .status .ok")
                page.wait_for_function("document.querySelector('#prompt').hidden === false")
                pages["contact_sent"] = page.evaluate(FINISH, "contact_sent")
                page.close()

                folder = OUT / lang
                folder.mkdir(parents=True, exist_ok=True)
                for name, html in pages.items():
                    check(f"{lang}/{name}", html)
                    (folder / f"{name}.html").write_text(html)
                assert "style=" not in json.dumps(pieces), "inline style in pieces"
                (folder / "pieces.json").write_text(json.dumps(pieces, ensure_ascii=False, indent=1) + "\n")
                print(f"{lang}: {', '.join(pages)} and {len(pieces['fragments'])} commands")

            # Link preview image: the welcome screen, with this server's real details.
            og = browser.new_page(viewport={"width": 1200, "height": 630}, bypass_csp=True)
            rendered(og, f"{BASE}/en/?prerender")
            og.screenshot(path=str(SITE / "static" / "og.png"))
            print("static/og.png")
            browser.close()
            if errors:
                raise SystemExit("browser errors:\n  " + "\n  ".join(errors))
    finally:
        server.terminate()
        server.wait()


if __name__ == "__main__":
    main()
