"""Single-worker examples for Kafka, HTTP mapping, SOAP identity responses and closed daily files."""
import csv
import io
import json
import sqlite3
from collections import Counter
from datetime import date, datetime
from decimal import Decimal
from pathlib import Path
from xml.etree import ElementTree as ET
from zoneinfo import ZoneInfo

import requests


class Journal:
    """The input offset can advance after a local commit. Kafka delivery has a separate checkpoint."""

    def __init__(self, path: Path, adapter: str, profile: dict):
        self.adapter = adapter
        self.profile = profile
        self.db = sqlite3.connect(path)
        self.db.executescript("""
            CREATE TABLE IF NOT EXISTS bank (id INTEGER PRIMARY KEY CHECK(id=1), profile TEXT);
            CREATE TABLE IF NOT EXISTS queue (event_id TEXT PRIMARY KEY, body TEXT, delivered INTEGER DEFAULT 0);
            CREATE TABLE IF NOT EXISTS dlq (reason TEXT, original BLOB);
            CREATE TABLE IF NOT EXISTS batch (id TEXT PRIMARY KEY, original TEXT);
            CREATE TABLE IF NOT EXISTS line (batch TEXT, number INTEGER, outcome TEXT, amount INTEGER,
                                               PRIMARY KEY(batch, number));
        """)
        # Earlier journals only stored the payload. Upgrade without dropping unsent events.
        if "headers" not in {row[1] for row in self.db.execute("PRAGMA table_info(queue)")}:
            self.db.execute("ALTER TABLE queue ADD COLUMN headers TEXT NOT NULL DEFAULT '{}'")
        key = json.dumps({k: profile[k] for k in ("bankId", "identity", "zone", "currencies")}, sort_keys=True)
        with self.db:
            self.db.execute("INSERT OR IGNORE INTO bank VALUES (1, ?)", (key,))
        if self.db.execute("SELECT profile FROM bank").fetchone()[0] != key:
            self.db.close()
            raise ValueError("profile mismatch")

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.db.close()

    def receive(self, card, *, row=None, headers=None):
        # Connection failures and 5xx are retryable. No offset or line is committed in that case.
        response = requests.post(self.adapter + "/map/card", json=card, timeout=5)
        if response.status_code == 400:
            outcome = "REJECTED"
        elif response.status_code == 204:
            if card.get("stage") not in ("INITIATED", "AUTHORISED", "CANCELLED"):
                raise ValueError("unexpected ignored stage")
            outcome = "IGNORED"
        elif response.status_code == 200:
            envelope = response.json()
            currency = card["currency"]
            units = Decimal(card["amount"]) * (10 ** self.profile["currencies"][currency])
            expected = {"schemaVersion": 2, "source": card["source"], "externalId": card["externalId"],
                        "channel": "card_spend", "event": {"eventId": card["transactionId"], "currency": currency,
                        "amountMinor": units, "occurredAt": card["occurredAt"]}}
            if (card["stage"] != "SETTLED" or envelope != expected
                    or type(envelope["event"]["amountMinor"]) is not int or type(envelope["schemaVersion"]) is not int):
                raise ValueError("mapper changed the settled event")
            outcome = "ACCEPTED"
        else:
            raise RuntimeError(f"unexpected mapping status {response.status_code}")
        with self.db:
            if outcome == "ACCEPTED":
                body = json.dumps(envelope, sort_keys=True, separators=(",", ":"))
                event_id = card["transactionId"]
                metadata = {k: v for k, v in (headers or {}).items() if k in ("source", "traceparent")}
                inserted = self.db.execute("INSERT OR IGNORE INTO queue(event_id,body,headers) VALUES (?,?,?)",
                                           (event_id, body, json.dumps(metadata)))
                if not inserted.rowcount:
                    saved = self.db.execute("SELECT body FROM queue WHERE event_id=?", (event_id,)).fetchone()
                    outcome = "DUPLICATE" if saved[0] == body else "CONFLICT"
            if outcome in ("REJECTED", "CONFLICT"):
                self.db.execute("INSERT INTO dlq VALUES (?,?)", (outcome, json.dumps(card)))
            if row is not None:
                batch, number, amount = row
                self.db.execute("INSERT INTO line VALUES (?,?,?,?)", (batch, number, outcome, amount))
        return outcome

    def deliver(self, publish):
        """publish must return only on broker acknowledgement, or raise on error."""
        for key, body, headers in self.db.execute(
                "SELECT event_id, body, headers FROM queue WHERE delivered=0 ORDER BY rowid"):
            publish(json.loads(body), json.loads(headers))
            with self.db:
                self.db.execute("UPDATE queue SET delivered=1 WHERE event_id=?", (key,))

    def pending(self):
        return self.db.execute("SELECT count(*) FROM queue WHERE delivered=0").fetchone()[0]

    def issues(self):
        return [row[0] for row in self.db.execute("SELECT reason FROM dlq ORDER BY rowid")]


