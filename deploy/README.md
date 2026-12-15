# Server setup (reference copies)

Copies of the live configuration on the server, kept here for reference.
The live files are the ones under `/etc/nginx/`; edit those, then copy back.

- `nginx/` → `/etc/nginx/`: one file per site in `sites-available/` (enabled by
  symlinks in `sites-enabled/`), Cloudflare real-IP and login rate limiting in
  `conf.d/`.
- TLS: Cloudflare Origin Certificate in `/etc/ssl/cloudflare/` (not in git).
  Cloudflare SSL mode must be "Full (strict)".
- Firewall (ufw): SSH from anywhere (rate limited); ports 80/443 only from
  Cloudflare's IP ranges (cloudflare.com/ips-v4, /ips-v6).
- `dev/`: the dev copies of the sites, updated from the `dev` branches (see its README).
- `ntfy/` → `/etc/ntfy/server.yml` and `/etc/systemd/system/ntfy.service.d/`:
  ntfy (Debian package) on 127.0.0.1:3004, behind nginx at ntfy.johanbaskovec.fr,
  for push notifications to Johan's phone. Everything is denied by default; users
  are managed with `runuser -u _ntfy -- ntfy user|access|token --config /etc/ntfy/server.yml`:
  `johan` (phone app) may only read the `alerts` topic, `server` may only write
  it, with a token in `/etc/credstore/ntfy-alert-token` (root only).
