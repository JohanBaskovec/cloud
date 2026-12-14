"""Browser end-to-end test for the terminal website, with a fake mail server.

Starts the site binary with a temporary database and a local SMTP server that
records what it receives, then drives the page in a headless browser.

Usage: [BROWSER=firefox] python test_site.py path/to/site-binary [screenshot-dir]
"""

import json
import os
import socketserver
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request

from playwright.sync_api import expect, sync_playwright

BINARY = sys.argv[1]
SHOTS = sys.argv[2] if len(sys.argv) > 2 else None
APP_PORT, SMTP_PORT = 3996, 2525
BASE = f"http://127.0.0.1:{APP_PORT}"

# ---- Fake SMTP server: just enough of the protocol for lettre ----

mails = []


class SMTPHandler(socketserver.StreamRequestHandler):
    def handle(self):
        send = lambda line: self.wfile.write((line + "\r\n").encode())
        send("220 fake.test ESMTP")
        envelope = {"rcpt": []}
        while line := self.rfile.readline().decode():
            cmd = line.strip().upper()
            if cmd.startswith(("EHLO", "HELO")):
                send("250-fake.test")
                send("250 8BITMIME")
            elif cmd.startswith("MAIL FROM"):
                envelope["from"] = line.strip()[10:]
                send("250 OK")
            elif cmd.startswith("RCPT TO"):
                envelope["rcpt"].append(line.strip()[8:])
                send("250 OK")
            elif cmd == "DATA":
                send("354 go ahead")
                data = []
                while (l := self.rfile.readline().decode()) not in (".\r\n", ""):
                    data.append(l)
                mails.append({**envelope, "data": "".join(data)})
                envelope = {"rcpt": []}
                send("250 queued")
            elif cmd == "QUIT":
                send("221 bye")
                return
            else:
                send("250 OK")


socketserver.ThreadingTCPServer.allow_reuse_address = True
smtp = socketserver.ThreadingTCPServer(("127.0.0.1", SMTP_PORT), SMTPHandler)
smtp.daemon_threads = True
threading.Thread(target=smtp.serve_forever, daemon=True).start()

tmp = tempfile.mkdtemp()
app = subprocess.Popen(
    [BINARY],
    env={
        **os.environ,
        "DATABASE_URL": f"sqlite://{tmp}/site.db?mode=rwc",
        "BIND": f"127.0.0.1:{APP_PORT}",
        "SMTP_HOST": "127.0.0.1",
        "SMTP_PORT": str(SMTP_PORT),
        "SMTP_SECURITY": "none",
        "MAIL_FROM": "contact@johanbaskovec.fr",
        "MAIL_TO": "contact@johanbaskovec.fr",
    },
    stdout=subprocess.DEVNULL,
    stderr=subprocess.DEVNULL,
)
time.sleep(1.5)

problems = []


def watch(page, name):
    page.on("pageerror", lambda e: problems.append(f"{name} page error: {e}"))
    page.on("console", lambda m: m.type == "error" and problems.append(f"{name} console: {m.text}"))


def step(msg):
    print(f"  ✓ {msg}")


def shot(page, name):
    if SHOTS:
        page.screenshot(path=f"{SHOTS}/{name}.png")


def wait_mails(n, timeout=10):
    deadline = time.time() + timeout
    while len(mails) < n and time.time() < deadline:
        time.sleep(0.2)
    return len(mails) >= n


def post(path, body, ip="198.51.100.7"):
    req = urllib.request.Request(BASE + path, data=json.dumps(body).encode(), method="POST",
                                 headers={"Content-Type": "application/json", "X-Real-IP": ip})
    try:
        with urllib.request.urlopen(req) as res:
            return res.status
    except urllib.error.HTTPError as e:
        return e.code


def run(page, command):
    page.keyboard.type(command, delay=10)
    page.keyboard.press("Enter")
    expect(page.locator("#prompt")).to_be_visible(timeout=15_000)


