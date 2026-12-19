"""Lab transports must not silently cut a file short or apply uncorrelated payment events."""
from pathlib import Path

import pytest

from bank_io import file_roundtrip, soap_identity
from payment_adapter import PayoutJournal


def test_sftp_roundtrip_and_soap_matching(tmp_path):
    source = Path(__file__).resolve().parents[1] / "adapters/samples/bank-c.csv"
    data = file_roundtrip(tmp_path, "purchases.csv", source.read_bytes())
    assert data == source.read_bytes()
    assert soap_identity("branch-42", "C-00042") == "C-00042"


@pytest.mark.parametrize("mode", ["callback", "batch"])
def test_pending_replay_recovery_and_conflicting_receipts(tmp_path, mode):
    db = tmp_path / "payments.db"
    order = {"orderId": "order-1", "source": "RETAIL", "externalId": "00123", "accountNumber": "00042",
             "amountMinor": 1234, "currency": "USD"}
    with PayoutJournal(db, mode) as journal:
        assert journal.claim(order)
        assert not journal.claim(order)
        with pytest.raises(ValueError):
            journal.claim({**order, "amountMinor": 100})
    with PayoutJournal(db, mode) as journal:
        assert journal.lookup("order-1") == {"orderId": "order-1", "status": "PENDING"}
        result = {"orderId": "order-1", "status": "PAID", "externalRef": "ref-0001"}
        for invalid in ({**result, "orderId": "other"}, {**result, "status": "DECLINED"},
                        {**result, "externalRef": ""}):
            with pytest.raises(ValueError):
                journal.complete(invalid)
        assert journal.complete(result)
        assert not journal.complete(result)
        with pytest.raises(ValueError):
            journal.complete({"orderId": "order-1", "status": "DECLINED"})
    with PayoutJournal(db, mode) as journal:
        assert journal.lookup("order-1") == result


@pytest.mark.parametrize("booked", [False, True])
def test_restart_before_send_or_with_lost_callback(tmp_path, monkeypatch, booked):
    from urllib.error import HTTPError
    import payment_adapter

    order = {"orderId": "restart-1", "amountMinor": 120}
    receipt = {"orderId": "restart-1", "status": "PAID", "externalRef": "pay-1"}
    sent = []

    def bank(path, data=None):
        if data:
            assert data == order and not booked and not sent
            sent.append(data)
        elif not booked and not sent:
            raise HTTPError(path, 404, "", {}, None)
        return receipt

    monkeypatch.setattr(payment_adapter, "bank_request", bank)
    db = tmp_path / "restart.db"
    with PayoutJournal(db, "callback") as journal:
        journal.claim(order)
    with PayoutJournal(db, "callback") as journal:
        assert journal.recover(order["orderId"]) == receipt
        assert journal.recover(order["orderId"]) == receipt
        assert not journal.complete(receipt)
    assert len(sent) == int(not booked)
