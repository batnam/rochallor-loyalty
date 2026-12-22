"""Pause a single response after real Core persistence to exercise Redemption crash recovery."""
import json
import time
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

faults = {}
observed = set()
orders = {}
delayed = {}


class Proxy(BaseHTTPRequestHandler):
    def do_PUT(self):
        _, resource, customer, stage = self.path.split("/")
        if resource == "fault" and stage == "resume-hold" and customer in delayed:
            body, headers = delayed.pop(customer)
            core = HTTPConnection("loyalty-core", 8081, timeout=10)
            try:
                core.request("POST", "/reservations/cashback", body, headers)
                self.send_response(core.getresponse().status)
                self.end_headers()
            finally:
                core.close()
            return
        if resource != "fault" or stage not in ("hold", "before-hold", "commit", "identity", "p2", "clear", "activated", "wrong-receipt"):
            return self.send_error(400)
        faults[customer] = stage
        self.send_response(204)
        self.end_headers()

    def do_GET(self):
        customer = self.path.split("/")[-1]
        if self.path.startswith("/v2/customer-identities/") and faults.get(customer) == "identity":
            del faults[customer]
            return self.send_error(503)
        if self.path.startswith("/fault/"):
            self.send_response(200 if self.path in observed else 204)
            self.end_headers()
            return
        self.forward()

    def do_PATCH(self):
        self.forward()

    def do_POST(self):
        self.forward()

    def forward(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.headers.get("Transfer-Encoding") == "chunked":
            while size := int(self.rfile.readline(), 16):
                body += self.rfile.read(size)
                self.rfile.readline()
            self.rfile.readline()
        if self.path == "/ledger/earn-events":
            request = json.loads(body)
            if request["programId"] == 2 and faults.get(request["eventId"]) == "p2":
                observed.add("/fault/" + request["eventId"] + "/p2")
                return self.send_error(503)
        headers = {k: v for k, v in self.headers.items()
                   if k.lower() in ("content-type", "x-actor", "x-actor-id", "idempotency-key", "x-customer-id", "x-cashback-order")}
        customer = self.headers.get("X-Customer-Id")
        if self.path == "/reservations/cashback" and faults.get(customer) == "before-hold":
            del faults[customer]
            delayed[customer] = body, headers
            return self.send_error(503)
        reward = self.path.startswith("/rewards/")
        rule = self.path.startswith(("/rules/", "/fact-upgrades/"))
        if rule and self.command == "PATCH" and faults.get(self.path.split("/")[-1]) == "wrong-receipt":
            del faults[self.path.split("/")[-1]]
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"status":"ACTIVE","programId":1,"ruleId":999,"activationRequestId":999}')
            return
        core = HTTPConnection("loyalty-earning" if rule else "loyalty-redemption" if reward else "loyalty-core", 8082 if rule else 8083 if reward else 8081, timeout=10)
        try:
            core.request(self.command, self.path, body, headers)
            response = core.getresponse()
            data = response.read()
        finally:
            core.close()
        if (reward or rule) and self.command == "PATCH" and 200 <= response.status < 300:
            target = self.path.split("/")[-1]
            if faults.get(target) == "activated":
                del faults[target]
                observed.add(f"/fault/{target}/activated")
                return self.send_error(503)
        order = self.headers.get("X-Cashback-Order")
        if order and 200 <= response.status < 300:
            if self.path == "/reservations/cashback":
                orders[order] = self.headers["X-Customer-Id"]
            customer = orders.get(order)
            stage = "commit" if self.path.endswith("/commit") else "hold"
            if customer and faults.get(customer) == stage:
                del faults[customer]
                observed.add(f"/fault/{customer}/{stage}")
                time.sleep(20)
                return
        self.send_response(response.status)
        self.send_header("Content-Type", response.getheader("Content-Type", "application/json"))
        self.end_headers()
        self.wfile.write(data)


if __name__ == "__main__":
    ThreadingHTTPServer(("", 8080), Proxy).serve_forever()
