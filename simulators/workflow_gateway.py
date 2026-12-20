"""Disposable lab proxy. Only the fixture principal can publish definitions and inject faults."""
import hmac
import json
import os
import re
from threading import Lock
from urllib.parse import urlsplit, parse_qs
from uuid import uuid4
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

faults = {}
KEYS = {name: os.environ[name.upper() + "_KEY"] for name in ("fixture", "rochallor", "bpm")}


def engine(method, path, body):
    conn = HTTPConnection("rochallor-engine", 8080, timeout=3)
    try:
        conn.request(method, path, body, {"Content-Type": "application/json"})
        res = conn.getresponse()
        return res.status, res.read()
    finally:
        conn.close()


class BankBPM:
    """Independent in-memory provider speaking the lab WAIT contract."""
    cases = {}
    lock = Lock()

    @classmethod
    def request(cls, method, route, data):
        with cls.lock:
            path = urlsplit(route)
            if path.path == "/v1/instances":
                if method == "GET":
                    query = parse_qs(path.query)
                    items = [v for v in cls.cases.values() if all(v[k] == arg[0] for k, arg in query.items())]
                    return 200, json.dumps({"items": items, "total": len(items)}).encode()
                record = json.loads(data)
                if any(c["businessKey"] == record["businessKey"] for c in cls.cases.values()):
                    return 409, b""
                key = uuid4().hex
                record.update(id=key, status="WAITING", currentStepIds=["decision"])
                cls.cases[key] = record
                return 201, json.dumps(record).encode()
            key = path.path.split("/")[3]
            case = cls.cases.get(key)
            if not case:
                return 404, b""
            waiting = case["status"] == "WAITING"
            if route.endswith("/signals/decision") and method == "POST":
                if not waiting:
                    return 409, b""
                case["variables"].update(json.loads(data))
                case.update(status="COMPLETED", currentStepIds=[])
                return 204, b""
            if route.endswith("/history"):
                steps = [{"stepId": name, "id": key + name, "instanceId": key, "attemptNumber": 1,
                          "stepType": "WAIT" if name == "decision" else "END",
                          "status": "RUNNING" if waiting else "COMPLETED"}
                         for name in (["decision"] if waiting else ["decision", "done"])]
                return 200, json.dumps({"items": steps}).encode()
            return 200, json.dumps(case).encode()


class Gateway(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def reply(self, status, data=b""):
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def handle_request(self):
        path = self.path.split("/", 2)
        if len(path) != 3 or path[1] not in ("fixture", "rochallor", "bpm"):
            return self.reply(404)
        owner, route = path[1], "/" + path[2]
        fixture = owner == "fixture"
        if not hmac.compare_digest(self.headers.get("X-Service-Key", ""), KEYS[owner]):
            return self.reply(403)
        if not fixture and not re.fullmatch(
                r"/v1/instances(?:\?[^/]+|/[\w-]+(?:/history|/signals/decision)?)?", route):
            return self.reply(403)
        data = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.headers.get("Transfer-Encoding") == "chunked":
            while size := int(self.rfile.readline(), 16):
                data += self.rfile.read(size)
                self.rfile.readline()
        try:
            if fixture and route == "/fault":
                if self.command == "GET":
                    return self.reply(200, json.dumps(faults).encode())
                spec = json.loads(data)
                faults[spec["owner"]] = spec["action"]
                return self.reply(204)
            fault = faults.get(owner)
            if "/signals/" in route and fault in ("before-signal-404", "before-signal-409", "before-signal-503"):
                faults.pop(owner, None)
                return self.reply(int(fault[-3:]))
            if fault == "offline":
                return self.reply(503)
            provider = BankBPM.request if owner == "bpm" else engine
            status, reply = provider(self.command, route, data)
            if status == 201 and route == "/v1/instances" and fault in ("lost-start", "conflict", "closed"):
                faults.pop(owner, None)
                if fault == "closed":
                    engine("POST", "/v1/instances/" + json.loads(reply)["id"] + "/cancel", b"{}")
                return self.reply(409 if fault == "conflict" else 503)
            if status == 204 and "/signals/" in route and fault == "lost-signal":
                faults.pop(owner, None)
                return self.reply(503)
            self.reply(status, reply)
        except (OSError, ValueError):
            self.reply(503)

    do_GET = do_POST = handle_request


if __name__ == "__main__":
    if not all(KEYS.values()) or len(set(KEYS.values())) != len(KEYS):
        raise ValueError("separate credentials required")
    ThreadingHTTPServer(("", 8080), Gateway).serve_forever()
