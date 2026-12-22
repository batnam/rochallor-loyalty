package io.github.batnam.loyalty.redemption.saga;

import io.github.batnam.loyalty.redemption.fulfil.FulfilmentResult;
import io.github.batnam.loyalty.redemption.fulfil.PartnerOutcome;
import io.github.batnam.loyalty.redemption.fulfil.SagaContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Durable bridge between a partner callback, the Engine WAIT and a settlement job. */
@Repository
public class VoucherWorkflows {
    private final JdbcTemplate db;
    private final boolean enabled;

    public VoucherWorkflows(JdbcTemplate db, @Value("${redemption.workflow.url:}") String url) {
        this.db = db;
        enabled = !url.isBlank();
    }

    public void open(long saga) {
        if (enabled) db.update("insert into voucher_workflow(saga_id, definition_version) values (?, 1)", saga);
    }

    /** Commit before trying to match. A failed Core call must leave the evidence available for retry. */
    public void receive(String ref, PartnerOutcome outcome) {
        Object code = outcome.payload() == null ? null : outcome.payload().get("voucherCode");
        db.update("""
                insert into voucher_inbox(external_ref, issued, voucher_code) values (?,?,?)
                on conflict do nothing
                """, ref, outcome.success(), code == null ? null : code.toString());
    }

    /** Both the callback and the HTTP response try this after their own transaction commits. */
    public List<PartnerOutcome> match(String ref, long saga) {
        return db.query("""
                with matched as (
                  update voucher_inbox set saga_id=? where external_ref=? and saga_id is null
                    and received_at >= (select created_at from redemption_saga where saga_id=?)
                  returning id, issued, voucher_code
                ) select issued, voucher_code from matched order by id
                """, (r,n) -> new PartnerOutcome(r.getBoolean(1), ref, r.getString(2) == null
                        ? Map.of() : Map.of("voucherCode", r.getString(2))), saga, ref, saga);
    }

    public boolean issued(long saga) {
        return Boolean.TRUE.equals(db.queryForObject(
                "select exists(select from voucher_inbox where saga_id=? and issued)", Boolean.class, saga));
    }

    public List<String> retryReferences() {
        return db.queryForList("""
                select distinct i.external_ref from voucher_inbox i
                join redemption_saga s on s.external_ref=i.external_ref and s.created_at<=i.received_at
                where i.saga_id is null and s.reward_type_code='THIRD_PARTY_VOUCHER'
                limit 50
                """, String.class);
    }

    public record Intent(String key, SagaContext context) {}

    /** Only the SKU is needed by the voucher adapter. Fulfilment parameters are immutable. */
    public List<Intent> retryReservations() {
        return db.query("""
                with due as (
                  update redemption_saga set updated_at=now() where saga_id in (
                    select saga_id from redemption_saga where status='RESERVED' and reward_type_code='THIRD_PARTY_VOUCHER'
                      and updated_at<now()-interval '10 seconds' order by updated_at limit 10 for update skip locked)
                  returning *
                )
                select d.*, k.idempotency_key, coalesce(r.fulfillment_params->>'sku','UNKNOWN-SKU') as sku
                from due d join redemption_idempotency k using(saga_id) join reward r using(reward_id)
                """, (r,n) -> new Intent(r.getString("idempotency_key"), new SagaContext(r.getLong("saga_id"),
                        null, r.getLong("program_id"), r.getLong("member_id"), 0, null, r.getLong("reward_id"),
                        r.getLong("point_cost"), Map.of("sku", r.getString("sku")))));
    }

    /** Serialize attachment of a freshly observed hold with its independently delivered TTL event. */
    public void lockReservation(long id) {
        db.queryForObject("select 1 from pg_advisory_xact_lock(hashtextextended(?::text, 712))", Integer.class, id);
    }

    /** Called under the saga lock. First evidence wins, even after a worker restart. */
    public boolean record(long saga, FulfilmentResult result) {
        if (result.isPending()) return false;
        int changed = db.update("""
                update voucher_workflow set outcome=?, voucher_code=?, next_attempt=now()
                where saga_id=? and outcome is null
                """, result.isSuccess() ? "ISSUED" : "DECLINED", result.externalRef(), saga);
        return changed == 1 || Boolean.TRUE.equals(db.queryForObject(
                "select exists(select from voucher_workflow where saga_id=?)", Boolean.class, saga));
    }

    public boolean expire(long saga) {
        db.update("""
                update voucher_workflow set outcome='EXPIRED', next_attempt=now()
                where saga_id=? and outcome is null
                """, saga);
        return Boolean.TRUE.equals(db.queryForObject(
                "select exists(select from voucher_workflow where saga_id=? and outcome='ISSUED')", Boolean.class, saga));
    }

    public record Settlement(long sagaId, String code) {}

    public Settlement verify(UUID reference, String instanceId, boolean commit) {
        return db.queryForObject("""
                select saga_id, voucher_code from voucher_workflow
                where reference=? and instance_id=? and outcome=?
                """, (r, n) -> new Settlement(r.getLong(1), r.getString(2)),
                reference, instanceId, commit ? "ISSUED" : "DECLINED");
    }

    public record Pending(UUID reference, int version, String instanceId, String outcome) {}

    public List<Pending> claim() {
        // Commit the lease before HTTP. A crash or lost response leaves a retryable row.
        return db.query("""
                update voucher_workflow set next_attempt=now()+interval '10 seconds' where saga_id in
                  (select saga_id from voucher_workflow where next_attempt<=now()
                   order by next_attempt limit 10 for update skip locked)
                returning reference, definition_version, instance_id, outcome
                """, (r, n) -> new Pending(r.getObject(1, UUID.class), r.getInt(2), r.getString(3), r.getString(4)));
    }

    public void link(UUID reference, String instance) {
        db.update("""
                update voucher_workflow set instance_id=?, next_attempt=case when outcome is not null then now() end
                where reference=? and instance_id is null
                """, instance, reference);
    }

    public void signalled(UUID reference) {
        db.update("update voucher_workflow set next_attempt=null, signalled_at=now() where reference=?", reference);
    }
}