try:
    with sync_playwright() as p:
        engine = p.firefox if os.environ.get("BROWSER") == "firefox" else p.chromium
        launch = {} if engine is p.firefox else {"executable_path": "/usr/bin/chromium"}
        browser = engine.launch(**launch)
        ctx = browser.new_context(viewport={"width": 1100, "height": 800}, locale="en-US",
                                  device_scale_factor=2 if SHOTS else 1)
        page = ctx.new_page()
        watch(page, "desktop")

        response = page.goto(BASE)
        assert "script-src 'self'" in response.headers.get("content-security-policy", "")
        out = page.locator("#output")
        expect(out).to_contain_text("ssh user@johanbaskovec.fr")
        expect(page.locator("#prompt")).to_be_hidden()  # still "logging in"
        expect(page.locator("#prompt")).to_be_visible(timeout=20_000)
        kernel = open("/proc/sys/kernel/osrelease").read().strip()
        expect(out).to_contain_text(f"Linux johanbaskovec.fr {kernel}")
        expect(out).to_contain_text("Debian GNU/Linux")
        expect(out).to_contain_text("This is your first login")
        banner = page.locator(".banner")
        assert banner.get_attribute("data-cols") == "94", banner.get_attribute("data-cols")
        expect(out.locator("s")).to_have_text("ticket")
        expect(out).to_contain_text("please send me a ticket e-mail")
        for cmd in ["help", "resume", "contact", "change_language", "projects"]:
            expect(out.locator(f"a.cmd[data-cmd='{cmd}']")).to_have_count(1)
        for cmd in ["aide", "cv", "changer_langue", "projets"]:  # menu in the current language only
            expect(out.locator(f"a.cmd[data-cmd='{cmd}']")).to_have_count(0)
        expect(page.locator("#ps1-remote")).to_have_text("user@johanbaskovec.fr:~$ ")
        expect(page.locator("#input")).to_be_focused()
        shot(page, "1-welcome")
        step("arrival: ssh, kernel and distro, ASCII banner, welcome with ~~ticket~~, command links")

        start = time.time()
        page.reload()
        expect(out).to_contain_text("ssh")
        page.keyboard.press("Space")  # skip the animation
        expect(page.locator("#prompt")).to_be_visible(timeout=5000)
        assert time.time() - start < 4, time.time() - start
        expect(out).to_contain_text("Last login: ")
        expect(out).to_contain_text(" from 127.0.0.1")
        step("second visit: 'Last login', and a key press skips the animation")

        run(page, "clear")
        expect(out.locator(".line")).to_have_count(0)
        run(page, "aide")
        expect(out).to_contain_text("Available commands:")
        run(page, "HELP")
        expect(out.get_by_text("Available commands:")).to_have_count(2)
        step("commands work in English and French, any case")

        run(page, "helo")
        expect(out).to_contain_text("bash: helo: command not found")
        expect(out.locator("a.cmd[data-cmd='help']").last).to_be_visible()
        expect(out).to_contain_text("Did you mean help?")
        step("unknown command: 'command not found' and a suggestion")

        page.keyboard.type("chan")
        page.keyboard.press("Tab")
        expect(page.locator("#before")).to_have_text("change")  # change_language, changer_langue
        page.keyboard.type("_")
        page.keyboard.press("Tab")
        expect(page.locator("#before")).to_have_text("change_language ")
        page.keyboard.press("Control+u")
        page.keyboard.type("pro")
        page.keyboard.press("Tab")
        expect(page.locator("#before")).to_have_text("proje")
        page.keyboard.press("Tab")
        expect(out).to_contain_text("projects  projets")
        page.keyboard.press("Control+u")
        step("Tab completion")

        page.keyboard.press("ArrowUp")
        expect(page.locator("#before")).to_have_text("helo")
        page.keyboard.press("ArrowUp")
        expect(page.locator("#before")).to_have_text("HELP")
        page.keyboard.press("Control+c")
        expect(out).to_contain_text("HELP^C")
        step("history with Up, Ctrl+C")

        out.locator("a.cmd[data-cmd='resume']").last.click()
        expect(out).to_contain_text("Want to work together?", timeout=10_000)
        expect(out.locator(".line", has_text="user@johanbaskovec.fr:~$ resume")).to_have_count(1)
        step("clicking a command types it and runs it")

        expect(out).to_contain_text("Full-stack developer, Mindance")
        bullet = out.locator(".line", has_text="Built a cross-platform chat").last
        pad, indent, ch = bullet.evaluate("""e => {
          const s = getComputedStyle(e), probe = document.createElement("span");
          probe.textContent = "0".repeat(100); probe.className = "probe"; e.append(probe);
          const ch = probe.getBoundingClientRect().width / 100; probe.remove();
          return [parseFloat(s.paddingLeft), parseFloat(s.textIndent), ch];
        }""")
        assert abs(pad - 4 * ch) < 1 and abs(indent + 2 * ch) < 1, (pad, indent, ch)
        pdf_link = out.locator("a.ext[href$='/cv_johan_baskovec_en.pdf']").last
        expect(pdf_link).to_be_visible()
        for lang in ["en", "fr"]:
            r = page.request.get(f"{BASE}/cv_johan_baskovec_{lang}.pdf")
            assert r.status == 200 and r.headers["content-type"] == "application/pdf", (r.status, r.headers)
            body = r.body()
            assert body.startswith(b"%PDF"), f"{lang}: not a PDF"
        step("resume: full content, bullets wrap neatly, public PDFs (no phone number)")

        run(page, "echo <img src=x onerror=window.pwned=1> [[contact]] <<javascript:alert(1)|x>>")
        expect(out).to_contain_text("<img src=x onerror=window.pwned=1> [[contact]]")
        assert page.locator("#output img").count() == 0 and page.evaluate("window.pwned") is None
        assert page.locator("#output a[href^='javascript']").count() == 0
        step("typed text is shown as text, never as HTML or links")

        run(page, "legal")
        expect(out).to_contain_text("Contabo GmbH")
        run(page, "changer_langue")
        expect(out).to_contain_text("Langue : français.")
        assert page.evaluate("document.documentElement.lang") == "fr"
        run(page, "help")
        expect(out).to_contain_text("Commandes disponibles :")
        menu = out.locator(".line").filter(has=page.locator("a.cmd[data-cmd='changer_langue']")).last
        expect(menu).to_be_visible()
        expect(out.locator("a.cmd[data-cmd='aide']").last).to_be_visible()
        run(page, "clear")
        run(page, "aide")
        expect(out.locator("a.cmd[data-cmd='change_language']")).to_have_count(0)
        expect(out.locator("a.cmd[data-cmd='help']")).to_have_count(0)
        run(page, "foo")
        expect(out).to_contain_text("bash: foo : commande introuvable")
        run(page, "change_language en")
        expect(out).to_contain_text("Language: English.")
        step("change_language / changer_langue switch between English and French")

        # ---- Contact form ----
        run(page, "clear")
        page.keyboard.type("contact", delay=10)
        page.keyboard.press("Enter")
        form = page.locator("form.contact")
        expect(form).to_be_visible()
        expect(out.locator("a.ext[href='mailto:contact@johanbaskovec.fr']")).to_be_visible()
        expect(form.locator("[name=name]")).to_be_focused()
        expect(page.locator("#prompt")).to_be_hidden()
        page.keyboard.press("Control+Enter")
        expect(form).to_contain_text("error: please enter your name")
        page.keyboard.type("Ada Lovelace")
        page.keyboard.press("Enter")
        expect(form.locator("[name=email]")).to_be_focused()
        page.keyboard.type("not an email")
        page.keyboard.press("Enter")
        page.keyboard.type("Hello Johan,\nI have a question about Rust.")
        page.keyboard.press("Control+Enter")
        expect(form).to_contain_text("error: please enter a valid e-mail address")
        form.locator("[name=email]").fill("ada@example.com")
        shot(page, "2-contact")
        form.get_by_role("button", name="[ send ]").click()
        expect(form).to_contain_text("Sending message")
        expect(form).to_contain_text("[ OK ] Message sent.", timeout=10_000)
        expect(form.locator("[name=message]")).to_be_disabled()
        expect(page.locator("#prompt")).to_be_visible()
        shot(page, "3-sent")
        step("contact form: validation, keyboard navigation, sent")

        assert wait_mails(1), "no e-mail received"
        mail = mails[0]
        assert mail["rcpt"] == ["<contact@johanbaskovec.fr>"], mail
        assert "Reply-To: \"Ada Lovelace\" <ada@example.com>" in mail["data"], mail["data"]
        assert "Subject: [johanbaskovec.fr] Message from Ada Lovelace" in mail["data"], mail["data"]
        assert "I have a question about Rust." in mail["data"]
        step("the message arrives by e-mail, with Reply-To set to the visitor")

        page.keyboard.type("contact")
        page.keyboard.press("Enter")
        expect(page.locator("form.contact.form-active")).to_be_visible()
        page.keyboard.press("Escape")
        expect(page.locator("form.contact").last).to_contain_text("Cancelled.")
        expect(page.locator("#prompt")).to_be_visible()
        step("Esc cancels the form")

        # ---- Spam protection (API) ----
        assert post("/api/contact", {"name": "Bot", "email": "bot@example.com", "message": "buy", "website": "x"}) == 200
        time.sleep(1.5)
        assert len(mails) == 1, "the honeypot message was sent"
        statuses = [post("/api/contact", {"name": "N", "email": "n@example.com", "message": f"m{i}"}, ip="203.0.113.9")
                    for i in range(6)]
        assert statuses == [200] * 5 + [429], statuses
        assert post("/api/contact", {"name": "Evil\r\nBcc: x@evil.test", "email": "a@b.co", "message": "x"}) == 400
        step("bots caught by the hidden field; 5 messages per hour per visitor; no header injection")

        # ---- exit / reconnect ----
        run(page, "exit")
        expect(out).to_contain_text("Connection to johanbaskovec.fr closed.")
        expect(page.locator("#ps1-local")).to_be_visible()
        run(page, "help")
        expect(out).to_contain_text("bash: help: command not found")
        out.locator("a.cmd[data-cmd='reconnect']").last.click()
        expect(page.locator("#ps1-remote")).to_be_visible(timeout=15_000)
        expect(out).to_contain_text("Last login:", timeout=15_000)
        expect(page.locator("#prompt")).to_be_visible(timeout=15_000)
        step("exit closes the connection; reconnect logs in again")

        # ---- Phone: tmux look, touch ----
        phone = browser.new_context(viewport={"width": 390, "height": 760}, has_touch=True, is_mobile=engine is p.chromium,
                                    locale="fr-FR", device_scale_factor=2 if SHOTS else 1)
        m = phone.new_page()
        watch(m, "phone")
        m.goto(BASE)
        expect(m.locator("#prompt")).to_be_visible(timeout=20_000)
        expect(m.locator("#tmux")).to_be_visible()
        expect(m.locator("#tmux")).to_contain_text("0:bash*")
        expect(m.locator("#tmux-clock")).to_contain_text('"johanbaskovec.fr"')
        expect(m.locator("#output")).to_contain_text("Bienvenue ! Je suis Johan")
        cols = int(m.locator(".banner").get_attribute("data-cols"))
        assert cols < 60, cols
        overflow = m.evaluate("document.querySelector('#screen').scrollWidth - document.querySelector('#screen').clientWidth")
        assert overflow <= 1, f"horizontal scrolling on the phone: {overflow}px"
        shot(m, "4-phone")
        m.locator("a.cmd[data-cmd='cv']").first.tap()
        expect(m.locator("#output")).to_contain_text("Envie de travailler ensemble", timeout=10_000)
        overflow = m.evaluate("document.querySelector('#screen').scrollWidth - document.querySelector('#screen').clientWidth")
        assert overflow <= 1, f"horizontal scrolling in the phone resume: {overflow}px"
        shot(m, "5-phone-cv")
        step(f"phone: tmux status bar, French by default, banner fits ({cols} columns), tap a command")
        phone.close()

        # ---- Without JavaScript: the pre-rendered HTML version ----
        nojs = browser.new_context(java_script_enabled=False, viewport={"width": 1100, "height": 800}, locale="en-US",
                                   extra_http_headers={"X-Real-IP": "192.0.2.44"})
        n = nojs.new_page()
        watch(n, "no-js")
        n.goto(BASE + "/")
        out = n.locator("#output")
        expect(out).to_contain_text(f"Linux johanbaskovec.fr {kernel}")
        expect(n.locator(".banner .v94")).to_be_visible()
        expect(n.locator(".banner .v38")).to_be_hidden()
        expect(n).to_have_title("Johan Baskovec - Full-stack developer")
        assert n.locator("link[rel=canonical]").get_attribute("href") == "https://johanbaskovec.fr/en/"
        n.locator("a.cmd[data-cmd='resume']").click()
        expect(n).to_have_url(BASE + "/en/resume")
        expect(out).to_contain_text("Full-stack developer, Mindance")
        expect(n).to_have_title("Resume - Johan Baskovec")
        step("no JavaScript: same look, links are pages (/en/resume)")

        n.fill("#input", "whoami")
        n.press("#input", "Enter")
        expect(out).to_contain_text("a very welcome guest")
        n.fill("#input", "echo <img src=x onerror=alert(1)> [[contact]]")
        n.press("#input", "Enter")
        expect(out).to_contain_text("<img src=x onerror=alert(1)> [[contact]]")
        assert n.locator("#output img, #output a.cmd").count() == 0
        n.fill("#input", "helo")
        n.press("#input", "Enter")
        expect(out).to_contain_text("bash: helo: command not found")
        n.fill("#input", "changer_langue")
        n.press("#input", "Enter")
        expect(n).to_have_url(BASE + "/fr/")
        expect(out).to_contain_text("Bienvenue ! Je suis Johan")
        step("no JavaScript: the prompt still runs commands (whoami, echo, typos, language)")

        n.goto(BASE + "/fr/help")
        expect(n).to_have_url(BASE + "/fr/aide")
        assert n.request.get(BASE + "/nope").status == 404
        french = n.request.get(BASE + "/cv", headers={"Accept-Language": "fr-FR,fr;q=0.9,en;q=0.5"})
        assert "Développeur full-stack, Mindance" in french.text() and french.headers["vary"] == "Accept-Language"
        step("addresses: /fr/help -> /fr/aide, 404 for unknown pages, /cv in the browser's language")

        n.goto(BASE + "/en/")
        n.locator("a.cmd[data-cmd='privacy']").click()
        expect(n).to_have_url(BASE + "/en/privacy")
        expect(out).to_contain_text("no cookies, no tracking")
        n.goto(BASE + "/fr/mentions_legales")
        expect(out).to_contain_text("Contabo GmbH, Welfenstraße 22")
        expect(n).to_have_title("Mentions légales - Johan Baskovec")
        step("legal notice and privacy pages, linked under the menu")

        # A message sent more than 12 months ago: deleted when the mailer next runs.
        subprocess.run(["sqlite3", f"{tmp}/site.db", "INSERT INTO messages (name, email, message, lang, sent_at) "
                        "VALUES ('Old', 'old@example.com', 'old', 'en', '2020-01-01T00:00:00Z')"], check=True)
        n.goto(BASE + "/en/contact")
        expect(n.locator("form.contact .js-only").first).to_be_hidden()
        expect(n.locator("form.contact a.ext[href$='/en/privacy']")).to_be_visible()
        n.fill("form.contact [name=name]", "No Script")
        n.fill("form.contact [name=email]", "not-an-address")
        n.fill("form.contact [name=message]", "Sent <without> JavaScript & co")
        n.click("form.contact button[type=submit]")
        expect(out).to_contain_text("valid e-mail address")
        expect(n.locator("form.contact [name=name]")).to_have_value("No Script")
        expect(n.locator("form.contact [name=message]")).to_have_value("Sent <without> JavaScript & co")
        n.fill("form.contact [name=email]", "noscript@example.com")
        n.click("form.contact button[type=submit]")
        expect(out).to_contain_text("Message sent")
        deadline = time.time() + 10
        while time.time() < deadline and not any("Sent <without> JavaScript & co" in m["data"] for m in mails):
            time.sleep(0.2)
        mail = next((m for m in mails if "Sent <without> JavaScript & co" in m["data"]), None)
        assert mail and "Reply-To: \"No Script\" <noscript@example.com>" in mail["data"], mail
        old = subprocess.run(["sqlite3", f"{tmp}/site.db", "SELECT count(*) FROM messages WHERE name = 'Old'"],
                             capture_output=True, text=True, check=True).stdout.strip()
        assert old == "0", "messages sent more than 12 months ago should be deleted"
        step("no JavaScript: the contact form keeps the text after an error, and sends; old messages deleted")

        m = nojs.new_page()
        watch(m, "no-js phone")
        m.set_viewport_size({"width": 390, "height": 760})
        m.goto(BASE + "/fr/")
        expect(m.locator(".banner .v38")).to_be_visible()
        expect(m.locator(".banner .v94")).to_be_hidden()
        overflow = m.evaluate("document.querySelector('#screen').scrollWidth - document.querySelector('#screen').clientWidth")
        assert overflow <= 1, f"horizontal scrolling without JavaScript: {overflow}px"
        name_top, desc_top = m.locator(".cols").first.evaluate("e => [...e.children].map(c => c.getBoundingClientRect().top)")
        assert desc_top > name_top, "the French menu should stack on a phone"
        shot(m, "6-nojs-phone")
        step("no JavaScript, phone: the banner and the menu fit")
        nojs.close()

        # ---- With JavaScript: an address opens its page ----
        d = ctx.new_page()
        watch(d, "deep link")
        d.goto(BASE + "/fr/cv")
        expect(d.locator("#output")).to_contain_text("Développeur full-stack, Mindance", timeout=20_000)
        assert d.evaluate("document.documentElement.lang") == "fr"
        expect(d).to_have_title("CV - Johan Baskovec")
        d.keyboard.type("contact", delay=10)
        d.keyboard.press("Enter")
        expect(d.locator("form.contact")).to_be_visible()
        expect(d).to_have_url(BASE + "/fr/contact")
        d.keyboard.press("Escape")
        step("with JavaScript: /fr/cv opens the French resume, the address follows the commands")
        browser.close()

    expected = ("404", "422")  # favicon requests in some browsers; the contact form error page
    unexpected = [m for m in problems if not any(x in m for x in expected)]
    if unexpected:
        print("\nUnexpected browser problems:\n  " + "\n  ".join(unexpected))
        sys.exit(1)
    print("\nAll site checks passed.")
finally:
    app.terminate()
    smtp.shutdown()
