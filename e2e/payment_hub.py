"""Test-only Payment Hub. The SQLite statement survives process restarts, independent of Loyalty."""
import json
import sqlite3
import time
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.request import Request, urlopen
from uuid import uuid4

DB = "/data/statement.sqlite"


class Hub(BaseHTTPRequestHandler):
    def reply(self, data, status=200):
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps(data).encode())

    def body(self):
        if self.headers.get("Transfer-Encoding") == "chunked":
            chunks = []
            while size := int(self.rfile.readline(), 16):
                chunks.append(self.rfile.read(size))
                self.rfile.readline()
            return json.loads(b"".join(chunks))
        return json.loads(self.rfile.read(int(self.headers["Content-Length"])))

    def do_PUT(self):
        if not self.path.startswith("/scenario/"):
            return self.send_error(404)
        with closing(sqlite3.connect(DB)) as db, db:
            customer = self.path.split("/")[-1]
            scenario = self.body()
            db.execute("INSERT OR REPLACE INTO scenario VALUES (?, ?)", (customer, scenario["mode"]))
            if "externalId" in scenario:
                db.execute("INSERT INTO beneficiary VALUES (?, ?, ?, ?)",
                           (customer, scenario["source"], scenario["externalId"], scenario["accountNumber"]))
        self.reply({})

    def do_GET(self):
        if self.path == "/actuator/health":
            return self.reply({"status": "UP"})
        with closing(sqlite3.connect(DB)) as db:
            db.row_factory = sqlite3.Row
            if self.path == "/settlements":
                rows = db.execute('SELECT orderId AS "order", amount, currency, status, booked FROM orders '
                                  'LEFT JOIN booking USING(orderId) ORDER BY orderId')
                return self.reply([dict(row) for row in rows])
            if self.path == "/statement":
                rows = db.execute("SELECT orderId, customer, amount, currency, requests, status, "
                                  "json_extract(receipt, '$.externalRef') AS ref, source, external_id FROM orders "
                                  "LEFT JOIN beneficiary USING(customer) ORDER BY orderId")
                return self.reply([dict(row) for row in rows])
            _, resource, key = self.path.split("/")
            if resource == "statement":
                rows = db.execute("SELECT orderId, amount, currency, requests, status FROM orders WHERE customer=?",
                                  (key,))
                return self.reply([dict(row) for row in rows])
            row = db.execute("SELECT * FROM orders JOIN scenario USING(customer) WHERE orderId=?", (key,)).fetchone()
            if not row or resource != "disbursements":
                return self.reply({}, 404)
            if row["mode"] in ("disconnect", "pause", "malformed", "ref-only"):
                return self.reply({"orderId": key, "status": "PENDING"})
            self.reply(json.loads(row["receipt"]))

    def do_POST(self):
        if self.path not in ("/disbursements", "/v2/disbursements"):
            return self.send_error(404)
        payment = self.body()
        with closing(sqlite3.connect(DB)) as db, db:
            wrong_account = False
            if self.path == "/v2/disbursements":
                owner = db.execute("SELECT customer,account FROM beneficiary WHERE source=? AND external_id=?",
                                   (payment["source"], payment["externalId"])).fetchone()
                if not owner or "customerId" in payment:
                    return self.reply({}, 409)
                customer, account = owner
                wrong_account = account != payment["accountNumber"]
                payment["amount"] = payment["amountMinor"]
            else:
                customer = payment["customerId"]
            scenario = db.execute("SELECT mode FROM scenario WHERE customer=?", (customer,)).fetchone()
            if not scenario:
                # Keep the original WireMock contract for the existing ordered journey.
                request = Request("http://wiremock:8080/disbursements", json.dumps(payment).encode(),
                                  {"Content-Type": "application/json"})
                with urlopen(request, timeout=4) as response:
                    legacy_receipt = json.load(response)
            mode = scenario[0] if scenario else "wiremock"
            # Legacy clients omit the order ID. Each such request is a distinct bank instruction.
            order = payment.get("orderId") or str(uuid4())
            status = "DECLINED" if mode == "decline" or wrong_account else "PAID"
            receipt = {"orderId": order, "status": status}
            if status == "PAID":
                receipt["externalRef"] = "PH-" + str(uuid4())
            if mode == "wiremock":
                receipt = legacy_receipt
            params = (customer, payment["accountNumber"], payment["amount"], payment["currency"])
            inserted = db.execute("INSERT OR IGNORE INTO orders VALUES (?,?,?,?,?,?,?,0)",
                       (order, *params, status, json.dumps(receipt)))
            if inserted.rowcount:
                db.execute("INSERT INTO booking VALUES (?,strftime('%Y-%m-%dT%H:%M:%fZ','now'))", (order,))
            row = db.execute("SELECT customer, account, amount, currency, receipt FROM orders WHERE orderId=?",
                             (order,)).fetchone()
            if row[:4] != params:
                return self.reply({}, 409)
            db.execute("UPDATE orders SET requests=requests+1 WHERE orderId=?", (order,))
        # Failure injection must happen *after* durable booking.
        if mode == "pause":
            time.sleep(30)
        if mode in ("disconnect", "pause"):
            self.close_connection = True
            return
        if mode == "ref-only":
            return self.reply({"externalRef": receipt["externalRef"]})
        self.reply({} if mode == "malformed" else json.loads(row[4]))


if __name__ == "__main__":
    with closing(sqlite3.connect(DB)) as conn:
        conn.executescript("""
            CREATE TABLE IF NOT EXISTS scenario(customer INTEGER PRIMARY KEY, mode TEXT);
            CREATE TABLE IF NOT EXISTS beneficiary(customer INTEGER PRIMARY KEY, source TEXT, external_id TEXT,
                account TEXT, UNIQUE(source,external_id));
            CREATE TABLE IF NOT EXISTS booking(orderId TEXT PRIMARY KEY, booked TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS orders(orderId TEXT PRIMARY KEY, customer INTEGER, account TEXT,
                amount INTEGER, currency TEXT, status TEXT, receipt TEXT, requests INTEGER);
        """)
    ThreadingHTTPServer(("", 8080), Hub).serve_forever()
