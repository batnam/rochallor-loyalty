"""Single-worker examples for Kafka, HTTP mapping, SOAP identity responses and closed daily files."""
import csv
import io
import json
import sqlite3
from collections import Counter
from contextlib import closing
from datetime import date, datetime
from decimal import Decimal
from pathlib import Path
from uuid import uuid4
from xml.etree import ElementTree as ET
from zoneinfo import ZoneInfo

import requests


def _bank_key(profile):
    return json.dumps({k: profile[k] for k in ("bankId", "identity", "zone", "currencies")}, sort_keys=True)


class SourceArchive:
    """A second, bank-owned copy of accepted events. Delivery never advances its replay cut."""

    @classmethod
    def create(cls, path: Path, profile: dict):
        path.touch(mode=0o600, exist_ok=False)
        with closing(sqlite3.connect(path)) as db, db:
            db.execute("CREATE TABLE origin (id TEXT, profile TEXT)")
            db.execute("INSERT INTO origin VALUES (?, ?)", (uuid4().hex, _bank_key(profile)))
            db.execute("""CREATE TABLE events (seq INTEGER PRIMARY KEY, event_id TEXT UNIQUE NOT NULL,
                          body TEXT NOT NULL, headers TEXT NOT NULL)""")
        return cls(path, profile)

    def __init__(self, path: Path, profile: dict):
        self.path = path.resolve()
        self.db = sqlite3.connect(self.path.as_uri() + "?mode=rw", uri=True)
        try:
            self.id, self.bank = self.db.execute("SELECT id, profile FROM origin").fetchone()
            if self.bank != _bank_key(profile):
                raise ValueError("archive profile mismatch")
        except Exception:
            self.db.close()
            raise

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.db.close()

    def _append(self, key, body, headers):
        with self.db:
            saved = self.db.execute("SELECT body, headers FROM events WHERE event_id=?", (key,)).fetchone()
            if saved:
                if saved[0] != body:
                    raise ValueError("archived event conflicts with input")
                return saved[1]
            self.db.execute("INSERT INTO events(event_id, body, headers) VALUES (?,?,?)", (key, body, headers))
            return headers

    def _last(self):
        return self.db.execute("SELECT coalesce(max(seq),0) FROM events").fetchone()[0]

    def checkpoint(self):
        return f"{self.id}:{self._last()}"

    def replay(self, publish, *, after: str, through: str):
        """Publish a fixed (after, through] range in admission order. Retry with the same bounds."""
        def position(token):
            origin, _, seq = token.partition(":")
            if origin != self.id or not seq.isdecimal():
                raise ValueError("invalid recovery checkpoint")
            return int(seq)

        start, end = position(after), position(through)
        if start > end or end > self._last():
            raise ValueError("invalid recovery range")
        count = self.db.execute("SELECT count(*) FROM events WHERE seq <= ?", (end,)).fetchone()[0]
        if count != end:
            raise ValueError("incomplete recovery range")
        for body, headers in self.db.execute(
                "SELECT body,headers FROM events WHERE seq > ? AND seq <= ? ORDER BY seq", (start, end)):
            publish(json.loads(body), json.loads(headers))


class Journal:
    """The input offset can advance after a local commit. Kafka delivery has a separate checkpoint."""

    def __init__(self, path: Path, adapter: str, profile: dict, *, archive: SourceArchive | None = None):
        key = _bank_key(profile)
        if archive and archive.bank != key:
            raise ValueError("archive profile mismatch")
        if archive and path.exists() and path.samefile(archive.path):
            raise ValueError("use independent archive storage")
        self.adapter = adapter
        self.profile = profile
        self.archive = archive
        self.db = sqlite3.connect(path)
        self.db.executescript("""
            CREATE TABLE IF NOT EXISTS bank (id INTEGER PRIMARY KEY CHECK(id=1), profile TEXT);
            CREATE TABLE IF NOT EXISTS recovery (id INTEGER PRIMARY KEY CHECK(id=1), archive TEXT, seq INTEGER);
            CREATE TABLE IF NOT EXISTS queue (event_id TEXT PRIMARY KEY, body TEXT, delivered INTEGER DEFAULT 0);
            CREATE TABLE IF NOT EXISTS dlq (reason TEXT, original BLOB);
            CREATE TABLE IF NOT EXISTS batch (id TEXT PRIMARY KEY, original TEXT);
            CREATE TABLE IF NOT EXISTS line (batch TEXT, number INTEGER, outcome TEXT, amount INTEGER,
                                               PRIMARY KEY(batch, number));
        """)
        # Earlier journals only stored the payload. Upgrade without dropping unsent events.
        if "headers" not in {row[1] for row in self.db.execute("PRAGMA table_info(queue)")}:
            self.db.execute("ALTER TABLE queue ADD COLUMN headers TEXT NOT NULL DEFAULT '{}'")
        with self.db:
            self.db.execute("INSERT OR IGNORE INTO bank VALUES (1, ?)", (key,))
        if self.db.execute("SELECT profile FROM bank").fetchone()[0] != key:
            self.db.close()
            raise ValueError("profile mismatch")
        bound = self.db.execute("SELECT archive,seq FROM recovery").fetchone()
        if bound and (not archive or archive.id != bound[0]):
            self.db.close()
            raise ValueError("original recovery archive required")
        if bound and archive._last() < bound[1]:
            self.db.close()
            raise ValueError("archive is behind the delivery journal")
        if not bound and archive:
            try:
                with self.db:
                    for row in self.db.execute("SELECT event_id,body,headers FROM queue ORDER BY rowid"):
                        archive._append(*row)
                    self.db.execute("INSERT INTO recovery VALUES (1, ?, ?)", (archive.id, archive._last()))
            except Exception:
                self.db.close()
                raise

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
                elif self.archive:
                    # Commit the independent copy first. A failed local commit can safely retry the same ID.
                    original = self.archive._append(event_id, body, json.dumps(metadata))
                    self.db.execute("UPDATE queue SET headers=? WHERE event_id=?", (original, event_id))
                    self.db.execute("UPDATE recovery SET seq=?", (self.archive._last(),))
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
