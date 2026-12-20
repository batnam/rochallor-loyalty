package io.github.batnam.loyalty.redemption.saga;

import io.github.batnam.loyalty.redemption.fulfil.FulfilmentResult;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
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
