#!/usr/bin/env python3
"""xrnrule sync server: the state the phone and the laptop share, behind HTTP Basic auth.

One JSON document per user, the `SharedState` of `:domain` (docs/domain-contract.md §2.4).
The server keeps no logic of its own: each device merges three ways on its side and writes back
with If-Match, so two devices can't overwrite each other. Made to run on a small home server
next to Radicale, published under a path (e.g. /xrnrule) by a reverse proxy such as Tailscale
Funnel, which may or may not strip that prefix. Standard library only, plus `bcrypt` to read an
htpasswd file of bcrypt hashes (the one the other xrn sync servers read too, so one sync
password signs in to each of them).

    GET  /state               200, the document; ETag: "<version>"
                              If-None-Match: "<version>" -> 304 when unchanged (a cheap check)
                              ?wait=S with If-None-Match long-polls up to S seconds (the laptop);
                              one whose caller hangs up first ends there, unanswered
    PUT  /state               needs If-Match: "<version>" (or "*"); 200 with the new ETag, or
                              412 if someone wrote first: re-read, merge, try again
                              503 if the stored file can't be read: never an empty document, which
                              a device would take as everything deleted (contract I45)
    GET  /devices             when each device last checked in (X-Device), for the status page:
                              {device: ms}; with ?versions=1, {"devices": {device: ms}, "versions":
                              {device: the app version it last named (X-Version)}}
    POST /events              {"events": [{"t": "blocked"|"habit"|"unlock"|"bought"|"break"|"rule"|"would",
                              "at": ms, ...}]} from a device's local log (X-Device); duplicates are
                              dropped, and so is one stamped more than a day ahead of this server.
                              "rule" is a block's rules changed, "what" one of RULE_CHANGES; "would",
                              a try at what an only watching block would have blocked. 120 days
                              kept, and at most EVENTS_MAX of them
    GET  /events?since=MS     those events, for the weekly review in the habits web app
    GET  /limits              each block's daily limit use per device and day, as the devices'
                              writes of /state said it (its `allowance`), for the history pages:
                              {"limits": {block: {device id: {day start ms: ms}}}}; 120 days kept
    POST /usage               {"days": {"YYYY-MM-DD": {"apps": {app id: ms}, "sites": {host: ms}}},
                              "names": {app id: name}}: a device's screen time (X-Device), the laptop's
                              (docs/laptop-screen-time.md). For each device, day and app or site the
                              largest figure stays: a day's use only grows. A day may also have
                              "hours": {"0".."23": ms in use in that hour}, the largest kept too, and
                              "day": {"pickups": n, "first": ms, "last": ms}: how often it was unlocked,
                              and when it was first and last in use. 120 days kept
    GET  /usage?since=DAY     {"usage": {device: {day: {"apps": {...}, "sites": {...}}}}, "names": {...}},
                              and a day's "hours" and "day" where a device sent them
    GET  /usage/months        {"months": {device: {"YYYY-MM": {"apps": {...}, "sites": {...}, "days": n}}},
                              "names": {...}}: each month whole, the days still kept and those that
                              aged out alike. Months stay for good
    GET  /icons               the blocked apps' and sites' logos kept here, for the pages:
                              {"site:reddit.com" | "app:<package>" | "desk:<laptop app id>": the first
                              12 hex of its SHA-256}
    GET  /icons/<key>         one of them, its key URL-encoded: the image as it was sent (PNG, JPEG,
                              GIF, WebP or ICO), cached a day, or 404. The status page's <img> asks
                              with its login cookie alone, since an image can't carry X-Xrn-Client
    PUT  /icons/<key>         a device's copy: a raster image of at most ICON_MAX bytes, told by its
                              first bytes (never SVG, which could carry script); 204. At most
                              ICONS_MAX per user, the one written longest ago dropped first
    GET  /outside?kind=focus  {"kind": "focus", "hours": {id: {"start": ms, "end": ms}}}: the owner's
                              focus hours from now-24 h to now+48 h, for blocks that follow them
                              (contract I76): the timed events of the hub's calendar in a calendar
                              named Focus, or with #focus in their title or description, any case.
                              An id is one occurrence's, the same on every read; it has no ":".
                              400 for another kind
    GET  /cards               {"left": n, "due": n}: xrnlrn's cards left of today over every deck
                              (new, learning and due), and the due ones among them (learning too)
                              Both read the owner's hub (below), at most HUB_CACHE_S old, and answer
                              503 when it can't be read, and for any other user: never an empty answer
    POST /session             with Basic auth: sets the web pages' login cookie (below); a
                              device token can't
    DELETE /session           signs the browser out, and ends its cookie on every server (below)
    GET  /health              200 "ok", no login (for monitoring)
    GET  /update/<file>       releases from scripts/release.mjs, in <data>/update: the browser
                              extension's updates.xml and signed .crx with no login (a browser's
                              own updater fetches them), the phone app's app.json and .apk with it
    GET  /, /status.js, ...   a read-only status page (static files; the data needs a login)
    HEAD                      any GET above, answered without its body

Each user's files sit in <data>/users/<user>: state.json, whose last 14 daily copies are in backups/,
and events.jsonl, usage.json, hours.json, months.json and limits.json, whose last 14 are in copies/,
gzipped. To go back to one, stop the service and
`gunzip -c copies/events-2026-12-20.jsonl.gz > events.jsonl`.

The devices send Basic auth with every request, or a device token, `Authorization: Bearer
xrndev_...`: a login of its own for one device and the services it names, which the server's owner
makes and revokes in device-tokens.json beside the users file (see DeviceTokens). A token for other
services only is answered 403, and so is one sent with an X-Device other than the device it was
made for (speaks_for); without X-Device, a token's request is from that device. The web pages (this
status page, the xrnloop web app on the same host) sign in once and then carry an HttpOnly cookie,
`xrn_session`, so the password never sits where a page's script could read it: the host is shared
with other apps, and a script bug in any of them could read the pages' storage. The cookie counts
only with an `X-Xrn-Client` header, which another site's page can't send. It's signed with
`session.key`, made next to the users file on first start, which xrnloop-sync shares, so either
sign-in works for both. A new password ends every session; so does deleting session.key. Signing
out ends that one cookie: its SHA-256 goes on `signed-out.json` beside session.key until it would
have run out, a list that xrnhub, xrnloop-sync and xrnins (which take the same cookie) also write
to and refuse.

/outside and /cards come from the owner's xrnhub, named in the --hub file (default
~/.config/xrnrule/hub.json): {"user": "alex", "hub": "http://127.0.0.1:5238", "token": "xrnhub_..."},
a read-only token for `calendar,cards` (`xrnhub.py token add --paths calendar,cards`). Only that
user is answered. With no file, or a wrong one, both answer 503 and nothing else changes.

    python3 xrnrule-sync.py --data ~/xrnrule-sync/data --users ~/.config/xrn-sync/users \
        --web ~/xrnrule-sync/web
"""
import argparse
import base64
import fcntl
import gzip
import hashlib
import hmac
import ipaddress
import json
import math
import mimetypes
import os
import re
import select
import shutil
import signal
import socket
import sys
import threading
import time
import urllib.request
import zlib
from datetime import date, datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, unquote

MAX_BODY = 8 * 1024 * 1024
# How many lists and objects deep a state document may go. The devices' own nest a handful;
# json.dump gives up near a thousand (the recursion limit), while json.loads takes thousands,
# more on Python 3.14.
MAX_DEPTH = 64
FAIL_DELAY_S = 2  # after a wrong password, as Radicale does
AUTH_CACHE_S = 600  # a bcrypt check costs ~0.3s on a phone; don't pay it per request
MAX_WAIT_S = 55
GONE_CHECK_S = 1  # how often a long-poll that hears nothing looks whether its caller is still there
BACKUP_DAYS = 14  # daily copies of each user's state, next to it in backups/, and of the rest in copies/
FAIL_LIMIT = 10  # wrong logins from one address within FAIL_WINDOW_S, then 429 until they age out
FAIL_WINDOW_S = 15 * 60
SEEN_WRITE_S = 60  # devices.json is rewritten at most this often per user
APP_VERSION = re.compile(r"[0-9A-Za-z][0-9A-Za-z.+_-]{0,31}")  # X-Version: "0.12.0"
VERSIONS_MAX = 50  # devices whose version is kept
EVENTS_KEEP_DAYS = 120
EVENTS_AHEAD_MS = 86400 * 1000  # an event stamped further ahead of this server's clock is no time at all
# The most events kept for one user, oldest dropped first: some 400 a day for the 120 days, about
# 5 MB of file and 30 MB here, where a device could otherwise send 8 MB a batch without end.
EVENTS_MAX = 50000
EVENT_TYPES = {"blocked", "habit", "unlock", "bought", "break", "rule", "would"}
# What a "rule" event says was done to a block's rules.
RULE_CHANGES = {"add", "delete", "off", "on", "watch", "lock", "unlock", "ease", "edit"}
LIMITS_WRITE_S = 60  # limits.json is rewritten at most this often per user
LIMITS_MAX_KEYS = 200  # blocks, devices per block: more than any real state has
USAGE_WRITE_S = 300  # usage.json is rewritten at most this often per user; devices send today's again
USAGE_MAX_KEYS = 500  # apps, and sites, a device a day: far more than anyone visits
USAGE_MAX_MS = 25 * 3600 * 1000  # the most one app can have in a day (25 h: the day clocks go back)
USAGE_MAX_NAMES = 2000
USAGE_HOUR = re.compile(r"1?[0-9]|2[0-3]")
USAGE_HOUR_MAX_MS = 2 * 3600 * 1000  # an hour of the day comes twice when the clocks go back
USAGE_MAX_PICKUPS = 10000
# The months screen time is added up into once its days age out are kept for good, so each holds only
# so much: its largest apps and sites. A month is some 24 KB at the very most, and a tenth of that
# as a rule; MONTHS_MAX of them, every device's together, are 25 years of a phone and a laptop.
MONTH_MAX_KEYS = 300
MONTHS_MAX = 600
MONTH_MAX_MS = 31 * USAGE_MAX_MS
USAGE_APP = re.compile(r"[A-Za-z0-9._ +-]{1,200}")  # a phone package or a laptop app id
USAGE_HOST = re.compile(r"[a-z0-9.-]{1,253}")
USAGE_DAY = re.compile(r"\d{4}-\d{2}-\d{2}")
USAGE_MONTH = re.compile(r"\d{4}-(?:0[1-9]|1[0-2])")
# Logos of what blocks name, sent by the devices for the pages (GET/PUT /icons). An icon of 96-128 px
# is a few KB; the most a user keeps, 400 of the largest, is some 25 MB.
ICON_MAX = 64 * 1024
ICONS_MAX = 400
ICON_KEY = re.compile(r"site:[a-z0-9.-]{1,253}|app:[A-Za-z0-9._]{1,200}|desk:[A-Za-z0-9._ +-]{1,200}")
# Served as an image only: no script runs in it even opened on its own, and no other site's page can load it.
ICON_HEADERS = {
    "Content-Security-Policy": "default-src 'none'; frame-ancestors 'none'; sandbox",
    "Cross-Origin-Resource-Policy": "same-origin",
}
PREFIX = "/xrnrule"
# What /update/ may serve: a plain file name, no path, no leading dot. The extension's two kinds
# are public, since a browser's updater sends no login; the app is the private repo's code.
UPDATE_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]*\.(?:xml|crx|json|apk)")
UPDATE_TYPES = {
    ".xml": "application/xml; charset=utf-8",
    ".crx": "application/x-chrome-extension",
    ".json": "application/json; charset=utf-8",
    ".apk": "application/vnd.android.package-archive",
}
PUBLIC_UPDATES = (".xml", ".crx")
SESSION_COOKIE = "xrn_session"
SESSION_S = 30 * 86400
HUB_TIMEOUT_S = 10  # a device waits on the answer
HUB_CACHE_S = 60
OUTSIDE_BEFORE_MS = 24 * 3600 * 1000  # /outside gives the hours that touch this much before now
OUTSIDE_AHEAD_MS = 48 * 3600 * 1000  # and this much after
OUTSIDE_KINDS = ("focus",)
FOCUS_CALENDAR = "focus"
FOCUS_TAG = re.compile(r"#focus(?!\w)", re.IGNORECASE)

