package io.github.batnam.loyalty.core.reversal;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Payment evidence only. The ledger and member projections remain exclusively Core Ledger writes. */
@Repository
public class PaymentStore {
    private final JdbcTemplate db;

    public PaymentStore(JdbcTemplate db) {
        this.db = db;
    }

    public record Payment(String eventId, long customerId, long memberId, long programId, String currency,
                          Long amount, long refunded, boolean fullyReversed) {}

    public record Grant(long entryId, long qualifying, long redeemable, boolean proportional,
                        Long cohortId, long expired, Instant occurredAt, String sourceRef,
                        boolean floorQualifying, boolean floorRedeemable, boolean restoreCap,
                        boolean corrected) {}

    public record LegacyGrant(Long cohortId, long expired, String currency, Instant earnedAt, boolean reversed,
                              boolean corrected) {}

    public boolean hasRecordedEarn(String eventId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from point_ledger where entry_type='Earned'
                    and source_ref like '%:%' and regexp_replace(source_ref, ':[^:]+$', '')=?)
                """, Boolean.class, eventId));
    }

    public LegacyGrant legacyGrant(long entryId) {
        return db.queryForObject("""
                select c.cohort_id, c.expired_amount + coalesce(due.free, 0), l.currency, coalesce(l.occurred_at, l.created_at),
                       exists(select 1 from point_ledger r where r.source_ref=l.source_ref and r.entry_type='Reversed'),
                       d.entry_id is not null
                from point_ledger l left join point_cohort c on c.entry_id=l.entry_id
                left join free_cohorts(l.member_id, statement_timestamp()) due
                  on due.cohort_id = c.cohort_id and due.expires_at <= statement_timestamp()
                left join closure_debit d on d.entry_id=l.entry_id where l.entry_id=?
                """, (rs, n) -> new LegacyGrant(rs.getObject(1, Long.class), rs.getLong(2), rs.getString(3),
                        rs.getTimestamp(4).toInstant(), rs.getBoolean(5), rs.getBoolean(6)), entryId);
    }

    public record Refund(long id, String reversalId, String originalId, long customerId, BigDecimal amount,
                         String currency, String status, String reason, Instant createdAt, boolean conflictingReplay) {}

    /** Serialise the two possible first arrivals, including when no payment row exists yet. */
    public void lock(String eventId) {
        db.queryForObject("select 1 from pg_advisory_xact_lock(hashtextextended(?, 41))", Integer.class, eventId);
    }

    public record Unallocated(String eventId, long customerId, String earnSourceCode, BigDecimal amount,
                              String currency, Instant occurredAt) {}

    public void recordUnallocated(Unallocated event, String request, Long amount) {
        int count = db.update("""
                insert into payment_without_target(event_id,customer_id,currency,amount_minor,request)
                values (?,?,?,?,cast(? as jsonb)) on conflict(event_id) do nothing
                """, event.eventId(), event.customerId(), event.currency(), amount, request);
        if (count == 0 && !Boolean.TRUE.equals(db.queryForObject("""
                select request=cast(? as jsonb) from payment_without_target where event_id=?
                """, Boolean.class, request, event.eventId()))) {
            throw new IllegalArgumentException("conflicting no-target decision");
        }
    }

    public boolean unallocated(String eventId) {
        return Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from payment_without_target where event_id=?)",
                Boolean.class, eventId));
    }

    public boolean replayOfKnownGrant(String eventId, String ref, long program, long member, long q, long r) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from payment_grant g join point_ledger l using(entry_id)
                  where g.event_id=? and l.source_ref=? and l.program_id=? and l.member_id=?
                    and l.qualifying_delta=? and l.redeemable_delta=?)
                """, Boolean.class, eventId, ref, program, member, q, r));
    }

    public List<Payment> payments(String eventId) {
        return db.query("select * from payment_earn where event_id=? order by member_id for update", (rs, n) ->
                new Payment(eventId, rs.getLong("customer_id"), rs.getLong("member_id"), rs.getLong("program_id"),
                        rs.getString("currency"), rs.getObject("amount_minor", Long.class), rs.getLong("refunded_minor"),
                        rs.getBoolean("fully_reversed")), eventId);
    }

    public boolean resolveUnallocated(Refund refund) {
        if (!unallocated(refund.originalId())) return false;
        var record = db.queryForMap("select * from payment_without_target where event_id=?", refund.originalId());
        Long amount = (Long) record.get("amount_minor");
        long refunded = (long) record.get("refunded_minor");
        if (refund.customerId() != (long) record.get("customer_id")) {
            resolve(refund, "REJECTED", "CUSTOMER_MISMATCH");
        } else if (refund.currency() != null && !refund.currency().equals(record.get("currency"))) {
            resolve(refund, "REJECTED", "CURRENCY_MISMATCH");
        } else if (amount == null && refund.amount() != null) {
            resolve(refund, "REVIEW", "MISSING_ORIGINAL_AMOUNT");
        } else {
            long original = amount == null ? 0 : amount;
            long increment = refund.amount() == null ? original - refunded
                    : io.github.batnam.loyalty.core.domain.refund.PaymentAmount.minor(refund.amount(), refund.currency());
            if ((boolean) record.get("fully_reversed") || increment > original - refunded) {
                resolve(refund, "REJECTED", "EXCEEDS_ORIGINAL");
            } else {
                db.update("update payment_without_target set refunded_minor=?,fully_reversed=? where event_id=?",
                        refunded + increment, refunded + increment == original, refund.originalId());
                resolve(refund, "APPLIED", "NO_POINTS");
            }
        }
        return true;
    }

    public void insert(Payment p, String request) {
        db.update("""
                insert into payment_earn(event_id, customer_id, member_id, program_id, currency, amount_minor, request)
                values (?, ?, ?, ?, ?, ?, cast(? as jsonb))
                """, p.eventId(), p.customerId(), p.memberId(), p.programId(), p.currency(), p.amount(), request);
    }

    public List<Long> missingTargets(String eventId) {
        return db.queryForList("""
                select value::bigint from
                    (select request from payment_earn where event_id=? limit 1) first_receipt
                    cross join lateral jsonb_array_elements_text(nullif(request->'targetPrograms','null'::jsonb)) target
                 where not exists (select 1 from payment_earn p where p.event_id=? and p.program_id=value::bigint)
                 order by 1
                """, Long.class, eventId, eventId);
    }

    public boolean excluded(String eventId, long program) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from payment_excluded_target where event_id=? and program_id=?)
                """, Boolean.class, eventId, program));
    }

    public void exclude(String eventId, long program) {
        db.update("insert into payment_excluded_target(event_id,program_id) values(?,?) on conflict do nothing",
                eventId, program);
    }

    public Refund lastAppliedRefund(Payment payment) {
        return refunds("""
                where original_id=? and id in (select refund_id from payment_refund_target
                    where program_id=? and (status='APPLIED' or reason='RECOVERY_SHORTFALL'))
                order by id desc limit 1
                """, payment.eventId(), payment.programId()).getFirst();
    }

    /** Only a partial receipt can grow. Every original grant must remain byte-for-byte equivalent in JSON. */
    public boolean extend(String eventId, long program, String snapshot) {
        int saved = db.update("""
                insert into partial_award_history(event_id,program_id,request)
                select event_id,program_id,request from payment_earn
                 where event_id=? and program_id=? and request->>'partial'='true'
                   and (request-'partial'-'grants')=(?::jsonb-'partial'-'grants')
                   and (?::jsonb->'grants') @> (request->'grants')
                   and not exists(select 1 from jsonb_array_elements(request->'grants') old_grant
                        where not exists(select 1 from jsonb_array_elements(?::jsonb->'grants') new_grant
                            where old_grant=new_grant))
                """, eventId, program, snapshot, snapshot, snapshot);
        if (saved != 1) return false;
        db.update("update payment_earn set request=?::jsonb where event_id=? and program_id=?", snapshot, eventId, program);
        return true;
    }

    public boolean matches(String eventId, long programId, String request) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select jsonb_strip_nulls(request)=jsonb_strip_nulls(cast(? as jsonb))
                from payment_earn where event_id=? and program_id=?
                """, Boolean.class, request, eventId, programId));
    }

    public boolean sameSource(String eventId, String request) {
        // A pre-upgrade singleton has no target list and can never acquire additional targets.
        return Boolean.TRUE.equals(db.queryForObject("""
                select request->'targetPrograms' is not null
                   and (request - 'programId' - 'memberId' - 'grants' - 'partial')
                     = (cast(? as jsonb) - 'programId' - 'memberId' - 'grants' - 'partial')
                from payment_earn where event_id=? limit 1
                """, Boolean.class, request, eventId));
    }

    public void linkGrant(String eventId, long programId, long entryId, boolean proportional,
                          boolean floorQualifying, boolean floorRedeemable, boolean restoreCap) {
        db.update("""
                insert into payment_grant(event_id,program_id,entry_id,proportional,floor_qualifying,floor_redeemable,restore_cap)
                values (?,?,?,?,?,?,?)
                """, eventId, programId, entryId, proportional, floorQualifying, floorRedeemable, restoreCap);
    }

    public List<Grant> grants(Payment payment) {
        return db.query("""
                select g.entry_id, l.qualifying_delta, l.redeemable_delta, g.proportional,
                       c.cohort_id, c.expired_amount + coalesce(due.free, 0), coalesce(l.occurred_at, l.created_at),
                       l.source_ref, g.floor_qualifying, g.floor_redeemable, g.restore_cap, d.entry_id is not null
                from payment_grant g join point_ledger l on l.entry_id=g.entry_id
                left join point_cohort c on c.entry_id=g.entry_id
                left join free_cohorts(l.member_id, statement_timestamp()) due
                  on due.cohort_id = c.cohort_id and due.expires_at <= statement_timestamp()
                left join closure_debit d on d.entry_id=g.entry_id
                where g.event_id=? and g.program_id=? order by g.entry_id
                """, (rs, n) -> new Grant(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getBoolean(4),
                rs.getObject(5, Long.class), rs.getLong(6), rs.getTimestamp(7).toInstant(), rs.getString(8),
                rs.getBoolean(9), rs.getBoolean(10), rs.getBoolean(11), rs.getBoolean(12)), payment.eventId(), payment.programId());
    }

    public void shortfall(long refundId, long entryId, long qualifying, long redeemable) {
        db.update("insert into recovery_shortfall(refund_id,entry_id,qualifying,redeemable) values(?,?,?,?)",
                refundId, entryId, qualifying, redeemable);
    }

    public record Shortfall(long id, String eventId, String reversalId, long entryId, long qualifying, long redeemable) {}

    public List<Shortfall> shortfalls(long program, long after) {
        return db.query("""
                select s.id,g.event_id,r.reversal_id,s.entry_id,s.qualifying,s.redeemable
                  from recovery_shortfall s join payment_grant g using(entry_id)
                  join payment_refund r on r.id=s.refund_id where g.program_id=? and s.id>? order by s.id limit 100
                """, (rs,n) -> new Shortfall(rs.getLong(1), rs.getString(2), rs.getString(3),
                rs.getLong(4), rs.getLong(5), rs.getLong(6)), program, after);
    }

    public boolean register(String reversalId, String originalId, long customer, BigDecimal amount, String currency) {
        int inserted = db.update("""
                insert into payment_refund(reversal_id, original_id, customer_id, amount, currency)
                values (?, ?, ?, ?, ?) on conflict (reversal_id) do nothing
                """, reversalId, originalId, customer, amount, currency);
        if (inserted == 0) {
            db.update("""
                    update payment_refund set conflicting_replay=true where reversal_id=?
                      and (original_id,customer_id,amount,currency) is distinct from (?, ?, ?, ?)
                    """, reversalId, originalId, customer, amount, currency);
        }
        return inserted == 1;
    }

    public List<Refund> waiting(String eventId) {
        return refunds("where original_id=? and status='WAITING' order by id for update", eventId);
    }

    public List<Refund> cases(long after) {
        return refunds("where id>? and (status in ('WAITING','REVIEW','REJECTED') or conflicting_replay) order by id limit 100",
                after);
    }

    private List<Refund> refunds(String filter, Object... parameter) {
        return db.query("select * from payment_refund " + filter, (rs, n) ->
                new Refund(rs.getLong("id"), rs.getString("reversal_id"), rs.getString("original_id"),
                        rs.getLong("customer_id"), rs.getBigDecimal("amount"), rs.getString("currency"),
                        rs.getString("status"), rs.getString("reason"), rs.getTimestamp("created_at").toInstant(),
                        rs.getBoolean("conflicting_replay")), parameter);
    }

    public void resolve(Refund refund, String status, String reason) {
        db.update("update payment_refund set status=?, reason=?, resolved_at=now() where id=?",
                status, reason, refund.id());
    }

    public boolean resolved(Refund refund, Payment payment) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from payment_refund_target where refund_id=? and program_id=?)
                """, Boolean.class, refund.id(), payment.programId()));
    }

    public void resolveTarget(Refund refund, Payment payment, String status, String reason) {
        db.update("""
                insert into payment_refund_target(refund_id, program_id, member_id, status, reason)
                values (?,?,?,?,?)
                """, refund.id(), payment.programId(), payment.memberId(), status, reason);
        finish(refund, payment);
    }

    public void finish(Refund refund, Payment payment) {
        db.update("""
                with results as (
                    select status, reason, count(*) over () as n from payment_refund_target
                    where refund_id=? order by (status='REVIEW') desc, (status='REJECTED') desc,
                                               reason nulls first, program_id limit 1
                )
                update payment_refund r set status=t.status, reason=t.reason, resolved_at=now()
                  from results t, payment_earn p
                 where r.id=? and p.event_id=r.original_id and p.program_id=?
                   and t.n+(select count(*) from payment_excluded_target x where x.event_id=p.event_id)
                      =coalesce(jsonb_array_length(nullif(p.request->'targetPrograms','null'::jsonb)),1)
                """, refund.id(), refund.id(), payment.programId());
    }

    public void advance(Payment payment, long refunded, boolean full) {
        db.update("update payment_earn set refunded_minor=?, fully_reversed=? where event_id=? and program_id=?",
                refunded, full, payment.eventId(), payment.programId());
    }

    public void linkReversal(long refundId, long original, long reversed) {
        db.update("insert into payment_clawback values (?, ?, ?)", refundId, original, reversed);
    }
}
