"""Rehearse upgrades on populated pre-FIN schemas without touching the running services' rows."""
import os

import pytest

import config
from database import psql


def upgrade(service, previous, seed, checks):
    if config.ASSUME_RUNNING and os.getenv("E2E_ALLOW_RESTART") != "1":
        pytest.skip("schema rehearsal requires the disposable E2E project")
    migrations = config.SRC_DIR / f"loyalty-{service}" / "src/main/resources/db/migration"
    versions = {int(f.name.split("__")[0][1:]): f.read_text() for f in migrations.glob("V*__*.sql")}
    commands = ["BEGIN;", "CREATE SCHEMA fin_upgrade;", "SET LOCAL search_path TO fin_upgrade;"]
    for number in sorted(versions):
        commands.append(versions[number])
        if number == previous:
            commands.append(seed)
    return psql(service, "\n".join([*commands, checks, "ROLLBACK;"]))


def test_inflight_sagas_and_old_keys_survive_upgrade():
    assert upgrade("redemption", 3, """
        INSERT INTO redemption_saga
            (program_id,member_id,reward_id,reward_type_code,point_cost,reservation_id,status,external_ref)
        VALUES (1,1,2,'THIRD_PARTY_VOUCHER',10,12,'FULFILLING','old-voucher'),
               (1,1,3,'CASHBACK',20,13,'COMMITTED','old-payout');
        INSERT INTO redemption_idempotency(idempotency_key,saga_id) VALUES ('a',1), ('b',2);
    """, """
        SELECT idempotency_key,status,external_ref,reservation_id,order_id IS NULL,late_delivery_at IS NULL
        FROM redemption_saga JOIN redemption_idempotency USING(saga_id) ORDER BY saga_id;
    """).splitlines() == ["a|FULFILLING|old-voucher|12|t|t", "b|COMMITTED|old-payout|13|t|t"]


def test_legacy_balance_and_reversal_survive_upgrade():
    assert upgrade("core", 7, """
        INSERT INTO member(program_id,customer_id) VALUES (1,7);
        INSERT INTO point_ledger(member_id,program_id,entry_type,qualifying_delta,redeemable_delta,source_ref)
        VALUES (1,1,'Earned',25,25,'old'), (1,1,'Reversed',-25,-25,'old');
    """, """
        SELECT count(*),sum(redeemable_delta),sum(qualifying_delta),(SELECT count(*) FROM payment_earn)
        FROM point_ledger WHERE source_ref='old';
        SELECT source,external_id,customer_id FROM customer_identity;
    """).splitlines() == ["2|0|0|0", "CIF|7|7"]


def test_delivered_earn_is_not_requeued_on_upgrade():
    assert upgrade("earning", 3, """
        INSERT INTO idempotency_key(event_id,member_id,program_id) VALUES ('old-event',1,1);
    """, """
        SELECT event_id, pending_request IS NULL, next_attempt IS NULL FROM idempotency_key;
    """) == "old-event|t|t"


def test_program_upgrade_preserves_paid_grant_and_previously_applied_refund():
    assert upgrade("core", 12, """
        INSERT INTO member(program_id,customer_id) VALUES (1,52);
        INSERT INTO point_ledger(member_id,program_id,entry_type,qualifying_delta,redeemable_delta,source_ref)
        VALUES (1,1,'Earned',100,100,'migrate-1:22'),(1,1,'Reversed',-10,-10,'refund/1/1');
        INSERT INTO payment_earn(event_id,member_id,program_id,customer_id,amount_minor,refunded_minor,currency,request)
        VALUES ('migrate-1',1,1,52,100,10,'USD','{"eventId":"migrate-1"}');
        INSERT INTO payment_grant(event_id,entry_id,proportional) VALUES ('migrate-1',1,true);
        INSERT INTO payment_refund(reversal_id,original_id,customer_id,status)
        VALUES ('already','migrate-1',52,'APPLIED');
        INSERT INTO payment_clawback VALUES(1,1,2);
    """, """
        SELECT g.program_id,p.refunded_minor,c.original_entry_id,c.reversed_entry_id,t.status,t.member_id
        FROM payment_earn p JOIN payment_grant g USING(event_id,program_id)
        JOIN payment_clawback c ON c.original_entry_id=g.entry_id
        JOIN payment_refund_target t ON t.refund_id=c.refund_id;
        SELECT legacy_baseline FROM membership_history;
    """).splitlines() == ["1|10|1|2|APPLIED|1", "t"]


def test_target_migration_never_fans_out_an_old_singleton_or_replays_ambiguous_history():
    assert upgrade("earning", 4, """
        INSERT INTO earn_event_log(event_id,source,customer_id,payload,occurred_at)
        VALUES ('unknown','TOPUP',2,'{}',now()), ('pending','TOPUP',2,'{}',now());
        INSERT INTO idempotency_key(event_id,member_id,program_id,pending_request,next_attempt)
        VALUES ('pending',3,1,'{"eventId":"pending"}',now());
    """, """
        SELECT l.event_id,l.resolution,k.program_id,k.pending_request=k.evaluation
        FROM earn_event_log l LEFT JOIN idempotency_key k USING(event_id) ORDER BY l.event_id;
    """).splitlines() == ["pending|TARGETS|1|t", "unknown|LEGACY_REVIEW||"]