def receive_kafka(journal, consumer, message):
    if message.error():
        raise RuntimeError("Kafka input unavailable")
    try:
        card = json.loads(message.value() or b"")
    except (ValueError, UnicodeError):
        with journal.db:
            journal.db.execute("INSERT INTO dlq VALUES ('REJECTED',?)", (message.value(),))
        result = "REJECTED"
    else:
        headers = {k: v.decode("utf-8") for k, v in (message.headers() or [])
                   if k in ("source", "traceparent") and v is not None}
        result = journal.receive(card, headers=headers)
    consumer.commit(message=message, asynchronous=False)
    return result


def lookup_customer(xml: bytes, reference: str):
    if len(xml) > 65536 or b"<!DOCTYPE" in xml or b"<!ENTITY" in xml:
        raise ValueError("unsupported SOAP message")
    ns = {"s": "http://schemas.xmlsoap.org/soap/envelope/", "c": "urn:bank:customer"}
    try:
        envelope = ET.fromstring(xml.decode("utf-8"))
    except (ET.ParseError, UnicodeError) as error:
        raise ValueError("invalid SOAP response") from error
    matches = envelope.findall("s:Body/c:LookupResponse", ns)
    if envelope.tag != "{%s}Envelope" % ns["s"] or len(matches) != 1:
        raise ValueError("expected one lookup response")
    response = matches[0]
    ids = response.findall("c:externalId", ns)
    if (len(ids) != 1 or not ids[0].text or len(response.findall("c:reference", ns)) != 1
            or response.findtext("c:reference", namespaces=ns) != reference):
        raise ValueError("unmatched lookup response")
    return ids[0].text


def import_batch(journal, text: str):
    """Validate the whole file before admitting any line. Retain each row's first durable outcome."""
    rows = list(csv.reader(io.StringIO(text, newline=""), strict=True))
    if len(rows) < 3 or len(rows[0]) != 4 or len(rows[-1]) != 4:
        raise ValueError("incomplete batch")
    header, batch, day, code = rows[0]
    trailer, closed, count, total = rows[-1]
    if (header != "H" or not batch or trailer != "T" or closed != batch or int(count) != len(rows) - 2
            or code not in journal.profile["currencies"]):
        raise ValueError("batch control mismatch")
    zone = ZoneInfo(journal.profile["zone"])
    expected_day = date.fromisoformat(day)
    scale = journal.profile["currencies"][code]
    amount_sum = 0
    for kind, _, _, minor, timestamp in rows[1:-1]:
        instant = datetime.fromisoformat(timestamp)
        if (kind != "D" or instant.tzinfo is None or instant.astimezone(zone).date() != expected_day
                or not minor.isdecimal() or not 0 < int(minor) <= 2**63 - 1):
            raise ValueError("invalid record or business day")
        amount_sum += int(minor)
    if amount_sum != int(total):
        raise ValueError("batch total mismatch")
    db = journal.db
    with db:
        db.execute("INSERT OR IGNORE INTO batch VALUES (?,?)", (batch, text))
        if db.execute("SELECT original FROM batch WHERE id=?", (batch,)).fetchone()[0] != text:
            raise ValueError("batch ID reused with changed contents")
    saved = {r[0] for r in db.execute("SELECT number FROM line WHERE batch=?", (batch,))}
    for number, (_, key, customer, minor, timestamp) in enumerate(rows[1:-1], 1):
        if number in saved:
            continue
        units, cents = divmod(int(minor), 10**scale)
        major = f"{units}.{cents:02}" if scale else str(units)
        card = {"source": journal.profile["identity"]["source"], "externalId": customer,
                "transactionId": key, "stage": "SETTLED", "occurredAt": timestamp, "amount": major, "currency": code}
        journal.receive(card, row=(batch, number, int(minor)))
    outcomes = list(db.execute("SELECT outcome, amount FROM line WHERE batch=? ORDER BY number", (batch,)))
    return {**Counter(outcome for outcome, _ in outcomes),
            "acceptedMinor": sum(amount for outcome, amount in outcomes if outcome == "ACCEPTED")}
