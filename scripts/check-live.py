#!/usr/bin/env python3
"""Checks, from outside the server, that the live sites serve exactly the
pages and scripts of a commit of the main branch: someone who took over the
server could otherwise change them, e.g. the link to the Android app.

    scripts/check-live.py [--ref main] organizer=https://organizer.example

Run every hour by .github/workflows/live-check.yml. For each site it looks for
a commit of the branch (the newest first) whose files are all what the site
serves: those of common/static/ and <app>/static/ (the websites, until they
were removed), at their path, and index.html at "/". A file the site doesn't
serve (404) is skipped: it can't run in the page. The websites' sw.js is
compared without the version number the app put in it, the pages without the
statistics script Cloudflare adds.
Exits with 1 if a site serves something that isn't in any commit.

It only sees what the site shows to a stranger: a server that serves its own
pages only to some visitors (one address, one cookie) isn't caught.
"""

import argparse
import difflib
import hashlib
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request


def git(*args: str) -> bytes:
    return subprocess.run(["git", *args], check=True, capture_output=True).stdout


def blob_id(data: bytes) -> str:
    """What git calls this content (`git hash-object`)."""
    return hashlib.sha1(b"blob %d\0" % len(data) + data).hexdigest()


def served_files(commit: str, app: str) -> dict[str, str]:
    """URL path -> git blob, as the app built from this commit would serve them."""
    files: dict[str, str] = {}
    for folder in ("common/static", f"{app}/static"):  # the app's own files win
        out = git("ls-tree", "-r", commit, "--", folder + "/").decode()
        for line in out.splitlines():
            meta, path = line.split("\t", 1)
            files[path[len(folder) + 1:]] = meta.split()[2]
    if "index.html" in files:
        files[""] = files["index.html"]
    return files


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url, code, f"unexpected redirect to {newurl}", headers, fp)


_OPENER = urllib.request.build_opener(_NoRedirect())


class Site:
    def __init__(self, base: str):
        self.base = base.rstrip("/")
        self.cache: dict[str, tuple[bytes, dict[str, str]] | None] = {}

    def fetch(self, path: str) -> tuple[bytes, dict[str, str]] | None:
        """(body, lowercase headers), or None if the site doesn't serve it (404)."""
        if path not in self.cache:
            request = urllib.request.Request(f"{self.base}/{path}", headers={"User-Agent": "live-check", "Cache-Control": "no-cache"})
            for attempt in range(3):
                try:
                    with _OPENER.open(request, timeout=20) as response:
                        headers = {k.lower(): v for k, v in response.headers.items()}
                        self.cache[path] = (response.read(), headers)
                    break
                except urllib.error.HTTPError as error:
                    if error.code == 404:
                        self.cache[path] = None
                        break
                    if attempt == 2:
                        raise
                except OSError:
                    if attempt == 2:
                        raise
                time.sleep(5)
        return self.cache[path]

    def get(self, path: str) -> bytes | None:
        res = self.fetch(path)
        return None if res is None else res[0]


# Cloudflare's "Web Analytics" adds this before </body> (the sites' CSP stops it
# from running anyway). Only Cloudflare's own script with an explicit allowlist
# of safe attributes (never event handlers like onload/onerror).
_CF_ATTR = (
    rb'(?:defer'
    rb'|src="https://static\.cloudflareinsights\.com/beacon\.min\.js/[A-Za-z0-9._-]+"'
    rb'|integrity="sha512-[A-Za-z0-9+/=]+"'
    rb'|data-cf-beacon=\'[A-Za-z0-9{}" :,._-]+\''
    rb'|crossorigin="anonymous")'
)
CLOUDFLARE_BEACON = re.compile(
    rb'<script(?:\s+' + _CF_ATTR + rb')+\s*></script>\n?(?=</body>)'
)


def same(path: str, served: bytes, blob: str, blobs: dict[str, bytes]) -> bool:
    if path == "" or path.endswith(".html"):
        m = CLOUDFLARE_BEACON.search(served)
        if m and b'src="https://static.cloudflareinsights.com/beacon.min.js/' in m.group(0) and b'integrity="sha512-' in m.group(0):
            served = served[:m.start()] + served[m.end():]
    if blob_id(served) == blob:
        return True
    if path.rsplit("/", 1)[-1] != "sw.js":
        return False
    # The app replaces __VERSION__ with a hash of its files.
    if blob not in blobs:
        blobs[blob] = git("cat-file", "blob", blob)
    parts = [re.escape(part) for part in blobs[blob].split(b"__VERSION__")]
    return re.fullmatch(b"[0-9a-f]+".join(parts), served) is not None


