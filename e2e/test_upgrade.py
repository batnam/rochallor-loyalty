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


def test_upgrade_defers_unsettled_open_draw_but_preserves_closed_results():
    assert upgrade("campaign", 4, """
        INSERT INTO drawing (campaign_id, program_id, entry_window_start, entry_window_end, draw_at, status)
        VALUES (1,1,now()-interval '2 days',now()-interval '1 day',now(),'CLOSED');
        INSERT INTO drawing_entry(drawing_id,member_id,saga_id,idempotency_key)
        VALUES (1,10,20,'open'),(2,11,21,'closed');
    """, """
        SELECT idempotency_key,settlement,ledger_entry_id IS NULL FROM drawing_entry ORDER BY entry_id;
    """).splitlines() == ["open|PENDING|t", "closed|COMMITTED|t"]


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


def test_v25_holds_pin_eligible_cohorts_and_late_closure_needs_one_review():
    assert upgrade("core", 25, """
        INSERT INTO member(program_id,customer_id,status,redeemable_balance) VALUES (1,52,'CLOSED',230);
        INSERT INTO point_ledger(member_id,program_id,entry_type,qualifying_delta,redeemable_delta,
                                 source_ref,occurred_at,created_at)
        SELECT 1,1,'Earned',0,50,ref,now()-earned*interval '1 hour',now()-posted*interval '1 hour'
        FROM (VALUES ('expired',9,9),('posted-late',8,1),('newest',5,5),('old-a',6,6),('old-b',6,6))
             AS grants(ref,earned,posted);
        INSERT INTO point_cohort(entry_id,member_id,program_id,original_amount,consumed_amount,earned_at,expires_at)
        SELECT entry_id,1,1,50,CASE WHEN source_ref='old-a' THEN 20 ELSE 0 END,occurred_at,
               CASE source_ref WHEN 'expired' THEN now()-interval '4 hours'
                               WHEN 'old-a' THEN now()-interval '1 hour' ELSE now()+interval '1 day' END
        FROM point_ledger ORDER BY entry_id;
        INSERT INTO point_ledger(member_id,program_id,entry_type,qualifying_delta,redeemable_delta,source_ref)
        VALUES (1,1,'Redeemed',0,-20,'spent');
        INSERT INTO point_reservation(member_id,program_id,points,status,created_at,held_until)
        VALUES (1,1,10,'HELD',now()-interval '3 hours',now()-interval '1 hour'),
               (1,1,20,'RELEASED',now()-interval '3 hours',now()+interval '1 hour'),
               (1,1,50,'RECONCILING',now()-interval '2 hours',now()-interval '1 hour'),
               (1,1,40,'HELD',now()-interval '90 minutes',now()+interval '1 hour');
        INSERT INTO late_member_closure(member_id,closed_from)
        VALUES (1,now()-interval '330 minutes'),(1,now()-interval '315 minutes');
    """, """
        SELECT r.reservation_id,l.source_ref,r.points FROM reservation_cohort r
        JOIN point_cohort c USING(cohort_id) JOIN point_ledger l USING(entry_id)
        ORDER BY r.reservation_id, c.earned_at, c.cohort_id;
        SELECT a.status,l.source_ref FROM approval_request a JOIN point_ledger l ON l.entry_id=a.target_id
        WHERE a.request_type='CLOSURE_REVIEW';
        SELECT redeemable_balance,(SELECT sum(redeemable_delta) FROM point_ledger) FROM member;
    """).splitlines() == ["3|old-a|30", "3|old-b|20", "4|old-b|30", "4|newest|10", "REVIEW|newest", "230|230"]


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
