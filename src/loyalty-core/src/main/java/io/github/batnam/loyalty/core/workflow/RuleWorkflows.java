package io.github.batnam.loyalty.core.workflow;

import io.github.batnam.loyalty.core.approval.ApprovalRequest;
import io.github.batnam.loyalty.core.audit.AuditLogWriter;
import io.github.batnam.loyalty.core.error.CoreException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class RuleWorkflows {
    public enum Mode { OFF, OBSERVE, COORDINATE, PAUSED }
    public enum Owner { ROCHALLOR, BPM }
    public record Route(Mode mode, Owner owner, int version) {}
    public record Case(long requestId, long programId, Mode mode, Owner owner, String definitionId,
                       int version, String businessKey, String instanceId, String state, String decision,
                       long ruleId, int revision, String policyVersion, String eventId, String stepExecution,
                       String error, boolean overdue) {}

    private final JdbcTemplate db;
    private final AuditLogWriter audit;
    private final String bank;
    private final String key;
    private final int alertSeconds;
    @Value("${bank.workflow.allow-coordination:false}")
    private boolean coordination;
    @Value("${bank.workflow.observe-program:0}")
    private long observeProgram;

    public RuleWorkflows(JdbcTemplate db, AuditLogWriter audit, @Value("${bank.id:local}") String bank,
                         @Value("${bank.workflow.key:}") String key,
                         @Value("${bank.workflow.alert-seconds:3600}") int alertSeconds) {
        this.db = db;
        this.audit = audit;
        this.bank = bank;
        this.key = key;
        this.alertSeconds = alertSeconds;
    }

    public void authorize(String credential) {
        if (key.isBlank() || !key.equals(credential))
            throw new CoreException(org.springframework.http.HttpStatus.FORBIDDEN, "WORKFLOW_SCOPE", "service access required");
    }

    @Transactional
    public Route configure(long program, String actor, Route route) {
        if (route.mode() == null || route.owner() == null || route.version() < 1)
            throw CoreException.badRequest("INVALID_ROUTE", "mode, owner and positive version required");
        if (route.mode() == Mode.COORDINATE && (!coordination || !Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from rule_workflow w join approval_request a on w.request_id=a.approval_request_id
                  where bank=? and w.program_id=? and mode='OBSERVE' and state='MATCHED' and a.status='APPLIED')
                """, Boolean.class, bank, program))))
            throw CoreException.conflict("OBSERVATION_REQUIRED", "release gate or observation missing");
        db.update("""
                insert into rule_workflow_route(bank,program_id,mode,owner,definition_version) values(?,?,?,?,?)
                on conflict(bank,program_id) do update set mode=excluded.mode,owner=excluded.owner,
                    definition_version=excluded.definition_version
                """, bank, program, route.mode().name(), route.owner().name(), route.version());
        audit.record(actor, "WORKFLOW_ROUTE", "program", Long.toString(program), null, route.toString());
        return route;
    }

    public void enqueue(ApprovalRequest request) {
        if (!"RULE_ACTIVATION".equals(request.getRequestType())) return;
        var routes = db.query("""
                select mode,owner,definition_version from rule_workflow_route
                 where bank=? and program_id=? for share
                """, (rs, n) -> new Route(Mode.valueOf(rs.getString(1)), Owner.valueOf(rs.getString(2)),
                rs.getInt(3)), bank, request.getProgramId());
        if (routes.isEmpty() && request.getProgramId() != observeProgram) return;
        // A saved route (including OFF) overrides the local Compose default.
        Route route = routes.isEmpty() ? new Route(Mode.OBSERVE, Owner.ROCHALLOR, 1) : routes.getFirst();
        if (route.mode() == Mode.OFF) return;
        if (route.mode() == Mode.PAUSED || key.isBlank() && route.mode() == Mode.COORDINATE)
            throw CoreException.conflict("WORKFLOW_PAUSED", "new proposals paused");
        db.update("""
                insert into rule_workflow(request_id,bank,program_id,mode,owner,definition_id,definition_version)
                values(?,?,?,?,?,'loyalty-rule',?)
                """, request.getApprovalRequestId(), bank, request.getProgramId(),
                route.mode().name(), route.owner().name(), route.version());
    }

    public Case get(long program, long request) {
        return find(request).stream().filter(item -> item.programId() == program).findFirst()
                .orElseThrow(() -> CoreException.notFound("NO_WORKFLOW", "no workflow linked"));
    }

    List<Case> find(Long request) {
        String filter = request == null
                ? """
                  and w.state not in ('MATCHED','REVIEW') and (w.next_check<=now()
                      or (w.state='WAITING' and w.last_error is null and a.status in ('APPLIED','REJECTED','REVIEW')))
                  order by (w.state='WAITING' and a.status='PENDING'),w.next_check limit 24
                  """
                : "and w.request_id=?";
        return db.query("""
                select w.*,a.status,a.target_id,a.target_version,a.rule_requirements->>'policyVersion' as policy,
                       (w.completed_at is null and extract(epoch from now()-w.opened_at)>=?) as overdue
                  from rule_workflow w join approval_request a on w.request_id=a.approval_request_id
                 where w.bank=? and w.program_id=a.program_id
                """ + filter, (r,n) -> new Case(r.getLong("request_id"), r.getLong("program_id"),
                Mode.valueOf(r.getString("mode")), Owner.valueOf(r.getString("owner")), r.getString("definition_id"),
                r.getInt("definition_version"), r.getString("business_key"), r.getString("instance_id"),
                r.getString("state"), r.getString("status"), r.getLong("target_id"), r.getInt("target_version"),
                r.getString("policy"), r.getString("event_id"), r.getString("step_execution"), r.getString("last_error"),
                r.getBoolean("overdue")), request == null ? new Object[]{alertSeconds,bank}
                : new Object[]{alertSeconds,bank,request});
    }

    boolean update(Case item, String state, String instance, String step, String error) {
        return db.update("""
                update rule_workflow set state=?, instance_id=coalesce(instance_id,?), step_execution=coalesce(step_execution,?),
                    last_error=?, next_check=now() + case when ?::text is not null then interval '3 seconds'
                      when ?='WAITING' and ?='PENDING' then interval '10 seconds' else interval '0.5 seconds' end,
                    completed_at=case when ?='MATCHED' then now() end
                 where bank=? and request_id=? and state=?
                """, state, instance, step, error, error, state, item.decision(), state, bank,
                item.requestId(), item.state()) == 1;
    }
}
