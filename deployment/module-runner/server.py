"""Private, single-operation worker. The host supplies only the package and one permitted field."""
import hmac
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os

from module_sdk import Invalid, classify, inspect_package

KEY = os.environ["RUNNER_KEY"]
if not KEY:
    raise SystemExit("missing runner key")


class Runner(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, status, body):
        encoded = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(encoded)))
        self.end_headers()
        self.wfile.write(encoded)

    def do_POST(self):
        if not hmac.compare_digest(self.headers.get("X-Service-Key", "").encode(), KEY.encode()):
            return self.reply(403, {})
        try:
            size = int(self.headers.get("Content-Length", "-1"))
            if not 0 < size <= 32768:
                return self.reply(413, {})
            self.connection.settimeout(1)
            obj = json.loads(self.rfile.read(size))
            if self.path == "/inspect":
                result = inspect_package(obj)
            elif self.path == "/classify":
                result = classify(obj["package"], obj["mcc"])
                print("classify", result["digest"], flush=True)
            else:
                return self.reply(404, {})
        except Invalid as error:
            return self.reply(422, {"code": str(error)})
        except (KeyError, ValueError, TypeError, RecursionError):
            return self.reply(400, {"code": "INVALID_PACKAGE"})
        self.reply(200, result)


HTTPServer(("0.0.0.0", 8080), Runner).serve_forever()
