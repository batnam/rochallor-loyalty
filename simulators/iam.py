"""Opaque synthetic bank credentials. Run only inside the disposable controls matrix."""
import hmac
import json
import os
import secrets
import sqlite3
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Evidence:
    def __init__(self, path):
        self.db = sqlite3.connect(path)
        self.db.execute("""CREATE TABLE IF NOT EXISTS proof(
            token TEXT PRIMARY KEY, kind TEXT, claims TEXT, expires INTEGER, used_for TEXT)""")

        self.db.execute("""CREATE TABLE IF NOT EXISTS owner(
            account TEXT PRIMARY KEY, source TEXT NOT NULL, external_id TEXT NOT NULL)""")

    def register(self, account, source, external_id):
        with self.db:
            self.db.execute("INSERT INTO owner VALUES (?,?,?)", (account, source, external_id))

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.db.close()

    def issue(self, kind, claims, expires):
        token = secrets.token_urlsafe(32)
        with self.db:
            self.db.execute("INSERT INTO proof VALUES (?,?,?,?,NULL)",
                            (token, kind, json.dumps(claims, sort_keys=True), expires))
        return token

    def context(self, token, kind, now):
        row = self.db.execute("SELECT claims FROM proof WHERE token=? AND kind=? AND expires>?",
                              (token, kind, now)).fetchone()
        if kind not in ("mobile", "employee") or not row:
            raise ValueError("invalid principal")
        return json.loads(row[0])

    def authorize(self, kind, token, claims, key, now):
        if kind not in ("step", "approval") or not key:
            return False
        if kind == "step" and not self.db.execute(
                "SELECT 1 FROM owner WHERE account=? AND source=? AND external_id=?",
                (claims.get("account"), claims.get("source"), claims.get("externalId"))).fetchone():
            return False
        with self.db:
            return self.db.execute("""
                UPDATE proof SET used_for=? WHERE token=? AND kind=? AND claims=? AND expires>?
                AND (used_for IS NULL OR used_for=?)
            """, (key, token, kind, json.dumps(claims, sort_keys=True), now, key)).rowcount == 1


class LabIAM(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def result(self, status, data):
        body = json.dumps(data).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        fixture = self.path == "/fixture"
        key = os.environ["FIXTURE_KEY" if fixture else "SERVICE_KEY"]
        if not hmac.compare_digest(self.headers.get("X-Service-Key", ""), key):
            return self.result(403, {})
        try:
            data = self.rfile.read(int(self.headers.get("Content-Length", "0")))
            if self.headers.get("Transfer-Encoding") == "chunked":
                while size := int(self.rfile.readline(), 16):
                    data += self.rfile.read(size)
                    self.rfile.readline()
                self.rfile.readline()
            request = json.loads(data)
            now = int(time.time())
            with Evidence("/data/iam.sqlite") as bank:
                if fixture:
                    if request["kind"] == "owner":
                        owner = request["claims"]
                        bank.register(owner["account"], owner["source"], owner["externalId"])
                        return self.result(201, {"token": None})
                    token = bank.issue(request["kind"], request["claims"], now + request.get("ttl", 300))
                    return self.result(201, {"token": token})
                if self.path == "/context":
                    return self.result(200, bank.context(request["token"], request["kind"], now))
                if self.path in ("/step", "/approval"):
                    valid = bank.authorize(self.path[1:], request["token"], request["claims"], request["key"], now)
                    return self.result(200, {"authorized": valid})
        except (ValueError, KeyError, TypeError):
            return self.result(403, {})
        self.result(404, {})


if __name__ == "__main__":
    if os.environ.get("LAB_ONLY") != "1" or not os.environ["FIXTURE_KEY"] or not os.environ["SERVICE_KEY"]:
        raise RuntimeError("requires explicit lab mode")
    ThreadingHTTPServer(("", 8080), LabIAM).serve_forever()
