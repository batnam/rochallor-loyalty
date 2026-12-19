"""Bank B callback and Bank C file adapter for the disposable lab network only."""
import json
import os
import sqlite3
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen


class PayoutJournal:
    def __init__(self, db, mode):
        self.mode = mode
        self.db = sqlite3.connect(db)
        self.db.execute("""CREATE TABLE IF NOT EXISTS payout(
            id TEXT PRIMARY KEY, mode TEXT, instruction TEXT NOT NULL, receipt TEXT)""")

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.db.close()

    def claim(self, order):
        body = json.dumps(order, sort_keys=True)
        with self.db:
            insert = self.db.execute("INSERT OR IGNORE INTO payout VALUES (?,?,?,NULL)",
                                     (order["orderId"], self.mode, body))
            if not insert.rowcount and self.instruction(order["orderId"]) != order:
                raise ValueError("order conflict")
            return bool(insert.rowcount)

    def instruction(self, key):
        row = self.db.execute("SELECT instruction FROM payout WHERE id=? AND mode=?", (key, self.mode)).fetchone()
        if not row:
            raise ValueError("unknown order")
        return json.loads(row[0])

    def lookup(self, key):
        row = self.db.execute("SELECT receipt FROM payout WHERE id=? AND mode=?", (key, self.mode)).fetchone()
        if not row:
            raise ValueError("unknown order")
        return json.loads(row[0]) if row[0] else {"orderId": key, "status": "PENDING"}

    def recover(self, key):
        result = self.lookup(key)
        if self.mode == "callback" and result["status"] == "PENDING":
            try:
                result = bank_request("/disbursements/" + key)
            except HTTPError as error:
                if error.code != 404:
                    raise
                # The lab bank guarantees idempotency for this exact order, even after a timeout.
                result = bank_request("/v2/disbursements", self.instruction(key))
            if result.get("orderId") != key:
                raise ValueError("incorrect bank reference")
            if result["status"] != "PENDING":
                self.complete(result)
        return result

    def complete(self, result):
        key = result.get("orderId")
        ref = result.get("externalRef")
        paid = result.get("status") == "PAID" and isinstance(ref, str) and ref.strip() and len(ref) <= 255
        if not paid and not (result.get("status") == "DECLINED" and ref is None):
            raise ValueError("invalid receipt")
        with self.db:
            update = self.db.execute("UPDATE payout SET receipt=? WHERE id=? AND mode=? AND receipt IS NULL",
                                     (json.dumps(result), key, self.mode))
            if not update.rowcount and self.lookup(key) != result:
                raise ValueError("conflicting result")
            return bool(update.rowcount)


def bank_request(path, order=None):
    data = json.dumps(order).encode() if order else None
    headers = {"Content-Type": "application/json"}
    if order:
        headers["Idempotency-Key"] = order["orderId"]
    with urlopen(Request("http://payment-hub:8080" + path, data=data, headers=headers), timeout=3) as response:
        return json.load(response)


class LabAdapter(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def reply(self, code, data):
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps(data).encode())

    def do_GET(self):
        with PayoutJournal("/data/adapter.sqlite", self.server.mode) as journal:
            try:
                if self.path == "/pending":
                    ids = journal.db.execute("SELECT id FROM payout WHERE receipt IS NULL ORDER BY rowid")
                    return self.reply(200, [row[0] for row in ids])
                if self.path.startswith("/disbursements/"):
                    return self.reply(200, journal.recover(self.path.split("/")[-1]))
                if self.server.mode == "batch" and self.path.startswith("/outgoing/"):
                    return self.reply(200, journal.instruction(self.path.split("/")[-1]))
            except (URLError, TimeoutError, OSError):
                return self.reply(503, {})
            except (ValueError, KeyError):
                pass
            self.reply(404, {})

    def do_POST(self):
        with PayoutJournal("/data/adapter.sqlite", self.server.mode) as journal:
            try:
                body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
                if self.headers.get("Transfer-Encoding") == "chunked":
                    while size := int(self.rfile.readline(), 16):
                        body += self.rfile.read(size)
                        self.rfile.readline()
                    self.rfile.readline()
                data = json.loads(body)
                key = data["orderId"]
                if self.path == "/v2/disbursements":
                    if not key or self.headers.get("Idempotency-Key") != key:
                        return self.reply(400, {})
                    if journal.claim(data):
                        if self.server.mode == "callback":
                            bank_request("/v2/disbursements", data)
                        result = journal.lookup(key)
                    else:
                        result = journal.recover(key)
                    return self.reply(202 if result["status"] == "PENDING" else 200, result)
                if self.path != "/" + self.server.mode:
                    return self.reply(404, {})
                # A callback or file only triggers recovery. Confirm with the independent bank statement.
                journal.instruction(key)
                confirmed = bank_request("/disbursements/" + key)
                if data != confirmed:
                    return self.reply(409, {})
                self.reply(200, {"applied": journal.complete(confirmed)})
            except (ValueError, KeyError, TypeError):
                self.reply(409, {})
            except (URLError, TimeoutError, OSError):
                self.reply(503, {})


if __name__ == "__main__":
    mode = os.environ["LAB_ADAPTER_MODE"]
    if mode not in ("callback", "batch"):
        raise ValueError("invalid lab mode")
    server = ThreadingHTTPServer(("", 8080), LabAdapter)
    server.mode = mode
    server.serve_forever()
