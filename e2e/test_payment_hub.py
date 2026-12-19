"""Payment Hub contract checked independently of the loyalty services."""
from uuid import uuid4

import pytest
import requests

from config import HUB_PROBE_CUSTOMER, PAYMENT_HUB as HUB


def test_hub_books_before_disconnect_and_deduplicates(http):
    order = str(uuid4())
    customer = HUB_PROBE_CUSTOMER
    http.put(f"{HUB}/scenario/{customer}", json={"mode": "disconnect"}, timeout=3).raise_for_status()
    payment = {"customerId": customer, "accountNumber": "00001", "amount": 200, "currency": "VND",
               "orderId": order}
    with pytest.raises(requests.ConnectionError):
        http.post(HUB + "/disbursements", json=payment, timeout=3)
    assert http.get(f"{HUB}/disbursements/{order}", timeout=3).json()["status"] == "PENDING"
    http.put(f"{HUB}/scenario/{customer}", json={"mode": "paid"}, timeout=3).raise_for_status()
    receipt = http.get(f"{HUB}/disbursements/{order}", timeout=3).json()
    assert receipt["status"] == "PAID" and receipt["externalRef"]
    assert http.post(HUB + "/disbursements", json=payment, timeout=3).json() == receipt
    assert http.post(HUB + "/disbursements", json={**payment, "amount": 201}, timeout=3).status_code == 409
    rows = http.get(f"{HUB}/statement/{customer}", timeout=3).json()
    assert [row for row in rows if row["orderId"] == order] == [
        {"orderId": order, "amount": 200, "currency": "VND", "requests": 2, "status": "PAID"}]