args = None
lock = threading.Lock()
changed = threading.Condition(lock)
auth_cache = {}  # sha256(user:password) -> (user, expires, users-file mtime)
fail_lock = threading.Lock()
fail_settled = threading.Condition(fail_lock)  # a login being checked has been settled
failures = {}  # client address -> (monotonic time, user name tried) of its recent wrong logins
checking = {}  # client address -> how many of its logins are being checked right now
seen_lock = threading.Lock()
seen = {}  # user -> {device: epoch ms of its last request}, mirrored to devices.json
seen_written = {}  # user -> time.monotonic() of the last devices.json write
versions = {}  # user -> {device: the app version it last named}, mirrored to versions.json
versions_dirty = set()  # users whose versions.json is behind what's here
events_lock = threading.Lock()
events = {}  # user -> list of event dicts, oldest first, mirrored to events.jsonl
event_keys = {}  # user -> the event_key of each of events[user], so a batch needn't go over them all
hub_lock = threading.Lock()
hub_answers = {}  # (hub, token, path) -> (time.monotonic() it was read, what its reader made of it)
hub_said = {}  # a hub path, or the hub file -> the trouble with it the log last said
limits_lock = threading.Lock()
limits = {}  # user -> {block: {device id: {day start ms (str): ms}}}, mirrored to limits.json
limits_written = {}  # user -> time.monotonic() of the last limits.json write
limits_dirty = set()  # users whose limits.json is behind what's here
usage_lock = threading.Lock()
# user -> {"days": {device: {day: {"apps": {id: ms}, "sites": {host: ms}, "hours"?: {hour: ms},
# "day"?: {"pickups"?, "first"?, "last"?}}}}, "names": {id: name}}, mirrored to usage.json, its
# hours and days' figures to hours.json
usage = {}
usage_written = {}  # user -> time.monotonic() of the last usage.json write
usage_dirty = set()  # users whose usage.json is behind what's here
# user -> {device: {"YYYY-MM": {"apps": {id: ms}, "sites": {host: ms}, "days": [the days in it]}}},
# mirrored to months.json; under usage_lock
months = {}
months_dirty = set()  # users whose months.json is behind what's here
icons_lock = threading.Lock()
icons = {}  # user -> {key: {"h": first 12 hex of the image's sha256, "at": ms it was written}}, mirrored to icons/index.json
session_key = b""  # signs the web pages' login cookies; see load_session_key()
devices = None  # DeviceTokens, made on first use: see device_tokens()
signed_out_lock = threading.Lock()
signed_out_seen = None  # the signed-out.json (path, inode, mtime, size) signed_out_list was read from
signed_out_list = {}  # sha256 of a signed-out cookie -> when it would have run out; see signed_out()


SECURITY_HEADERS = {  # on every answer; main() adds the status page's Content-Security-Policy
    "X-Content-Type-Options": "nosniff",
    "X-Frame-Options": "DENY",
    "Referrer-Policy": "no-referrer",
}


def content_policy(web):
    """The status page's CSP: its own files only, plus index.html's inline scripts by hash."""
    hashes = []
    try:
        with open(os.path.join(web, "index.html"), encoding="utf-8") as f:
            for script in re.findall(r"<script>(.*?)</script>", f.read(), re.S):
                digest = base64.b64encode(hashlib.sha256(script.encode()).digest()).decode()
                hashes.append(f" 'sha256-{digest}'")
    except OSError:
        pass
    return ("default-src 'self'; script-src 'self'" + "".join(hashes) + "; style-src 'self'; img-src 'self' data:; "
            "object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'")


def users_mtime():
    try:
        return os.stat(args.users).st_mtime
    except OSError:
        return 0


def basic_login(header):
    """(user, password) from `Authorization: Basic ...`, or None."""
    if not header or not header.startswith("Basic "):
        return None
    try:
        user, _, password = base64.b64decode(header[6:]).decode("utf-8").partition(":")
    except Exception:
        return None
    return user, password


def cached_login(header):
    """The user name for a password already found right (the auth cache), else None: no check."""
    login = basic_login(header)
    if not login:
        return None
    hit = auth_cache.get(hashlib.sha256(f"{login[0]}:{login[1]}".encode()).hexdigest())
    return hit[0] if hit and hit[1] > time.time() and hit[2] == users_mtime() else None


def check_login(header):
    """The user name for a valid `Authorization: Basic ...`, else None."""
    login = basic_login(header)
    if not login:
        return None
    user, password = login
    key = hashlib.sha256(f"{user}:{password}".encode()).hexdigest()
    mtime = users_mtime()
    hit = auth_cache.get(key)
    if hit and hit[1] > time.time() and hit[2] == mtime:
        return hit[0]
    import bcrypt  # only needed once someone logs in, so the tests can run without it

    try:
        checked, spare = False, None
        with open(args.users, encoding="utf-8") as f:
            for line in f:
                name, _, hashed = line.strip().partition(":")
                spare = hashed or spare
                if name == user and hashed:
                    checked = True
                    if bcrypt.checkpw(password.encode(), hashed.encode()):
                        auth_cache[key] = (user, time.time() + AUTH_CACHE_S, mtime)
                        return user
        if not checked and spare:
            # A name that isn't there takes as long as a wrong password for one that is, or
            # the time an answer takes says which names exist. The result is never used.
            bcrypt.checkpw(password.encode(), spare.encode())
    except (OSError, ValueError):
        pass
    return None


def load_session_key():
    """The key that signs login cookies: random, made on first start next to the users file, so
    every server reading that file (xrnloop-sync too) takes the others' cookies."""
    path = os.path.join(os.path.dirname(args.users), "session.key")
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    except FileExistsError:
        pass
    else:
        with os.fdopen(fd, "wb") as f:
            f.write(os.urandom(32))
    for _ in range(50):  # the other server may be writing it this very moment
        with open(path, "rb") as f:
            key = f.read()
        if len(key) >= 32:
            return key
        time.sleep(0.1)
    raise SystemExit(f"{path} is too short to sign with")


def password_tag(user):
    """A fingerprint of [user]'s password hash, so a new password ends the old sessions."""
    try:
        with open(args.users, encoding="utf-8") as f:
            for line in f:
                name, _, hashed = line.strip().partition(":")
                if name == user and hashed:
                    return hashlib.sha256(hashed.encode()).hexdigest()
    except OSError:
        pass
    return None


def session_mac(body, tag):
    return hmac.new(session_key, f"{body}|{tag}".encode(), hashlib.sha256).hexdigest()


def signed_out_path():
    """The cookies signed out on any server that shares the users file and session.key (xrnhub,
    xrnloop-sync and xrnins too): {sha256 of the cookie: when it would have run out}, beside them."""
    return os.path.join(os.path.dirname(args.users), "signed-out.json")


def read_signed_out(path):
    """signed-out.json's list: {} with no file, None (and a line in the log) for one that can't be read."""
    try:
        with open(path, encoding="utf-8") as f:
            doc = json.load(f)
        if not isinstance(doc, dict):
            raise ValueError("not a JSON object")
    except FileNotFoundError:
        return {}
    except (OSError, ValueError, RecursionError) as e:  # ValueError: also bad UTF-8
        sys.stderr.write(f"{path} can't be read, so the sign-outs read before it hold: {e}\n")
        return None
    return {k: v for k, v in doc.items() if isinstance(k, str) and isinstance(v, (int, float))}


def signed_out():
    """The list as the file has it now, read again only when it has changed, so a sign-out on
    another server counts here from the next request. A file that can't be read keeps the last list."""
    global signed_out_seen, signed_out_list
    path = signed_out_path()
    try:
        st = os.stat(path)
        now = (path, st.st_ino, st.st_mtime_ns, st.st_size)
    except FileNotFoundError:
        now = (path, None)
    except OSError as e:
        now = (path, "unreadable", e.errno)
    with signed_out_lock:
        if now != signed_out_seen:
            signed_out_seen = now
            listed = {} if now[1] is None else read_signed_out(path)
            if listed is not None:
                signed_out_list = listed
        return signed_out_list


def sign_out(token):
    """Puts a cookie on the list, dropping what has run out. Under an flock on signed-out.json.lock,
    with the file read again inside it, so two servers signing out at once both keep theirs; written
    whole to a new file that then takes the old one's place."""
    global signed_out_seen, signed_out_list
    path = signed_out_path()
    lock = os.open(f"{path}.lock", os.O_RDWR | os.O_CREAT, 0o600)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX)
        listed = read_signed_out(path)
        if listed is None:
            listed = dict(signed_out_list)
        listed[hashlib.sha256(token.encode()).hexdigest()] = int(token.split(".")[1])
        now = time.time()
        kept = {k: v for k, v in listed.items() if v >= now}  # run out: refused anyway
        tmp = f"{path}.{os.getpid()}.{threading.get_ident()}.tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(kept, f, separators=(",", ":"))
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
        st = os.stat(path)
        with signed_out_lock:
            signed_out_seen, signed_out_list = (path, st.st_ino, st.st_mtime_ns, st.st_size), kept
    finally:
        os.close(lock)  # and with it the flock


def make_session(user):
    """A login cookie's value for [user]: who, until when, and a signature over both."""
    who = base64.urlsafe_b64encode(user.encode()).decode().rstrip("=")
    tag = password_tag(user)
    expires = int(time.time()) + SESSION_S
    # A cookie is made from the name, the second it runs out and the password alone, so one made in
    # the second the same one was signed out (here or on another server) would be that cookie. It
    # runs out a second later instead, which keeps the format every server reads.
    listed = signed_out()
    while True:
        body = f"{who}.{expires}"
        token = f"{body}.{session_mac(body, tag)}"
        if hashlib.sha256(token.encode()).hexdigest() not in listed:
            return token
        expires += 1


def session_token(cookie_header):
    """The login cookie's value in a Cookie header, or ""."""
    token = ""
    for part in (cookie_header or "").split(";"):
        name, _, value = part.strip().partition("=")
        if name == SESSION_COOKIE:
            token = value
    return token


def check_session(cookie_header):
    """The user a request's login cookie names, if it's ours, unexpired, not signed out and the
    password unchanged."""
    token = session_token(cookie_header)
    try:
        who, expires, mac = token.split(".")
        user = base64.urlsafe_b64decode(who + "=" * (-len(who) % 4)).decode("utf-8")
        if int(expires) < time.time():
            return None
    except ValueError:  # also a bad base64 or UTF-8
        return None
    if hashlib.sha256(token.encode()).hexdigest() in signed_out():
        return None
    tag = password_tag(user)
    # As bytes: compare_digest raises on a str that isn't ASCII, and a cookie can hold anything.
    if tag is None or not hmac.compare_digest(session_mac(f"{who}.{expires}", tag).encode(), mac.encode()):
        return None
    return user


def end_session(cookie_header):
    """Signs out the session a request's cookie carries, on every server that takes it, until it
    would have run out anyway. The user it was, or None when it was no session of ours."""
    user = check_session(cookie_header)
    if not user:
        return None
    try:
        sign_out(session_token(cookie_header))
    except OSError as e:
        sys.stderr.write(f"sign-out not kept: {e!r}\n")
    return user


def session_cookie(value, max_age):
    # Path=/: the xrnloop web app (/xrnloop) signs in for this page too.
    return f"{SESSION_COOKIE}={value}; Path=/; Max-Age={max_age}; HttpOnly; Secure; SameSite=Strict"


# ---- device logins ----------------------------------------------------------------------------
# The same block is in every xrn sync server that reads the shared users file.

DEVICE_TOKEN = re.compile(r"xrndev_([0-9a-f]{8})_([A-Za-z0-9_-]{43})")
DEVICE_USER = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
DEVICE_HASH = re.compile(r"[0-9a-f]{64}")
DEVICE_SEEN_S = 600  # when a device was last here is written down at most this often
DEVICE_SPARE = "0" * 64  # what a token whose id isn't listed is held against, so it takes as long


