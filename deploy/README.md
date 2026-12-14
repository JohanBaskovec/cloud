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
