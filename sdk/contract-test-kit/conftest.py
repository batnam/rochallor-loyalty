"""Connect to an adapter or start the packaged reference with synthetic lab settings."""
import json
import subprocess
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]


def pytest_addoption(parser):
    group = parser.getgroup("bank")
    group.addoption("--profile", type=Path, default=ROOT / "docs/deployments/bank-a/profile.json")
    group.addoption("--adapter-url")
    group.addoption("--hub-port", type=int, default=0)
    group.addoption("--capabilities", default="card,payout", help="Comma-separated mandatory capabilities")


@pytest.fixture(scope="session")
def profile(request):
    return json.loads(request.config.getoption("--profile").read_text())


@pytest.fixture(scope="session")
def required(request):
    result = set(request.config.getoption("--capabilities").split(","))
    if not result or result - {"card", "payout"}:
        pytest.fail("Unknown capability requested")
    return result


@pytest.fixture(scope="session")
def adapter(request, bank):
    url = request.config.getoption("--adapter-url")
    if url:
        yield url.rstrip("/")
        return
    executable = ROOT / "adapters/java-reference/build/install/java-reference/bin/java-reference"
    if not executable.is_file():
        pytest.fail("Build the Java adapter with :java-reference:installDist or use --adapter-url")
    with subprocess.Popen([executable, str(request.config.getoption("--profile")), bank.url, "0"],
                          stdout=subprocess.PIPE, text=True) as child:
        try:
            url = child.stdout.readline().strip()
            assert url.startswith("http://127.0.0.1:")
            yield url
        finally:
            child.terminate()
            child.wait(timeout=10)


@pytest.fixture(scope="session")
def bank(request):
    class Hub(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            self.server.bookings.append((self.path, self.headers.get("Idempotency-Key"), body))
            if body["orderId"] == "lost":
                self.close_connection = True
                return
            self.reply(body["orderId"])

        def do_GET(self):
            self.server.lookups.append(self.path)
            self.reply(self.path.split("/")[-1])

        def reply(self, order):
            result = {"orderId": order, "status": "PAID", "externalRef": "ref-" + order}
            if order == "decline":
                result = {"orderId": order, "status": "DECLINED"}
            if order == "wrong":
                result["orderId"] = "different"
            if order == "partial":
                result = {"externalRef": "unconfirmed"}
            self.send_response(503 if order == "temporary" else 200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps(result).encode())

    with ThreadingHTTPServer(("127.0.0.1", request.config.getoption("--hub-port")), Hub) as server:
        server.url = "http://127.0.0.1:" + str(server.server_port)
        server.bookings, server.lookups = [], []
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()