class DeviceTokens:
    """Device logins: `Authorization: Bearer xrndev_<id>_<secret>`, one per device, each for the
    services it names. The server's owner makes and revokes them in device-tokens.json, beside the
    users file, which no server writes:

        {"tokens": [{"id": "<8 hex>", "user": "alex", "device": "laptop",
                     "services": ["xrnloop", "xrnrule"], "sha256": "<SHA-256 of the secret, hex>",
                     "created": <unix seconds>}]}

    Only the secret's SHA-256 is kept, so a copy of the file signs no one in; the secret is 32
    random bytes, which no guessing reaches, so no bcrypt is paid per request. The file is read
    again whenever it (or the users file) changes, so a revoked token is refused from its next
    request on. One that can't be read lets no token in; the password still works. A token signs
    in as its user only while the users file lists them, and only to the services it names. When
    each was last used here goes to device-seen/<service>.json beside it, at most every
    DEVICE_SEEN_S, never on every request."""

    def __init__(self, users_path, service):
        folder = os.path.dirname(os.path.abspath(users_path))
        self.path = os.path.join(folder, "device-tokens.json")
        self.seen_path = os.path.join(folder, "device-seen", f"{service}.json")
        self.users_path = users_path
        self.service = service
        self.lock = threading.Lock()
        self.stamps = None  # the two files' (inode, mtime, size) [tokens] was read from
        self.tokens = {}  # id -> entry, of users the users file lists
        self.seen = None  # id -> unix seconds, as device-seen/<service>.json has them

    @staticmethod
    def stamp(path):
        try:
            st = os.stat(path)
            return st.st_ino, st.st_mtime_ns, st.st_size
        except FileNotFoundError:
            return None
        except OSError as e:
            return "unreadable", e.errno

    def current(self):
        """The tokens as the files say now, read again only when one of them has changed."""
        stamps = (self.stamp(self.path), self.stamp(self.users_path))
        with self.lock:
            if stamps == self.stamps:
                return self.tokens
        tokens = {}
        if stamps[0] is not None:
            try:
                with open(self.path, encoding="utf-8") as f:
                    doc = json.load(f)
                listed = doc.get("tokens") if isinstance(doc, dict) else None
                if not isinstance(listed, list):
                    raise ValueError("not a list of tokens")
                users = set()
                with open(self.users_path, encoding="utf-8") as f:
                    for line in f:
                        name, _, hashed = line.strip().partition(":")
                        if hashed:
                            users.add(name)
                for t in listed:
                    if not isinstance(t, dict):
                        continue
                    token_id, user, services, digest = t.get("id"), t.get("user"), t.get("services"), t.get("sha256")
                    if (isinstance(token_id, str) and isinstance(digest, str) and DEVICE_HASH.fullmatch(digest)
                            and isinstance(user, str) and DEVICE_USER.fullmatch(user) and user in users
                            and isinstance(services, list)):
                        device = t.get("device")
                        tokens[token_id] = {"user": user, "sha256": digest,
                                            "services": {s for s in services if isinstance(s, str)},
                                            "device": device if isinstance(device, str) else ""}
            except (OSError, ValueError, RecursionError) as e:  # ValueError: also bad UTF-8
                sys.stderr.write(f"{self.path} can't be read, so no device token signs in: {e}\n")
                tokens = {}
        with self.lock:
            self.stamps, self.tokens = stamps, tokens
        return tokens

    def check(self, header):
        """(user, False, device) for a device token that signs in here, [device] the name it was
        made for ("" for none); (None, True, None) for a right one that is for other services only;
        (None, False, None) for anything else: no device token, or a wrong or revoked one."""
        if not header or not header.startswith("Bearer "):
            return None, False, None
        m = DEVICE_TOKEN.fullmatch(header[7:].strip())
        if not m:
            return None, False, None
        token_id, secret = m.groups()
        entry = self.current().get(token_id)
        right = hmac.compare_digest(hashlib.sha256(secret.encode()).hexdigest(),
                                    entry["sha256"] if entry else DEVICE_SPARE)
        if not (entry and right):
            return None, False, None
        if self.service not in entry["services"]:
            return None, True, None
        self.note(token_id)
        return entry["user"], False, entry["device"]

    def note(self, token_id):
        """Writes down that [token_id] was here now, if it last was DEVICE_SEEN_S ago or more."""
        now = int(time.time())
        with self.lock:
            if self.seen is None:
                try:
                    with open(self.seen_path, encoding="utf-8") as f:
                        doc = json.load(f)
                    self.seen = {k: v for k, v in doc.items() if isinstance(v, int)} if isinstance(doc, dict) else {}
                except (OSError, ValueError, RecursionError):
                    self.seen = {}
            if now - self.seen.get(token_id, 0) < DEVICE_SEEN_S:
                return
            # Revoked ones go; the file holds no more than the tokens there are.
            self.seen = {k: v for k, v in self.seen.items() if k in self.tokens}
            self.seen[token_id] = now
            try:
                os.makedirs(os.path.dirname(self.seen_path), mode=0o700, exist_ok=True)
                tmp = f"{self.seen_path}.{os.getpid()}.tmp"
                fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
                with os.fdopen(fd, "w", encoding="utf-8") as f:
                    json.dump(self.seen, f, separators=(",", ":"))
                    f.flush()
                    os.fsync(f.fileno())
                os.replace(tmp, self.seen_path)
            except OSError as e:  # the login counts all the same
                sys.stderr.write(f"{self.seen_path} not written: {e}\n")


def device_tokens():
    """The device logins beside the users file in use."""
    global devices
    if devices is None or devices.users_path != args.users:
        devices = DeviceTokens(args.users, "xrnrule")
    return devices


def client_address(handler):
    """The caller's address. Behind the local proxy (Funnel) that's the last X-Forwarded-For hop,
    the one the proxy added: anything before it came from the caller, who could make up a new
    address for every password guess. Only trusted from a loopback peer, for the same reason.
    An IPv6 address counts as its /64: a line comes with at least that many, so counted one by one
    its owner had a new address for every guess and never reached the limit."""
    peer = handler.client_address[0]
    forwarded = handler.headers.get("X-Forwarded-For")
    addr = forwarded.split(",")[-1].strip() if forwarded and peer in ("127.0.0.1", "::1") else peer
    try:
        ip = ipaddress.ip_address(addr)
    except ValueError:
        return addr
    if ip.version == 4:
        return addr
    if ip.ipv4_mapped:
        return str(ip.ipv4_mapped)
    return f"{ipaddress.IPv6Address(int(ip) >> 64 << 64)}/64"


def from_another_site(headers):
    """Whether a request came from another site's page. A browser that was once given the password
    in its own sign-in box sends it again with a form any site posts here, and a text/plain form
    body can be JSON. The browser says where the page was in Sec-Fetch-Site; one too old for that
    still sends Origin with a POST, held against this host's name (or the proxy's X-Forwarded-Host).
    The devices send neither. The extensions' pages are another origin, and may write."""
    origin = (headers.get("Origin") or "").strip().lower()
    if origin.startswith(("chrome-extension://", "moz-extension://")):
        return False
    site = (headers.get("Sec-Fetch-Site") or "").strip().lower()
    if site:
        return site in ("cross-site", "same-site")
    scheme, _, host = origin.partition("://")
    if scheme not in ("http", "https"):
        return False  # no Origin, or "null"
    ours = [headers.get("Host") or "", *(headers.get("X-Forwarded-Host") or "").split(",")]
    return host_key(host) not in {host_key(h) for h in ours if h.strip()}


def host_key(host):
    """A host as Origin and Host both write it: lower case, without the default port."""
    return host.strip().lower().removesuffix(":443").removesuffix(":80")


def recent_failures(addr, now):
    """This address's wrong logins within FAIL_WINDOW_S; older ones are forgotten. Under fail_lock."""
    recent = [f for f in failures.get(addr, ()) if now - f[0] < FAIL_WINDOW_S]
    if recent:
        failures[addr] = recent
    else:
        failures.pop(addr, None)
    return recent


def locked_out(addr):
    """Whether this address has used up its wrong logins for now."""
    with fail_lock:
        return len(recent_failures(addr, time.monotonic())) >= FAIL_LIMIT


def reserve_guess(addr):
    """Waits for a place to check a password from this address in; False once the address has
    used up its wrong logins. A login being checked holds a place until settle_guess: counted only
    afterwards, guesses sent at once all passed the check while the first were still in bcrypt.
    It isn't a wrong login, though: one that finds no place waits for it to be settled rather than
    being turned away, so two devices signing in at once never lock each other out."""
    with fail_settled:
        now = time.monotonic()
        if len(failures) > 10000:  # a flood from many addresses: forget the stale ones
            for a in [a for a, fs in failures.items() if now - fs[-1][0] >= FAIL_WINDOW_S]:
                del failures[a]
        while True:
            wrong = len(recent_failures(addr, time.monotonic()))
            if wrong >= FAIL_LIMIT:
                return False
            if wrong + checking.get(addr, 0) < FAIL_LIMIT:
                checking[addr] = checking.get(addr, 0) + 1
                return True
            fail_settled.wait(1)


def settle_guess(addr, name, right):
    """A login reserve_guess let through has been checked. A wrong one counts against the address,
    under the name it tried. A right one clears that name's mistakes from this address, and no one
    else's: a device logging in mustn't give a guesser behind the same address its guesses back.
    None, a password already found right (cached_login) or a check that broke, settles nothing."""
    with fail_settled:
        left = checking.get(addr, 1) - 1
        if left > 0:
            checking[addr] = left
        else:
            checking.pop(addr, None)
        if right is False:
            failures.setdefault(addr, []).append((time.monotonic(), name[:64]))
        elif right:
            kept = [f for f in failures.get(addr, ()) if f[1] != name[:64]]
            if kept:
                failures[addr] = kept
            else:
                failures.pop(addr, None)
        fail_settled.notify_all()


DEVICE_NAME = re.compile(r"[A-Za-z0-9._-]{1,64}")


def device_name(header):
    """X-Device as sent ("phone", "laptop"), or None when it isn't one: a name of letters, digits,
    dots, dashes and underscores. It's stored and sent back in X-Updated-By, so nothing else gets in."""
    return header if header is not None and DEVICE_NAME.fullmatch(header) else None


def speaks_for(made_for, sent):
    """Whether a device token made for the device [made_for] may send X-Device: [sent]. xrn-device
    names a token after its device and app ("laptop-xrnrule"), so that name or its start up to a
    dash ("laptop"): a laptop's token never writes as the phone."""
    return made_for == sent or made_for.startswith(sent + "-")


def devices_path(user):
    return os.path.join(args.data, "users", user, "devices.json")


def versions_path(user):
    return os.path.join(args.data, "users", user, "versions.json")


def load_versions(user):
    """The app version each device last named (cached). Call under seen_lock."""
    if user not in versions:
        try:
            with open(versions_path(user), encoding="utf-8") as f:
                kept = json.load(f)
        except (OSError, ValueError, RecursionError):
            kept = {}
        versions[user] = {d: v for d, v in (kept.items() if isinstance(kept, dict) else [])
                          if isinstance(v, str) and APP_VERSION.fullmatch(v)}
    return versions[user]


def versions_of(user):
    with seen_lock:
        return dict(load_versions(user))


def note_version(user, device, version):
    """Keeps the app version a device names with its requests (X-Version). In a file of its own:
    devices.json is {device: ms} to all that read it, the home server's health report among them,
    and to the server before this one. What isn't a version is left out; a device that names none
    keeps the one it named last. Call under seen_lock."""
    if not version or not APP_VERSION.fullmatch(version):
        return
    have = load_versions(user)
    if have.get(device) != version and (device in have or len(have) < VERSIONS_MAX):
        have[device] = version
        versions_dirty.add(user)


