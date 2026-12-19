"""The bank, not the caller, owns the principal, account and decision."""
import pytest

from iam import Evidence


def test_step_up_bound_to_account_value_and_original_key_across_restart(tmp_path):
    path = tmp_path / "proofs"
    proof = {"source": "CIF", "externalId": "42", "account": "0001", "program": 1,
             "reward": 7, "revision": 1, "amountMinor": 5, "currency": "USD", "points": 30}
    with Evidence(path) as lab:
        token = lab.issue("step", proof, expires=20)
        assert not lab.authorize("step", token, proof, "one", now=10)
        lab.register("0001", "CIF", "42")
        assert not lab.authorize("step", token, proof, "one", now=20)
        for field in proof:
            assert not lab.authorize("step", token, {**proof, field: "tampered"}, "one", now=10)
        assert lab.authorize("step", token, proof, "one", now=10)
    with Evidence(path) as lab:
        assert lab.authorize("step", token, proof, "one", now=11)
        assert not lab.authorize("step", token, proof, "two", now=11)
        assert not lab.authorize("approval", token, proof, "one", now=11)


def test_approval_is_bound_to_callback_and_request_version(tmp_path):
    decision = {"actor": "checker", "requestId": 7, "decision": "APPROVED", "version": 1, "programId": 1}
    with Evidence(tmp_path / "auth") as lab:
        token = lab.issue("approval", decision, expires=30)
        for field in decision:
            assert not lab.authorize("approval", token, {**decision, field: 0}, "7", now=11)
        assert lab.authorize("approval", token, decision, "7", now=12)
        assert not lab.authorize("approval", token, decision, "8", now=12)
        with pytest.raises(ValueError):
            lab.context(token, "mobile", now=12)
