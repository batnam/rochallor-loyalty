"""The transport journal must survive restarts even when Kafka or the mapper is unavailable."""
import json
import sys
from pathlib import Path
from unittest.mock import Mock

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "adapters"))
from ingress import Journal, import_batch, lookup_customer, receive_kafka


def test_soap_lookup_only_uses_a_matching_reference():
    envelope = b"""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
       <s:Body><LookupResponse xmlns="urn:bank:customer"><reference>r1</reference>
       <externalId>C-00042</externalId></LookupResponse></s:Body></s:Envelope>"""
    assert lookup_customer(envelope, "r1") == "C-00042"
    with pytest.raises(ValueError):
        lookup_customer(envelope, "r2")
    with pytest.raises(ValueError):
        lookup_customer(b"<broken>", "r1")


def test_transport_ack_and_delivery_are_separate(tmp_path, adapter, profile):
    identity = profile["identity"]
    external = {"CIF": "00012", "UUID": "01234567-89ab-4cde-8f01-0123456789ab", "TEXT": "C-00005"}
    data = {"source": identity["source"], "externalId": external[identity["format"]], "amount": "12",
            "stage": "SETTLED", "transactionId": "tx-1", "currency": next(iter(profile["currencies"])),
            "occurredAt": "2026-04-01T00:30:00Z"}
    state = tmp_path / "journal.sqlite"
    message = Mock()
    message.value.return_value = json.dumps(data).encode()
    message.error.return_value = None
    message.headers.return_value = [("source", b"bank"), ("traceparent", b"trace-1"), ("account", b"private")]
    consumer = Mock()
    with Journal(state, adapter, profile) as journal:
        assert receive_kafka(journal, consumer, message) == "ACCEPTED"
        consumer.commit.assert_called_once_with(message=message, asynchronous=False)
        assert journal.receive(data) == "DUPLICATE"
        assert journal.receive({**data, "amount": "42"}) == "CONFLICT"
        assert journal.receive({**data, "currency": "EUR"}) == "REJECTED"
        with pytest.raises(TimeoutError):
            journal.deliver(Mock(side_effect=TimeoutError))
    sent = []
    with Journal(state, adapter, profile) as journal:
        journal.deliver(lambda event, headers: sent.append((event, headers)))
        journal.deliver(lambda event, headers: sent.append((event, headers)))
    assert [event["event"]["eventId"] for event, _ in sent] == ["tx-1"]
    assert sent[0][1] == {"source": "bank", "traceparent": "trace-1"}
    bad = Mock()
    bad.value.return_value = b"<bad JSON>"
    bad.error.return_value = None
    with Journal(state, adapter, profile) as journal:
        assert receive_kafka(journal, consumer, bad) == "REJECTED"
        assert consumer.commit.call_count == 2
        assert journal.issues() == ["CONFLICT", "REJECTED", "REJECTED"]


def test_completed_file_is_resumable_and_idempotent(tmp_path, adapter, profile):
    if profile["bankId"] != "bank-c":
        pytest.skip("Bank C end-of-day file")
    state = tmp_path / "journal.sqlite"
    records = [f"D,t-{i},C-00042,1234,2026-04-01T00:30:00Z" for i in range(97)]
    records += records[:2] + ["D,t-bad,,1234,2026-04-01T00:30:00Z"]
    lines = ["H,day1,2026-04-01,THB", *records, "T,day1,100,123400"]
    with Journal(state, adapter, profile) as journal:
        for broken in (lines[:-1], lines[:-1] + ["T,day1,100,123401"], [lines[0], *records[1:], lines[-1]]):
            with pytest.raises(ValueError):
                import_batch(journal, "\n".join(broken))
        assert journal.pending() == 0
        invalid_id = 'H,embedded,2026-04-01,THB\nD,hidden,"C-00\n042",1234,2026-04-01T00:30:00Z\nT,embedded,1,1234'
        assert import_batch(journal, invalid_id) == {"REJECTED": 1, "acceptedMinor": 0}
        assert journal.pending() == 0
        original = journal.receive
        count = 0

        def stop(card, **kwargs):
            nonlocal count
            if count == 20:
                raise InterruptedError()
            count += 1
            return original(card, **kwargs)

        journal.receive = stop
        with pytest.raises(InterruptedError):
            import_batch(journal, "\n".join(lines))
        assert journal.pending() == 20
    with Journal(state, adapter, profile) as journal:
        for _ in range(2):
            result = import_batch(journal, "\n".join(lines))
            assert result == {"ACCEPTED": 97, "DUPLICATE": 2, "REJECTED": 1, "acceptedMinor": 119698}
            assert journal.pending() == 97
        with pytest.raises(ValueError):
            import_batch(journal, "\n".join(lines).replace("C-00042", "X-00042"))


@pytest.mark.parametrize("mutation", [{"amountMinor": 1}, {"accountNumber": "private"}, {"eventId": "other"}])
def test_never_checkpoints_a_corrupt_mapping(tmp_path, monkeypatch, profile, mutation):
    code = next(iter(profile["currencies"]))
    source = profile["identity"]["source"]
    card = {"source": source, "externalId": "123", "transactionId": "tx", "amount": "20",
            "stage": "SETTLED", "currency": code, "occurredAt": "2026-04-01T00:30:00Z"}
    response = Mock(status_code=200)
    response.json.return_value = {"schemaVersion": 2, "channel": "card_spend", "source": source, "externalId": "123",
                                  "event": {"eventId": "tx", "amountMinor": 20 * 10**profile["currencies"][code],
                                            "currency": code, "occurredAt": card["occurredAt"], **mutation}}
    monkeypatch.setattr("ingress.requests.post", Mock(return_value=response))
    with Journal(tmp_path / "state", "http://127.0.0.1", profile) as journal:
        with pytest.raises(ValueError):
            journal.receive(card)
        assert journal.pending() == 0