def note_device(user, device, version=None):
    """Remember when [device] (the phone, the laptop) last checked in, and the app [version] it
    named. devices.json is written as state.json is (a new file, synced to disk, then moved over
    the old one), at most every SEEN_WRITE_S, and counts as written only once that worked: a failed
    write is tried again with the next check-in."""
    device = (device or "")[:64]
    if not device:
        return
    with seen_lock:
        devices = seen.get(user)
        if devices is None:
            try:
                with open(devices_path(user), encoding="utf-8") as f:
                    devices = json.load(f)
            except (OSError, ValueError):
                devices = {}
            seen[user] = devices
        devices[device] = int(time.time() * 1000)
        note_version(user, device, version)
        if time.monotonic() - seen_written.get(user, -SEEN_WRITE_S) >= SEEN_WRITE_S:
            path = devices_path(user)
            try:
                os.makedirs(os.path.dirname(path), exist_ok=True)
                with open(path + ".tmp", "w", encoding="utf-8") as f:
                    json.dump(devices, f)
                    f.flush()
                    os.fsync(f.fileno())
                os.replace(path + ".tmp", path)
                if user in versions_dirty:
                    write_whole(versions_path(user), json.dumps(versions[user]).encode())
                    versions_dirty.discard(user)
            except OSError as e:  # a check-in kept in memory isn't worth failing the request it came with
                print(f"devices of {user} not written ({e})", file=sys.stderr, flush=True)
                return
            seen_written[user] = time.monotonic()


