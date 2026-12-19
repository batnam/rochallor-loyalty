"""Isolated lab transport for the Bank C file and customer lookup examples."""
import asyncio
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from xml.etree import ElementTree as ET

import asyncssh
import requests

SOAP = "http://schemas.xmlsoap.org/soap/envelope/"
CUSTOMER = "urn:bank:customer"


def _envelope(operation, values):
    root = ET.Element(f"{{{SOAP}}}Envelope")
    body = ET.SubElement(root, f"{{{SOAP}}}Body")
    element = ET.SubElement(body, f"{{{CUSTOMER}}}{operation}")
    for key, value in values.items():
        ET.SubElement(element, f"{{{CUSTOMER}}}{key}").text = value
    return ET.tostring(root, encoding="utf-8")


def soap_identity(reference, customer):
    from ingress import lookup_customer

    class CustomerService(BaseHTTPRequestHandler):
        def do_POST(self):
            request = ET.fromstring(self.rfile.read(int(self.headers["Content-Length"])))
            ref = request.findtext(f"{{{SOAP}}}Body/{{{CUSTOMER}}}Lookup/{{{CUSTOMER}}}reference")
            if self.path != "/customers" or ref != reference:
                return self.send_error(404)
            result = _envelope("LookupResponse", {"reference": ref, "externalId": customer})
            self.send_response(200)
            self.send_header("Content-Type", "text/xml")
            self.end_headers()
            self.wfile.write(result)

        def log_message(self, *_):
            pass

    with HTTPServer(("127.0.0.1", 0), CustomerService) as server:
        worker = threading.Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            result = requests.post(f"http://127.0.0.1:{server.server_port}/customers",
                                   data=_envelope("Lookup", {"reference": reference}),
                                   headers={"Content-Type": "text/xml", "SOAPAction": "Lookup"}, timeout=5)
            result.raise_for_status()
            return lookup_customer(result.content, reference)
        finally:
            server.shutdown()
            worker.join()


async def _transfer(root, name, contents):
    host_key = asyncssh.generate_private_key("ssh-ed25519")
    client_key = asyncssh.generate_private_key("ssh-ed25519")
    authorized = asyncssh.import_authorized_keys(client_key.export_public_key().decode())
    async with await asyncssh.listen("127.0.0.1", 0, server_host_keys=[host_key],
                                    authorized_client_keys=authorized,
                                    sftp_factory=lambda chan: asyncssh.SFTPServer(chan, chroot=str(root))) as server:
        async with asyncssh.connect("127.0.0.1", server.get_port(), username="fixture", config=None,
                                    client_keys=[client_key], agent_path=None,
                                    known_hosts=([host_key.convert_to_public()], [], [])) as conn:
            async with conn.start_sftp_client() as sftp:
                async with sftp.open(name + ".part", "wb") as file:
                    await file.write(contents)
                await sftp.rename(name + ".part", name)
                async with sftp.open(name, "rb") as file:
                    return await file.read()


def file_roundtrip(root, name, contents):
    if Path(name).name != name or name in {"", ".", ".."}:
        raise ValueError("invalid lab filename")
    return asyncio.run(asyncio.wait_for(_transfer(root, name, contents), timeout=10))
