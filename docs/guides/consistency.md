# Reconcile a loyalty upgrade

Run these checks on a restored copy first. For cutover, pause new transactions, approvals and scheduled draws. Drain consumers to a recorded position and take consistent backups of all four application databases, Engine and the broker. Preserve provider statements, original request keys and current deployment artifacts. Follow the [release instructions](release.md#replacing-an-earlier-installation) before replacing a broker that stored its logs inside the container.

## Before migration

Run each query using a read-only account in the named database. Keep identifiers in the restricted reconciliation record. Use the same cutoff across exports.

**Core** must explain every difference between the ledger and the two cumulative Member balances. Compare windowed qualifying points separately through the projection. A valid refund can leave debt, so check equality even for negative balances.

```sql
SELECT m.member_id, m.program_id
FROM member m LEFT JOIN point_ledger l USING (member_id, program_id)
GROUP BY m.member_id, m.program_id
HAVING m.redeemable_balance <> coalesce(sum(l.redeemable_delta), 0)
    OR m.qualifying_balance <> coalesce(sum(l.qualifying_delta), 0);

SELECT m.member_id, m.program_id
FROM member m JOIN program p USING (program_id)
WHERE m.tcs_version_accepted > p.current_tcs_version;
```

Investigate historical double debits even when the ledger totals agree. Compare each expired source with its original grant, expenditure, adjustments and refunds. Require fresh acceptance for future terms values. Never infer customer consent from a later Program change.

**Earning** must have valid v1 caps. Check active rules, scheduled drafts and versions pinned by pending grants. Replace invalid rules through maker-checker. A malformed active cap will stop evaluation.

```sql
SELECT r.rule_id, r.version, r.status, c.key
FROM earning_rule r
CROSS JOIN LATERAL jsonb_each(CASE WHEN jsonb_typeof(r.dsl_json->'caps') = 'object'
    THEN r.dsl_json->'caps' ELSE '{}'::jsonb END) c
WHERE CASE WHEN jsonb_typeof(c.value) = 'number'
    THEN (c.value::numeric NOT BETWEEN 0 AND 2147483647 OR trunc(c.value::numeric) <> c.value::numeric)
    ELSE true END;
```

**Audit continuity** must hold in all four databases. Replace `core_audit_log` with `campaign_audit_log`, `earning_audit_log` and `redemption_audit_log` in their respective databases. Preserve evidence of any old discontinuity for independent review. The new append lock protects future writes. It does not repair historical chains.

```sql
SELECT audit_id FROM (
    SELECT audit_id, prev_hash, lag(row_hash) OVER (ORDER BY audit_id) AS previous
    FROM core_audit_log
) chain WHERE nullif(prev_hash, '') IS DISTINCT FROM previous;
```

## Before reopening writes

Deploy matching Core V28, Earning V16, Campaign V5 and Redemption V12 schemas and binaries. Drain older Core writers and pending reservations before installing Redemption V12. Preserve Core’s cashback fences across restores. [Check requeued cashback orders](maintainer.md) before resuming payouts. Keep entry creation and settlement private to Redemption. The T-13 contract now requires the Program and a separate settlement message.

1. **Core V26** reconstructs open holds in reservation order using remaining eligible cohorts known when each hold started. Old records lack exact allocations. Reconcile every open hold, including protected cashback, against the pre-upgrade snapshot. A gap can be backed by an adjustment without a cohort or a subsequent refund. Investigate it before resuming. Never move an unexplained gap onto a newer grant.
2. **Core V27** can open historical `CLOSURE_REVIEW` cases. Verify the closure time against the purchase, refund and expiry. Any correction needs a linked adjustment and an independent checker. Preserve existing ledger entries.
3. **Voucher operations** must compare unmatched `voucher_inbox` rows with provider history. A lost response can leave only the client reference `saga-<id>` locally. Keep the evidence pending until the partner confirms the mapping. Check the late-delivery queue separately. Never resend an uncertain issuance under a new key.
4. **Drawings** created before migration retain their completed results. Entries in open drawings start pending. For each, match the original key, drawing, Program, member and saga. For a paid entry require a committed reservation, the same ledger ID and amount on its Core `Redeemed` entry, and a committed saga whose external reference equals the entry ID. Use [settlement](../openapi/internal/loyalty-campaign.yaml) with the original identifiers and both receipt IDs. Cancel only after confirming release and absence of a debit. Leave uncertain cases pending. A pending entry blocks winner selection.
5. **Operations** must verify acknowledged messages and consumer offsets, configured retention covering the velocity window, and empty unexplained outbox backlogs. Match inventory with committed and outstanding orders. Reconcile all provider statements twice at the same cutoff. Check [service health and restore procedures](maintainer.md) before resuming.

```sql
-- Core, after migration. Investigate positive gaps and any over-allocation.
SELECT r.reservation_id, r.points, coalesce(sum(a.points), 0) AS allocated
FROM point_reservation r LEFT JOIN reservation_cohort a USING (reservation_id)
WHERE r.status = 'RECONCILING' OR (r.status = 'HELD' AND r.held_until > now())
GROUP BY r.reservation_id HAVING r.points <> coalesce(sum(a.points), 0);

-- Redemption
SELECT count(*), min(received_at) FROM voucher_inbox WHERE saga_id IS NULL;
SELECT saga_id, status, updated_at FROM redemption_saga WHERE drawing_params IS NOT NULL;

-- Campaign
SELECT drawing_id, entry_id, saga_id FROM drawing_entry WHERE settlement = 'PENDING';
```

## Stop conditions and recovery

Keep intake paused on unexplained differences, incomplete evidence, missing broker positions or incompatible workers. Preserve the failed state. Restore a compatible set of databases, Engine, broker state and application images in isolation. Compare external bookings since the backup and reconcile by original ID before replay. Reverting application binaries alone can lose settlement state. Require independent sign-off on the opening totals.

The disposable E2E reconciliation and recovery drills cover synthetic statements and four application databases. A live release also needs the target bank's protected identities and network, provider acceptance, sustained peak-load results, a failover and recovery rehearsal including Engine and Kafka, and measured recovery times against agreed targets.