def devices_of(user):
    with seen_lock:
        if user in seen:
            return dict(seen[user])
    try:
        with open(devices_path(user), encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def events_path(user):
    return os.path.join(args.data, "users", user, "events.jsonl")


def event_key(e):
    return (e.get("d"), e.get("t"), e.get("at"), e.get("block"), e.get("target"), e.get("ms"), e.get("what"))


def clean_event(raw, device, latest):
    """A device's event as stored, or None if it isn't one we know or is stamped after [latest]."""
    if not isinstance(raw, dict) or not isinstance(raw.get("t"), str) or raw["t"] not in EVENT_TYPES \
            or type(raw.get("at")) is not int:  # True is an int too
        return None
    if raw["at"] > latest:  # it would never age out, and would count as today's every day
        return None
    e = {"d": device, "t": raw["t"], "at": raw["at"]}
    for k in ("block", "target", "name"):
        if isinstance(raw.get(k), str) and raw[k]:
            e[k] = raw[k][:200]
    for k in ("ms", "start"):  # start: an unlock's session (I28), the same on every device that logs it
        if type(raw.get(k)) is int and raw[k] >= 0:
            e[k] = raw[k]
    if e["t"] == "rule":
        if not isinstance(raw.get("what"), str) or raw["what"] not in RULE_CHANGES or "block" not in e:
            return None
        e["what"] = raw["what"]
    if e["t"] == "would" and not ("block" in e and "target" in e):
        return None
    return e


def load_events(user):
    """The user's events (cached), oldest first, dropping any stamped more than EVENTS_AHEAD_MS
    ahead, any past the newest EVENTS_MAX (from before those were refused) and those past
    EVENTS_KEEP_DAYS, these a day's worth at a time: one aging out at every event logged wrote the
    whole log out again each time. Read them with events_since, which leaves the old ones out.
    Call under events_lock."""
    if user not in events:
        kept = []
        try:
            # A power cut mid-append can leave half a character, or half a line: such a line is
            # skipped, never the whole log.
            with open(events_path(user), encoding="utf-8", errors="replace") as f:
                for line in f:
                    try:
                        e = json.loads(line)
                    except ValueError:
                        continue
                    if isinstance(e, dict) and isinstance(e.get("at"), int):
                        kept.append(e)
        except OSError:
            pass
        kept.sort(key=lambda e: e.get("at", 0))  # the file is in the order events came in
        events[user] = kept
        event_keys.pop(user, None)
    now = time.time()
    cutoff = int((now - EVENTS_KEEP_DAYS * 86400) * 1000)
    latest = int(now * 1000) + EVENTS_AHEAD_MS
    have = events[user]
    if have and (have[0].get("at", 0) < cutoff - 86400 * 1000 or have[-1].get("at", 0) > latest or len(have) > EVENTS_MAX):
        events[user] = [e for e in have if cutoff <= e.get("at", 0) <= latest][-EVENTS_MAX:]
        event_keys.pop(user, None)
        rewrite_events(user)
    if user not in event_keys:
        event_keys[user] = {event_key(e) for e in events[user]}
    return events[user]


def events_since(user, since):
    """The user's events at [since] (ms) and after, oldest first, none past EVENTS_KEEP_DAYS."""
    cutoff = int((time.time() - EVENTS_KEEP_DAYS * 86400) * 1000)
    with events_lock:
        return [e for e in load_events(user) if e.get("at", 0) >= max(since, cutoff)]


def rewrite_events(user):
    """The log written anew, as state.json is: a new file, synced to disk, then moved over the old
    one, so a power cut leaves the old log or the new, never an empty one."""
    path = events_path(user)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    keep_copy(path)
    with open(path + ".tmp", "w", encoding="utf-8") as f:
        for e in events[user]:
            f.write(json.dumps(e, ensure_ascii=False, separators=(",", ":")) + "\n")
        f.flush()
        os.fsync(f.fileno())
    os.replace(path + ".tmp", path)


def ends_a_line(path):
    """Whether the file at [path] is empty, missing or ends with a newline."""
    try:
        with open(path, "rb") as f:
            f.seek(0, os.SEEK_END)
            if f.tell() == 0:
                return True
            f.seek(-1, os.SEEK_END)
            return f.read(1) == b"\n"
    except OSError:
        return True


def add_events(user, device, raw_events):
    """Stores the new ones; returns how many were new."""
    with events_lock:
        stored = load_events(user)
        known = event_keys[user]
        latest = int(time.time() * 1000) + EVENTS_AHEAD_MS
        new = []
        for raw in raw_events:
            e = clean_event(raw, device, latest)
            if e and event_key(e) not in known:
                known.add(event_key(e))
                new.append(e)
        if new:
            stored.extend(new)
            stored.sort(key=lambda e: e.get("at", 0))
            if len(stored) > EVENTS_MAX:
                # The oldest go, as they would with age; a tenth at once, so that a full log isn't
                # written out again for every batch.
                del stored[:len(stored) - EVENTS_MAX * 9 // 10]
                event_keys[user] = {event_key(e) for e in stored}
                rewrite_events(user)
            else:
                path = events_path(user)
                os.makedirs(os.path.dirname(path), exist_ok=True)
                keep_copy(path)
                cut = not ends_a_line(path)
                with open(path, "a", encoding="utf-8") as f:
                    if cut:  # a line cut short by a power cut would swallow the first one
                        f.write("\n")
                    for e in new:
                        f.write(json.dumps(e, ensure_ascii=False, separators=(",", ":")) + "\n")
        return len(new)


def limits_path(user):
    return os.path.join(args.data, "users", user, "limits.json")


def load_limits(user):
    """The user's limit record (cached). Call under limits_lock."""
    if user not in limits:
        try:
            with open(limits_path(user), encoding="utf-8") as f:
                kept = json.load(f)
        except (OSError, ValueError):
            kept = {}
        # Only the shape note_limits writes: block -> device -> day -> ms.
        limits[user] = {
            block: {device: {day: ms for day, ms in days.items() if isinstance(ms, int)}
                    for device, days in by_device.items() if isinstance(days, dict)}
            for block, by_device in (kept.items() if isinstance(kept, dict) else []) if isinstance(by_device, dict)
        }
    return limits[user]


def note_limits(user, data):
    """Keeps each block's limit use per device and day out of a state document's `allowance` and
    `moreUse` (SharedState: block -> device id -> {dayStartWall, ms, ...}). A device reports only
    its current day, so the day before is gone from the state once its next day starts: kept here,
    the history pages can show a block's use against its limit day by day. The largest use seen
    for a day stays (a day's use only grows). Anything malformed is skipped: this never stands in
    the way of a write."""
    if not isinstance(data, dict):
        return
    allowance = {}
    for part in (data.get("moreUse"), data.get("allowance")):
        allowance.update(part if isinstance(part, dict) else {})
    if not allowance:
        return
    cutoff = int((time.time() - EVENTS_KEEP_DAYS * 86400) * 1000)
    latest = int(time.time() * 1000) + EVENTS_AHEAD_MS
    with limits_lock:
        record = load_limits(user)
        changed = False
        for block, by_device in list(allowance.items())[:LIMITS_MAX_KEYS]:
            if not isinstance(block, str) or not isinstance(by_device, dict):
                continue
            for device, use in list(by_device.items())[:LIMITS_MAX_KEYS]:
                if not isinstance(device, str) or not isinstance(use, dict):
                    continue
                day, ms = use.get("dayStartWall"), use.get("ms")
                if not isinstance(day, int) or not isinstance(ms, int) or isinstance(ms, bool) or ms < 0 \
                        or not cutoff <= day <= latest:
                    continue
                days = record.setdefault(block[:200], {}).setdefault(device[:64], {})
                if days.get(str(day), -1) < ms:
                    days[str(day)] = ms
                    changed = True
        # Days past what events are kept for go, and blocks or devices left with none.
        for block in list(record):
            for device in list(record[block]):
                days = record[block][device]
                for day in [d for d in days if not d.lstrip("-").isdigit() or int(d) < cutoff]:
                    del days[day]
                    changed = True
                if not days:
                    del record[block][device]
            if not record[block]:
                del record[block]
        if changed:
            limits_dirty.add(user)
        if user in limits_dirty and time.monotonic() - limits_written.get(user, -LIMITS_WRITE_S) >= LIMITS_WRITE_S:
            write_limits(user)


def write_limits(user):
    """Writes limits.json as state.json is written: a new file, synced to disk, then moved over the
    old one. It counts as written only once that worked; a failed write is tried again at the next
    look, and never takes the request it came with down. Call under limits_lock."""
    path = limits_path(user)
    try:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        keep_copy(path)
        with open(path + ".tmp", "w", encoding="utf-8") as f:
            json.dump(limits[user], f, separators=(",", ":"))
            f.flush()
            os.fsync(f.fileno())
        os.replace(path + ".tmp", path)
    except OSError as e:
        print(f"limits of {user} not written ({e}), trying again with the next", file=sys.stderr, flush=True)
        return
    limits_written[user] = time.monotonic()
    limits_dirty.discard(user)


def limits_of(user):
    """The limit record, with the stored state's own figures in it: the first read after an
    update has them before any device writes again."""
    try:
        note_limits(user, read_state(user).get("data"))
    except Unreadable:
        pass
    with limits_lock:
        return json.loads(json.dumps(load_limits(user)))


def usage_path(user):
    return os.path.join(args.data, "users", user, "usage.json")


def usage_window():
    """The days kept: EVENTS_KEEP_DAYS back, and one ahead of UTC, where a device far east already is."""
    today = datetime.now(timezone.utc).date()
    return today - timedelta(days=EVENTS_KEEP_DAYS), today + timedelta(days=1)


def usage_day(text):
    """A day's name as a date, or None for one that isn't a day there is."""
    if not isinstance(text, str) or not USAGE_DAY.fullmatch(text):
        return None
    try:
        return date.fromisoformat(text)
    except ValueError:
        return None


def usage_ms(ms):
    return isinstance(ms, int) and not isinstance(ms, bool) and 0 <= ms <= USAGE_MAX_MS


def hours_path(user):
    """The days' hours, pickups and first and last use, beside usage.json: a server from before them
    writes only apps and sites back to usage.json, so going back to it would have dropped them."""
    return os.path.join(args.data, "users", user, "hours.json")


def months_path(user):
    """The months, in a file of their own as hours.json is, and written only when a day is added."""
    return os.path.join(args.data, "users", user, "months.json")


def read_kept(user, path, what):
    """The JSON object in [path], or {}. One that can't be read is kept aside, never written over:
    it's up to EVENTS_KEEP_DAYS of every device's screen time, or all the months."""
    try:
        with open(path, encoding="utf-8") as f:
            kept = json.load(f)
    except FileNotFoundError:
        kept = {}
    except (OSError, ValueError, RecursionError) as e:
        aside = f"{path}.unreadable-{int(time.time())}"
        try:
            os.replace(path, aside)
            print(f"{what} of {user} unreadable ({e}), kept as {os.path.basename(aside)}", file=sys.stderr, flush=True)
        except OSError as moved:
            print(f"{what} of {user} unreadable ({e}) and couldn't be moved aside ({moved})", file=sys.stderr, flush=True)
        kept = {}
    return kept if isinstance(kept, dict) else {}


def clean_hours(raw):
    """{"0".."23": ms} of a day's "hours", only what an hour can hold."""
    if not isinstance(raw, dict):
        return {}
    return {hour: ms for hour, ms in raw.items() if isinstance(hour, str) and USAGE_HOUR.fullmatch(hour)
            and type(ms) is int and 0 <= ms <= USAGE_HOUR_MAX_MS}


def clean_figures(raw, when):
    """A day's "day": how often the phone was picked up, and when the device was first and last in
    use, each where it makes sense: a moment of the day [when] somewhere on earth."""
    if not isinstance(raw, dict):
        return {}
    out = {}
    if type(raw.get("pickups")) is int and 0 <= raw["pickups"] <= USAGE_MAX_PICKUPS:
        out["pickups"] = raw["pickups"]
    began = int(datetime(when.year, when.month, when.day, tzinfo=timezone.utc).timestamp() * 1000)
    for k in ("first", "last"):
        if type(raw.get(k)) is int and began - 14 * 3600 * 1000 <= raw[k] < began + 36 * 3600 * 1000:
            out[k] = raw[k]
    return out


def load_usage(user):
    """The user's screen time (cached), only the shape add_usage writes. Call under usage_lock."""
    if user not in usage:
        kept = read_kept(user, usage_path(user), "usage")
        days = {}
        for device, by_day in (kept.get("days") if isinstance(kept.get("days"), dict) else {}).items():
            if not isinstance(by_day, dict):
                continue
            for day, use in by_day.items():
                if usage_day(day) is None or not isinstance(use, dict):
                    continue
                clean = {kind: {k: ms for k, ms in use.get(kind).items() if isinstance(k, str) and usage_ms(ms)}
                         for kind in ("apps", "sites") if isinstance(use.get(kind), dict)}
                days.setdefault(device, {})[day] = {"apps": clean.get("apps", {}), "sites": clean.get("sites", {})}
        more = read_kept(user, hours_path(user), "hours").get("days")
        for device, by_day in (more if isinstance(more, dict) else {}).items():
            for day, use in (by_day if isinstance(by_day, dict) else {}).items():
                when = usage_day(day)
                if when is None or not isinstance(use, dict):
                    continue
                for kind, clean in (("hours", clean_hours(use.get("hours"))), ("day", clean_figures(use.get("day"), when))):
                    if clean:
                        days.setdefault(device, {}).setdefault(day, {"apps": {}, "sites": {}})[kind] = clean
        names = kept.get("names") if isinstance(kept.get("names"), dict) else {}
        usage[user] = {"days": days, "names": {k: v for k, v in names.items() if isinstance(k, str) and isinstance(v, str)}}
    return usage[user]


def load_months(user):
    """The user's months (cached), only the shape add_to_months writes. Call under usage_lock."""
    if user not in months:
        kept = read_kept(user, months_path(user), "months").get("months")
        clean = {}
        for device, by_month in (kept if isinstance(kept, dict) else {}).items():
            for name, month in (by_month if isinstance(by_month, dict) else {}).items():
                if not USAGE_MONTH.fullmatch(name) or not isinstance(month, dict) or not isinstance(month.get("days"), list):
                    continue
                clean.setdefault(device, {})[name] = {
                    **{kind: {k: ms for k, ms in (month[kind] if isinstance(month.get(kind), dict) else {}).items()
                              if type(ms) is int and 0 <= ms <= MONTH_MAX_MS} for kind in ("apps", "sites")},
                    "days": sorted({d for d in month["days"] if type(d) is int and 1 <= d <= 31}),
                }
        months[user] = clean
    return months[user]


def add_to_months(record, device, day, use):
    """Adds a day's apps and sites to its month in [record]. The month keeps which days are in it, so
    a day counts once however often it comes: after a power cut between the month's write and the
    day's leaving usage.json, say. Returns whether it was new."""
    if not use["apps"] and not use["sites"]:
        return False  # hours alone: nothing to add, and no day of use to count
    number = int(day[8:])
    month = record.setdefault(device, {}).setdefault(day[:7], {"apps": {}, "sites": {}, "days": []})
    if number in month["days"]:
        return False
    month["days"] = sorted([*month["days"], number])
    for kind in ("apps", "sites"):
        for key, ms in use[kind].items():
            month[kind][key] = min(month[kind].get(key, 0) + ms, MONTH_MAX_MS)
    return True


def trim_months(record):
    """Each month's MONTH_MAX_KEYS largest apps and sites, and the newest MONTHS_MAX months."""
    for by_month in record.values():
        for month in by_month.values():
            for kind in ("apps", "sites"):
                if len(month[kind]) > MONTH_MAX_KEYS:
                    month[kind] = dict(sorted(month[kind].items(), key=lambda x: (-x[1], x[0]))[:MONTH_MAX_KEYS])
    every = sorted((name, device) for device, by_month in record.items() for name in by_month)
    for name, device in every[:-MONTHS_MAX]:
        del record[device][name]
        if not record[device]:
            del record[device]


def write_months(user):
    """Writes months.json if it's behind. Returns whether it's on the disk. Call under usage_lock."""
    if user not in months_dirty:
        return True
    path = months_path(user)
    try:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        keep_copy(path)
        write_whole(path, json.dumps({"months": months[user]}, ensure_ascii=False, separators=(",", ":")).encode())
    except OSError as e:
        print(f"months of {user} not written ({e}), trying again with the next", file=sys.stderr, flush=True)
        return False
    months_dirty.discard(user)
    return True


def age_out(user, record, first):
    """Takes the days before [first] out of [record] and into their months: the months are on the
    disk before a day goes, and know which days they hold, so a day is in them once, whatever
    breaks in between. Days whose months couldn't be written stay until they can be. Returns
    whether any went. Call under usage_lock."""
    old = [(device, day) for device, by_day in record["days"].items() for day in by_day if usage_day(day) < first]
    if not old:
        return False
    kept = load_months(user)
    for device, day in sorted(old):
        if add_to_months(kept, device, day, record["days"][device][day]):
            months_dirty.add(user)
    trim_months(kept)
    if not write_months(user):
        return False
    for device, day in old:
        del record["days"][device][day]
    return True


def add_usage(user, device, body):
    """Keeps a device's screen time out of a POST /usage body: for each day, app, site and hour the
    largest figure seen (a day's use only grows, so a device that lost its own file can't lower
    it), the most pickups, the earliest first use and the latest last. What isn't a day kept here,
    an app id, a host or a figure a day can hold is skipped. Returns how many figures changed."""
    sent = body.get("days") if isinstance(body, dict) else None
    if not isinstance(sent, dict):
        raise ValueError("no days")
    first, last = usage_window()
    grew = 0
    with usage_lock:
        record = load_usage(user)
        mine = record["days"].setdefault(device, {})
        for day, use in list(sent.items())[:EVENTS_KEEP_DAYS + 10]:
            when = usage_day(day)
            if when is None or not first <= when <= last or not isinstance(use, dict):
                continue
            for kind, pattern in (("apps", USAGE_APP), ("sites", USAGE_HOST)):
                figures = use.get(kind)
                if not isinstance(figures, dict):
                    continue
                for key, ms in list(figures.items())[:USAGE_MAX_KEYS]:
                    if not isinstance(key, str) or not pattern.fullmatch(key) or not usage_ms(ms):
                        continue
                    have = mine.setdefault(day, {"apps": {}, "sites": {}})[kind]
                    if key not in have and len(have) >= USAGE_MAX_KEYS:
                        continue
                    if have.get(key, -1) < ms:
                        have[key] = ms
                        grew += 1
            for kind, figures in (("hours", clean_hours(use.get("hours"))), ("day", clean_figures(use.get("day"), when))):
                for key, n in figures.items():
                    have = mine.setdefault(day, {"apps": {}, "sites": {}}).setdefault(kind, {})
                    if key not in have or (n < have[key] if key == "first" else n > have[key]):
                        have[key] = n
                        grew += 1
        names = body.get("names")
        for app, name in (list(names.items())[:USAGE_MAX_KEYS] if isinstance(names, dict) else []):
            if isinstance(app, str) and USAGE_APP.fullmatch(app) and isinstance(name, str) and name \
                    and record["names"].get(app) != name[:200] \
                    and (app in record["names"] or len(record["names"]) < USAGE_MAX_NAMES):
                record["names"][app] = name[:200]
                grew += 1
        # Days past what's kept go to their months, and devices left with none.
        dropped = age_out(user, record, first)
        for dev in [d for d, by_day in record["days"].items() if not by_day]:
            del record["days"][dev]
        if grew or dropped:
            usage_dirty.add(user)
        flush_usage(user)
    return grew


def flush_usage(user, now=False):
    """Writes usage.json and hours.json if they're behind and weren't written in the last
    USAGE_WRITE_S ([now]: whenever they're behind), as state.json is written: a new file, synced to
    disk, then moved over the old one. They count as written only once both worked; a failed write is
    tried again next time. Call under usage_lock."""
    if user not in usage_dirty:
        return
    if not now and time.monotonic() - usage_written.get(user, -USAGE_WRITE_S) < USAGE_WRITE_S:
        return
    path, hours, days = usage_path(user), hours_path(user), usage[user]["days"]
    use = {device: {day: {"apps": d["apps"], "sites": d["sites"]} for day, d in by_day.items()} for device, by_day in days.items()}
    more = {device: {day: {k: d[k] for k in ("hours", "day") if k in d} for day, d in by_day.items() if "hours" in d or "day" in d}
            for device, by_day in days.items()}
    more = {device: by_day for device, by_day in more.items() if by_day}
    try:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        if more or os.path.exists(hours):
            keep_copy(hours)
            write_whole(hours, json.dumps({"days": more}, separators=(",", ":")).encode())
        keep_copy(path)
        write_whole(path, json.dumps({"days": use, "names": usage[user]["names"]}, ensure_ascii=False, separators=(",", ":")).encode())
    except OSError as e:
        print(f"usage of {user} not written ({e}), trying again with the next", file=sys.stderr, flush=True)
        return
    usage_written[user] = time.monotonic()
    usage_dirty.discard(user)


def flush_all_usage():
    """Every user's usage.json that is behind, written now: at shutdown (runit's sv restart sends SIGTERM)."""
    with usage_lock:
        for user in list(usage_dirty):
            flush_usage(user, now=True)


def usage_since(user, since):
    """The screen time of [since] (a date) and after, every device's, with the apps' names."""
    with usage_lock:
        record = load_usage(user)
        flush_usage(user)
        days = {dev: {day: use for day, use in by_day.items() if usage_day(day) >= since}
                for dev, by_day in record["days"].items()}
        return json.loads(json.dumps({"usage": {d: v for d, v in days.items() if v}, "names": record["names"]}))


def months_of(user):
    """Every device's months whole: what aged out, and the days still kept, of each month."""
    with usage_lock:
        record = load_usage(user)
        whole = json.loads(json.dumps(load_months(user)))
        for device, by_day in record["days"].items():
            for day, use in by_day.items():
                add_to_months(whole, device, day, use)
        trim_months(whole)
        for by_month in whole.values():
            for month in by_month.values():
                month["days"] = len(month["days"])
        return {"months": whole, "names": dict(record["names"])}


def icon_type(data):
    """The media type of a raster image, told by its first bytes; None for anything else. SVG,
    HTML and text above all: served from this origin, a browser could run script in them."""
    if data[:8] == b"\x89PNG\r\n\x1a\n":
        return "image/png"
    if data[:3] == b"\xff\xd8\xff":
        return "image/jpeg"
    if data[:6] in (b"GIF87a", b"GIF89a"):
        return "image/gif"
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp"
    if data[:4] == b"\x00\x00\x01\x00":
        return "image/x-icon"
    return None


def icon_hash(data):
    return hashlib.sha256(data).hexdigest()[:12]


def icons_dir(user):
    return os.path.join(args.data, "users", user, "icons")


def icon_file(user, key):
    """Named by the key's hash: a key is the devices' text, never a path."""
    return os.path.join(icons_dir(user), hashlib.sha256(key.encode()).hexdigest())


def load_icons(user):
    """The user's icon index (cached). One that can't be read starts over: the devices send again
    what it lacks, and the files it named go with the next write. Call under icons_lock."""
    if user not in icons:
        path = os.path.join(icons_dir(user), "index.json")
        try:
            with open(path, encoding="utf-8") as f:
                doc = json.load(f)
            if not isinstance(doc, dict):
                raise ValueError("not a JSON object")
        except FileNotFoundError:
            doc = {}
        except (OSError, ValueError, RecursionError) as e:
            print(f"icons of {user} unreadable, starting over: {e}", file=sys.stderr, flush=True)
            doc = {}
        icons[user] = {k: v for k, v in doc.items() if isinstance(k, str) and ICON_KEY.fullmatch(k) and isinstance(v, dict)
                       and isinstance(v.get("h"), str) and isinstance(v.get("at"), int)}
    return icons[user]


def write_whole(path, data):
    """[data] in [path], all or nothing: a new file that then takes the old one's place."""
    tmp = f"{path}.{threading.get_ident()}.tmp"
    with open(tmp, "wb") as f:
        f.write(data)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def put_icon(user, key, data):
    """Keeps [data] as [key]'s icon. Past ICONS_MAX, the ones written longest ago go."""
    with icons_lock:
        index = load_icons(user)
        folder = icons_dir(user)
        os.makedirs(folder, exist_ok=True)
        write_whole(icon_file(user, key), data)
        index[key] = {"h": icon_hash(data), "at": int(time.time() * 1000)}
        if len(index) > ICONS_MAX:
            # Never the one just written, whatever the clock says.
            for old in sorted((k for k in index if k != key), key=lambda k: index[k]["at"])[:len(index) - ICONS_MAX]:
                del index[old]
        write_whole(os.path.join(folder, "index.json"), json.dumps(index, separators=(",", ":")).encode())
        # The files of icons dropped, of an index that couldn't be read and of a write cut off: nothing
        # names them now, and every write here is under this lock.
        kept = {os.path.basename(icon_file(user, k)) for k in index} | {"index.json"}
        for name in os.listdir(folder):
            if name not in kept:
                try:
                    os.remove(os.path.join(folder, name))
                except OSError:
                    pass


def get_icon(user, key):
    """[key]'s image, or None."""
    with icons_lock:
        if key not in load_icons(user):
            return None
        try:
            with open(icon_file(user, key), "rb") as f:
                return f.read(ICON_MAX + 1)
        except OSError:
            return None


def icon_index(user):
    with icons_lock:
        return {k: v["h"] for k, v in load_icons(user).items()}


def state_path(user):
    return os.path.join(args.data, "users", user, "state.json")


class Unreadable(Exception):
    """state.json is there and can't be read. Never answer that with an empty document: a device
    takes what's missing as deleted and drops its blocks (docs/domain-contract.md, I45)."""


def read_state(user):
    try:
        with open(state_path(user), encoding="utf-8") as f:
            doc = json.load(f)
    except FileNotFoundError:
        return {"version": 0, "data": {}}  # a new user; the devices fill it
    except (OSError, ValueError) as e:
        print(f"state of {user} unreadable: {e}", file=sys.stderr, flush=True)
        raise Unreadable from e
    if not isinstance(doc, dict) or not isinstance(doc.get("version"), int):
        print(f"state of {user} has no version", file=sys.stderr, flush=True)
        raise Unreadable
    return doc


def state_stamp(user):
    """Which state.json is there now: each write replaces the file, so a new one is another stamp."""
    try:
        st = os.stat(state_path(user))
    except OSError:
        return None
    return st.st_ino, st.st_mtime_ns, st.st_size


def keep_backup(path):
    """The first write of a day keeps what's there, for BACKUP_DAYS days."""
    folder = os.path.join(os.path.dirname(path), "backups")
    name = f"state-{datetime.now(timezone.utc):%Y-%m-%d}.json"
    if os.path.exists(os.path.join(folder, name)) or not os.path.exists(path):
        return
    os.makedirs(folder, exist_ok=True)
    shutil.copyfile(path, os.path.join(folder, name))
    for old in sorted(os.listdir(folder))[:-BACKUP_DAYS]:
        os.remove(os.path.join(folder, old))


def keep_copy(path):
    """As keep_backup, for a user's other files: before the day's first write of [path], what's there
    goes to copies/ beside it, gzipped (a full events.jsonl is some 5 MB and packs to a tenth), for
    BACKUP_DAYS days. A folder of its own: keep_backup keeps the last 14 names in backups/, whatever
    they are, and so did the servers before this one. A copy that can't be made is only logged."""
    folder = os.path.join(os.path.dirname(path), "copies")
    stem, ext = os.path.splitext(os.path.basename(path))
    copy = os.path.join(folder, f"{stem}-{datetime.now(timezone.utc):%Y-%m-%d}{ext}.gz")
    if os.path.exists(copy) or not os.path.exists(path):
        return
    try:
        os.makedirs(folder, exist_ok=True)
        with open(path, "rb") as f, open(copy + ".tmp", "wb") as out:
            with gzip.GzipFile(filename="", mode="wb", compresslevel=6, fileobj=out) as packed:
                shutil.copyfileobj(f, packed, 1 << 20)
            out.flush()
            os.fsync(out.fileno())
        os.replace(copy + ".tmp", copy)
        ours = re.compile(rf"{re.escape(stem)}-\d{{4}}-\d{{2}}-\d{{2}}{re.escape(ext)}\.gz(\.tmp)?")
        mine = sorted(n for n in os.listdir(folder) if ours.fullmatch(n))
        whole = [n for n in mine if not n.endswith(".tmp")]
        for old in [*whole[:-BACKUP_DAYS], *(n for n in mine if n.endswith(".tmp"))]:  # a .tmp: a copy cut short
            os.remove(os.path.join(folder, old))
    except OSError as e:
        print(f"no copy of {os.path.basename(path)} today ({e})", file=sys.stderr, flush=True)


def nested_within(value, limit):
    """Whether no list or object in [value] sits more than [limit] deep, the outermost being 1.
    Walked with a list of its own, not by recursion, so any depth is measured without a stack."""
    todo = [(value, 1)] if isinstance(value, (dict, list)) else []
    while todo:
        value, depth = todo.pop()
        if depth > limit:
            return False
        for v in value.values() if isinstance(value, dict) else value:
            if isinstance(v, (dict, list)):
                todo.append((v, depth + 1))
    return True


# Half of a UTF-16 pair: JSON can carry one as an escape ("\ud83d", an emoji cut in two), and
# json.loads takes it, but no UTF-8 file or answer can hold it.
HALF_PAIR = re.compile("[\ud800-\udfff]")


def whole_text(value):
    """Whether every string in [value], a parsed body, keys too, is text UTF-8 can write. Half a
    pair, taken in, made every later write of the file it went to fail (usage.json: screen time
    held in memory until a restart lost it) and every answer that held it go unanswered. Walked
    with a list of its own, as nested_within does."""
    todo = [value]
    while todo:
        v = todo.pop()
        if isinstance(v, str):
            if HALF_PAIR.search(v):
                return False
        elif isinstance(v, dict):
            todo.extend(v.keys())
            todo.extend(v.values())
        elif isinstance(v, list):
            todo.extend(v)
    return True


def write_state(user, doc):
    path = state_path(user)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    keep_backup(path)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, separators=(",", ":"))
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def etag_version(header):
    return (header or "").strip().removeprefix("W/").strip('"')


class HubUnread(Exception):
    """The owner's hub couldn't be read, or said nothing to go by. Answered 503, never with an empty
    answer: a device takes no focus hours as none planned, and would let through what they block."""


def hub_config(path):
    """The hub file, {"user", "hub", "token"}, or None when there is none. A wrong one raises ValueError."""
    try:
        with open(path, encoding="utf-8") as f:
            config = json.load(f)
    except FileNotFoundError:
        return None
    except (OSError, ValueError) as e:
        raise ValueError(str(e))
    if not isinstance(config, dict):
        raise ValueError("not an object")
    for key in ("user", "hub", "token"):
        if not isinstance(config.get(key), str) or not config[key]:
            raise ValueError(f"needs \"{key}\"")
    if not re.fullmatch(r"https?://[^\s?#]+", config["hub"]):
        raise ValueError("\"hub\" must be an http address")
    return config


def hub_trouble(about, text):
    """The log gets trouble with [about], a hub path or the hub file, once: when it begins or
    changes, and when it ends ([text] ""); not per request."""
    with hub_lock:
        if hub_said.get(about, "") == text:
            return
        hub_said[about] = text
    sys.stderr.write(f"hub: {about}: {text or 'fine again'}\n")
    sys.stderr.flush()


def hub_read(config, path, reader):
    """What [reader] makes of the hub's answer to [path], read at most HUB_CACHE_S ago. Only what
    the reader took is kept: an answer it refused is asked for again next time. Raises HubUnread."""
    key = (config["hub"], config["token"], path)
    with hub_lock:
        hit = hub_answers.get(key)
    if hit and time.monotonic() - hit[0] < HUB_CACHE_S:
        return hit[1]
    request = urllib.request.Request(config["hub"].rstrip("/") + path, headers={"Authorization": "Bearer " + config["token"]})
    try:
        with urllib.request.urlopen(request, timeout=HUB_TIMEOUT_S) as answer:
            found = reader(json.loads(answer.read(MAX_BODY)))
    except Exception as e:  # down, refused, or an answer of another shape: nothing is known
        hub_trouble(path.partition("?")[0], str(e))
        raise HubUnread from e
    hub_trouble(path.partition("?")[0], "")
    with hub_lock:
        now = time.monotonic()
        for old in [k for k, (at, _) in hub_answers.items() if now - at >= HUB_CACHE_S]:
            del hub_answers[old]
        hub_answers[key] = (now, found)
    return found


def hub_ms(text):
    """Epoch ms of a time as the hub writes it ("2026-11-18T09:00:00+09:00"), or None for a whole
    day ("2026-11-18") or anything else."""
    try:
        moment = datetime.fromisoformat(str(text).replace("Z", "+00:00"))
    except ValueError:
        return None
    if moment.tzinfo is None:
        return None
    return (moment - datetime(1970, 1, 1, tzinfo=timezone.utc)) // timedelta(milliseconds=1)


def focus_hours(answer):
    """The focus hours in the hub's calendar answer: its timed events in a calendar named Focus, or
    tagged #focus in their title or description, any case. {id: (start ms, end ms)}. An id is the
    same for an occurrence on every read, and different for each occurrence of a repeating event:
    the hub's events have no uid, so it is made of the calendar, title and start."""
    if not isinstance(answer, dict) or answer.get("ready") is not True or not isinstance(answer.get("events"), list):
        raise ValueError("no calendar read yet")
    found = {}
    for event in answer["events"]:
        if not isinstance(event, dict) or event.get("allDay") is not False:
            continue
        start, end = hub_ms(event.get("start")), hub_ms(event.get("end"))
        if start is None or end is None or end <= start:
            continue
        calendar, title, notes = (event.get(k) if isinstance(event.get(k), str) else ""
                                  for k in ("calendar", "title", "description"))
        if calendar.strip().casefold() != FOCUS_CALENDAR and not FOCUS_TAG.search(title) and not FOCUS_TAG.search(notes):
            continue
        made = f"{event['uid']}|{event['start']}" if isinstance(event.get("uid"), str) and event["uid"] \
            else f"{calendar}|{title}|{event['start']}"
        key = hashlib.sha256(made.encode("utf-8", "surrogatepass")).hexdigest()[:16]
        if key in found:  # the same event twice: the two as one
            start, end = min(start, found[key][0]), max(end, found[key][1])
        found[key] = (start, end)
    return found


def outside_now(config, now_ms):
    """/outside?kind=focus: the focus hours that touch OUTSIDE_BEFORE_MS before now to OUTSIDE_AHEAD_MS
    after. The hub's days are this machine's, as it runs beside it."""
    lo, hi = now_ms - OUTSIDE_BEFORE_MS, now_ms + OUTSIDE_AHEAD_MS
    first, last = (datetime.fromtimestamp(t / 1000).date().isoformat() for t in (lo, hi))
    hours = hub_read(config, f"/api/v1/calendar?from={first}&to={last}", focus_hours)
    return {"kind": "focus", "hours": {k: {"start": s, "end": e} for k, (s, e) in sorted(hours.items(), key=lambda kv: kv[1])
                                       if s < hi and e > lo}}


def cards_left(answer):
    """/cards: the cards left of today over every deck, new, learning and due, and of those the ones
    due (learning counts as due). A deck's figures have those of the decks under it ("A::B" is in
    "A"), so only the topmost are added up. A hub that knows no decks hasn't read any: it says nothing."""
    if not isinstance(answer, dict) or not isinstance(answer.get("day"), str) or not isinstance(answer.get("decks"), list):
        raise ValueError("no decks read")
    decks = answer["decks"]
    for d in decks:
        if not isinstance(d, dict) or not isinstance(d.get("name"), str) or not all(
                isinstance(d.get(k), int) and not isinstance(d[k], bool) and d[k] >= 0 for k in ("new", "learning", "due")):
            raise ValueError("a deck of another shape")
    names = {d["name"] for d in decks}

    def under_another(name):
        parts = name.split("::")
        return any("::".join(parts[:n]) in names for n in range(1, len(parts)))

    top = [d for d in decks if not under_another(d["name"])]
    return {"left": sum(d["new"] + d["learning"] + d["due"] for d in top), "due": sum(d["learning"] + d["due"] for d in top)}


# The request line and X-Forwarded-For come from the caller. Written to the log as they are, a
# control character in them could rewrite the terminal the log is read in, or (a \r) start a line
# of its own for xrnhub's log reader. Escaped as http.server's own log_message, replaced here, does.
LOG_ESCAPES = str.maketrans({**{c: f"\\x{c:02x}" for c in (*range(0x20), *range(0x7F, 0xA0))}, "\\": "\\\\"})


NOT_TEXT = "body must be text: half of a UTF-16 pair (a lone \\ud800-\\udfff) can't be kept"


class Handler(BaseHTTPRequestHandler):
    server_version = "xrnrule-sync/1"
    sys_version = ""  # the Server header named the Python version too
    timeout = 120  # seconds of silence before a connection is dropped, so a stalled client can't hold a thread

    def log_request(self, code="-", size="-"):
        # A logo the server hasn't got is routine: the pages ask for every target's and draw a glyph
        # instead. xrnhub's log page counts each 404 as a warning, and a page asks for dozens.
        if code == 404 and getattr(self, "icon_miss", False):
            return
        super().log_request(code, size)

    def log_message(self, fmt, *a):
        headers = getattr(self, "headers", None)  # none yet on a request line that didn't parse
        who = headers.get("X-Forwarded-For", self.client_address[0]) if headers else "-"
        sys.stderr.write(f"{who} {fmt % a}".translate(LOG_ESCAPES) + "\n")

    def send_header(self, keyword, value):
        if keyword.lower() == "connection":
            self.said_connection = True
        super().send_header(keyword, value)

    def end_headers(self):
        # Every connection is closed after its answer (http.server's HTTP/1.0), and a server that
        # keeps none open must say so in each answer (RFC 9112, 9.6). Java's HttpClient, the laptop
        # daemon's, goes by this header alone: without it, it kept the connection to send its next
        # request down, and when this side closed first that request was lost. Java sends a GET
        # again on a new connection, but not a PUT, so an icon pass ended part way.
        if self.close_connection and not getattr(self, "said_connection", False):
            super().send_header("Connection", "close")
        self.said_connection = False
        super().end_headers()

    def handle(self):
        # A caller hanging up, mid-request or before the answer is out, is the network, not a fault
        # here: the laptop's tailnet path drops, a phone loses its signal, a page is closed. One
        # line says so. socketserver printed some 30 lines of traceback for each, which xrnhub's
        # log page shows as an error.
        try:
            super().handle()
        except ConnectionError as e:
            self.close_connection = True
            self.log_message("connection dropped: %s", type(e).__name__)

    def caller_gone(self):
        """Whether the caller has closed its end, as Funnel does once the caller gives up on a
        long-poll: what it would have been told is then for no one."""
        try:
            readable, _, _ = select.select([self.connection], [], [], 0)
            return bool(readable) and not self.connection.recv(1, socket.MSG_PEEK)
        except (OSError, ValueError):
            return True

    def parse_request(self):
        self.icon_miss = False
        if not super().parse_request():
            return False
        # Before the login, which a page elsewhere can have the browser pass for it.
        if self.command not in ("GET", "HEAD", "OPTIONS") and from_another_site(self.headers):
            self.send(403, "refused: sent from another site's page")
            return False
        return True

    def route(self):
        path, _, query = self.path.partition("?")
        if path == PREFIX or path.startswith(PREFIX + "/"):
            path = path[len(PREFIX):] or "/"
        return path, {k: v[-1] for k, v in parse_qs(query).items()}

    def send(self, code, body=b"", ctype="text/plain; charset=utf-8", headers=None):
        if isinstance(body, str):
            body = body.encode()
        if len(body) > 1024 and "gzip" in (self.headers.get("Accept-Encoding") or ""):
            body = gzip.compress(body, 6)
            headers = {**(headers or {}), "Content-Encoding": "gzip"}
        self.send_response(code)
        if "Cache-Control" not in (headers or {}):  # the page's own files are kept (static)
            self.send_header("Cache-Control", "no-store")
        for k, v in SECURITY_HEADERS.items():
            if k not in (headers or {}):  # an icon's answer has a policy of its own
                self.send_header(k, v)
        if code != 304:
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD" and code != 304:
            self.wfile.write(body)

    def body(self, limit=MAX_BODY):
        """The request's body, gunzipped if it came so, of at most [limit] bytes; None once an error
        has been answered."""
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            self.send(400, "bad Content-Length")
            return None
        if length <= 0 or length > limit:
            self.send(413, "body missing or too large")
            return None
        raw = self.rfile.read(length)
        if len(raw) < length:
            # The connection closed part way: what came is no document, so it isn't read as one.
            self.close_connection = True
            self.send(400, "the upload stopped short")
            return None
        if (self.headers.get("Content-Encoding") or "").lower() != "gzip":
            return raw
        # Unpacked only up to the limit: a few megabytes of gzip can unpack to gigabytes.
        unpack = zlib.decompressobj(wbits=16 + zlib.MAX_WBITS)
        try:
            out = unpack.decompress(raw, limit + 1)
        except zlib.error:
            out = None
        if out is None or (not unpack.eof and len(out) <= limit):
            self.send(400, "bad gzip")
            return None
        if len(out) > limit:
            self.send(413, "body too large")
            return None
        return out

    def login(self, image=False):
        """The user a request is from, or None once a 401 or 429 has been answered. [image]: an
        <img> on the status page, which can't add X-Xrn-Client, signs in with its cookie alone. It
        reads one logo, and no other site's page gets it: the cookie is SameSite=Strict and the
        answer same-origin only (ICON_HEADERS)."""
        # A web page: its login cookie, with the header another site's page couldn't add.
        cookie_alone = image and session_token(self.headers.get("Cookie"))
        sent = self.headers.get("X-Device")
        self.device = device_name(sent)  # the device the request is from, for those that keep one
        if not self.headers.get("Authorization") and (self.headers.get("X-Xrn-Client") or cookie_alone):
            user = check_session(self.headers.get("Cookie"))
            if not user:
                self.send(401, "login required", headers=ICON_HEADERS if image else None)
            return user
        addr = client_address(self)
        password = self.headers.get("Authorization")
        if not (reserve_guess(addr) if password else not locked_out(addr)):
            if password:
                time.sleep(FAIL_DELAY_S)
            self.send(429, "too many wrong passwords; try again later", headers={"Retry-After": str(FAIL_WINDOW_S)})
            return None
        right, elsewhere, made_for = None, False, None
        try:
            # A password already found right is a session, not a login, and settles nothing: a
            # device sending it with every sync cleared the count for its whole address, so a
            # guesser behind the same one never ran out of guesses. Nor does a device token, which
            # is never a password; a wrong one counts as a wrong password does.
            user = cached_login(password)
            if not user:
                user = check_login(password)
                right = user is not None
            if not user:
                user, elsewhere, made_for = device_tokens().check(password)
                right = None if user or elsewhere else False
        finally:
            if password:
                settle_guess(addr, (basic_login(password) or ("",))[0], right)
        if elsewhere:
            # Its secret was right, so it guessed nothing; a 401 would say the token is wrong.
            self.send(403, "this device's login doesn't reach xrnrule", headers=ICON_HEADERS if image else None)
            return None
        if not user:
            if password:  # a request with none guessed nothing, and needn't hold a thread for it
                time.sleep(FAIL_DELAY_S)
            # The status page logs in with its own form: a challenge would pop the browser's dialog,
            # and would for each of its images too.
            quiet = self.headers.get("X-Xrn-Client") or (image and not password)
            challenge = {} if quiet else {"WWW-Authenticate": 'Basic realm="xrnrule"'}
            self.send(401, "login required", headers={**challenge, **(ICON_HEADERS if image else {})})
            return None
        if made_for is not None:
            # A device token is one device's login: the request is from that device, whatever
            # X-Device says, and one naming another is refused before anything is kept.
            if sent is not None and not speaks_for(made_for, sent):
                self.send(403, "X-Device names another device than the one this login was made for",
                          headers=ICON_HEADERS if image else None)
                return None
            if sent is None:
                self.device = device_name(made_for.split("-", 1)[0])
        note_device(user, self.device, self.headers.get("X-Version"))
        return user

    def do_GET(self):
        path, query = self.route()
        if path == "/health":
            return self.send(200, "ok")
        if path.startswith("/update/"):
            return self.update_file(path[len("/update/"):])
        if path == "/devices":
            user = self.login()
            if user:
                seen_at = devices_of(user)
                answer = {"devices": seen_at, "versions": versions_of(user)} if query.get("versions") else seen_at
                self.send(200, json.dumps(answer), "application/json; charset=utf-8")
            return
        if path == "/events":
            user = self.login()
            if not user:
                return
            try:
                since = int(query.get("since", 0))
            except ValueError:
                return self.send(400, "bad since")
            found = events_since(user, since)
            return self.send(200, json.dumps({"events": found}, ensure_ascii=False, separators=(",", ":")),
                             "application/json; charset=utf-8")
        if path == "/limits":
            user = self.login()
            if user:
                self.send(200, json.dumps({"limits": limits_of(user)}, separators=(",", ":")),
                          "application/json; charset=utf-8")
            return
        if path == "/usage":
            user = self.login()
            if not user:
                return
            since = usage_day(query.get("since", "")) if query.get("since") else date.min
            if since is None:
                return self.send(400, "since must be a day, as 2026-11-26")
            return self.send(200, json.dumps(usage_since(user, since), ensure_ascii=False, separators=(",", ":")),
                             "application/json; charset=utf-8")
        if path == "/usage/months":
            user = self.login()
            if user:
                self.send(200, json.dumps(months_of(user), ensure_ascii=False, separators=(",", ":")),
                          "application/json; charset=utf-8")
            return
        if path == "/icons":
            user = self.login()
            if user:
                self.send(200, json.dumps(icon_index(user), separators=(",", ":")), "application/json; charset=utf-8")
            return
        if path in ("/outside", "/cards"):
            user = self.login()
            if user:
                self.from_hub(user, path, query)
            return
        if path.startswith("/icons/"):
            return self.icon(path[len("/icons/"):])
        if path != "/state":
            return self.static(path)
        user = self.login()
        if not user:
            return
        known = etag_version(self.headers.get("If-None-Match"))
        try:
            wait = float(query.get("wait", 0))
            if not math.isfinite(wait):  # NaN is past every comparison: the wait below would never end
                raise ValueError
            wait = min(max(wait, 0), MAX_WAIT_S)
        except ValueError:
            return self.send(400, "bad wait")
        try:
            with lock:
                doc = read_state(user)
                seen = state_stamp(user)
                deadline = time.monotonic() + wait
                while known and known == str(doc["version"]):
                    left = deadline - time.monotonic()
                    if left <= 0:
                        break
                    # Whatever the wait says, a file that changed is read again: a write whose
                    # notify came as the wait ran out leaves it "timed out", and the version read
                    # before held this poll to its deadline.
                    woke = changed.wait(min(left, GONE_CHECK_S))
                    stamp = state_stamp(user)
                    if woke or stamp != seen:
                        doc, seen = read_state(user), stamp
                    if known == str(doc["version"]) and self.caller_gone():
                        self.close_connection = True
                        return self.log_message("caller left a long-poll after %.0fs",
                                                wait - (deadline - time.monotonic()))
        except Unreadable:
            return self.send(503, "the stored state can't be read")
        etag = {"ETag": f'"{doc["version"]}"'}
        if known and known == str(doc["version"]):
            return self.send(304, headers=etag)
        body = json.dumps(doc.get("data") or {}, ensure_ascii=False, separators=(",", ":"))
        self.send(200, body, "application/json; charset=utf-8",
                  {**etag, "X-Updated": doc.get("updated", ""), "X-Updated-By": doc.get("by", "")})

    # A GET's answer without its body, as curl -I and monitors ask: http.server answered 501
    # "Unsupported method", which xrnhub's log page shows as an error.
    do_HEAD = do_GET

    def do_POST(self):
        path, _ = self.route()
        if path == "/session":
            # Only a password signs in: a cookie can't be stretched into a new one, and a device
            # token can't become a cookie, which every page here would take for 30 days.
            if not (self.headers.get("Authorization") or "").startswith("Basic "):
                return self.send(401, "login required")
            user = self.login()
            if user:
                self.send(200, '{"ok":true}', "application/json",
                          {"Set-Cookie": session_cookie(make_session(user), SESSION_S)})
            return
        user = self.login()
        if not user:
            return
        if path == "/usage":
            return self.post_usage(user)
        if path != "/events":
            return self.send(404, "not found")
        raw = self.body()
        if raw is None:
            return
        try:
            body = json.loads(raw)
            raw = body["events"]
            if not isinstance(raw, list):
                raise ValueError
        except (ValueError, KeyError, TypeError, RecursionError):  # RecursionError: nested too deep
            return self.send(400, 'body must be {"events": [...]}')
        if not whole_text(raw):
            return self.send(400, NOT_TEXT)
        if not self.device:
            return self.send(400, "X-Device required: letters, digits, '.', '-' and '_', at most 64")
        added = add_events(user, self.device, raw)
        self.send(200, json.dumps({"ok": True, "added": added}), "application/json")

    def post_usage(self, user):
        raw = self.body()
        if raw is None:
            return
        if not self.device:
            return self.send(400, "X-Device required: letters, digits, '.', '-' and '_', at most 64")
        try:
            body = json.loads(raw)
        except (ValueError, RecursionError):  # RecursionError: nested too deep
            return self.send(400, 'body must be {"days": {...}}')
        if not whole_text(body):
            return self.send(400, NOT_TEXT)
        try:
            grew = add_usage(user, self.device, body)
        except (ValueError, TypeError):
            return self.send(400, 'body must be {"days": {...}}')
        self.send(200, json.dumps({"ok": True, "grew": grew}), "application/json")

    def do_DELETE(self):
        path, _ = self.route()
        if path != "/session":
            return self.send(404, "not found")
        # Emptying the browser's cookie alone left any copy of it signing in for its full 30 days.
        end_session(self.headers.get("Cookie"))
        self.send(200, '{"ok":true}', "application/json", {"Set-Cookie": session_cookie("", 0)})

    def do_PUT(self):
        path, _ = self.route()
        user = self.login()
        if not user:
            return
        if path.startswith("/icons/"):
            return self.icon_sent(path[len("/icons/"):], user)
        if path != "/state":
            return self.send(404, "not found")
        raw = self.body()
        if raw is None:
            return
        try:
            data = json.loads(raw)
            if not isinstance(data, dict):
                raise ValueError
        except (ValueError, RecursionError):  # RecursionError: nested too deep
            return self.send(400, "body must be a JSON object")
        if not nested_within(data, MAX_DEPTH):
            # Parsed, but past what json.dump can write back: it raised RecursionError after the
            # day's copy was kept, and the device got no answer. Refused before anything is written.
            return self.send(400, f"body nested deeper than {MAX_DEPTH} levels")
        if not whole_text(data):
            return self.send(400, NOT_TEXT)
        want = (self.headers.get("If-Match") or "").strip()
        if not want:
            return self.send(428, "If-Match required")
        if self.headers.get("X-Device") is not None and not self.device:
            return self.send(400, "X-Device: letters, digits, '.', '-' and '_', at most 64")
        with lock:
            try:
                cur = read_state(user)
            except Unreadable:
                return self.send(503, "the stored state can't be read")
            if want != "*" and etag_version(want) != str(cur["version"]):
                return self.send(412, "changed since you read it", headers={"ETag": f'"{cur["version"]}"'})
            version = cur["version"] + 1
            write_state(user, {"version": version, "updated": datetime.now(timezone.utc).isoformat(),
                               "by": self.device or "", "data": data})
            changed.notify_all()
        try:
            note_limits(user, data)
        except Exception as e:  # a history for the pages: never a failed write for a device
            print(f"limits of {user} not kept: {e}", file=sys.stderr, flush=True)
        self.send(200, '{"ok":true}', "application/json", {"ETag": f'"{version}"'})

    def icon(self, raw_key):
        """GET /icons/<key>: the image as a device sent it, or 404."""
        user = self.login(image=True)
        if not user:
            return
        key = unquote(raw_key)
        if not ICON_KEY.fullmatch(key):
            return self.send(400, "bad icon key", headers=ICON_HEADERS)
        data = get_icon(user, key)
        ctype = icon_type(data) if data and len(data) <= ICON_MAX else None
        if not ctype:
            self.icon_miss = True
            return self.send(404, "no such icon", headers=ICON_HEADERS)
        etag = icon_hash(data)
        code = 304 if etag_version(self.headers.get("If-None-Match")) == etag else 200
        self.send_response(code)
        self.send_header("Cache-Control", "private, max-age=86400")
        for k, v in {**SECURITY_HEADERS, **ICON_HEADERS}.items():
            self.send_header(k, v)
        self.send_header("ETag", f'"{etag}"')
        if code == 200:
            self.send_header("Content-Type", ctype)  # from the bytes themselves, never from the device
            self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if code == 200 and self.command != "HEAD":
            self.wfile.write(data)

    def icon_sent(self, raw_key, user):
        """PUT /icons/<key>: a device's copy of a logo, a raster image only."""
        key = unquote(raw_key)
        if not ICON_KEY.fullmatch(key):
            return self.send(400, "bad icon key")
        data = self.body(ICON_MAX)
        if data is None:
            return
        if not icon_type(data):
            return self.send(400, "not a PNG, JPEG, GIF, WebP or ICO image")
        put_icon(user, key, data)
        self.send(204)

    def update_file(self, name):
        """A release, streamed as is: an .apk is already compressed and runs to megabytes."""
        if not UPDATE_NAME.fullmatch(name):
            return self.send(404, "not found")
        ext = os.path.splitext(name)[1]
        # The login comes first, so a caller without one can't even tell which releases exist.
        if ext not in PUBLIC_UPDATES and not self.login():
            return
        try:
            f = open(os.path.join(args.data, "update", name), "rb")
        except OSError:
            return self.send(404, "not found")
        with f:
            # The release script swaps files in by rename, so the open file is one whole version.
            size = os.fstat(f.fileno()).st_size
            self.send_response(200)
            self.send_header("Cache-Control", "no-store")
            for k, v in SECURITY_HEADERS.items():
                self.send_header(k, v)
            self.send_header("Content-Type", UPDATE_TYPES[ext])
            self.send_header("Content-Length", str(size))
            self.end_headers()
            if self.command != "HEAD":
                shutil.copyfileobj(f, self.wfile)

    def from_hub(self, user, path, query):
        """GET /outside and /cards: the owner's hub, read with its token. 503 whenever it can't be."""
        if path == "/outside" and query.get("kind") not in OUTSIDE_KINDS:
            return self.send(400, "kind must be one of: " + ", ".join(OUTSIDE_KINDS))
        try:
            config = hub_config(args.hub)
            hub_trouble(args.hub, "")
        except ValueError as e:
            hub_trouble(args.hub, str(e))
            config = None
        if config is None or config["user"] != user:
            return self.send(503, "no hub is read for this user")
        try:
            if path == "/outside":
                answer = outside_now(config, int(time.time() * 1000))
            else:
                answer = hub_read(config, "/api/v1/cards", cards_left)
        except HubUnread:
            return self.send(503, "the hub can't be read")
        self.send(200, json.dumps(answer, separators=(",", ":")), "application/json; charset=utf-8")

    def static(self, path):
        if path in ("", "/"):
            path = "/index.html"
        name = os.path.normpath(path.lstrip("/"))
        file = os.path.join(args.web, name)
        if name.startswith("..") or not os.path.isfile(file):
            return self.send(404, "not found")
        with open(file, "rb") as f:
            data = f.read()
        ctype = mimetypes.guess_type(file)[0] or "application/octet-stream"
        if ctype.startswith("text/") or ctype in ("application/javascript", "image/svg+xml"):
            ctype += "; charset=utf-8"
        # The same for everyone, so the browser may keep them. It asks each time whether its copy is
        # still the one here, but for the font, which never changes under its name.
        etag = icon_hash(data)
        kept = "private, max-age=86400" if file.endswith(".woff2") else "no-cache"
        code = 304 if etag_version(self.headers.get("If-None-Match")) == etag else 200
        self.send(code, data if code == 200 else b"", ctype, {"ETag": f'"{etag}"', "Cache-Control": kept})


class Server(ThreadingHTTPServer):
    daemon_threads = True
    # Five, the default, is fewer than the files a page asks for together: the rest waited a second
    # for their next try, or were cut off.
    request_queue_size = 128


def main():
    global args, session_key
    p = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=5235)
    p.add_argument("--data", required=True, help="where the documents live")
    p.add_argument("--users", required=True, help="htpasswd file with bcrypt hashes")
    p.add_argument("--web", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "web"),
                   help="the status page's folder")
    p.add_argument("--hub", default="~/.config/xrnrule/hub.json",
                   help="the owner's hub and its read-only token, for /outside and /cards")
    args = p.parse_args()
    args.data = os.path.expanduser(args.data)
    args.users = os.path.expanduser(args.users)
    args.hub = os.path.expanduser(args.hub)
    args.web = os.path.abspath(os.path.expanduser(args.web))
    mimetypes.add_type("text/javascript", ".js")
    SECURITY_HEADERS["Content-Security-Policy"] = content_policy(args.web)
    session_key = load_session_key()
    srv = Server((args.host, args.port), Handler)
    sys.stderr.write(f"xrnrule-sync on http://{args.host}:{args.port}, data in {args.data}\n")

    def stop(_signum, _frame):
        flush_all_usage()  # up to USAGE_WRITE_S of screen time is only in memory
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, stop)
    srv.serve_forever()


if __name__ == "__main__":
    main()
