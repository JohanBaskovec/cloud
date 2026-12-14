# johanbaskovec.fr

The personal website: a fake terminal, as if the visitor had just logged in to
the server over SSH. On phones it looks like a tmux session. No frontend
framework, no build step: plain ES modules in `static/`, served by a small
Axum app.

## Without JavaScript

Every page also exists as plain HTML, for visitors without JavaScript, search
engines and link previews: `/en/`, `/en/help`, `/en/resume`, `/en/contact`,
`/en/projects`, `/en/legal`, `/en/privacy`, and `/fr/`, `/fr/aide`, `/fr/cv`,
`/fr/contact`, `/fr/projets`, `/fr/mentions_legales`, `/fr/confidentialite`
(`/` and `/cv` use the browser's language). Links are real links, the prompt is
a form (`/run?cmd=whoami`), and the contact form posts normally. With
JavaScript, the terminal replaces the HTML and plays the animation.

That HTML is the terminal itself, run once in headless Chromium with no
animation (`prerender/prerender.py`), saved in `prerendered/` and compiled into
the binary. **After changing anything in `static/`, run `prerender/build.sh`**
(it builds, pre-renders, and builds again), then commit `prerendered/` too.
It also makes `static/og.png`, the link preview image.

## Files

| File                  | What                                                          |
|-----------------------|---------------------------------------------------------------|
| `static/terminal.js`  | The terminal: printing lines one by one, prompt, history, Tab |
| `static/commands.js`  | The commands (help, resume, contact...), login, tmux bar       |
| `static/text.js`      | All the text, in English and French. Edit the resume here     |
| `static/banner.js`    | The big ASCII-art title, in several widths (made with figlet) |
| `src/contact.rs`      | `POST /api/contact`: checks and stores messages               |
| `src/mailer.rs`       | Sends stored messages by e-mail, retries until it works       |
| `src/main.rs`         | `GET /api/info` (kernel, distro, visitor IP), static files    |
| `src/pages.rs`        | The HTML version: pages, `/run`, contact form without JavaScript |
| `prerender/`          | Makes the HTML version from the terminal (see above)          |

Text markup in `text.js`: `[[command]]` or `[[command|label]]` is a clickable
command, `<<https://...|label>>` a link, `~~text~~` strikethrough, `**text**` bold.

## Contact messages

Every message is saved in the `messages` table first, then e-mailed. If sending
fails (or e-mail isn't set up yet), it is retried later with growing delays
(up to every 6 hours), so nothing is lost. Visitor IPs are kept 30 days for
rate limiting (5 messages per hour per IP, 100 per day in total), then erased.
Sent messages are deleted from the database after 12 months (the e-mail stays in
the mailbox), as the `privacy` page says: update it if this changes.

    sqlite3 /var/lib/site/site.db "SELECT created_at, name, email, sent_at, last_error FROM messages ORDER BY id DESC LIMIT 10"

E-mail goes through OVH's SMTP server, logged in as an OVH mailbox: the domain's
SPF record only allows OVH to send mail for johanbaskovec.fr.

| Variable             | Default                     |                                       |
|----------------------|-----------------------------|---------------------------------------|
| `SMTP_HOST`          | (unset: only store)         | `ssl0.ovh.net`                        |
| `SMTP_PORT`          | 465 (tls), 587 (starttls)   |                                       |
| `SMTP_SECURITY`      | `tls`                       | `tls`, `starttls` or `none` (tests)   |
| `SMTP_USERNAME`      | (none)                      | The mailbox to log in as              |
| `SMTP_PASSWORD_FILE` | systemd credential `site-smtp-password` |                           |
| `MAIL_FROM`          | `SMTP_USERNAME`             |                                       |
| `MAIL_TO`            | (required with SMTP_HOST)   | `contact@johanbaskovec.fr`            |

The password file, `/etc/credstore/site-smtp-password` (root, mode 600), is
passed to the service by systemd (`ImportCredential=` in `deploy/site.service`).
After creating or changing it: `systemctl restart site`.

## Test

    site/prerender/build.sh
    [BROWSER=firefox] /root/e2e-venv/bin/python site/e2e/test_site.py target/debug/site [screenshot-dir]

It runs the app with a temporary database and a fake mail server, with and
without JavaScript.
