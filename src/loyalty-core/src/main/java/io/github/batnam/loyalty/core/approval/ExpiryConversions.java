package io.github.batnam.loyalty.core.approval;

import io.github.batnam.loyalty.core.audit.AuditLogWriter;
import io.github.batnam.loyalty.core.cohort.CohortRepository;
import io.github.batnam.loyalty.core.error.CoreException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;

/** The original ledger stays intact. Only the expiry projection changes after proof of delivery and grace. */
@Service
public class ExpiryConversions {
    public record Change(long cohortId, int months, int graceDays) {}
    public record Plan(long requestId, long cohortId, long remaining, Instant original, Instant proposed,
                       int graceDays, boolean approved, Instant effectiveAt, boolean applied) {}

    private final JdbcTemplate db;
    private final CohortRepository cohorts;
    private final ApprovalRepository approvals;
    private final AuditLogWriter audit;
    private final ZoneId zone;
    private final String key;

    public ExpiryConversions(JdbcTemplate db, CohortRepository cohorts, ApprovalRepository approvals, AuditLogWriter audit,
                             @Value("${bank.zone:UTC}") String zone, @Value("${bank.expiry.notice-key:}") String key) {
        this.db = db;
        this.cohorts = cohorts;
        this.approvals = approvals;
        this.audit = audit;
        this.zone = ZoneId.of(zone);
        this.key = key;
    }

    @Transactional
    public Plan propose(long program, String actor, Change change) {
        var cohort = cohorts.findById(change.cohortId()).filter(c -> c.getProgramId() == program)
                .orElseThrow(() -> CoreException.notFound("COHORT_UNKNOWN","cohort unavailable"));
        if (change.months() < 1 || change.months() > 1200 || change.graceDays() < 1 || change.graceDays() > 36500)
            throw CoreException.badRequest("INVALID_TERM","positive term and grace required");
        Instant proposed = cohort.getEarnedAt().atZone(zone).plusMonths(change.months()).toInstant();
        if (cohort.remaining() <= 0 || !proposed.isBefore(cohort.getExpiresAt()) ||
                !Instant.now().atZone(zone).plusDays(change.graceDays()).toInstant().isBefore(cohort.getExpiresAt()))
            throw CoreException.conflict("NO_IMPACT","no remaining points eligible for earlier expiry");
        var request = approvals.save(ApprovalRequest.activation(actor,"EXPIRY_CHANGE",program,change.cohortId(),1));
        long id = request.getApprovalRequestId();
        db.update("""
                insert into expiry_conversion(request_id,program_id,cohort_id,remaining,original,proposed,grace_days)
                values (?,?,?,?,?,?,?)
                """, id,program,change.cohortId(),cohort.remaining(),Timestamp.from(cohort.getExpiresAt()),
                Timestamp.from(proposed),change.graceDays());
        var plan = get(program,id);
        audit.record(actor,"ExpiryProposed","expiry_conversion",String.valueOf(id),null,plan.toString());
        return plan;
    }

    public Plan get(long program, long id) {
        return db.query("select * from expiry_conversion where program_id=? and request_id=?", (rs,n) -> {
            var at = rs.getTimestamp("effective_at");
            return new Plan(id,rs.getLong("cohort_id"),rs.getLong("remaining"),rs.getTimestamp("original").toInstant(),
                    rs.getTimestamp("proposed").toInstant(),rs.getInt("grace_days"),rs.getTimestamp("approved_at") != null,
                    at == null ? null : at.toInstant(),rs.getTimestamp("applied_at") != null);
        }, program,id).stream().findFirst().orElseThrow(() -> CoreException.notFound("PLAN_UNKNOWN","plan unavailable"));
    }

    void approve(ApprovalRequest request) {
        long id = request.getApprovalRequestId();
        db.queryForList("select cohort_id from point_cohort where cohort_id=? for update",request.getTargetId());
        int changed = db.update("""
                update expiry_conversion e set approved_at=now() from point_cohort c
                where e.request_id=? and c.cohort_id=e.cohort_id and c.program_id=e.program_id and c.expires_at=e.original
                  and c.expires_at>now() and c.original_amount-c.consumed_amount-c.expired_amount=e.remaining
                  and not exists (select 1 from expiry_conversion other where other.cohort_id=e.cohort_id
                                  and other.approved_at is not null and other.applied_at is null)
                """, id);
        if (changed != 1) throw CoreException.conflict("STALE_COHORT","simulate the remaining points again");
    }

    @Transactional
    public Plan notice(long program, long id, String credential, String ref) {
        if (key.isBlank() || !key.equals(credential))
            throw new CoreException(org.springframework.http.HttpStatus.FORBIDDEN,"NOTICE_DENIED","trusted notifier required");
        if (ref == null || ref.isBlank() || ref.length() > 128)
            throw CoreException.badRequest("NOTICE_REQUIRED","delivery receipt required");
        var plan = get(program,id);
        if (!plan.approved()) throw CoreException.conflict("NOT_APPROVED","checker decision required");
        var now = Instant.now();
        var effective = now.atZone(zone).plusDays(plan.graceDays()).toInstant();
        int recorded;
        try {
            recorded = db.update("""
                    update expiry_conversion set notice_ref=?,notified_at=?,effective_at=?
                     where request_id=? and notice_ref is null
                    """, ref, Timestamp.from(now), Timestamp.from(effective), id);
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            throw CoreException.conflict("OTHER_RECEIPT","delivery receipt already used");
        }
        if (recorded == 1 && !effective.isBefore(plan.original()))
            throw CoreException.conflict("NOTICE_TOO_LATE","grace would exceed the original term");
        if (recorded == 0 && !ref.equals(db.queryForObject(
                "select notice_ref from expiry_conversion where request_id=?",String.class,id)))
            throw CoreException.conflict("OTHER_RECEIPT","notification already confirmed");
        if (recorded == 1) audit.record("notifier","ExpiryNotified","expiry_conversion",String.valueOf(id),null,effective.toString());
        return get(program,id);
    }

    /** A rejoining member processes only their own approved changes. */
    public void applyDue(long program, Instant now, Long member) {
        db.update("""
                with changed as (
                    update point_cohort c set expires_at=greatest(d.proposed,d.effective_at)
                      from expiry_conversion d where d.program_id=? and d.effective_at<=?
                        and d.applied_at is null and d.approved_at is not null and d.effective_at<d.original
                        and c.cohort_id=d.cohort_id and c.expires_at=d.original
                        and (cast(? as bigint) is null or c.member_id=?)
                    returning d.request_id
                )
                update expiry_conversion set applied_at=? where request_id in (select request_id from changed)
                """, program,Timestamp.from(now),member,member,Timestamp.from(now));
    }
}