def _parse_csp(csp: str) -> dict[str, list[str]]:
    directives: dict[str, list[str]] = {}
    for part in csp.split(";"):
        tokens = part.strip().split()
        if tokens:
            directives[tokens[0].lower()] = tokens[1:]
    return directives


def check_headers(app: str, site: Site) -> bool:
    res = site.fetch("")
    if res is None:
        return False
    _, headers = res
    csp = headers.get("content-security-policy", "")
    nosniff = headers.get("x-content-type-options", "").lower()
    directives = _parse_csp(csp)
    expected = {
        "default-src": ["'self'"],
        "script-src": ["'self'"],
        "object-src": ["'none'"],
        "base-uri": ["'none'"],
        "form-action": ["'none'"],
        "frame-ancestors": ["'none'"],
    }
    bad_tokens = {"'unsafe-inline'", "'unsafe-eval'", "*"}
    if any(directives.get(k) != v for k, v in expected.items()) or any(
        tok.lower() in bad_tokens for vals in directives.values() for tok in vals
    ):
        print(f"{app}: {site.base} has an unexpected Content-Security-Policy: {csp!r}")
        return False
    if nosniff != "nosniff":
        print(f"{app}: {site.base} is missing X-Content-Type-Options: nosniff (got {nosniff!r})")
        return False
    return True


def check(app: str, site: Site, commits: list[str], blobs: dict[str, bytes]) -> bool:
    newest: tuple[dict[str, str], list[str]] | None = None
    if site.get("") is None:
        print(f"{app}: {site.base} has no page at /")
        return False
    if not check_headers(app, site):
        return False
    for commit in commits:
        files = served_files(commit, app)
        if "" not in files:
            continue  # from before this app
        differences = []
        for path, blob in sorted(files.items()):
            # index.html is served at "/" (not "/index.html") by common::server::landing_page.
            if path == "index.html":
                continue
            served = site.get(path)
            if served is None or not same(path, served, blob, blobs):
                differences.append(path)
        if not differences:
            print(f"{app}: {site.base} serves the files of {commit[:7]}")
            return True
        if newest is None:
            newest = files, differences
    print(f"{app}: {site.base} SERVES FILES THAT AREN'T IN ANY ALLOWED COMMIT of the branch.")
    for path in newest[1] if newest else []:
        explain(app, site, path, newest[0][path], commits, blobs)
    return False


def explain(app: str, site: Site, path: str, blob: str, commits: list[str], blobs: dict[str, bytes]) -> None:
    """Where this one file comes from, or how it differs from the newest commit."""
    served = site.get(path)
    if served is None:
        print(f"  /{path}: missing (404)")
        return
    for commit in commits:
        old = served_files(commit, app).get(path)
        if old and same(path, served, old, blobs):
            print(f"  /{path}: as in {commit[:7]}")
            return
    if blob not in blobs:
        blobs[blob] = git("cat-file", "blob", blob)
    diff = difflib.unified_diff(
        blobs[blob].decode(errors="replace").splitlines(), served.decode(errors="replace").splitlines(),
        f"{path} in the newest commit", f"{path} served", lineterm="", n=1)
    print(f"  /{path}: in no allowed commit")
    for line in list(diff)[:40]:
        print(f"    {line[:300]}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--ref", default="HEAD", help="branch whose commits are allowed (default: the checked-out one)")
    parser.add_argument("--max-commits", type=int, default=5, help="how many recent commits of --ref are accepted (default: 5)")
    parser.add_argument("sites", nargs="+", metavar="app=URL")
    args = parser.parse_args()
    commits = git("rev-list", f"-n{args.max_commits}", args.ref).decode().split()
    blobs: dict[str, bytes] = {}
    ok = True
    for pair in args.sites:
        app, _, url = pair.partition("=")
        try:
            ok = check(app, Site(url), commits, blobs) and ok
        except OSError as error:
            print(f"{app}: {url} can't be reached ({error})")
            ok = False
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
