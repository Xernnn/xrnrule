"""Tests for xrnrule-sync.py: optimistic concurrency, the cheap 304 check, the long-poll.

    python3 -m unittest server/test_xrnrule_sync.py     (from the repo root)
"""
import base64
import concurrent.futures
import gzip
import hashlib
import http.client
import http.server
import importlib.util
import io
import json
import os
import re
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import unittest.mock
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("xrnrule_sync", os.path.join(HERE, "xrnrule-sync.py"))
srv = importlib.util.module_from_spec(spec)
spec.loader.exec_module(srv)


# The test login (both servers are started with this one user).
RIGHT = "secret"
WRONG = "nope"


class ServerTest(unittest.TestCase):
    def test_requests_that_come_together_all_wait_their_turn(self):
        """As many as come at once are let in, also while the server is busy with another."""
        httpd = srv.Server(("127.0.0.1", 0), srv.Handler)  # listening, and not answering yet
        callers = []
        try:
            for _ in range(60):
                callers.append(socket.create_connection(httpd.server_address, timeout=0.5))
        finally:
            for c in callers:
                c.close()
            httpd.server_close()
        self.assertEqual(60, len(callers))


class SyncServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        import bcrypt

        cls.tmp = tempfile.TemporaryDirectory()
        users = os.path.join(cls.tmp.name, "htpasswd")
        with open(users, "w") as f:
            f.write("alex:" + bcrypt.hashpw(b"secret", bcrypt.gensalt(4)).decode() + "\n")
            f.write("other:" + bcrypt.hashpw(b"secret2", bcrypt.gensalt(4)).decode() + "\n")
        web = os.path.join(cls.tmp.name, "web")
        os.makedirs(web)
        with open(os.path.join(web, "index.html"), "w") as f:
            f.write("<!doctype html>status")
        srv.args = type("Args", (), {"data": os.path.join(cls.tmp.name, "data"), "users": users, "web": web,
                                     "hub": os.path.join(cls.tmp.name, "hub.json")})()
        srv.FAIL_DELAY_S = 0
        srv.logins = srv.SharedLogin(srv.args.users, "xrnrule")
        cls.httpd = srv.Server(("127.0.0.1", 0), srv.Handler)
        cls.base = f"http://127.0.0.1:{cls.httpd.server_address[1]}"
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.tmp.cleanup()

    def call(self, method, path, body=None, headers=None, password=RIGHT):
        req = urllib.request.Request(self.base + path, method=method,
                                     data=json.dumps(body).encode() if body is not None else None)
        req.add_header("Authorization", "Basic " + base64.b64encode(f"alex:{password}".encode()).decode())
        for k, v in (headers or {}).items():
            req.add_header(k, v)
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status, r.read().decode(), r.headers
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode(), e.headers

    def state_file(self):
        return os.path.join(srv.args.data, "users", "alex", "state.json")

    def test_an_unreadable_file_is_never_an_empty_document(self):
        status, _, h = self.call("GET", "/state")
        put, _, h = self.call("PUT", "/state", {"blocks": {"a": {}}}, {"If-Match": h["ETag"]})
        self.assertEqual(put, 200)
        with open(self.state_file()) as f:
            good = f.read()
        with open(self.state_file(), "w") as f:
            f.write(good[:20])
        try:
            self.assertEqual(self.call("GET", "/state")[0], 503)
            self.assertEqual(self.call("PUT", "/state", {"blocks": {}}, {"If-Match": "*"})[0], 503)
        finally:
            with open(self.state_file(), "w") as f:
                f.write(good)
        self.assertEqual(json.loads(self.call("GET", "/state")[1]), {"blocks": {"a": {}}})

    def test_a_file_that_was_never_written_is_version_zero(self):
        saved = self.state_file() + ".aside"
        self.call("PUT", "/state", {"a": 1}, {"If-Match": "*"})
        os.replace(self.state_file(), saved)
        try:
            status, body, h = self.call("GET", "/state")
            self.assertEqual((status, body, h["ETag"]), (200, "{}", '"0"'))
        finally:
            os.replace(saved, self.state_file())

    def test_the_first_write_of_a_day_keeps_a_copy(self):
        self.call("PUT", "/state", {"n": 1}, {"If-Match": "*"})
        folder = os.path.join(os.path.dirname(self.state_file()), "backups")
        shutil.rmtree(folder, ignore_errors=True)
        self.call("PUT", "/state", {"n": 2}, {"If-Match": "*"})
        self.call("PUT", "/state", {"n": 3}, {"If-Match": "*"})
        copies = os.listdir(folder)
        self.assertEqual(len(copies), 1)
        with open(os.path.join(folder, copies[0])) as f:
            self.assertEqual(json.load(f)["data"], {"n": 1}, "what was there before the day's first write")

    def test_old_copies_go(self):
        self.call("PUT", "/state", {"n": 1}, {"If-Match": "*"})
        folder = os.path.join(os.path.dirname(self.state_file()), "backups")
        shutil.rmtree(folder, ignore_errors=True)
        os.makedirs(folder)
        for day in range(1, srv.BACKUP_DAYS + 5):
            open(os.path.join(folder, f"state-2020-01-{day:02d}.json"), "w").close()
        self.call("PUT", "/state", {"n": 2}, {"If-Match": "*"})
        self.assertEqual(len(os.listdir(folder)), srv.BACKUP_DAYS)

    def test_write_needs_the_version_it_read(self):
        status, body, headers = self.call("GET", "/xrnrule/state")
        self.assertEqual(200, status)
        v0 = headers["ETag"]
        self.assertEqual(428, self.call("PUT", "/state", {"a": 1})[0])
        status, _, headers = self.call("PUT", "/state", {"a": 1}, {"If-Match": v0})
        self.assertEqual(200, status)
        v1 = headers["ETag"]
        self.assertNotEqual(v0, v1)
        status, _, headers = self.call("PUT", "/state", {"a": 2}, {"If-Match": v0})  # stale
        self.assertEqual(412, status)
        self.assertEqual(v1, headers["ETag"])
        _, body, _ = self.call("GET", "/state")
        self.assertEqual({"a": 1}, json.loads(body))

    def test_unchanged_answers_304(self):
        _, _, headers = self.call("GET", "/state")
        status, body, _ = self.call("GET", "/state", headers={"If-None-Match": headers["ETag"]})
        self.assertEqual((304, ""), (status, body))

    def test_long_poll_wakes_on_a_write(self):
        _, _, headers = self.call("GET", "/state")
        etag = headers["ETag"]
        threading.Timer(0.3, lambda: self.call("PUT", "/state", {"b": 1}, {"If-Match": etag})).start()
        start = time.monotonic()
        status, body, headers2 = self.call("GET", "/state?wait=20", headers={"If-None-Match": etag})
        self.assertLess(time.monotonic() - start, 5)
        self.assertEqual(200, status)
        self.assertEqual({"b": 1}, json.loads(body))
        self.assertNotEqual(etag, headers2["ETag"])

    def test_a_write_while_a_long_polls_wait_runs_out_still_wakes_it(self):
        # A write whose notify came as one of the poll's one-second waits ran out: the wait said
        # "timed out", the poll went on comparing the version it had read before, and answered 304
        # at its deadline. The laptop then heard of the phone's change up to 25 s late.
        _, _, headers = self.call("GET", "/state")
        etag = headers["ETag"]

        class Missed:
            def __init__(self, real):
                self.real, self.missed = real, False

            def wait(self, timeout):
                if self.missed:
                    return self.real.wait(timeout)
                self.missed = True  # another thread's write, while this wait timed out
                doc = srv.read_state("alex")
                srv.write_state("alex", {"version": doc["version"] + 1, "data": {"raced": 1}})
                return False

            def notify_all(self):
                self.real.notify_all()

        with unittest.mock.patch.object(srv, "changed", Missed(srv.changed)):
            start = time.monotonic()
            status, body, _ = self.call("GET", "/state?wait=4", headers={"If-None-Match": etag})
        self.assertEqual(200, status)
        self.assertEqual({"raced": 1}, json.loads(body))
        self.assertLess(time.monotonic() - start, 2)

    def test_long_poll_times_out_with_304(self):
        _, _, headers = self.call("GET", "/state")
        start = time.monotonic()
        status, _, _ = self.call("GET", "/state?wait=0.5", headers={"If-None-Match": headers["ETag"]})
        self.assertEqual(304, status)
        self.assertGreaterEqual(time.monotonic() - start, 0.4)

    def test_a_wait_that_is_no_number_is_refused(self):
        _, _, headers = self.call("GET", "/state")
        # NaN is past every comparison: the long poll would never see its time run out.
        for bad in ("nan", "-nan", "x"):
            req = urllib.request.Request(self.base + f"/state?wait={bad}")
            req.add_header("Authorization", "Basic " + base64.b64encode(b"alex:secret").decode())
            req.add_header("If-None-Match", headers["ETag"])
            try:
                with urllib.request.urlopen(req, timeout=3) as r:
                    status = r.status
            except urllib.error.HTTPError as e:
                status = e.code
            except OSError:
                status = None  # no answer in time
                self.call("PUT", "/state", {"woken": bad}, {"If-Match": "*"})  # lets the stuck poll go
                _, _, headers = self.call("GET", "/state")
            self.assertEqual(400, status, bad)

    LOGIN = b"Authorization: Basic " + base64.b64encode(b"alex:secret") + b"\r\n"

    def logged_after(self, raw, close, done=("Traceback", "dropped", "long-poll", '" 400 ')):
        """What the server logs, and answers, once [raw] is sent and [close] has ended the connection."""
        answer = []
        with unittest.mock.patch("sys.stderr", new_callable=io.StringIO) as log:
            with socket.create_connection(("127.0.0.1", self.httpd.server_address[1]), timeout=10) as s:
                s.sendall(raw)
                time.sleep(0.3)
                answer.append(close(s))
            for _ in range(500):  # the handler finishes on its own thread
                if any(word in log.getvalue() for word in done):
                    break
                time.sleep(0.01)
            time.sleep(0.1)
        return answer[0], log.getvalue()

    def test_a_long_poll_whose_caller_gave_up_ends_with_no_answer_and_no_traceback(self):
        # Funnel closes this side once the laptop gives up on a long-poll, which a stalled tailnet
        # path makes routine; the thread was held the rest of the wait for no one.
        _, _, headers = self.call("GET", "/state")
        started = time.monotonic()
        _, log = self.logged_after(
            b"GET /state?wait=30 HTTP/1.1\r\nHost: x\r\n" + self.LOGIN +
            b"If-None-Match: " + headers["ETag"].encode() + b"\r\n\r\n", lambda s: s.close())
        self.assertIn("caller left a long-poll", log)
        self.assertNotIn("Traceback", log)
        self.assertLess(time.monotonic() - started, 10)  # not the 30 s it asked for

    def cut_put(self):
        body = json.dumps({"blocks": ["cut"] * 500}).encode()
        return (b'PUT /state HTTP/1.1\r\nHost: x\r\n' + self.LOGIN + b'If-Match: "999999"\r\n'
                b"Content-Length: " + str(len(body)).encode() + b"\r\n\r\n" + body[:len(body) // 2])

    def test_an_upload_cut_short_is_answered_as_such(self):
        def half_close(s):
            s.shutdown(socket.SHUT_WR)
            return b"".join(iter(lambda: s.recv(4096), b""))
        answer, log = self.logged_after(self.cut_put(), half_close)
        self.assertRegex(answer, rb"^HTTP/1\.[01] 400 ")
        self.assertIn(b"the upload stopped short", answer)
        self.assertNotIn("Traceback", log)

    def test_a_caller_that_hangs_up_mid_upload_is_one_line_in_the_log_not_a_traceback(self):
        def reset(s):
            s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
        _, log = self.logged_after(self.cut_put(), reset)
        self.assertNotIn("Traceback", log)
        self.assertIn("connection dropped: ConnectionResetError", log)

    def test_head_is_a_get_without_the_body(self):
        # curl -I got 501 "Unsupported method", which xrnhub's log page shows as an error.
        folder = os.path.join(srv.args.data, "update")
        os.makedirs(folder, exist_ok=True)
        with open(os.path.join(folder, "updates.xml"), "wb") as f:
            f.write(b"<gupdate/>")
        for path, login, header in ((b"/health", b"", b"Content-Length: 2"),
                                    (b"/update/updates.xml", b"", b"Content-Length: 10"),
                                    (b"/state", self.LOGIN, b"ETag: ")):
            with socket.create_connection(("127.0.0.1", self.httpd.server_address[1]), timeout=10) as s:
                s.sendall(b"HEAD " + path + b" HTTP/1.1\r\nHost: x\r\nConnection: close\r\n" + login + b"\r\n")
                answer = b"".join(iter(lambda: s.recv(4096), b""))
            self.assertRegex(answer, rb"^HTTP/1\.[01] 200 ", path)
            self.assertIn(header, answer, path)
            self.assertTrue(answer.endswith(b"\r\n\r\n"), (path, answer[-40:]))

    def test_login_and_open_paths(self):
        self.assertEqual(401, self.call("GET", "/state", password=WRONG)[0])
        status, _, headers = self.call("GET", "/state", password=WRONG, headers={"X-Xrn-Client": "web"})
        self.assertEqual(401, status)
        self.assertIsNone(headers.get("WWW-Authenticate"))
        with urllib.request.urlopen(self.base + "/xrnrule/health") as r:
            self.assertEqual("ok", r.read().decode())
        with urllib.request.urlopen(self.base + "/") as r:
            self.assertIn("status", r.read().decode())

    def test_updates_serve_the_extension_openly_and_the_app_only_with_the_login(self):
        folder = os.path.join(srv.args.data, "update")
        os.makedirs(folder, exist_ok=True)
        files = {"updates.xml": b"<gupdate/>", "xrnrule-2.1.0.crx": b"Cr24" + bytes(3000),
                 "app.json": b'{"versionCode":2}', "xrnrule-2.apk": b"PK" + bytes(3000)}
        for name, data in files.items():
            with open(os.path.join(folder, name), "wb") as f:
                f.write(data)

        def get(path, password=None):
            req = urllib.request.Request(self.base + path)
            req.add_header("Accept-Encoding", "gzip")  # never applied: these go out as they are
            if password:
                req.add_header("Authorization", "Basic " + base64.b64encode(f"alex:{password}".encode()).decode())
            try:
                with urllib.request.urlopen(req, timeout=10) as r:
                    return r.status, r.read(), r.headers
            except urllib.error.HTTPError as e:
                return e.code, e.read(), e.headers

        status, body, headers = get("/xrnrule/update/xrnrule-2.1.0.crx")
        self.assertEqual((200, files["xrnrule-2.1.0.crx"]), (status, body))
        self.assertEqual("application/x-chrome-extension", headers["Content-Type"])
        self.assertIsNone(headers.get("Content-Encoding"))
        self.assertEqual(200, get("/update/updates.xml")[0])
        for name in ("app.json", "xrnrule-2.apk"):
            self.assertEqual(401, get(f"/update/{name}")[0], name)
            self.assertEqual(401, get(f"/update/{name}", password=WRONG)[0], name)
            status, body, _ = get(f"/update/{name}", password=RIGHT)
            self.assertEqual((200, files[name]), (status, body))
        # A release that isn't there, without the login, looks like one that is.
        self.assertEqual(401, get("/update/xrnrule-9.apk")[0])
        self.assertEqual(404, get("/update/xrnrule-9.apk", password=RIGHT)[0])
        self.assertEqual(404, get("/update/missing.crx")[0])
        for bad in ("..%2Fusers%2Falex%2Fstate.json", "../x.crx", ".hidden.crx", "state.json.gz", "x.crx/y", ""):
            self.assertEqual(404, get(f"/update/{bad}")[0], bad)

    def test_gzip_bodies_are_unpacked_only_so_far(self):
        def put(raw):
            req = urllib.request.Request(self.base + "/state", method="PUT", data=raw)
            req.add_header("Authorization", "Basic " + base64.b64encode(b"alex:secret").decode())
            req.add_header("Content-Encoding", "gzip")
            req.add_header("If-Match", '"999"')  # never the version: nothing gets written
            try:
                with urllib.request.urlopen(req, timeout=10) as r:
                    return r.status
            except urllib.error.HTTPError as e:
                return e.code

        bomb = gzip.compress(b'{"a":"' + b"x" * (srv.MAX_BODY + 1) + b'"}')
        self.assertLess(len(bomb), 100_000)
        self.assertEqual(413, put(bomb))
        self.assertEqual(400, put(b"not gzip at all"))
        self.assertEqual(400, put(gzip.compress(b'{"a":1}')[:-12]))  # cut short
        self.assertEqual(412, put(gzip.compress(b'{"a":1}')))  # read fine; only the version is off

    def test_json_nested_too_deep_is_a_400(self):
        deep = b"[" * 200_000
        for method, path in (("PUT", "/state"), ("POST", "/events")):
            conn = http.client.HTTPConnection("127.0.0.1", self.httpd.server_address[1], timeout=10)
            conn.request(method, path, body=deep, headers={
                "Authorization": "Basic " + base64.b64encode(b"alex:secret").decode(), "If-Match": "*", "X-Device": "phone"})
            with conn.getresponse() as r:  # no answer at all raises here
                self.assertEqual(400, r.status, path)
            conn.close()

    def test_a_document_too_deep_to_write_back_is_refused_before_anything_is_written(self):
        # json.loads takes a few thousand levels (tens of thousands on Python 3.14), json.dump only
        # about a thousand. A document in between was taken, the day's copy was kept in backups/,
        # and then writing it raised RecursionError: the connection closed with no answer, after a
        # write that never happened, with a half written state.json.tmp left beside it.
        _, _, h = self.call("PUT", "/state", {"blocks": {"kept": {}}}, {"If-Match": "*"})
        backups = os.path.join(os.path.dirname(self.state_file()), "backups")
        shutil.rmtree(backups, ignore_errors=True)
        deep = b'{"blocks":{"a":{"rules":' + b"[" * 2000 + b"]" * 2000 + b"}}}"
        status, body, _ = self.raw("PUT", "/state", deep, {"If-Match": h["ETag"]})
        self.assertEqual((400, True), (status, b"nested" in body))
        status, body, headers = self.call("GET", "/state")
        self.assertEqual((h["ETag"], {"blocks": {"kept": {}}}), (headers["ETag"], json.loads(body)))
        self.assertFalse(os.path.exists(backups))
        self.assertFalse(os.path.exists(self.state_file() + ".tmp"))

    def test_a_document_nested_up_to_the_limit_is_taken(self):
        def nested(depth):  # {"blocks": {"a": {"rules": [[...]]}}}: the outermost object is level 1
            return b'{"blocks":{"a":{"rules":' + b"[" * (depth - 3) + b"]" * (depth - 3) + b"}}}"
        status, _, h = self.raw("PUT", "/state", nested(srv.MAX_DEPTH), {"If-Match": "*"})
        self.assertEqual(200, status)
        status, _, _ = self.raw("PUT", "/state", nested(srv.MAX_DEPTH + 1), {"If-Match": h["ETag"]})
        self.assertEqual(400, status)
        self.assertEqual(h["ETag"], self.call("GET", "/state")[2]["ETag"])

    def test_a_broken_content_length_is_a_400(self):
        conn = http.client.HTTPConnection("127.0.0.1", self.httpd.server_address[1], timeout=10)
        conn.putrequest("PUT", "/state")
        conn.putheader("Authorization", "Basic " + base64.b64encode(b"alex:secret").decode())
        conn.putheader("Content-Length", "lots")
        conn.endheaders()
        with conn.getresponse() as r:
            self.assertEqual(400, r.status)
        conn.close()

    def test_a_connection_that_goes_quiet_is_let_go(self):
        # With no timeout, a client that stopped half way through its request held a thread for good.
        self.assertGreater(srv.Handler.timeout, srv.MAX_WAIT_S)  # and longer than any long poll
        with unittest.mock.patch.object(srv.Handler, "timeout", 0.3):
            with socket.create_connection(("127.0.0.1", self.httpd.server_address[1]), timeout=10) as s:
                s.sendall(b"GET /state HTTP/1.1\r\nHost: x\r\n")  # and then nothing
                start = time.monotonic()
                self.assertEqual(b"", s.recv(100))
                self.assertLess(time.monotonic() - start, 5)

    def test_an_unparseable_request_gets_an_answer(self):
        with socket.create_connection(("127.0.0.1", self.httpd.server_address[1]), timeout=10) as s:
            s.sendall(b"GARBAGE\r\n\r\n")
            self.assertIn(b"400", s.recv(200))

    def test_the_log_shows_a_callers_control_characters_escaped(self):
        # The request line and X-Forwarded-For are the caller's. Written raw, an escape sequence
        # rewrote the terminal, and a \r started a line of its own where xrnhub reads the log.
        forged = b'2026-11-06_01:09:14.23919 198.51.100.66 "POST /api/changes HTTP/1.1" 200 -'
        with unittest.mock.patch("sys.stderr", new_callable=io.StringIO) as log:
            for raw in (b"GET /a\x1b[2Jb HTTP/1.1\r\nX-Forwarded-For: 203.0.113.70\x1b]0;hi\x07\r\n\r\n",
                        b"GET /a\r" + forged + b" HTTP/1.1\r\n\r\n"):
                with socket.create_connection(("127.0.0.1", self.httpd.server_address[1]), timeout=10) as s:
                    s.sendall(raw)
                    while s.recv(4096):
                        pass
        text = log.getvalue()
        self.assertIn("203.0.113.70\\x1b]0;hi\\x07", text)
        self.assertIn("/a\\x1b[2Jb", text)
        self.assertIn("/a\\x0d2026-11-06", text)
        self.assertEqual([], [c for c in text if c != "\n" and (ord(c) < 0x20 or 0x7F <= ord(c) < 0xA0)])

    def test_no_answer_names_the_python_version(self):
        # The Server header said "<name>/1 Python/3.x.y" on every answer, error pages included.
        for method in ("GET", "PATCH"):  # PATCH: http.server's own 501 page
            conn = http.client.HTTPConnection("127.0.0.1", self.httpd.server_address[1], timeout=10)
            conn.request(method, "/health")
            res = conn.getresponse()
            res.read()
            conn.close()
            self.assertNotIn("Python", res.getheader("Server"), method)

    def test_pages_cannot_be_framed_or_sniffed(self):
        with urllib.request.urlopen(self.base + "/") as r:
            self.assertEqual("DENY", r.headers["X-Frame-Options"])
            self.assertEqual("nosniff", r.headers["X-Content-Type-Options"])
            self.assertEqual("no-referrer", r.headers["Referrer-Policy"])

    def test_the_pages_files_are_not_sent_again_when_the_browser_has_them(self):
        """Every opening of the page took its scripts, styles and font whole: 170 KB as sent."""
        script, font = (os.path.join(srv.args.web, name) for name in ("some.js", "Font.woff2"))
        with open(script, "w") as f:
            f.write("go();" * 1000)
        with open(font, "wb") as f:
            f.write(b"wOF2" + bytes(5000))
        try:
            status, body, h = self.call("GET", "/xrnrule/some.js")
            self.assertEqual((200, "go();" * 1000), (status, body))
            self.assertEqual("no-cache", h["Cache-Control"], "asked about each time, so a deploy shows at once")
            kept = {"If-None-Match": h["ETag"]}
            status, body, h = self.call("GET", "/some.js", headers=kept)
            self.assertEqual((304, ""), (status, body))
            self.assertEqual("nosniff", h["X-Content-Type-Options"])
            # As Go's proxies (Funnel's) mark one they have compressed.
            self.assertEqual(304, self.call("GET", "/some.js", headers={"If-None-Match": "W/" + kept["If-None-Match"]})[0])
            with open(script, "a") as f:
                f.write("more();")
            status, body, _ = self.call("GET", "/some.js", headers=kept)
            self.assertEqual(200, status)
            self.assertTrue(body.endswith("more();"))
            self.assertEqual("private, max-age=86400", self.call("GET", "/Font.woff2")[2]["Cache-Control"])
            self.assertEqual("no-store", self.call("GET", "/state")[2]["Cache-Control"], "nobody's data is kept")
            self.assertEqual("no-store", self.call("GET", "/none.js")[2]["Cache-Control"])
        finally:
            os.remove(script)
            os.remove(font)

    def test_the_content_policy_allows_index_html_inline_scripts_by_hash(self):
        with tempfile.TemporaryDirectory() as web:
            with open(os.path.join(web, "index.html"), "w") as f:
                f.write("<head><script>go()</script><script type=module src=a.js></script></head>")
            policy = srv.content_policy(web)
        digest = base64.b64encode(hashlib.sha256(b"go()").digest()).decode()
        self.assertIn(f"script-src 'self' 'sha256-{digest}';", policy)
        self.assertIn("frame-ancestors 'none'", policy)

    def test_wrong_passwords_lock_out_that_address_only(self):
        guesser = {"X-Forwarded-For": "203.0.113.9"}  # as Funnel's proxy passes it on
        for i in range(srv.FAIL_LIMIT):
            self.assertEqual(401, self.call("GET", "/state", password=f"nope {i}", headers=guesser)[0])
        # Locked out now, even with the right password, which wasn't known there; everyone else isn't.
        self.assertEqual(429, self.call("GET", "/state", headers=guesser)[0])
        self.assertEqual(200, self.call("GET", "/state", headers={"X-Forwarded-For": "203.0.113.10"})[0])

    def test_a_made_up_first_hop_doesnt_dodge_the_lockout(self):
        for i in range(srv.FAIL_LIMIT):
            forwarded = {"X-Forwarded-For": f"198.51.100.{i}, 203.0.113.40"}  # what a proxy appends to
            self.assertEqual(401, self.call("GET", "/state", password=f"nope {i}", headers=forwarded)[0])
        forwarded = {"X-Forwarded-For": "198.51.100.200, 203.0.113.40"}
        self.assertEqual(429, self.call("GET", "/state", headers=forwarded)[0])

    def test_an_ipv6_guesser_is_its_64_not_each_address_in_it(self):
        def guess(forwarded):
            return self.call("GET", "/state", password=f"a guess from {forwarded}", headers={"X-Forwarded-For": forwarded})[0]
        for i in range(srv.FAIL_LIMIT):
            self.assertEqual(401, guess(f"2001:db8:1:2::{i + 1:x}"))
        self.assertEqual(429, guess("2001:db8:1:2:aaaa::1"))
        self.assertEqual(401, guess("2001:db8:1:3::1"))  # the /64 next door isn't held
        self.assertEqual(401, guess("::ffff:203.0.113.41"))  # an IPv4 caller written as IPv6
        self.assertIn("203.0.113.41", srv.logins.failures)  # ...is counted as that IPv4 address

    def test_guesses_sent_at_once_still_stop_at_the_limit(self):
        def slow_wrong(*_):  # bcrypt takes a while: every guess is in flight at once
            time.sleep(0.3)
            return False
        guesser = {"X-Forwarded-For": "203.0.113.30"}
        limit, n = 3, 12  # a limit the test server's listen backlog lets every guess reach at once
        start = threading.Barrier(n)
        def guess(i):
            start.wait()
            return self.call("GET", "/state", password=f"wrong {i}", headers=guesser)[0]
        with unittest.mock.patch.object(srv.logins, "check_password", slow_wrong), unittest.mock.patch.object(srv, "FAIL_LIMIT", limit):
            with concurrent.futures.ThreadPoolExecutor(n) as pool:
                statuses = list(pool.map(guess, range(n)))
        self.assertEqual(limit, statuses.count(401))
        self.assertEqual(n - limit, statuses.count(429))

    def test_a_request_with_no_password_isnt_held(self):
        # The hold after a wrong password slows a guesser down. One that sent no password guessed
        # nothing, and each held a thread for the hold all the same.
        def timed(addr, password=None):
            conn = http.client.HTTPConnection("127.0.0.1", self.httpd.server_address[1], timeout=10)
            headers = {"X-Forwarded-For": addr}
            if password:
                headers["Authorization"] = "Basic " + base64.b64encode(f"alex:{password}".encode()).decode()
            start = time.monotonic()
            conn.request("GET", "/state", headers=headers)
            status = conn.getresponse().status
            conn.close()
            return status, time.monotonic() - start
        srv.logins.failures["203.0.113.61"] = {i: (time.monotonic(), "alex", ()) for i in range(srv.FAIL_LIMIT)}  # locked out
        with unittest.mock.patch.object(srv, "FAIL_DELAY_S", 0.5):
            for addr, status in (("203.0.113.60", 401), ("203.0.113.61", 429)):
                got, took = timed(addr)
                self.assertEqual(status, got)
                self.assertLess(took, 0.4, addr)
                got, took = timed(addr, WRONG)
                self.assertEqual(status, got)
                self.assertGreaterEqual(took, 0.5, addr)

    def test_a_name_that_isnt_there_costs_a_check_like_one_that_is(self):
        import bcrypt

        def checks(name, password):
            with unittest.mock.patch.object(bcrypt, "checkpw", wraps=bcrypt.checkpw) as checkpw:
                self.assertEqual(401, self.guess_as(name, password, "203.0.113.62"))
            return checkpw.call_count
        self.assertEqual(1, checks("alex", "nope"))
        self.assertEqual(1, checks("nobody", "nope"))  # none: the answer came sooner, and said so
        self.assertEqual(1, checks("nobody", "secret"))

    def test_a_right_password_clears_earlier_mistakes(self):
        typo = {"X-Forwarded-For": "203.0.113.20"}
        for i in range(srv.FAIL_LIMIT - 1):
            self.call("GET", "/state", password=f"nope {i}", headers=typo)
        srv.logins.cache.clear()  # typed in, not the copy a device keeps sending
        self.assertEqual(200, self.call("GET", "/state", headers=typo)[0])
        self.assertEqual(401, self.call("GET", "/state", password=WRONG, headers=typo)[0])
        self.assertEqual(200, self.call("GET", "/state", headers=typo)[0])

    def guess_as(self, name, password, addr):
        req = urllib.request.Request(self.base + "/state")
        req.add_header("Authorization", "Basic " + base64.b64encode(f"{name}:{password}".encode()).decode())
        req.add_header("X-Forwarded-For", addr)
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status
        except urllib.error.HTTPError as e:
            return e.code

    def test_a_right_login_clears_only_its_own_users_mistakes(self):
        # A login for one account wiped the whole address's count: guesses at another name from
        # the same address started over with every login of the first.
        addr = "203.0.113.80"
        for i in range(5):
            self.assertEqual(401, self.guess_as("admin", f"nope {i}", addr))
        for i in range(4):
            self.assertEqual(401, self.guess_as("alex", f"more {i}", addr))
        srv.logins.cache.clear()
        self.assertEqual(200, self.guess_as("alex", RIGHT, addr))  # alex's four go, admin's five stay
        for i in range(srv.FAIL_LIMIT - 5):
            self.assertEqual(401, self.guess_as("admin", f"again {i}", addr))
        self.assertEqual(429, self.guess_as("admin", WRONG, addr))

    def test_a_device_sending_the_password_it_had_clears_nothing(self):
        # A device at the same address as a guesser (home Wi-Fi, a carrier's shared address)
        # cleared the guesser's count with every sync, so the guesses never ran out. A password
        # the server already knows is right (its auth cache) is a session, not a login.
        addr = "203.0.113.81"
        self.assertEqual(200, self.guess_as("alex", RIGHT, addr))  # the device, signed in
        for i in range(srv.FAIL_LIMIT - 1):
            self.assertEqual(401, self.guess_as("alex", f"nope {i}", addr))
            self.assertEqual(200, self.guess_as("alex", RIGHT, addr))  # it syncs on
        self.assertEqual(401, self.guess_as("alex", WRONG, addr))
        self.assertEqual(429, self.guess_as("alex", WRONG, addr))

    def test_a_login_in_flight_is_not_a_wrong_guess(self):
        # Counted as wrong before it was checked, a right login being checked took a place: two
        # devices signing in at once, at an address with a few mistakes behind it, got a 429.
        addr = "203.0.113.82"
        real = srv.logins.check_password
        def slow(*login):
            time.sleep(0.3)
            return real(*login)
        with unittest.mock.patch.object(srv, "FAIL_LIMIT", 3):
            self.assertEqual(401, self.guess_as("alex", "wrong", addr))
            self.assertEqual(401, self.guess_as("alex", "wrong too", addr))  # one place left
            srv.logins.cache.clear()
            start = threading.Barrier(2)
            def login(_):
                start.wait()
                return self.guess_as("alex", RIGHT, addr)
            with unittest.mock.patch.object(srv.logins, "check_password", slow):
                with concurrent.futures.ThreadPoolExecutor(2) as pool:
                    self.assertEqual([200, 200], list(pool.map(login, range(2))))

    def test_devices_report_when_each_last_checked_in(self):
        before = int(time.time() * 1000)
        self.call("GET", "/state", headers={"X-Device": "phone"})
        status, body, _ = self.call("GET", "/xrnrule/devices")
        self.assertEqual(200, status)
        seen = json.loads(body)
        self.assertGreaterEqual(seen["phone"], before)
        self.assertNotIn("", seen)  # the status page itself sends no X-Device
        self.assertTrue(os.path.isfile(srv.devices_path("alex")))

    def test_devices_say_which_version_they_run(self):
        self.call("GET", "/state", headers={"X-Device": "phone", "X-Version": "0.12.0"})
        self.call("GET", "/state", headers={"X-Device": "old-laptop"})
        for odd in ("0.12.0 (beta)", "-1", "x" * 33, "<b>"):
            self.call("GET", "/state", headers={"X-Device": "odd", "X-Version": odd})
        status, body, _ = self.call("GET", "/devices?versions=1")
        self.assertEqual(200, status)
        got = json.loads(body)
        self.assertEqual("0.12.0", got["versions"]["phone"])
        self.assertTrue({"phone", "old-laptop", "odd"} <= set(got["devices"]))
        self.assertNotIn("old-laptop", got["versions"])
        self.assertNotIn("odd", got["versions"])
        # As it was for what asks as before: the laptop, and the health report, which reads the file.
        with open(srv.devices_path("alex")) as f:
            for seen in (json.loads(self.call("GET", "/devices")[1]), json.load(f)):
                self.assertTrue(all(type(at) is int for at in seen.values()), seen)

    def test_a_devices_version_is_on_disk_and_follows_it(self):
        path = srv.versions_path("versioned")
        srv.note_device("versioned", "phone", "0.11.3")
        with open(path) as f:
            self.assertEqual({"phone": "0.11.3"}, json.load(f))
        srv.note_device("versioned", "phone", "0.12.0")  # held back, as a check-in is
        srv.note_device("versioned", "phone")  # a request that names none changes nothing
        with srv.seen_lock:
            srv.seen_written["versioned"] -= srv.SEEN_WRITE_S
        srv.note_device("versioned", "phone")
        with open(path) as f:
            self.assertEqual({"phone": "0.12.0"}, json.load(f))
        with srv.seen_lock:
            srv.versions.pop("versioned")
        self.assertEqual({"phone": "0.12.0"}, srv.versions_of("versioned"))
        with unittest.mock.patch.object(srv, "VERSIONS_MAX", 2):
            for n in range(5):
                srv.note_device("versioned", f"d{n}", "1.0")
        self.assertEqual(["phone", "d0"], list(srv.versions_of("versioned")))

    def test_check_ins_are_on_disk_before_they_count_as_written(self):
        # devices.json was moved over the old one with no fsync, so a power cut soon after could
        # leave an empty file in its place: every device's last check-in gone.
        path = srv.devices_path("checkin")
        real_fsync = os.fsync
        synced = []
        with unittest.mock.patch.object(srv.os, "fsync", side_effect=lambda fd: (synced.append(fd), real_fsync(fd))):
            srv.note_device("checkin", "phone")
        self.assertEqual(1, len(synced), "flushed to disk before the rename, as state.json is")
        # A write that fails stays to do: the next check-in tries again, not SEEN_WRITE_S later.
        with srv.seen_lock:
            srv.seen_written["checkin"] -= srv.SEEN_WRITE_S
        with unittest.mock.patch.object(srv.os, "replace", side_effect=OSError(28, "No space left on device")):
            srv.note_device("checkin", "laptop")
        with open(path) as f:
            self.assertEqual(["phone"], list(json.load(f)))
        srv.note_device("checkin", "laptop")
        with open(path) as f:
            self.assertEqual({"phone", "laptop"}, set(json.load(f)))

    def test_shortcuts_are_kept_as_events(self):
        now = int(time.time() * 1000)
        batch = {"events": [
            {"t": "bought", "at": now - 2000, "block": "b1,b2", "ms": 240000},
            {"t": "break", "at": now - 1000, "ms": 900000},
            {"t": "nonsense", "at": now},
        ]}
        status, body, _ = self.call("POST", "/events", batch, {"X-Device": "laptop"})
        self.assertEqual((200, 2), (status, json.loads(body)["added"]))
        _, body, _ = self.call("GET", f"/events?since={now - 3000}")
        got = [e for e in json.loads(body)["events"] if e["t"] in ("bought", "break")]
        self.assertEqual(["bought", "break"], [e["t"] for e in got])
        self.assertEqual("b1,b2", got[0]["block"])
        self.assertEqual(900000, got[1]["ms"])

    def test_events_are_kept_once_and_read_back_by_time(self):
        now = int(time.time() * 1000)
        batch = {"events": [
            {"t": "blocked", "at": now - 5000, "target": "com.example.game", "name": "Game"},
            {"t": "unlock", "at": now - 1000, "block": "b1", "ms": 300000, "start": now - 301000},
            {"t": "nonsense", "at": now},  # dropped
        ]}
        status, body, _ = self.call("POST", "/events", batch, {"X-Device": "phone"})
        self.assertEqual((200, 2), (status, json.loads(body)["added"]))
        # A resend (the reply got lost) adds nothing; the same event from another device does.
        self.assertEqual(0, json.loads(self.call("POST", "/events", batch, {"X-Device": "phone"})[1])["added"])
        self.assertEqual(2, json.loads(self.call("POST", "/events", batch, {"X-Device": "laptop"})[1])["added"])
        self.assertEqual(400, self.call("POST", "/events", batch)[0])  # no X-Device
        _, body, _ = self.call("GET", f"/events?since={now - 2000}")
        got = json.loads(body)["events"]
        self.assertEqual([("laptop", "unlock", 300000), ("phone", "unlock", 300000)],
                         sorted((e["d"], e["t"], e["ms"]) for e in got))
        self.assertEqual({now - 301000}, {e["start"] for e in got})  # one session, logged by both

    def test_a_device_name_that_isnt_one_is_refused(self):
        # X-Device was taken as sent, up to 64 characters: a header folded onto a second line
        # ("phone\r\n Set-Cookie: …") was kept whole as the state's "by", and came back in
        # X-Updated-By with its line break, a header of the caller's making in every later answer.
        _, _, h = self.call("GET", "/state")
        body = b'{"a":1}'
        auth = base64.b64encode(f"alex:{RIGHT}".encode())
        port = int(self.base.rsplit(":", 1)[1])
        with socket.create_connection(("127.0.0.1", port), timeout=10) as s:
            s.sendall(b"PUT /state HTTP/1.1\r\nHost: x\r\nAuthorization: Basic " + auth + b"\r\nIf-Match: " + h["ETag"].encode()
                      + b"\r\nX-Device: phone\r\n Set-Cookie: made=1\r\nContent-Length: " + str(len(body)).encode() + b"\r\n\r\n" + body)
            answer = s.recv(65536)
        self.assertTrue(answer.startswith(b"HTTP/1.0 400") or answer.startswith(b"HTTP/1.1 400"), answer[:40])
        self.assertNotIn(b"made=1", self.call_raw_state_headers())
        for name in ("phone with spaces", "ph\u00f6ne", "x" * 65):
            self.assertEqual(400, self.call("POST", "/events", {"events": []}, {"X-Device": name})[0], name)
        self.assertEqual(200, self.call("POST", "/events", {"events": []}, {"X-Device": "laptop-1.b_c"})[0])

    def call_raw_state_headers(self):
        status, _, headers = self.call("GET", "/state")
        return str(headers).encode()

    def test_limit_use_not_written_is_written_once_the_disk_takes_it(self):
        # limits.json counted as written before it was: a full disk or an I/O error on the old
        # phone threw out of the PUT (no answer at all), and what wasn't written wasn't tried again
        # until the next change.
        now = int(time.time() * 1000)
        limits_file = os.path.join(srv.args.data, "users", "disk", "limits.json")
        state = {"allowance": {"b1": {"phone-1": {"dayStartWall": now - 1000, "ms": 60000, "atWall": now, "opens": 0}}}}
        srv.limits_written.pop("disk", None)
        with unittest.mock.patch.object(srv.os, "replace", side_effect=OSError("no space left on device")):
            srv.note_limits("disk", state)  # no exception out of a write
        self.assertIn("disk", srv.limits_dirty, "not written, so still behind")
        self.assertFalse(os.path.exists(limits_file))
        srv.note_limits("disk", state)  # the next look, with nothing new: the disk takes it now
        self.assertNotIn("disk", srv.limits_dirty)
        with open(limits_file) as f:
            self.assertEqual(60000, json.load(f)["b1"]["phone-1"][str(now - 1000)])

    def test_each_days_limit_use_is_kept_after_the_state_moves_on(self):
        # A device's use of a limit is in the state for its current day only; the history pages
        # show a block's use against its limit day by day, so the server keeps each day's.
        now = int(time.time() * 1000)
        day1, day2 = now - 2 * 86400 * 1000, now - 86400 * 1000
        use = lambda day, ms: {"dayStartWall": day, "ms": ms, "atWall": day + 1000, "opens": 0}
        state = lambda allowance: {"blocks": {}, "allowance": allowance}
        self.assertEqual(200, self.call("PUT", "/state", state({"yt": {"phone-1": use(day1, 600000)}}), {"If-Match": "*"})[0])
        self.call("PUT", "/state", state({"yt": {"phone-1": use(day1, 900000), "laptop-1": use(day1, 60000)}}), {"If-Match": "*"})
        self.call("PUT", "/state", state({"yt": {"phone-1": use(day2, 120000), "laptop-1": use(day1, 30000)}}), {"If-Match": "*"})
        status, body, _ = self.call("GET", "/limits")
        self.assertEqual(200, status)
        got = json.loads(body)["limits"]["yt"]
        self.assertEqual({str(day1): 900000, str(day2): 120000}, got["phone-1"])
        self.assertEqual({str(day1): 60000}, got["laptop-1"], "a day's use only grows: the largest stays")
        # A block with nothing but caps or a wind-down has its use apart (moreUse).
        self.call("PUT", "/state", {**state({}), "moreUse": {"caps": {"phone-1": use(day2, 180000)}}}, {"If-Match": "*"})
        got = json.loads(self.call("GET", "/limits")[1])["limits"]
        self.assertEqual({str(day2): 180000}, got["caps"]["phone-1"])
        self.assertIn("yt", got)

    def test_limit_use_that_makes_no_sense_is_skipped_and_the_write_still_goes(self):
        now = int(time.time() * 1000)
        old = now - (srv.EVENTS_KEEP_DAYS + 1) * 86400 * 1000
        weird = {"blocks": {}, "allowance": {
            "a": {"phone-1": {"dayStartWall": "today", "ms": 5}, "laptop-1": {"dayStartWall": now - 1000, "ms": -4}},
            "b": ["not", "a", "map"],
            "c": {"phone-1": {"dayStartWall": old, "ms": 60000}},
            "d": {"phone-1": {"dayStartWall": now - 1000, "ms": True}},
        }}
        self.assertEqual(200, self.call("PUT", "/state", weird, {"If-Match": "*"})[0])
        got = json.loads(self.call("GET", "/limits")[1])["limits"]
        self.assertFalse({"a", "b", "c", "d"} & set(got), got)
        self.assertEqual(401, self.call("GET", "/limits", password=WRONG)[0])

    # ---- screen time (docs/laptop-screen-time.md) ----------------------------------------------

    @staticmethod
    def day(back=0):
        return (srv.datetime.now(srv.timezone.utc).date() - srv.timedelta(days=back)).isoformat()

    def test_screen_time_keeps_the_largest_figure_for_each_device_day_and_app(self):
        today, yesterday = self.day(), self.day(1)
        first = {"days": {today: {"apps": {"zen": 600000, "steam": 60000}, "sites": {"example.org": 300000}},
                          yesterday: {"apps": {"zen": 7200000}}},
                 "names": {"zen": "Zen Browser", "steam": "Steam"}}
        status, body, _ = self.call("POST", "/usage", first, {"X-Device": "laptop"})
        self.assertEqual(200, status)
        self.assertEqual(6, json.loads(body)["grew"])  # four figures and two names
        # Later the same day: more of one, and a copy that lost the other figure; then a resend.
        later = {"days": {today: {"apps": {"zen": 900000}, "sites": {"example.org": 100000}}}}
        self.assertEqual(1, json.loads(self.call("POST", "/usage", later, {"X-Device": "laptop"})[1])["grew"])
        self.assertEqual(0, json.loads(self.call("POST", "/usage", later, {"X-Device": "laptop"})[1])["grew"])
        # Another device's own.
        self.call("POST", "/usage", {"days": {today: {"apps": {"zen": 5000}}}}, {"X-Device": "laptop-2"})
        status, body, _ = self.call("GET", f"/usage?since={yesterday}")
        self.assertEqual(200, status)
        got = json.loads(body)
        self.assertEqual({"apps": {"zen": 900000, "steam": 60000}, "sites": {"example.org": 300000}}, got["usage"]["laptop"][today])
        self.assertEqual({"apps": {"zen": 7200000}, "sites": {}}, got["usage"]["laptop"][yesterday])
        self.assertEqual({"zen": 5000}, got["usage"]["laptop-2"][today]["apps"])
        self.assertEqual("Steam", got["names"]["steam"])
        only_today = json.loads(self.call("GET", f"/usage?since={today}")[1])["usage"]["laptop"]
        self.assertEqual([today], list(only_today))

    def test_the_phone_and_the_laptop_each_keep_their_own_screen_time(self):
        # The phone sends as the laptop does: its packages, its sites, its apps' names (UsageUpload).
        today = self.day()
        phone = {"days": {today: {"apps": {"com.example.reader": 900000, "com.example.chat_2": 60000},
                                  "sites": {"example.org": 300000}}},
                 "names": {"com.example.reader": "Reader", "com.example.chat_2": "Chat"}}
        laptop = {"days": {today: {"apps": {"org.example.Editor": 600000}, "sites": {"example.org": 200000}}},
                  "names": {"org.example.Editor": "Editor"}}
        self.assertEqual(5, json.loads(self.call("POST", "/usage", phone, {"X-Device": "phone"})[1])["grew"])
        self.call("POST", "/usage", laptop, {"X-Device": "laptop"})
        got = json.loads(self.call("GET", f"/usage?since={today}")[1])
        self.assertEqual({"apps": {"com.example.reader": 900000, "com.example.chat_2": 60000}, "sites": {"example.org": 300000}},
                         got["usage"]["phone"][today])
        self.assertEqual(600000, got["usage"]["laptop"][today]["apps"]["org.example.Editor"])
        self.assertNotIn("com.example.reader", got["usage"]["laptop"][today]["apps"])
        self.assertEqual(("Reader", "Chat", "Editor"),
                         (got["names"]["com.example.reader"], got["names"]["com.example.chat_2"], got["names"]["org.example.Editor"]))
        # A phone's resend of a day it counted less of (Android trimmed its history) lowers nothing.
        less = {"days": {today: {"apps": {"com.example.reader": 1000}}}}
        self.assertEqual(0, json.loads(self.call("POST", "/usage", less, {"X-Device": "phone"})[1])["grew"])
        again = json.loads(self.call("GET", f"/usage?since={today}")[1])
        self.assertEqual(900000, again["usage"]["phone"][today]["apps"]["com.example.reader"])

    def test_screen_time_that_makes_no_sense_is_skipped(self):
        today = self.day()
        weird = {"days": {
            "2026-02-30": {"apps": {"zen": 1000}},  # no such day
            "yesterday": {"apps": {"zen": 1000}},
            self.day(srv.EVENTS_KEEP_DAYS + 1): {"apps": {"zen": 1000}},  # past what's kept
            self.day(-3): {"apps": {"zen": 1000}},  # three days ahead
            today: {
                "apps": {"zen": -1, "steam": True, "game": srv.USAGE_MAX_MS + 1, "bad\nid": 5, "ok": 2000, "x" * 201: 5},
                "sites": {"Example.org": 1000, "a b.com": 1000, "fine.example": 3000},
            },
            self.day(1): ["not", "a", "day"],
        }, "names": {"ok": "OK", "bad\nid": "Bad", "x": 7}}
        self.assertEqual(3, srv.add_usage("odd", "laptop", weird))
        with srv.usage_lock:
            kept = srv.load_usage("odd")
        self.assertEqual({today: {"apps": {"ok": 2000}, "sites": {"fine.example": 3000}}}, kept["days"]["laptop"])
        self.assertEqual({"ok": "OK"}, kept["names"])
        self.assertEqual(400, self.call("POST", "/usage", {"days": []}, {"X-Device": "laptop"})[0])
        self.assertEqual(400, self.call("POST", "/usage", {"days": {}})[0])  # no X-Device
        self.assertEqual(400, self.call("GET", "/usage?since=last-week")[0])
        self.assertEqual(401, self.call("GET", "/usage", password=WRONG)[0])
        self.assertEqual(401, self.call("POST", "/usage", {"days": {}}, {"X-Device": "laptop"}, password=WRONG)[0])

    def test_a_day_holds_at_most_so_many_apps(self):
        today = self.day()
        with unittest.mock.patch.object(srv, "USAGE_MAX_KEYS", 3):
            srv.add_usage("many", "laptop", {"days": {today: {"apps": {f"a{i}": 1000 for i in range(5)}}}})
            srv.add_usage("many", "laptop", {"days": {today: {"apps": {"a9": 1000, "a0": 5000}}}})
            with srv.usage_lock:
                self.assertEqual({"a0": 5000, "a1": 1000, "a2": 1000}, srv.load_usage("many")["days"]["laptop"][today]["apps"])

    def test_screen_time_is_on_disk_and_old_days_go(self):
        today, old = self.day(), self.day(srv.EVENTS_KEEP_DAYS + 5)
        path = os.path.join(srv.args.data, "users", "kept", "usage.json")
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w") as f:  # as an earlier run left it, a day since aged out
            json.dump({"days": {"laptop": {old: {"apps": {"zen": 1000}, "sites": {}}}}, "names": {}}, f)
        with unittest.mock.patch.object(srv, "USAGE_WRITE_S", 0):
            srv.add_usage("kept", "laptop", {"days": {today: {"apps": {"zen": 42000}}}})
        with open(path) as f:
            on_disk = json.load(f)
        self.assertEqual({today: {"apps": {"zen": 42000}, "sites": {}}}, on_disk["days"]["laptop"])
        # Read in again after a restart.
        with srv.usage_lock:
            srv.usage.pop("kept")
        self.assertEqual(42000, srv.usage_since("kept", srv.date.min)["usage"]["laptop"][today]["apps"]["zen"])

    def test_screen_time_is_written_to_disk_before_it_counts_as_written(self):
        today = self.day()
        path = os.path.join(srv.args.data, "users", "synced", "usage.json")
        real_fsync = os.fsync
        synced = []
        with unittest.mock.patch.object(srv.os, "fsync", side_effect=lambda fd: (synced.append(fd), real_fsync(fd))):
            srv.add_usage("synced", "laptop", {"days": {today: {"apps": {"zen": 1000}}}})
        self.assertEqual(1, len(synced), "flushed to disk before the rename, as state.json is")
        # A write that fails stays to do: the next call tries again, whatever USAGE_WRITE_S says.
        with unittest.mock.patch.object(srv, "USAGE_WRITE_S", 0), \
                unittest.mock.patch.object(srv.os, "replace", side_effect=OSError(28, "No space left on device")):
            srv.add_usage("synced", "laptop", {"days": {today: {"apps": {"zen": 2000}}}})
        with open(path) as f:
            self.assertEqual(1000, json.load(f)["days"]["laptop"][today]["apps"]["zen"])
        with srv.usage_lock:
            self.assertIn("synced", srv.usage_dirty)
            srv.flush_usage("synced", now=True)
        with open(path) as f:
            self.assertEqual(2000, json.load(f)["days"]["laptop"][today]["apps"]["zen"])

    def user_file(self, user, name):
        return os.path.join(srv.args.data, "users", user, name)

    def restart_usage(self, user):
        """The server started again: what it knew is only what's on the disk."""
        with srv.usage_lock:
            for kept in (srv.usage, srv.months, srv.usage_written):
                kept.pop(user, None)
            srv.usage_dirty.discard(user)
            srv.months_dirty.discard(user)

    def at_noon(self, back=0):
        """Noon UTC of the day so many days back, in ms."""
        return int(srv.datetime.fromisoformat(self.day(back) + "T12:00:00+00:00").timestamp() * 1000)

    def test_a_days_hours_pickups_and_first_and_last_use_are_kept(self):
        today, noon = self.day(), self.at_noon()
        first = {"days": {today: {"apps": {"com.example.reader": 900000}, "hours": {"9": 600000, "13": 300000},
                                  "day": {"pickups": 12, "first": noon - 3000, "last": noon}}}}
        self.assertEqual(6, json.loads(self.call("POST", "/usage", first, {"X-Device": "phone-h"})[1])["grew"])
        # Later: one hour more, one less (a phone that lost its count), a first use later and one earlier.
        later = {"days": {today: {"hours": {"13": 900000, "9": 1000}, "day": {"pickups": 10, "first": noon - 1000, "last": noon + 5000}}}}
        self.assertEqual(2, json.loads(self.call("POST", "/usage", later, {"X-Device": "phone-h"})[1])["grew"])
        earlier = {"days": {today: {"day": {"first": noon - 9000}}}}
        self.assertEqual(1, json.loads(self.call("POST", "/usage", earlier, {"X-Device": "phone-h"})[1])["grew"])
        got = json.loads(self.call("GET", f"/usage?since={today}")[1])["usage"]["phone-h"][today]
        self.assertEqual({"apps": {"com.example.reader": 900000}, "sites": {}, "hours": {"9": 600000, "13": 900000},
                          "day": {"pickups": 12, "first": noon - 9000, "last": noon + 5000}}, got)
        # An older laptop's day has neither, as before.
        self.call("POST", "/usage", {"days": {today: {"apps": {"zen": 5000}}}}, {"X-Device": "laptop-h"})
        got = json.loads(self.call("GET", f"/usage?since={today}")[1])["usage"]["laptop-h"][today]
        self.assertEqual({"apps": {"zen": 5000}, "sites": {}}, got)

    def test_hours_and_figures_that_make_no_sense_are_skipped(self):
        today, noon = self.day(), self.at_noon()
        day_ms = 86400 * 1000
        most = srv.USAGE_HOUR_MAX_MS
        hours = {"24": 1000, "-1": 1000, "07": 1000, "7.0": 1000, "": 1000, "1": True, "2": -1, "3": most + 1, "4": 1.5,
                 "5": "1000", "6": float("nan"), "0": 1000, "23": most}
        weird = {"days": {today: {"hours": hours, "day": {"pickups": True, "first": noon - 3 * day_ms, "last": noon + 3 * day_ms, "more": 5}},
                          self.day(1): {"hours": [1000], "day": "busy"},
                          self.day(2): {"day": {"pickups": srv.USAGE_MAX_PICKUPS + 1, "first": float("nan"), "last": 1.5}},
                          self.day(srv.EVENTS_KEEP_DAYS + 1): {"hours": {"1": 1000}}}}
        self.assertEqual(2, srv.add_usage("oddhours", "phone", weird))
        with srv.usage_lock:
            self.assertEqual({today: {"apps": {}, "sites": {}, "hours": {"0": 1000, "23": most}}}, srv.load_usage("oddhours")["days"]["phone"])

    def test_hours_are_on_disk_where_a_server_from_before_them_leaves_them(self):
        # That server reads apps, sites and names out of usage.json and writes just those back, so
        # hours in it would have been gone five minutes after going back to it.
        today = self.day()
        srv.add_usage("back", "phone", {"days": {today: {"apps": {"com.example.reader": 1000}, "hours": {"9": 1000}, "day": {"pickups": 3}}}})
        with open(self.user_file("back", "usage.json")) as f:
            self.assertEqual({"days": {"phone": {today: {"apps": {"com.example.reader": 1000}, "sites": {}}}}, "names": {}}, json.load(f))
        with open(self.user_file("back", "hours.json")) as f:
            self.assertEqual({"days": {"phone": {today: {"hours": {"9": 1000}, "day": {"pickups": 3}}}}}, json.load(f))
        self.restart_usage("back")
        self.assertEqual({"apps": {"com.example.reader": 1000}, "sites": {}, "hours": {"9": 1000}, "day": {"pickups": 3}},
                         srv.usage_since("back", srv.date.min)["usage"]["phone"][today])

    def aged(self, user, days, names=None):
        """A usage.json from before months, with these days back from today in it: {back: use}."""
        os.makedirs(os.path.dirname(self.user_file(user, "x")), exist_ok=True)
        with open(self.user_file(user, "usage.json"), "w") as f:
            json.dump({"days": {"phone": {self.day(back): use for back, use in days.items()}}, "names": names or {}}, f)

    def test_a_day_that_ages_out_is_added_to_its_month(self):
        old = srv.EVENTS_KEEP_DAYS + 5
        self.aged("monthly", {old: {"apps": {"reader": 1000, "chat": 50}, "sites": {"example.org": 300}},
                              old + 1: {"apps": {"reader": 2000}, "sites": {}}}, {"reader": "Reader"})
        srv.add_usage("monthly", "phone", {"days": {self.day(): {"apps": {"reader": 42}}}})
        self.assertEqual([self.day()], list(srv.usage_since("monthly", srv.date.min)["usage"]["phone"]), "the days themselves are gone")
        self.restart_usage("monthly")
        got = srv.months_of("monthly")
        self.assertEqual({"reader": "Reader"}, got["names"])
        total = {}
        for month in got["months"]["phone"].values():
            for app, ms in month["apps"].items():
                total[app] = total.get(app, 0) + ms
        self.assertEqual({"reader": 3042, "chat": 50}, total, "those that aged out, and the day still kept")
        self.assertEqual(3, sum(m["days"] for m in got["months"]["phone"].values()))
        self.assertEqual(300, got["months"]["phone"][self.day(old)[:7]]["sites"]["example.org"])

    def test_months_are_given_whole(self):
        # A month part aged out and part still kept is one month, with nothing twice.
        day = srv.date.fromisoformat(self.day()).replace(day=1) - srv.timedelta(days=1)  # the last of a month
        name = f"{day:%Y-%m}"
        os.makedirs(os.path.dirname(self.user_file("whole", "x")), exist_ok=True)
        with open(self.user_file("whole", "months.json"), "w") as f:
            json.dump({"months": {"phone": {name: {"apps": {"reader": 100}, "sites": {}, "days": [1, 2]}}}}, f)
        with open(self.user_file("whole", "usage.json"), "w") as f:
            json.dump({"days": {"phone": {f"{name}-02": {"apps": {"reader": 7}, "sites": {}},  # added before, and still here
                                          f"{day}": {"apps": {"reader": 20, "chat": 5}, "sites": {}}}}, "names": {}}, f)
        self.assertEqual({name: {"apps": {"reader": 120, "chat": 5}, "sites": {}, "days": 3}}, srv.months_of("whole")["months"]["phone"])
        with srv.usage_lock:
            self.assertEqual([1, 2], srv.load_months("whole")["phone"][name]["days"], "a read adds nothing")

    def test_a_day_counts_once_in_its_month_whatever_breaks_in_between(self):
        old = srv.EVENTS_KEEP_DAYS + 5
        name = self.day(old)[:7]
        self.aged("once", {old: {"apps": {"reader": 1000}, "sites": {}}})
        today = {"days": {self.day(): {"apps": {"reader": 42}}}}
        real = os.replace

        def power_cut(src, dst):  # the month is on the disk, and usage.json never gets there
            if os.path.basename(dst) == "usage.json":
                raise OSError(5, "Input/output error")
            return real(src, dst)
        with unittest.mock.patch.object(srv.os, "replace", side_effect=power_cut):
            srv.add_usage("once", "phone", today)
        with open(self.user_file("once", "usage.json")) as f:
            self.assertIn(self.day(old), json.load(f)["days"]["phone"], "the day is still in the file")
        for _ in range(2):
            self.restart_usage("once")
            srv.add_usage("once", "phone", today)
            month = srv.months_of("once")["months"]["phone"][name]
            self.assertEqual(({"reader": 1000}, 1), (month["apps"], month["days"]))

    def test_a_day_stays_until_its_month_is_written(self):
        old = srv.EVENTS_KEEP_DAYS + 5
        name = self.day(old)[:7]
        self.aged("stuck", {old: {"apps": {"reader": 1000}, "sites": {}}})
        today = {"days": {self.day(): {"apps": {"reader": 42}}}}
        with unittest.mock.patch.object(srv.os, "replace", side_effect=OSError(28, "No space left on device")):
            srv.add_usage("stuck", "phone", today)
            self.assertIn(self.day(old), srv.usage_since("stuck", srv.date.min)["usage"]["phone"])
        srv.add_usage("stuck", "phone", today)
        self.assertEqual([self.day()], list(srv.usage_since("stuck", srv.date.min)["usage"]["phone"]))
        self.assertEqual({"apps": {"reader": 1000}, "sites": {}, "days": 1}, srv.months_of("stuck")["months"]["phone"][name])

    def test_a_month_keeps_its_largest_and_old_months_go_in_the_end(self):
        record = {}
        with unittest.mock.patch.object(srv, "MONTH_MAX_KEYS", 2), unittest.mock.patch.object(srv, "MONTHS_MAX", 3):
            for day in ("2026-01-01", "2026-01-02", "2026-02-01", "2026-03-01", "2026-04-01"):
                srv.add_to_months(record, "phone", day, {"apps": {"a": 5, "b": 9, "c": 7}, "sites": {}})
            srv.add_to_months(record, "gone", "2025-12-01", {"apps": {"a": 5}, "sites": {}})
            srv.trim_months(record)
        self.assertEqual({"phone": ["2026-02", "2026-03", "2026-04"]}, {d: list(m) for d, m in record.items()})
        self.assertEqual({"b": 9, "c": 7}, record["phone"]["2026-02"]["apps"])

    def test_months_over_the_network(self):
        today = self.day()
        self.call("POST", "/usage", {"days": {today: {"apps": {"zen": 5000}, "hours": {"1": 5000}}}, "names": {"zen": "Zen"}}, {"X-Device": "laptop-m"})
        self.call("POST", "/usage", {"days": {today: {"hours": {"1": 5000}}}}, {"X-Device": "laptop-n"})
        status, body, _ = self.call("GET", "/xrnrule/usage/months")
        self.assertEqual(200, status)
        self.assertEqual({today[:7]: {"apps": {"zen": 5000}, "sites": {}, "days": 1}}, json.loads(body)["months"]["laptop-m"])
        self.assertNotIn("laptop-n", json.loads(body)["months"], "hours alone are no month")
        self.assertEqual("Zen", json.loads(body)["names"]["zen"])
        self.assertEqual(401, self.call("GET", "/usage/months", password=WRONG)[0])

    def test_months_that_make_no_sense_are_left_out(self):
        os.makedirs(os.path.dirname(self.user_file("oddmonths", "x")), exist_ok=True)
        good = {"apps": {"a": 5, "b": True, "c": -1, "d": "5"}, "sites": [], "days": [3, 1, 3, 0, 32, True, "2"]}
        with open(self.user_file("oddmonths", "months.json"), "w") as f:
            json.dump({"months": {"phone": {"2026-01": good, "2026-13": good, "x": good, "2026-02": {"apps": {}}, "2026-03": 5}, "laptop": []}}, f)
        self.assertEqual({"phone": {"2026-01": {"apps": {"a": 5}, "sites": {}, "days": 2}}}, srv.months_of("oddmonths")["months"])

    def copies_of(self, user):
        folder = self.user_file(user, "copies")
        return {n: gzip.open(os.path.join(folder, n)).read().decode() for n in sorted(os.listdir(folder))}

    def test_the_first_write_of_a_day_keeps_a_copy_of_the_other_files_too(self):
        now, today = int(time.time() * 1000), self.day()
        stamp = f"{srv.datetime.now(srv.timezone.utc):%Y-%m-%d}"
        with unittest.mock.patch.object(srv, "USAGE_WRITE_S", 0), unittest.mock.patch.object(srv, "LIMITS_WRITE_S", 0):
            for n in (1, 2, 3):
                srv.add_events("copied", "phone", [{"t": "blocked", "at": now + n, "target": f"t{n}"}])
                srv.add_usage("copied", "phone", {"days": {today: {"apps": {"reader": n * 1000}, "hours": {"9": n * 1000}}}})
                srv.note_limits("copied", {"allowance": {"b1": {"phone": {"dayStartWall": now, "ms": n * 1000}}}})
        copies = self.copies_of("copied")
        self.assertEqual([f"{k}-{stamp}.{ext}.gz" for k, ext in (("events", "jsonl"), ("hours", "json"), ("limits", "json"), ("usage", "json"))],
                         list(copies))
        # What was there before the day's second write: there was nothing to keep before the first.
        self.assertEqual(["t1"], [json.loads(line)["target"] for line in copies[f"events-{stamp}.jsonl.gz"].splitlines()])
        self.assertEqual(1000, json.loads(copies[f"usage-{stamp}.json.gz"])["days"]["phone"][today]["apps"]["reader"])
        self.assertEqual({"9": 1000}, json.loads(copies[f"hours-{stamp}.json.gz"])["days"]["phone"][today]["hours"])
        self.assertEqual({str(now): 1000}, json.loads(copies[f"limits-{stamp}.json.gz"])["b1"]["phone"])

    def test_old_copies_go_by_kind_and_the_states_stay(self):
        folder = self.user_file("pruned", "copies")
        os.makedirs(folder)
        days = [f"2020-01-{d:02d}" for d in range(1, srv.BACKUP_DAYS + 5)]
        for day in days:
            open(os.path.join(folder, f"events-{day}.jsonl.gz"), "w").close()
        for name in ("usage-2020-01-01.json.gz", "events-2020-01-30.jsonl.gz.tmp", "note.txt"):
            open(os.path.join(folder, name), "w").close()
        for at in (1, 2):
            srv.add_events("pruned", "phone", [{"t": "blocked", "at": int(time.time() * 1000) + at, "target": "t"}])
        left = os.listdir(folder)
        self.assertEqual(srv.BACKUP_DAYS, len([n for n in left if n.startswith("events-")]))
        self.assertNotIn("events-2020-01-01.jsonl.gz", left)
        self.assertNotIn("events-2020-01-30.jsonl.gz.tmp", left, "a copy cut short by a power cut")
        self.assertIn("usage-2020-01-01.json.gz", left)
        self.assertIn("note.txt", left)
        # A server from before these keeps the last 14 names in backups/, whatever they are.
        self.assertFalse(os.path.exists(self.user_file("pruned", "backups")))

    def test_a_copy_that_cant_be_made_doesnt_stop_the_write(self):
        now = int(time.time() * 1000)
        srv.add_events("nocopy", "phone", [{"t": "blocked", "at": now, "target": "t1"}])
        with unittest.mock.patch.object(srv.gzip, "GzipFile", side_effect=OSError(28, "No space left on device")):
            self.assertEqual(1, srv.add_events("nocopy", "phone", [{"t": "blocked", "at": now + 1, "target": "t2"}]))
        with open(self.user_file("nocopy", "events.jsonl")) as f:
            self.assertEqual(2, len(f.readlines()))

    def test_an_unreadable_usage_file_is_kept_aside(self):
        today = self.day()
        folder = os.path.join(srv.args.data, "users", "garbled")
        os.makedirs(folder, exist_ok=True)
        with open(os.path.join(folder, "usage.json"), "w") as f:
            f.write('{"days": {"laptop": {')  # cut off by a power cut
        srv.add_usage("garbled", "laptop", {"days": {today: {"apps": {"zen": 1000}}}})
        aside = [n for n in os.listdir(folder) if n.startswith("usage.json.unreadable-")]
        self.assertEqual(1, len(aside))
        with open(os.path.join(folder, aside[0])) as f:
            self.assertEqual('{"days": {"laptop": {', f.read())

    def test_screen_time_still_in_memory_is_written_at_shutdown(self):
        today = self.day()
        path = os.path.join(srv.args.data, "users", "stopping", "usage.json")
        srv.add_usage("stopping", "laptop", {"days": {today: {"apps": {"zen": 1000}}}})
        srv.add_usage("stopping", "laptop", {"days": {today: {"apps": {"zen": 5000}}}})  # held back: written just now
        srv.flush_all_usage()
        with open(path) as f:
            self.assertEqual(5000, json.load(f)["days"]["laptop"][today]["apps"]["zen"])

    def test_screen_time_is_written_at_most_so_often(self):
        today = self.day()
        path = os.path.join(srv.args.data, "users", "often", "usage.json")
        srv.add_usage("often", "laptop", {"days": {today: {"apps": {"zen": 1000}}}})  # the first goes at once
        with open(path) as f:
            self.assertEqual(1000, json.load(f)["days"]["laptop"][today]["apps"]["zen"])
        srv.add_usage("often", "laptop", {"days": {today: {"apps": {"zen": 2000}}}})
        with open(path) as f:
            self.assertEqual(1000, json.load(f)["days"]["laptop"][today]["apps"]["zen"], "held back")
        with srv.usage_lock:
            srv.usage_written["often"] -= srv.USAGE_WRITE_S
        srv.usage_since("often", srv.date.min)  # a read writes what's held back once it may
        with open(path) as f:
            self.assertEqual(2000, json.load(f)["days"]["laptop"][today]["apps"]["zen"])

    def test_text_that_isnt_unicode_is_refused_and_screen_time_still_writes(self):
        # JSON can carry half of a UTF-16 pair as an escape ("\ud83d", an emoji cut in two), and
        # json.loads takes it, but no UTF-8 file or answer can hold it. In an app's name it made
        # every later write of usage.json fail, so screen time stayed in memory until a restart
        # lost it; in an event or the state, the log and the answers broke the same way.
        today = self.day()
        now = int(time.time() * 1000)
        half = "\ud83d"
        usage_file = os.path.join(srv.args.data, "users", "alex", "usage.json")
        with unittest.mock.patch.object(srv, "USAGE_WRITE_S", 0):
            refused = [
                self.call("POST", "/usage", {"days": {today: {"apps": {"half.app": 1000}}},
                                             "names": {"half.app": "Game " + half}}, {"X-Device": "laptop-9"}),
                self.call("POST", "/usage", {"days": {today: {"apps": {"half.app": 1000}}}, half: {}},
                          {"X-Device": "laptop-9"}),
                self.call("POST", "/events", {"events": [{"t": "blocked", "at": now, "name": half}]},
                          {"X-Device": "laptop-9"}),
                self.call("PUT", "/state", {"blocks": {"b" + half: {}}}, {"If-Match": "*"}),
            ]
            self.assertEqual([400] * 4, [r[0] for r in refused], [r[1] for r in refused])
            status, _, _ = self.call("POST", "/usage", {"days": {today: {"apps": {"half.app": 7000}}},
                                                        "names": {"half.app": "Game"}}, {"X-Device": "laptop-9"})
        self.assertEqual(200, status)
        with open(usage_file, encoding="utf-8") as f:
            kept = json.load(f)
        self.assertEqual(7000, kept["days"]["laptop-9"][today]["apps"]["half.app"], "written at once, as before")
        self.assertEqual("Game", kept["names"]["half.app"])
        self.assertEqual(200, self.call("GET", f"/usage?since={today}")[0])
        _, body, _ = self.call("GET", f"/events?since={now - 1000}")
        self.assertNotIn("laptop-9", body)
        self.assertEqual(200, self.call("GET", "/state")[0])

    def test_a_rule_changed_and_a_try_while_watching_are_kept_as_events(self):
        now = int(time.time() * 1000) - 40 * 86400 * 1000  # days the other tests don't look at
        sent = [{"t": "rule", "at": now, "block": "b1", "name": "Social", "what": what} for what in sorted(srv.RULE_CHANGES)]
        sent[0]["ms"] = 86400000
        sent.append({"t": "would", "at": now, "block": "b1", "target": "example.org"})
        status, body, _ = self.call("POST", "/events", {"events": sent}, {"X-Device": "phone-r"})
        # Nine changes of one block in one moment are nine events, and a resend adds none.
        self.assertEqual((200, 10), (status, json.loads(body)["added"]))
        self.assertEqual(0, json.loads(self.call("POST", "/events", {"events": sent}, {"X-Device": "phone-r"})[1])["added"])
        got = [e for e in json.loads(self.call("GET", f"/events?since={now}")[1])["events"] if e["d"] == "phone-r"]
        self.assertEqual([{"d": "phone-r", **e} for e in sent], got)

    def test_a_rule_event_that_says_nothing_known_is_dropped(self):
        now = int(time.time() * 1000)
        good = {"t": "rule", "at": now, "block": "b1", "what": "off"}
        bad = [{**good, "what": "vanish"}, {**good, "what": ["off"]}, {**good, "what": None}, {**good, "block": ""}, {**good, "block": 5},
               {"t": "would", "at": now, "block": "b1"}, {"t": "would", "at": now, "target": "example.org"}, {**good, "at": True}]
        self.assertEqual(0, srv.add_events("oddrules", "phone", bad))
        self.assertEqual(1, srv.add_events("oddrules", "phone", [{**good, "ms": True, "start": float("nan"), "extra": 1}]))
        # What isn't a rule change carries no "what".
        self.assertEqual(1, srv.add_events("oddrules", "phone", [{"t": "habit", "at": now, "block": "b1", "what": "off"}]))
        with srv.events_lock:
            self.assertEqual([{"d": "phone", **good}, {"d": "phone", "t": "habit", "at": now, "block": "b1"}], srv.load_events("oddrules"))

    def test_an_event_whose_type_is_no_string_is_dropped_not_a_dropped_connection(self):
        # A list or an object can't be looked up in the set of types: TypeError, no answer at all.
        day_ago = int(time.time() * 1000) - 86400 * 1000  # out of the other tests' way
        batch = {"events": [{"t": [], "at": day_ago}, {"t": {"a": 1}, "at": day_ago}, {"t": "break", "at": day_ago, "ms": 1000}]}
        status, body, _ = self.call("POST", "/events", batch, {"X-Device": "phone"})
        self.assertEqual((200, 1), (status, json.loads(body)["added"]))

    def test_an_event_stamped_far_ahead_of_the_clock_is_refused(self):
        # One would never age out, and xrnhub would count it among today's every day.
        now = int(time.time() * 1000)
        batch = {"events": [
            {"t": "blocked", "at": now + 3600 * 1000, "target": "hour-fast.example"},  # a clock an hour fast
            {"t": "blocked", "at": now + 2 * 86400 * 1000, "target": "days-ahead.example"},
            {"t": "blocked", "at": 10**20, "target": "no-time.example"},
        ]}
        self.assertEqual(1, srv.add_events("ahead", "phone", batch["events"]))  # as POST /events does
        with srv.events_lock:
            self.assertEqual(["hour-fast.example"], [e["target"] for e in srv.load_events("ahead")])
        # One kept before this rule goes when the log is next read in, and the file with it.
        path = os.path.join(srv.args.data, "users", "earlier", "events.jsonl")
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w") as f:
            for at, target in ((10**20, "no-time.example"), (now - 1000, "real.example")):
                f.write(json.dumps({"d": "phone", "t": "blocked", "at": at, "target": target}) + "\n")
        with srv.events_lock:
            srv.events.pop("earlier", None)
            self.assertEqual(["real.example"], [e["target"] for e in srv.load_events("earlier")])
        with open(path) as f:
            self.assertNotIn("no-time.example", f.read())

    def test_a_user_keeps_at_most_so_many_events_the_newest(self):
        # A device could send 8 MB of events a batch, and every one was kept, on disk and in memory.
        now = int(time.time() * 1000)
        def batch(first, n):
            return [{"t": "blocked", "at": now - 10**6 + i, "target": f"t{i}"} for i in range(first, first + n)]
        path = os.path.join(srv.args.data, "users", "busy", "events.jsonl")
        def on_disk():
            with open(path) as f:
                return [json.loads(line)["target"] for line in f]
        with unittest.mock.patch.object(srv, "EVENTS_MAX", 10, create=True):
            self.assertEqual(8, srv.add_events("busy", "phone", batch(0, 8)))
            self.assertEqual(5, srv.add_events("busy", "phone", batch(8, 5)))  # 13: down to the newest 9
            with srv.events_lock:
                kept = [e["target"] for e in srv.load_events("busy")]
            self.assertEqual([f"t{i}" for i in range(4, 13)], kept)
            self.assertEqual(kept, on_disk())
            # A log kept before the limit is held to it once it's read in again.
            with open(path, "a") as f:
                for e in batch(13, 5):
                    f.write(json.dumps({"d": "phone", **e}) + "\n")
            with srv.events_lock:
                srv.events.pop("busy")
                self.assertEqual([f"t{i}" for i in range(8, 18)], [e["target"] for e in srv.load_events("busy")])
            self.assertEqual([f"t{i}" for i in range(8, 18)], on_disk())

    def events_file(self, user):
        return os.path.join(srv.args.data, "users", user, "events.jsonl")

    def restart_events(self):
        with srv.events_lock:
            srv.events.clear()
            srv.event_keys.clear()

    def test_an_events_file_with_bytes_that_arent_utf8_still_answers(self):
        # A power cut in the middle of an append can leave half of "ạ", and a line can be anything
        # at all. Reading the log threw on the first, and every /events request went unanswered.
        now = int(time.time() * 1000)
        self.assertEqual(1, srv.add_events("torn", "phone", [{"t": "blocked", "at": now - 10, "target": "a.com", "name": "Mạng"}]))
        with open(self.events_file("torn"), "ab") as f:
            f.write("ạ".encode()[:2] + b"\n" + b'[1, 2]\n{"t": "blocked", "at": "soon"}\n')
        self.restart_events()
        with srv.events_lock:
            self.assertEqual(["a.com"], [e.get("target") for e in srv.load_events("torn")])
        self.assertEqual(1, srv.add_events("torn", "laptop", [{"t": "habit", "at": now}]))

    def test_an_event_line_cut_short_doesnt_take_the_next_one_with_it(self):
        # The next append went on the end of the cut line, and both were lost at the next start.
        now = int(time.time() * 1000)
        srv.add_events("cut", "phone", [{"t": "blocked", "at": now - 10, "target": "a.com"}])
        with open(self.events_file("cut"), "ab") as f:
            f.write(b'{"d":"phone","t":"blo')
        self.restart_events()
        self.assertEqual(1, srv.add_events("cut", "laptop", [{"t": "habit", "at": now, "block": "b1"}]))
        self.restart_events()
        with srv.events_lock:
            self.assertEqual([("phone", "blocked"), ("laptop", "habit")], [(e["d"], e["t"]) for e in srv.load_events("cut")])

    def test_events_ageing_out_rewrite_the_log_at_most_once_a_day(self):
        # One more event passing 120 days old wrote the whole log out again: about once for every
        # event logged, a hundred times a day for a megabyte each.
        day_s = 86400
        now_s = time.time()
        cutoff = int((now_s - srv.EVENTS_KEEP_DAYS * day_s) * 1000)
        srv.add_events("aging", "phone", [{"t": "blocked", "at": cutoff + i * 60_000, "target": f"t{i}"} for i in range(1, 30)])
        with unittest.mock.patch.object(srv, "rewrite_events", wraps=srv.rewrite_events) as rewrites:
            for minutes in range(1, 20):  # each minute one more of them passes 120 days old
                with unittest.mock.patch.object(srv.time, "time", return_value=now_s + minutes * 60):
                    with srv.events_lock:
                        srv.load_events("aging")
                    # Meanwhile what's past 120 days isn't read back.
                    self.assertEqual(f"t{minutes}", srv.events_since("aging", 0)[0]["target"])
            self.assertEqual(0, rewrites.call_count)
            with unittest.mock.patch.object(srv.time, "time", return_value=now_s + day_s + 600), \
                    unittest.mock.patch.object(srv.os, "fsync", wraps=os.fsync) as synced:
                with srv.events_lock:
                    srv.load_events("aging")
            self.assertEqual(1, rewrites.call_count)
            self.assertEqual(2, synced.call_count, "the day's copy, and the log before it replaces the old one")

    def test_a_batch_doesnt_go_over_the_whole_log_again(self):
        # The set of every stored event's key, up to 50,000, was built anew for each POST /events.
        now = int(time.time() * 1000)
        srv.add_events("long", "phone", [{"t": "blocked", "at": now - 10**6 + i, "target": f"t{i}"} for i in range(500)])
        with unittest.mock.patch.object(srv, "event_key", wraps=srv.event_key) as keyed:
            self.assertEqual(1, srv.add_events("long", "phone", [{"t": "blocked", "at": now, "target": "new"}]))
            self.assertLess(keyed.call_count, 10)
        # Still each one once, after the log is cut down to its newest as well.
        self.assertEqual(0, srv.add_events("long", "phone", [{"t": "blocked", "at": now, "target": "new"}]))
        with unittest.mock.patch.object(srv, "EVENTS_MAX", 100):
            srv.add_events("long", "phone", [{"t": "blocked", "at": now - 1, "target": "newer"}])
            with srv.events_lock:
                self.assertEqual(90, len(srv.load_events("long")))
            self.assertEqual(0, srv.add_events("long", "phone", [{"t": "blocked", "at": now - 1, "target": "newer"}]))
            self.assertEqual(1, srv.add_events("long", "phone", [{"t": "blocked", "at": now - 10**6, "target": "t0"}]))

    def test_a_page_on_another_site_cant_write_with_the_browsers_password(self):
        # A browser sends the password it was once given with a form another site posts here,
        # and a text/plain form body can be JSON.
        now = int(time.time() * 1000)
        forged = {"events": [{"t": "blocked", "at": now, "target": "forged.example"}]}
        def post(path, body, headers):
            return self.call("POST", path, body, {"Content-Type": "text/plain", "X-Device": "x", **headers})[0]
        for elsewhere in ({"Sec-Fetch-Site": "cross-site", "Origin": "https://evil.example"},
                          {"Sec-Fetch-Site": "same-site", "Origin": "https://other.homeserver.example"},
                          {"Origin": "https://evil.example"}):  # a browser from before Sec-Fetch-Site
            self.assertEqual(403, post("/events", forged, elsewhere), elsewhere)
            self.assertEqual(403, post("/session", None, elsewhere), elsewhere)
        self.assertNotIn("forged.example", self.call("GET", f"/events?since={now - 1000}")[1])
        # Reads, this host's own pages (behind the proxy too), the extensions and the devices still do.
        self.assertEqual(200, self.call("GET", "/state", headers={"Sec-Fetch-Site": "cross-site"})[0])
        empty = {"events": []}
        for ours in ({"Sec-Fetch-Site": "same-origin", "Origin": "https://homeserver.example"},
                     {"Origin": f"http://127.0.0.1:{self.httpd.server_address[1]}"},
                     {"Origin": "https://HomeServer.example", "X-Forwarded-Host": "homeserver.example:443"},
                     {"Sec-Fetch-Site": "cross-site", "Origin": "chrome-extension://abcdefghijklmnop"},
                     {"Sec-Fetch-Site": "cross-site", "Origin": "moz-extension://8c2f5e7a-0000-4000-8000-000000000000"},
                     {"Sec-Fetch-Site": "none"},
                     {}):
            self.assertEqual(200, post("/events", empty, ours), ours)

    def web(self, method, path, cookie=None, client=True, auth=None):
        """A request as the web pages make it: no password, the login cookie and X-Xrn-Client."""
        conn = http.client.HTTPConnection("127.0.0.1", self.httpd.server_address[1], timeout=10)
        headers = {}
        if cookie:
            headers["Cookie"] = f"other=1; {srv.logins.cookie}={cookie}"
        if client:
            headers["X-Xrn-Client"] = "web"
        if auth:
            headers["Authorization"] = "Basic " + base64.b64encode(auth.encode()).decode()
        conn.request(method, path, headers=headers)
        res = conn.getresponse()
        res.read()
        conn.close()
        return res.status, res.getheader("Set-Cookie") or ""

    def sign_in(self):
        status, set_cookie = self.web("POST", "/xrnrule/session", auth="alex:secret")
        self.assertEqual(200, status)
        return set_cookie.split(";")[0].partition("=")[2]

    def test_a_password_signs_the_web_pages_in_with_a_cookie_scripts_cannot_read(self):
        status, set_cookie = self.web("POST", "/xrnrule/session", auth="alex:secret")
        self.assertEqual(200, status)
        for flag in ("HttpOnly", "Secure", "SameSite=Strict", "Path=/", f"Max-Age={srv.SESSION_S}"):
            self.assertIn(flag, set_cookie)
        cookie = set_cookie.split(";")[0].partition("=")[2]
        self.assertEqual(200, self.web("GET", "/xrnrule/state", cookie)[0])
        self.assertEqual(200, self.web("GET", "/devices", cookie)[0])
        # Without the header another site's page can't add, the cookie is worth nothing.
        self.assertEqual(401, self.web("GET", "/state", cookie, client=False)[0])
        # A cookie can't make itself a new one, and a wrong password makes none.
        self.assertEqual(401, self.web("POST", "/session", cookie)[0])
        self.assertEqual((401, ""), self.web("POST", "/session", auth="alex:nope"))
        status, set_cookie = self.web("DELETE", "/session", cookie)
        self.assertEqual(200, status)
        self.assertIn("Max-Age=0", set_cookie)

    def test_a_forged_expired_or_old_password_cookie_is_refused(self):
        cookie = self.sign_in()
        who, expires, mac = cookie.split(".")
        other = base64.urlsafe_b64encode(b"admin").decode().rstrip("=")
        for bad in (f"{other}.{expires}.{mac}", f"{who}.{int(expires) + 1}.{mac}", f"{who}.{expires}.{'0' * 64}",
                    "garbage", "", f"{who}.{expires}", "%%%.1.2"):
            self.assertEqual(401, self.web("GET", "/state", bad)[0], bad)
        body = f"{who}.{int(time.time()) - 1}"
        self.assertEqual(401, self.web("GET", "/state", f"{body}.{srv.logins.session_mac(body, srv.logins.password_tag('alex'))}")[0])
        # A new password ends the sessions made with the old one.
        import bcrypt
        with open(srv.args.users) as f:
            old = f.read()
        try:
            with open(srv.args.users, "w") as f:
                f.write("alex:" + bcrypt.hashpw(b"secret", bcrypt.gensalt(4)).decode() + "\n")
            self.assertEqual(401, self.web("GET", "/state", cookie)[0])
        finally:
            with open(srv.args.users, "w") as f:
                f.write(old)
        self.assertEqual(200, self.web("GET", "/state", cookie)[0])

    def a_cookie(self, expires):
        """A login cookie as make_session makes it, running out at [expires]: two made in the same
        second are the same cookie."""
        who = base64.urlsafe_b64encode(b"alex").decode().rstrip("=")
        body = f"{who}.{expires}"
        return f"{body}.{srv.logins.session_mac(body, srv.logins.password_tag('alex'))}"

    def shared_list(self):
        """signed-out.json beside the users file: what every server that takes the cookie reads."""
        return os.path.join(os.path.dirname(srv.args.users), "signed-out.json")

    def read_list(self):
        try:
            with open(self.shared_list(), encoding="utf-8") as f:
                return json.load(f)
        except FileNotFoundError:
            return {}

    def write_list(self, doc):
        """The shared list as another server (the hub) writes it: a new file in the old one's place."""
        with open(self.shared_list() + ".test", "w", encoding="utf-8") as f:
            f.write(doc if isinstance(doc, str) else json.dumps(doc))
        os.replace(self.shared_list() + ".test", self.shared_list())

    @staticmethod
    def hash_of(cookie):
        return hashlib.sha256(cookie.encode()).hexdigest()

    def test_a_cookie_signed_out_on_another_server_is_refused_here(self):
        # Signing out of xrnhub ended the cookie there only: a copy of it went on opening the
        # blocks for the rest of its 30 days.
        expires = int(time.time()) + 8000
        cookie = self.a_cookie(expires)
        self.assertEqual(200, self.web("GET", "/state", cookie)[0])
        self.write_list({**self.read_list(), self.hash_of(cookie): expires})
        self.assertEqual(401, self.web("GET", "/state", cookie)[0])
        self.assertEqual(401, self.web("GET", "/devices", cookie)[0])
        self.assertEqual(200, self.call("GET", "/state")[0])  # a password still signs in

    def test_signing_out_ends_the_cookie_here_and_on_every_other_server(self):
        # DELETE /session only told the browser to drop its cookie: a copy of it (another browser,
        # a stolen one) went on signing in, here and on the hub, habits and songs pages.
        expires = int(time.time()) + 8100
        mine, other = self.a_cookie(expires), self.a_cookie(expires + 1)
        self.assertEqual(200, self.web("DELETE", "/xrnrule/session", mine)[0])
        self.assertEqual(401, self.web("GET", "/state", mine)[0])
        self.assertEqual(200, self.web("GET", "/state", other)[0])
        self.assertEqual(expires, self.read_list()[self.hash_of(mine)])
        self.assertEqual(0o600, os.stat(self.shared_list()).st_mode & 0o777)
        # A sign-out with no session of ours puts nothing on the list.
        before = self.read_list()
        for cookie in ("junk", self.a_cookie(int(time.time()) - 5), None):
            self.assertEqual(200, self.web("DELETE", "/session", cookie)[0])
        self.assertEqual(before, self.read_list())

    def test_a_missing_or_broken_list_breaks_no_sign_in(self):
        gone, live = self.a_cookie(int(time.time()) + 8200), self.a_cookie(int(time.time()) + 8300)
        srv.logins.end_session(f"{srv.logins.cookie}={gone}")
        self.write_list("{half a file")
        with unittest.mock.patch.object(sys, "stderr", io.StringIO()) as said:
            for _ in range(3):
                self.assertEqual(200, self.web("GET", "/state", live)[0])
                # The list read before the file broke still holds.
                self.assertEqual(401, self.web("GET", "/state", gone)[0])
            self.assertEqual(200, self.call("GET", "/state")[0])
            self.assertEqual(200, self.web("POST", "/session", auth="alex:secret")[0])
        self.assertEqual(1, said.getvalue().count("signed-out.json"), said.getvalue())  # one line, not one a request
        os.remove(self.shared_list())
        self.assertEqual(200, self.web("GET", "/state", live)[0])
        self.assertEqual(200, self.call("GET", "/state")[0])
        self.assertEqual(200, self.web("POST", "/session", auth="alex:secret")[0])

    def test_a_new_session_is_never_one_signed_out(self):
        # A cookie is made from the name, the second it runs out and the password, so a sign-in in
        # the second of a sign-out (here or on another server) was handed the cookie just ended.
        clock = unittest.mock.Mock()
        clock.time.return_value = 1_900_000_100.5
        with unittest.mock.patch.object(srv, "time", clock):
            first = srv.logins.make_session("alex")
            self.assertEqual("alex", srv.logins.end_session(f"{srv.logins.cookie}={first}"))
            again = srv.logins.make_session("alex")
            self.assertEqual(int(first.split(".")[1]) + 1, int(again.split(".")[1]))
            self.assertEqual("alex", srv.logins.check_session(f"{srv.logins.cookie}={again}"))
            # Signed out by the hub instead, the next one is new again.
            self.write_list({**self.read_list(), self.hash_of(again): int(again.split(".")[1])})
            third = srv.logins.make_session("alex")
            self.assertNotIn(third, (first, again))
            self.assertEqual("alex", srv.logins.check_session(f"{srv.logins.cookie}={third}"))

    def test_servers_signing_out_at_once_keep_every_sign_out(self):
        # The servers share one file: written without a lock, of two signing out together, one
        # would undo the other.
        go = os.path.join(self.tmp.name, "go")
        script = ("import importlib.util, os, sys, time\n"
                  "spec = importlib.util.spec_from_file_location('other', sys.argv[1])\n"
                  "m = importlib.util.module_from_spec(spec)\n"
                  "spec.loader.exec_module(m)\n"
                  "listed = m.SharedLogin(sys.argv[2], 'other').signed_out\n"
                  "while not os.path.exists(sys.argv[4]): time.sleep(0.001)\n"
                  "for i in range(30): listed.add({f'{sys.argv[3]}-{i}': 4000000000})\n")
        others = [subprocess.Popen([sys.executable, "-c", script, os.path.join(HERE, "xrnrule-sync.py"),
                                    srv.args.users, f"server{n}", go]) for n in range(3)]
        time.sleep(0.3)
        open(go, "w").close()

        def here(n):
            for i in range(30):
                srv.logins.signed_out.add({f"here{n}-{i}": 4_000_000_000})

        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            list(pool.map(here, range(2)))
        for other in others:
            self.assertEqual(0, other.wait(timeout=60))
        os.remove(go)
        listed = self.read_list()
        for who in ("server0", "server1", "server2", "here0", "here1"):
            self.assertEqual(30, sum(f"{who}-{i}" in listed for i in range(30)), who)
        self.write_list({k: v for k, v in listed.items() if v != 4_000_000_000})

    def test_a_sign_out_drops_the_ones_that_have_run_out(self):
        self.write_list({"a" * 64: int(time.time()) - 5, "b" * 64: int(time.time()) + 600})
        mine = self.a_cookie(int(time.time()) + 8400)
        srv.logins.end_session(f"{srv.logins.cookie}={mine}")
        listed = self.read_list()
        self.assertNotIn("a" * 64, listed)
        self.assertIn("b" * 64, listed)
        self.assertIn(self.hash_of(mine), listed)

    def test_a_cookie_that_isnt_ascii_is_refused_not_a_crash(self):
        who, expires, mac = self.sign_in().split(".")
        conn = http.client.HTTPConnection("127.0.0.1", self.httpd.server_address[1], timeout=10)
        conn.putrequest("GET", "/state")
        conn.putheader("X-Xrn-Client", "web")
        conn.putheader("Cookie", f"{srv.logins.cookie}={who}.{expires}.{mac[:-1]}".encode() + b"\xe9")
        conn.endheaders()
        with conn.getresponse() as r:  # no answer at all raises here
            self.assertEqual(401, r.status)
        conn.close()

    # ---- icons: the logos the pages show ----------------------------------------------------

    PNG = b"\x89PNG\r\n\x1a\n" + bytes(16) + b"a tiny made-up logo"

    def raw(self, method, path, data=None, headers=None, login="alex:secret"):
        """A request with [data] as it is (no JSON): (status, body bytes, headers)."""
        req = urllib.request.Request(self.base + path, method=method, data=data)
        if login:
            req.add_header("Authorization", "Basic " + base64.b64encode(login.encode()).decode())
        for k, v in (headers or {}).items():
            req.add_header(k, v)
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status, r.read(), r.headers
        except urllib.error.HTTPError as e:
            return e.code, e.read(), e.headers

    @staticmethod
    def quoted(key):
        return urllib.parse.quote(key, safe="")

    def icons_folder(self, user="alex"):
        return os.path.join(srv.args.data, "users", user, "icons")

    def test_an_icon_sent_is_listed_and_served_as_the_image_it_is(self):
        key = "app:com.example.chat"
        self.assertEqual(204, self.raw("PUT", f"/xrnrule/icons/{self.quoted(key)}", self.PNG, {"X-Device": "phone"})[0])
        status, body, _ = self.raw("GET", "/xrnrule/icons")
        self.assertEqual(200, status)
        listed = json.loads(body)
        self.assertEqual(hashlib.sha256(self.PNG).hexdigest()[:12], listed[key])
        for path in (f"/xrnrule/icons/{self.quoted(key)}", f"/icons/{key}"):  # with and without the prefix, the ':' as is
            status, body, h = self.raw("GET", path)
            self.assertEqual((200, self.PNG), (status, body), path)
            self.assertEqual("image/png", h["Content-Type"])
            self.assertEqual("nosniff", h["X-Content-Type-Options"])
            self.assertEqual("same-origin", h["Cross-Origin-Resource-Policy"])
            self.assertEqual("private, max-age=86400", h["Cache-Control"])
            self.assertEqual(f'"{listed[key]}"', h["ETag"])
            self.assertIn("sandbox", h["Content-Security-Policy"])
        self.assertEqual(304, self.raw("GET", f"/icons/{self.quoted(key)}", headers={"If-None-Match": f'"{listed[key]}"'})[0])
        # Sent again, changed: the new one, under the same key.
        changed = self.PNG + b" v2"
        self.assertEqual(204, self.raw("PUT", f"/icons/{self.quoted(key)}", changed)[0])
        self.assertEqual(changed, self.raw("GET", f"/icons/{self.quoted(key)}")[1])
        self.assertEqual(hashlib.sha256(changed).hexdigest()[:12], json.loads(self.raw("GET", "/icons")[1])[key])
        # A laptop app's id may have a space or a plus in it.
        for other in ("desk:Some App+", "site:news.example.org"):
            self.assertEqual(204, self.raw("PUT", f"/icons/{self.quoted(other)}", self.PNG)[0], other)
            self.assertEqual(200, self.raw("GET", f"/icons/{self.quoted(other)}")[0], other)

    def test_head_of_an_icon_is_its_headers(self):
        self.raw("PUT", "/icons/site%3Ahead.example", self.PNG)
        with socket.create_connection(("127.0.0.1", self.httpd.server_address[1]), timeout=10) as s:
            s.sendall(b"HEAD /icons/site%3Ahead.example HTTP/1.1\r\nHost: x\r\nConnection: close\r\n" + self.LOGIN + b"\r\n")
            answer = b"".join(iter(lambda: s.recv(4096), b""))
        self.assertRegex(answer, rb"^HTTP/1\.[01] 200 ")
        self.assertIn(b"Content-Type: image/png", answer)
        self.assertTrue(answer.endswith(b"\r\n\r\n"))

    def test_every_answer_says_the_connection_closes_as_it_does(self):
        # The server closes each connection after its answer but didn't say so. Java's HttpClient,
        # the laptop daemon's, kept such a connection for its next request, and a PUT it sent down
        # one this side had closed was lost: an icon pass ended part way.
        self.raw("PUT", "/icons/site%3Aclose.example", self.PNG)
        sent = {
            "a page": b"GET /health HTTP/1.1\r\nHost: x\r\n\r\n",
            "a PUT": b"PUT /icons/site%3Aclose.example HTTP/1.1\r\nHost: x\r\n" + self.LOGIN +
                     b"Content-Length: " + str(len(self.PNG)).encode() + b"\r\n\r\n" + self.PNG,
            "an icon": b"GET /icons/site%3Aclose.example HTTP/1.1\r\nHost: x\r\n" + self.LOGIN + b"\r\n",
            "an icon's 304": b"GET /icons/site%3Aclose.example HTTP/1.1\r\nHost: x\r\n" + self.LOGIN +
                             b'If-None-Match: "' + hashlib.sha256(self.PNG).hexdigest()[:12].encode() + b'"\r\n\r\n',
            "http.server's own error": b"BREW / HTTP/1.1\r\nHost: x\r\n\r\n",  # it says so itself: once
        }
        for what, request in sent.items():
            with socket.create_connection(("127.0.0.1", self.httpd.server_address[1]), timeout=10) as s:
                s.sendall(request)
                answer = b"".join(iter(lambda: s.recv(4096), b""))
            head = answer.split(b"\r\n\r\n", 1)[0].lower()
            self.assertRegex(head, rb"^http/1\.[01] [2-5]\d\d ", what)
            self.assertEqual(1, head.count(b"\r\nconnection:"), what)
            self.assertIn(b"\r\nconnection: close\r\n", head + b"\r\n", what)

    def test_an_icon_the_server_hasnt_got_is_a_404_left_out_of_the_log(self):
        # The pages ask for every target's logo; xrnhub's log page counts each 404 as a warning.
        with unittest.mock.patch("sys.stderr", new_callable=io.StringIO) as log:
            status, _, h = self.raw("GET", "/icons/site%3Anever-sent.example")
            self.assertEqual(404, status)
            self.assertEqual("same-origin", h["Cross-Origin-Resource-Policy"])
            self.assertEqual(404, self.raw("GET", "/nothing-here")[0])  # any other 404 still is
            time.sleep(0.1)
        self.assertNotIn("never-sent", log.getvalue())
        self.assertIn("/nothing-here", log.getvalue())

    def test_every_raster_kind_is_taken_and_served_by_its_first_bytes(self):
        kinds = {
            "image/png": self.PNG,
            "image/jpeg": b"\xff\xd8\xff\xe0" + bytes(20),
            "image/gif": b"GIF89a" + bytes(20),
            "image/webp": b"RIFF\x10\x00\x00\x00WEBPVP8 " + bytes(20),
            "image/x-icon": b"\x00\x00\x01\x00\x01\x00" + bytes(20),
        }
        for ctype, data in kinds.items():
            key = f"site:{ctype.split('/')[1]}.example"
            # Whatever the device says it is: the type comes from the bytes.
            self.assertEqual(204, self.raw("PUT", f"/icons/{self.quoted(key)}", data, {"Content-Type": "text/html"})[0], ctype)
            status, body, h = self.raw("GET", f"/icons/{self.quoted(key)}")
            self.assertEqual((200, data, ctype), (status, body, h["Content-Type"]))

    def test_svg_html_and_anything_else_but_a_raster_is_refused(self):
        # Served from the status page's origin, an SVG or HTML "icon" could run script there.
        for bad in (b'<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>',
                    b'<?xml version="1.0"?><svg/>',
                    b"<!doctype html><script>alert(1)</script>",
                    b"\xef\xbb\xbf<svg/>",  # behind a byte-order mark
                    b"  <svg/>",
                    b"\x89PN" + b"G" * 20,  # PNG's start, cut
                    b"GIF8<script>",
                    b"RIFF\x00\x00\x00\x00AVI LIST",
                    b"just text"):
            status, _, _ = self.raw("PUT", "/icons/site%3Abad.example", bad)
            self.assertEqual(400, status, bad)
        self.assertNotIn("site:bad.example", json.loads(self.raw("GET", "/icons")[1]))
        self.assertEqual(404, self.raw("GET", "/icons/site%3Abad.example")[0])

    def test_an_icon_over_64_kb_is_refused(self):
        exact = self.PNG + bytes(srv.ICON_MAX - len(self.PNG))
        self.assertEqual(204, self.raw("PUT", "/icons/site%3Aexact.example", exact)[0])
        self.assertEqual(413, self.raw("PUT", "/icons/site%3Abig.example", exact + b"x")[0])
        self.assertEqual(413, self.raw("PUT", "/icons/site%3Abig.example", b"")[0])  # nothing at all
        # Nor unpacked past it.
        bomb = gzip.compress(exact + bytes(srv.ICON_MAX))
        self.assertEqual(413, self.raw("PUT", "/icons/site%3Abig.example", bomb, {"Content-Encoding": "gzip"})[0])
        self.assertNotIn("site:big.example", json.loads(self.raw("GET", "/icons")[1]))

    def files_in_data(self):
        return {os.path.relpath(os.path.join(d, f), srv.args.data) for d, _, fs in os.walk(srv.args.data) for f in fs}

    def test_a_key_that_isnt_one_is_refused_and_never_a_path(self):
        before = self.files_in_data()
        bad_keys = ["../state.json", "..%2F..%2Fusers%2Falex%2Fstate.json", "%2e%2e%2fstate.json", "site:Reddit.com",
                    "site:reddit.com%2F..%2F..%2Fstate.json", "site:a%00b", "site:a%2Fb", "web:reddit.com", "app:a%20b",
                    "app:com.x%2F..", "desk:", "desk:a%0Ab", "site:" + "a" * 254, "app:" + "a" * 201, "site:%E2%80%AEx.com",
                    "state.json", "", "%"]
        for key in bad_keys:
            self.assertEqual(400, self.raw("PUT", f"/icons/{key}", self.PNG)[0], key)
            self.assertIn(self.raw("GET", f"/icons/{key}")[0], (400, 404), key)
        # A slash that isn't encoded is a path, which no key is.
        self.assertEqual(400, self.raw("PUT", "/icons/site:a.example/../../state.json", self.PNG)[0])
        listed = json.loads(self.raw("GET", "/icons")[1])
        self.assertFalse([k for k in listed if not srv.ICON_KEY.fullmatch(k)], listed)
        self.assertEqual(set(), self.files_in_data() - before, "nothing written anywhere")

    def test_icons_need_the_login(self):
        self.raw("PUT", "/icons/site%3Aprivate.example", self.PNG)
        guesser = {"X-Forwarded-For": "203.0.113.90"}  # its wrong passwords counted apart from the other tests'
        for method, path, data in (("GET", "/icons", None), ("GET", "/icons/site%3Aprivate.example", None),
                                   ("PUT", "/icons/site%3Anew.example", self.PNG)):
            self.assertEqual(401, self.raw(method, path, data, guesser, login=None)[0], (method, path))
            self.assertEqual(401, self.raw(method, path, data, guesser, login="alex:nope")[0], (method, path))
        self.assertNotIn("site:new.example", json.loads(self.raw("GET", "/icons")[1]))

    def test_the_status_pages_images_sign_in_with_the_cookie_alone(self):
        # An <img> can't add X-Xrn-Client: the page's images carry the login cookie and nothing else.
        self.raw("PUT", "/icons/site%3Acookie.example", self.PNG)
        cookie = self.sign_in()
        jar = {"Cookie": f"{srv.logins.cookie}={cookie}"}
        status, body, _ = self.raw("GET", "/xrnrule/icons/site%3Acookie.example", headers=jar, login=None)
        self.assertEqual((200, self.PNG), (status, body))
        # Nor does a missing or stale one pop the browser's login box for every image.
        for headers in ({}, {"Cookie": f"{srv.logins.cookie}=garbage"}):
            status, _, h = self.raw("GET", "/icons/site%3Acookie.example", headers=headers, login=None)
            self.assertEqual(401, status)
            self.assertIsNone(h.get("WWW-Authenticate"))
        # The cookie alone reads that one image, nothing more: the list, the state and every write
        # still want the header too.
        self.assertEqual(401, self.raw("GET", "/icons", headers=jar, login=None)[0])
        self.assertEqual(401, self.raw("GET", "/state", headers=jar, login=None)[0])
        self.assertEqual(401, self.raw("PUT", "/icons/site%3Aforged.example", self.PNG, headers=jar, login=None)[0])
        # A page on another site can't send one with the browser's login.
        self.assertEqual(403, self.raw("PUT", "/icons/site%3Aforged.example", self.PNG,
                                       {"Sec-Fetch-Site": "cross-site", "Origin": "https://evil.example"})[0])

    def test_one_user_cannot_read_or_overwrite_anothers_icons(self):
        self.assertEqual(204, self.raw("PUT", "/icons/site%3Amine.example", self.PNG)[0])
        self.assertNotIn("site:mine.example", json.loads(self.raw("GET", "/icons", login="other:secret2")[1]))
        self.assertEqual(404, self.raw("GET", "/icons/site%3Amine.example", login="other:secret2")[0])
        self.assertEqual(204, self.raw("PUT", "/icons/site%3Amine.example", self.PNG + b"theirs", login="other:secret2")[0])
        self.assertEqual(self.PNG, self.raw("GET", "/icons/site%3Amine.example")[1])

    def test_a_user_keeps_at_most_so_many_icons_those_written_longest_ago_going_first(self):
        user = "many"
        with unittest.mock.patch.object(srv, "ICONS_MAX", 3):
            for i in range(5):
                srv.put_icon(user, f"site:s{i}.example", self.PNG + bytes([i]))
                time.sleep(0.002)
            self.assertEqual(["site:s2.example", "site:s3.example", "site:s4.example"], sorted(srv.icon_index(user)))
            # Written again, an old one is new: the next to go is s3.
            srv.put_icon(user, "site:s2.example", self.PNG + b"again")
            srv.put_icon(user, "site:s5.example", self.PNG)
            self.assertEqual(["site:s2.example", "site:s4.example", "site:s5.example"], sorted(srv.icon_index(user)))
            self.assertIsNone(srv.get_icon(user, "site:s0.example"))
        # Their files go with them: what is on disk is what is listed.
        self.assertEqual(4, len(os.listdir(self.icons_folder(user))))  # three icons and the index
        srv.icons.pop(user)
        self.assertEqual(3, len(srv.icon_index(user)))  # read back from the disk the same

    def test_an_icon_index_that_cant_be_read_starts_over(self):
        # Every logo is a copy of one the devices have: they send again what the list lacks.
        user = "broken"
        srv.put_icon(user, "site:a.example", self.PNG)
        srv.put_icon(user, "site:b.example", self.PNG)
        with open(os.path.join(self.icons_folder(user), "index.json"), "w") as f:
            f.write("{half a file")
        srv.icons.pop(user)
        with unittest.mock.patch("sys.stderr", new_callable=io.StringIO) as log:
            self.assertEqual({}, srv.icon_index(user))
        self.assertIn("icons of broken unreadable", log.getvalue())
        srv.put_icon(user, "site:c.example", self.PNG)
        self.assertEqual(["site:c.example"], list(srv.icon_index(user)))
        self.assertEqual(2, len(os.listdir(self.icons_folder(user))))  # the old files went

    def test_the_session_key_is_private_and_shared_by_every_server_on_the_users_file(self):
        path = os.path.join(os.path.dirname(srv.args.users), "session.key")
        self.assertEqual(0o600, os.stat(path).st_mode & 0o777)
        self.assertEqual(srv.logins.session_key, srv.load_session_key(path))
        self.assertGreaterEqual(len(srv.logins.session_key), 32)

    # ---- device logins (DeviceTokens) ---------------------------------------------------------

    def tokens_path(self):
        return os.path.join(os.path.dirname(srv.args.users), "device-tokens.json")

    def write_tokens(self, entries):
        """device-tokens.json as the server's owner writes it: a new file in the old one's place."""
        with open(self.tokens_path() + ".test", "w", encoding="utf-8") as f:
            f.write(entries if isinstance(entries, str) else json.dumps({"tokens": entries}))
        os.replace(self.tokens_path() + ".test", self.tokens_path())

    @staticmethod
    def a_token(services=("xrnrule",), user="alex"):
        """(a device token, its entry in the file)."""
        token_id = os.urandom(4).hex()
        secret = base64.urlsafe_b64encode(os.urandom(32)).decode().rstrip("=")
        entry = {"id": token_id, "user": user, "device": f"device {token_id}", "services": list(services),
                 "sha256": hashlib.sha256(secret.encode()).hexdigest(), "created": 1764115200}
        return f"xrndev_{token_id}_{secret}", entry

    def device_call(self, auth, addr, method="GET", path="/state", body=b"", **headers):
        """(status, body, headers) of a request sent with Authorization: [auth], from [addr]."""
        conn = http.client.HTTPConnection("127.0.0.1", self.httpd.server_address[1], timeout=10)
        conn.request(method, path, body=body, headers={"Authorization": auth, "X-Forwarded-For": addr, **headers})
        res = conn.getresponse()
        answer = res.status, res.read(), res
        conn.close()
        return answer

    def bearer(self, token, addr, **kw):
        return self.device_call(f"Bearer {token}", addr, **kw)[0]

    def with_password(self, addr, **kw):
        return self.device_call("Basic " + base64.b64encode(b"alex:secret").decode(), addr, **kw)[0]

    def test_a_device_token_signs_in_as_its_user(self):
        token, entry = self.a_token()
        self.write_tokens([entry])
        status, body, _ = self.device_call(f"Bearer {token}", "198.18.7.1", path="/xrnrule/state")
        self.assertEqual(200, status)
        self.assertEqual(self.device_call("Basic " + base64.b64encode(b"alex:secret").decode(), "198.18.7.1")[1], body, "alex's, as the password reads them")

    def test_a_token_for_other_services_is_refused_and_guessed_nothing(self):
        token, entry = self.a_token(services=("xrnwal", "xrnnote"))
        self.write_tokens([entry])
        addr = "198.18.7.2"
        for _ in range(srv.FAIL_LIMIT + 2):
            status, body, res = self.device_call(f"Bearer {token}", addr)
            self.assertEqual(403, status)
            self.assertIn(b"xrnrule", body)
            self.assertIsNone(res.getheader("WWW-Authenticate"))
        self.assertEqual(200, self.with_password(addr), "not locked out: it guessed nothing")

    def test_a_wrong_token_is_a_wrong_login(self):
        token, entry = self.a_token()
        self.write_tokens([entry])
        addr = "198.18.7.3"
        wrong = [f"{token[:16]}{self.a_token()[0][16:]}",  # its id, another secret
                 self.a_token()[0],  # an id that isn't there
                 "xrnhub_" + token[7:],  # another kind of token
                 "not-a-token"]
        for bad in wrong + [self.a_token()[0] for _ in range(srv.FAIL_LIMIT - len(wrong))]:
            self.assertEqual(401, self.bearer(bad, addr))
        self.assertEqual(429, self.bearer(wrong[0], addr), "locked out")
        self.assertEqual(200, self.bearer(token, addr), "but the right token is no guess")

    def test_a_revoked_token_is_refused_from_its_next_request(self):
        token, entry = self.a_token()
        other, kept = self.a_token()
        self.write_tokens([entry, kept])
        self.assertEqual(200, self.bearer(token, "198.18.7.5"))
        self.write_tokens([kept])  # revoked, and nothing restarted
        self.assertEqual(401, self.bearer(token, "198.18.7.5"))
        self.assertEqual(200, self.bearer(other, "198.18.7.5"))

    def test_a_tokens_user_must_be_in_the_users_file(self):
        import bcrypt

        token, entry = self.a_token(user="sam")
        self.write_tokens([entry])
        self.assertEqual(401, self.bearer(token, "198.18.7.6"), "no sam in the users file")
        with open(srv.args.users, encoding="utf-8") as f:
            before = f.read()
        try:
            with open(srv.args.users, "a", encoding="utf-8") as f:
                f.write("sam:" + bcrypt.hashpw(b"other", bcrypt.gensalt(4)).decode() + "\n")
            self.assertEqual(200, self.bearer(token, "198.18.7.6"))
        finally:
            with open(srv.args.users + ".test", "w", encoding="utf-8") as f:
                f.write(before)
            os.replace(srv.args.users + ".test", srv.args.users)
        self.assertEqual(401, self.bearer(token, "198.18.7.6"), "taken out of it, sam's tokens end")

    def test_a_tokens_file_that_cant_be_read_lets_no_token_in_and_the_password_still_works(self):
        token, entry = self.a_token()
        addr = "198.18.7.7"
        broken = ("{not json", '{"tokens": {}}', "[1]")
        with unittest.mock.patch("sys.stderr", new_callable=io.StringIO) as log:
            for doc in broken:
                self.write_tokens(doc)
                # 503, not 401: it may be right, and a 401 has the device take it for a wrong one.
                self.assertEqual(503, self.bearer(token, addr))
                self.assertEqual(503, self.bearer(token, addr))
                self.assertEqual(200, self.with_password(addr))
        self.assertEqual(len(broken), log.getvalue().count("can't be read, so no device token signs in"),
                         "a line for each, not for each request")
        self.write_tokens([entry])
        self.assertEqual(200, self.bearer(token, "198.18.7.8"))
        os.remove(self.tokens_path())
        self.assertEqual(401, self.bearer(token, "198.18.7.8"), "no file, no tokens")

    def test_an_entry_not_as_it_should_be_signs_no_one_in(self):
        token, entry = self.a_token()
        for bad in (dict(entry, sha256="\u00e9" * 64), dict(entry, sha256=entry["sha256"].upper()),
                    dict(entry, user="../alex"), dict(entry, user=["alex"]), dict(entry, services="xrnrule"),
                    {k: v for k, v in entry.items() if k != "services"}):
            self.write_tokens([bad, "not an entry"])
            self.assertEqual(401, self.bearer(token, "198.18.7.9"), bad)

    def test_a_token_cant_become_a_sign_in_cookie(self):
        token, entry = self.a_token()
        self.write_tokens([entry])
        status, _, res = self.device_call(f"Bearer {token}", "198.18.7.10", method="POST", path="/session",
                                          **{"X-Xrn-Client": "web"})
        self.assertEqual(401, status)
        self.assertIsNone(res.getheader("Set-Cookie"))
        self.assertEqual(200, self.bearer(token, "198.18.7.10"), "and it still signs in itself")

    def test_when_a_device_was_last_here_is_written_down_now_and_then(self):
        token, entry = self.a_token()
        gone, revoked = self.a_token()
        self.write_tokens([entry, revoked])
        seen = os.path.join(os.path.dirname(srv.args.users), "device-seen", "xrnrule.json")

        def written():
            st = os.stat(seen)
            with open(seen, encoding="utf-8") as f:
                return (st.st_ino, st.st_mtime_ns), json.load(f), st.st_mode & 0o777

        start = int(time.time())
        self.assertEqual(200, self.bearer(gone, "198.18.7.11"))
        self.assertEqual(200, self.bearer(token, "198.18.7.11"))
        stamp, doc, mode = written()
        self.assertGreaterEqual(doc[entry["id"]], start)
        self.assertIn(revoked["id"], doc)
        self.assertEqual(0o600, mode)
        for _ in range(3):
            self.assertEqual(200, self.bearer(token, "198.18.7.11"))
        self.assertEqual(stamp, written()[0], "not written again within DEVICE_SEEN_S")
        self.write_tokens([entry])
        with unittest.mock.patch.object(srv, "DEVICE_SEEN_S", 0):
            self.assertEqual(200, self.bearer(token, "198.18.7.11"))
        stamp2, doc, _ = written()
        self.assertNotEqual(stamp, stamp2)
        self.assertEqual([entry["id"]], list(doc), "a revoked token's time goes with it")
        with open(seen, encoding="utf-8") as f:
            self.assertNotIn(token[16:], f.read())

    def test_a_device_token_speaks_only_for_the_device_it_was_made_for(self):
        # The token's device was never read: a laptop's token could post screen time and events
        # as X-Device: phone, and write the state "by" the phone. xrn-device names a token after
        # its device and app, so "laptop-xrnrule" is the laptop.
        token, entry = self.a_token()
        entry["device"] = "laptop-xrnrule"
        phone_token, phone_entry = self.a_token()
        phone_entry["device"] = "phone"
        self.write_tokens([entry, phone_entry])
        addr = "198.18.7.13"
        today = self.day(5)  # a day the other screen-time tests leave alone
        now = int(time.time() * 1000)
        usage = json.dumps({"days": {today: {"apps": {"token.app": 4000}}}}).encode()
        event = json.dumps({"events": [{"t": "blocked", "at": now, "target": "token.target"}]}).encode()
        _, _, res = self.device_call(f"Bearer {token}", addr)
        etag = res.getheader("ETag")
        as_phone = {"X-Device": "phone"}
        refused = [
            self.device_call(f"Bearer {token}", addr, "POST", "/usage", usage, **as_phone)[0],
            self.device_call(f"Bearer {token}", addr, "POST", "/events", event, **as_phone)[0],
            self.device_call(f"Bearer {token}", addr, "PUT", "/state", b'{"t":1}', **{"If-Match": etag}, **as_phone)[0],
            self.device_call(f"Bearer {token}", addr, "GET", "/devices", **as_phone)[0],
            self.device_call(f"Bearer {token}", addr, "POST", "/usage", usage, **{"X-Device": "laptop-xrnrule2"})[0],
        ]
        self.assertEqual([403] * 5, refused)
        got = srv.usage_since("alex", srv.date.min)["usage"]
        self.assertNotIn("token.app", json.dumps(got.get("phone", {})))
        self.assertNotIn("token.target", self.call("GET", f"/events?since={now - 1000}")[1])
        # Its own device, named or not: up to the first dash when not.
        self.assertEqual(200, self.device_call(f"Bearer {token}", addr, "POST", "/usage", usage, **{"X-Device": "laptop"})[0])
        self.assertEqual(4000, srv.usage_since("alex", srv.date.min)["usage"]["laptop"][today]["apps"]["token.app"])
        self.assertEqual(200, self.device_call(f"Bearer {token}", addr, "POST", "/events", event)[0])
        found = json.loads(self.call("GET", f"/events?since={now - 1000}")[1])["events"]
        self.assertEqual(["laptop"], [e["d"] for e in found if e.get("target") == "token.target"])
        status, _, res = self.device_call(f"Bearer {token}", addr, "PUT", "/state", b'{"t":2}', **{"If-Match": "*"})
        self.assertEqual(200, status)
        self.assertEqual("laptop", self.call("GET", "/state")[2]["X-Updated-By"])
        self.assertEqual(200, self.device_call(f"Bearer {phone_token}", addr, "POST", "/usage", usage, **as_phone)[0])
        # A password still names its device as it always has.
        self.assertEqual(200, self.call("POST", "/usage", {"days": {today: {"apps": {"token.app": 5000}}}}, as_phone)[0])

    def test_a_token_never_reaches_the_log(self):
        token, entry = self.a_token()
        self.write_tokens([entry])
        wrong = self.a_token()[0]
        with unittest.mock.patch("sys.stderr", new_callable=io.StringIO) as log:
            self.assertEqual(200, self.bearer(token, "198.18.7.12"))
            self.assertEqual(401, self.bearer(wrong, "198.18.7.12"))
            time.sleep(0.05)
        self.assertIn("/state", log.getvalue())
        for secret in (token[16:], wrong[16:]):
            self.assertNotIn(secret, log.getvalue())

    # ---- the owner's hub (/outside, /cards) -----------------------------------------------------

    def write_hub(self, config):
        """The hub file as the owner writes it, [config] as it is (a dict as JSON); none for None."""
        if os.path.exists(srv.args.hub):
            os.remove(srv.args.hub)
        if config is not None:
            with open(srv.args.hub, "w", encoding="utf-8") as f:
                f.write(config if isinstance(config, str) else json.dumps(config))
        self.addCleanup(lambda: os.path.exists(srv.args.hub) and os.remove(srv.args.hub))
        srv.hub_answers.clear()
        srv.hub_said.clear()

    def fake_hub(self, answers):
        """A hub on a port of its own answering [answers], {path without its query: (status, body)},
        a body being JSON or bytes as they are, and the hub file naming it. Returns what it was
        asked, [(path with its query, Authorization)]; [answers] may change as a test goes."""
        asked = []

        class Hub(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                asked.append((self.path, self.headers.get("Authorization")))
                status, body = answers.get(self.path.partition("?")[0], (404, {"error": "not found"}))
                data = body if isinstance(body, bytes) else json.dumps(body).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *_):
                pass

        hub = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Hub)
        threading.Thread(target=hub.serve_forever, daemon=True).start()
        self.addCleanup(hub.server_close)
        self.addCleanup(hub.shutdown)
        self.write_hub({"user": "alex", "hub": f"http://127.0.0.1:{hub.server_address[1]}/", "token": "xrnhub_test"})
        return asked

    @staticmethod
    def event(calendar, title, start, end, description="", all_day=False):
        """An event as the hub's /api/v1/calendar gives it, its times in Tokyo's offset."""
        tokyo = srv.timezone(srv.timedelta(hours=9))
        if all_day:
            start, end = start.date().isoformat(), end.date().isoformat()
        else:
            start, end = (t.astimezone(tokyo).isoformat(timespec="seconds") for t in (start, end))
        return {"title": title, "calendar": calendar, "allDay": all_day, "start": start, "end": end,
                "location": "", "description": description}

    def outside(self, **kw):
        status, body, _ = self.raw("GET", "/xrnrule/outside?kind=focus", **kw)
        return status, json.loads(body) if status == 200 else body

    def test_focus_hours_are_the_hubs_focus_events_from_a_day_back_to_two_ahead(self):
        now = srv.datetime.now(srv.timezone.utc).replace(microsecond=0)
        hour = srv.timedelta(hours=1)

        def ms(t):
            return int(t.timestamp() * 1000)

        wanted = {
            "a calendar named Focus": ("Focus", "Deep work", now + hour, now + 3 * hour, ""),
            "the next day's of the same": ("Focus", "Deep work", now + 25 * hour, now + 27 * hour, ""),
            "in progress": ("focus", "Thesis", now - 2 * hour, now + hour, ""),
            "tagged in its title": ("Work", "Write the report #Focus", now + 4 * hour, now + 5 * hour, ""),
            "tagged in its notes": ("Work", "Review", now + 6 * hour, now + 7 * hour, "chapter two\n#focus"),
            "ended within the day": ("Focus", "Early", now - 23 * hour, now - 22 * hour, ""),
        }
        left_out = [
            self.event("FOCUS", "A whole day", now, now + 24 * hour, all_day=True),
            self.event("Work", "Standup", now + hour, now + 2 * hour),
            self.event("Work", "#focusgroup notes", now + hour, now + 2 * hour),
            self.event("Focus", "Long gone", now - 27 * hour, now - 25 * hour),
            self.event("Focus", "Far ahead", now + 49 * hour, now + 50 * hour),
            self.event("Focus", "Ends as it starts", now + hour, now + hour),
        ]
        events = [self.event(*w[:4], description=w[4]) for w in wanted.values()] + left_out
        asked = self.fake_hub({"/api/v1/calendar": (200, {"ready": True, "calendars": [], "events": events})})
        before = time.time()
        status, answer = self.outside()
        after = time.time()
        self.assertEqual(200, status, answer)
        self.assertEqual("focus", answer["kind"])
        self.assertEqual(sorted((ms(w[2]), ms(w[3])) for w in wanted.values()),
                         sorted((h["start"], h["end"]) for h in answer["hours"].values()))
        self.assertEqual(len(wanted), len(set(answer["hours"])), "each occurrence an id of its own")
        self.assertFalse([i for i in answer["hours"] if ":" in i])
        # One request to the hub, with the token, for the days the window touches on this machine.
        self.assertEqual(1, len(asked))
        path, auth = asked[0]
        self.assertEqual("Bearer xrnhub_test", auth)
        query = urllib.parse.parse_qs(urllib.parse.urlsplit(path).query)
        days = {k: {srv.datetime.fromtimestamp(t + d).date().isoformat() for t in (before, after)}
                for k, d in (("from", -86400), ("to", 2 * 86400))}
        self.assertTrue(path.startswith("/api/v1/calendar?"))
        self.assertIn(query["from"][0], days["from"])
        self.assertIn(query["to"][0], days["to"])
        # The ids stay the same on the next read of the hub.
        srv.hub_answers.clear()
        self.assertEqual(answer["hours"], self.outside()[1]["hours"])

    def test_the_hub_is_read_at_most_once_a_minute_and_a_refused_answer_is_not_kept(self):
        now = srv.datetime.now(srv.timezone.utc)
        focus = self.event("Focus", "Deep work", now, now + srv.timedelta(hours=1))
        answers = {"/api/v1/calendar": (200, {"ready": False, "calendars": [], "events": []}),
                   "/api/v1/cards": (200, {"day": "2026-11-18", "decks": [{"name": "A", "new": 1, "learning": 0, "due": 2}]})}
        asked = self.fake_hub(answers)
        with unittest.mock.patch("sys.stderr", new_callable=io.StringIO):
            self.assertEqual(503, self.outside()[0])
        answers["/api/v1/calendar"] = (200, {"ready": True, "calendars": [], "events": [focus]})
        self.assertEqual(1, len(self.outside()[1]["hours"]), "asked again: the calendar not read yet wasn't kept")
        self.assertEqual(200, self.raw("GET", "/cards")[0])
        answers["/api/v1/calendar"] = (200, {"ready": True, "calendars": [], "events": []})
        answers["/api/v1/cards"] = (500, {"error": "down"})
        self.assertEqual(1, len(self.outside()[1]["hours"]))
        self.assertEqual(200, self.raw("GET", "/cards")[0])
        self.assertEqual(3, len(asked), "the second of each came from what was read")
        with unittest.mock.patch.object(srv, "HUB_CACHE_S", 0):
            self.assertEqual({}, self.outside()[1]["hours"])
            with unittest.mock.patch("sys.stderr", new_callable=io.StringIO):
                self.assertEqual(503, self.raw("GET", "/cards")[0])

    def test_no_hub_or_a_hub_that_cant_be_read_is_never_an_empty_answer(self):
        # A device takes an empty /outside as no focus hours planned, and lets through what they block.
        def both():
            return self.outside()[0], self.raw("GET", "/cards")[0]

        with unittest.mock.patch("sys.stderr", new_callable=io.StringIO) as log:
            self.write_hub(None)
            self.assertEqual((503, 503), both())
            self.assertNotIn("hub:", log.getvalue(), "no file is no hub, not a problem")
            for wrong in ("{not json", json.dumps({"user": "alex", "hub": "http://127.0.0.1:1"}),
                          json.dumps({"user": "alex", "hub": "file:///etc/passwd", "token": "xrnhub_x"}), "[]"):
                self.write_hub(wrong)
                self.assertEqual((503, 503), both(), wrong)
            closed = socket.socket()
            closed.bind(("127.0.0.1", 0))
            port = closed.getsockname()[1]
            closed.close()
            self.write_hub({"user": "alex", "hub": f"http://127.0.0.1:{port}", "token": "xrnhub_test"})
            self.assertEqual((503, 503), both())
            answers = {"/api/v1/calendar": (500, {"error": "boom"}), "/api/v1/cards": (500, {"error": "boom"})}
            self.fake_hub(answers)
            self.assertEqual((503, 503), both())
            for calendar, cards in (
                    (b"<html>", b"<html>"),
                    ({"ready": False, "calendars": [], "events": []}, {"day": None, "decks": []}),
                    ({"calendars": [], "events": []}, {"day": "2026-11-18", "decks": [{"name": "A", "new": "1", "learning": 0, "due": 0}]}),
                    ({"ready": True, "events": {}}, {"day": "2026-11-18", "decks": [{"name": "A", "new": True, "learning": 0, "due": 0}]}),
                    ({"ready": True}, {"day": "2026-11-18", "decks": [{"name": "A", "new": -1, "learning": 0, "due": 0}]})):
                answers.update({"/api/v1/calendar": (200, calendar), "/api/v1/cards": (200, cards)})
                srv.hub_answers.clear()
                self.assertEqual((503, 503), both(), (calendar, cards))
        self.assertEqual(1, log.getvalue().count("hub: /api/v1/calendar: no calendar read yet"), "said once, not per request")
        self.assertEqual(200, self.call("GET", "/state")[0], "nothing else changes")

    def test_only_the_hubs_own_user_is_answered(self):
        now = srv.datetime.now(srv.timezone.utc)
        asked = self.fake_hub({"/api/v1/calendar": (200, {"ready": True, "events": [
            self.event("Focus", "Deep work", now, now + srv.timedelta(hours=1))]})})
        for path in ("/outside?kind=focus", "/cards"):
            self.assertEqual(503, self.raw("GET", path, login="other:secret2")[0])
        self.assertEqual([], asked)
        self.assertEqual(200, self.outside()[0])

    def test_a_kind_it_doesnt_know_is_a_bad_request_and_a_login_comes_first(self):
        asked = self.fake_hub({})
        for query in ("?kind=bed", "?kind=Focus", ""):
            self.assertEqual(400, self.raw("GET", "/outside" + query)[0], query)
        guesser = {"X-Forwarded-For": "203.0.113.91"}
        for path in ("/outside?kind=focus", "/outside?kind=bed", "/cards"):
            self.assertEqual(401, self.raw("GET", path, headers=guesser, login=None)[0], path)
        self.assertEqual([], asked)

    def test_cards_left_and_due_add_up_the_topmost_decks(self):
        decks = [{"id": 1, "name": "Languages", "cards": 900, "new": 5, "learning": 2, "due": 10},
                 {"id": 2, "name": "Languages::Japanese", "cards": 400, "new": 3, "learning": 1, "due": 4},
                 {"id": 3, "name": "Languages::Japanese::Kana", "cards": 100, "new": 1, "learning": 0, "due": 2},
                 {"id": 4, "name": "Maths", "cards": 50, "new": 0, "learning": 0, "due": 3}]
        asked = self.fake_hub({"/api/v1/cards": (200, {"day": "2026-11-18", "decks": decks})})
        status, body, _ = self.raw("GET", "/xrnrule/cards")
        self.assertEqual((200, {"left": 20, "due": 15}), (status, json.loads(body)))
        self.assertEqual([("/api/v1/cards", "Bearer xrnhub_test")], asked)
        self.fake_hub({"/api/v1/cards": (200, {"day": "2026-11-18", "decks": []})})
        self.assertEqual({"left": 0, "due": 0}, json.loads(self.raw("GET", "/cards")[1]), "decks read, none left")

    def test_a_device_token_and_the_pages_cookie_read_them_as_the_state(self):
        token, entry = self.a_token()
        self.write_tokens([entry])
        self.fake_hub({"/api/v1/cards": (200, {"day": "2026-11-18", "decks": [{"name": "A", "new": 1, "learning": 1, "due": 1}]})})
        status, body, _ = self.device_call(f"Bearer {token}", "198.18.7.40", path="/xrnrule/cards")
        self.assertEqual((200, {"left": 3, "due": 2}), (status, json.loads(body)))
        self.assertEqual(200, self.web("GET", "/cards", self.sign_in())[0])
        other, other_entry = self.a_token(services=("xrnwal",))
        self.write_tokens([entry, other_entry])
        self.assertEqual(403, self.device_call(f"Bearer {other}", "198.18.7.41", path="/cards")[0])


class SharedLoginTest(unittest.TestCase):
    """The login every xrn server shares, in this program run as it is on the server: a process of
    its own, over a users folder that other servers read too. What the block does in full is tested
    beside its master (shared/test_xrn_login.py in the home-server repo)."""

    BEFORE = "3a45474"  # this server with a login of its own, as others beside it still have
    HERE = os.path.dirname(os.path.abspath(__file__))
    DATA, SESSION = "/xrnrule/state", "/xrnrule/session"  # what needs a login, and where the page signs in
    # The program as it is, but for the 2 s a wrong login waits for its answer.
    RUN = ("import importlib.util, sys\n"
           "sys.argv = sys.argv[1:]\n"
           "spec = importlib.util.spec_from_file_location('a_server', sys.argv[0])\n"
           "m = importlib.util.module_from_spec(spec)\n"
           "spec.loader.exec_module(m)\n"
           "m.FAIL_DELAY_S = 0\n"
           "m.main()\n")

    def setUp(self):
        import bcrypt

        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = tmp.name
        self.running = {}  # port -> its process
        self.write("users", "alex:" + bcrypt.hashpw(b"secret", bcrypt.gensalt(4)).decode() + "\n")
        self.token, entry = self.a_token()
        self.write("device-tokens.json", json.dumps({"tokens": [entry]}))

    def write(self, name, text):
        with open(os.path.join(self.dir, name), "w") as f:
            f.write(text)

    @staticmethod
    def a_token():
        """(the headers a device sends with its token, the token's entry in device-tokens.json)."""
        token_id, secret = os.urandom(4).hex(), base64.urlsafe_b64encode(os.urandom(32)).decode().rstrip("=")
        return {"Authorization": f"Bearer xrndev_{token_id}_{secret}"}, {
            "id": token_id, "user": "alex", "device": "phone", "services": ["xrnrule"],
            "sha256": hashlib.sha256(secret.encode()).hexdigest()}

    @staticmethod
    def password(password="secret"):
        return {"Authorization": "Basic " + base64.b64encode(f"alex:{password}".encode()).decode()}

    def before(self):
        """The program of BEFORE, or the test is skipped where that commit isn't at hand."""
        got = subprocess.run(["git", "-C", os.path.dirname(self.HERE), "archive", self.BEFORE, "server"], capture_output=True)
        if got.returncode:
            self.skipTest(f"needs commit {self.BEFORE}, which a shallow clone leaves out")
        subprocess.run(["tar", "-x", "-C", self.dir], input=got.stdout, check=True)
        return os.path.join(self.dir, "server", "xrnrule-sync.py")

    def start(self, program=os.path.join(HERE, "xrnrule-sync.py")):
        with socket.create_server(("127.0.0.1", 0)) as s:
            port = s.getsockname()[1]
        log = os.path.join(self.dir, f"log.{port}")
        with open(log, "w") as f:
            p = subprocess.Popen([sys.executable, "-B", "-c", self.RUN, program, "--port", str(port),
                                  "--data", os.path.join(self.dir, f"data.{port}"),
                                  "--users", os.path.join(self.dir, "users"), "--hub", os.path.join(self.dir, "hub.json")], stdout=f, stderr=f)
        self.running[port] = p
        self.addCleanup(self.stop, port)
        for _ in range(600):
            try:
                socket.create_connection(("127.0.0.1", port), 1).close()
                return port
            except OSError:
                if p.poll() is not None:
                    break
                time.sleep(0.05)
        with open(log) as f:
            self.fail(f"the server didn't start: {f.read()}")

    def stop(self, port):
        self.running[port].terminate()
        self.running[port].wait(10)

    def ask(self, port, way, addr="203.0.113.1", method="GET", path=DATA):
        """(status, headers, body) for a request from [addr] with the headers of [way]."""
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
        conn.request(method, path, headers={"X-Forwarded-For": addr, **way})
        res = conn.getresponse()
        body = res.read()
        conn.close()
        return res.status, {k: v for k, v in res.getheaders() if k not in ("Date", "Retry-After")}, body

    def status(self, port, way, addr="203.0.113.1"):
        return self.ask(port, way, addr)[0]

    def sign_in(self, port):
        """What a browser sends once its page has signed in there."""
        status, headers, _ = self.ask(port, {**self.password(), "X-Xrn-Client": "web"}, method="POST", path=self.SESSION)
        self.assertEqual(200, status)
        return {"Cookie": headers["Set-Cookie"].split(";")[0], "X-Xrn-Client": "web"}

    def lock_out(self, port, addr, tries=10):
        for i in range(tries):
            self.assertEqual(401, self.status(port, self.password(f"wrong {i}"), addr))
        self.assertEqual(429, self.status(port, self.password("wrong again"), addr))

    def test_the_block_is_the_masters_unedited(self):
        with open(os.path.join(self.HERE, "xrnrule-sync.py"), encoding="utf-8") as f:
            blocks = re.findall(r"^# >>> xrn shared login, sha256 (\w+) >>>\n(.*?)^# <<< xrn shared login <<<$", f.read(), re.M | re.S)
        self.assertEqual(1, len(blocks))
        self.assertEqual(blocks[0][0], hashlib.sha256(blocks[0][1].encode()).hexdigest(),
                         "The login block of xrnrule-sync.py was edited here. Every xrn server carries it: change "
                         "shared/xrn_login.py in the home-server repo instead, and run its shared/login-sync.")

    def test_a_login_counts_on_a_server_from_before_the_block_and_the_other_way_round(self):
        # The servers share a host and its logins, and get the block one after another.
        old, new = self.start(self.before()), self.start()
        for made, other in ((old, new), (new, old)):
            cookie = self.sign_in(made)
            for way in (cookie, self.token, self.password()):
                self.assertEqual([200, 200], [self.status(made, way), self.status(other, way)])
            self.assertEqual(200, self.ask(other, cookie, method="DELETE", path=self.SESSION)[0])
            self.assertEqual([401, 401], [self.status(made, cookie), self.status(other, cookie)])

    def test_a_lockout_refuses_no_one_who_is_signed_in_already(self):
        # One app with an old password had everything behind its address refused for 15 minutes.
        port, home, away = self.start(), "203.0.113.1", "198.51.100.1"
        self.assertEqual(200, self.status(port, self.password(), home))
        cookie = self.sign_in(port)
        for addr in (home, away):
            self.lock_out(port, addr)
            self.assertEqual([200, 200], [self.status(port, way, addr) for way in (self.token, cookie)])
        self.assertEqual(200, self.status(port, self.password(), home), "known there")
        right, wrong = self.ask(port, self.password(), away), self.ask(port, self.password("nope"), away)
        self.assertEqual(429, right[0], "never sent from there, it is a guess like any other")
        self.assertEqual(wrong, right)
        self.assertEqual(429, self.status(port, self.a_token()[0], home), "and so is a wrong token")
        self.assertEqual(200, self.status(port, self.password(), "198.51.100.2"))

    def test_an_app_that_goes_on_sending_an_old_login_counts_once(self):
        port, revoked = self.start(), self.a_token()[0]
        for _ in range(20):
            self.assertEqual([401, 401], [self.status(port, way) for way in (self.password("last year's"), revoked)])
        self.lock_out(port, "203.0.113.1", 8)  # ten different ones are still ten

    def test_a_restart_and_a_damaged_sign_out_list_sign_no_one_out(self):
        port = self.start()
        gone = self.sign_in(port)
        self.ask(port, gone, method="DELETE", path=self.SESSION)
        cookie = self.sign_in(port)
        self.lock_out(port, "203.0.113.1")
        self.stop(port)
        port = self.start()
        ways = (cookie, self.token, gone, self.password())
        self.assertEqual([200, 200, 401, 200], [self.status(port, way) for way in ways])
        self.write("signed-out.json", '{"half')
        self.assertEqual([200, 200, 401, 200], [self.status(port, way) for way in ways])


if __name__ == "__main__":
    unittest.main()
