package io.github.batnam.loyalty.earning.policy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.earning.config.EarningProperties;
import io.github.batnam.loyalty.earning.engine.EarnResult;
import io.github.batnam.loyalty.earning.engine.IdempotencyKey;
import io.github.batnam.loyalty.earning.engine.IdempotencyRepository;
import io.github.batnam.loyalty.earning.event.PointsEarnedEvent;
import io.github.batnam.loyalty.earning.ledger.LedgerClient;
import io.github.batnam.loyalty.earning.ledger.LedgerEarnRequest;
import io.github.batnam.loyalty.earning.outbox.OutboxRelay;
import io.github.batnam.loyalty.earning.rule.ActiveRule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** Earning's delivery progress for one event and Program. Core owns the Ledger receipt. */
@Service
public class PolicyDelivery {
    private static final Logger log = LoggerFactory.getLogger(PolicyDelivery.class);
    private final IdempotencyRepository idempotency;
    private final LedgerClient ledger;
    private final TransactionOperations transactions;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final OutboxRelay outbox;
    private final EarningProperties props;

    public PolicyDelivery(IdempotencyRepository idempotency, JdbcTemplate db, ObjectMapper mapper,
                          OutboxRelay outbox, EarningProperties props, LedgerClient ledger,
                          TransactionOperations transactions) {
        this.ledger = ledger;
        this.transactions = transactions;
        this.idempotency = idempotency;
        this.db = db;
        this.mapper = mapper;
        this.outbox = outbox;
        this.props = props;
    }

    /** Keep the exact serialized request for acknowledgement, even across worker retries. */
    public static final class Prepared {
        private final LedgerEarnRequest request;
        private final String snapshot;
        private final boolean waiting;

        private Prepared(LedgerEarnRequest request, String snapshot, boolean waiting) {
            this.request = request;
            this.snapshot = snapshot;
            this.waiting = waiting;
        }

        public boolean waiting() { return waiting; }
    }

    // Defer decoding until send, so a corrupt saved request cannot block other Programs.
    private static Prepared saved(IdempotencyKey key) {
        return new Prepared(null, key.getPendingRequest(), false);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public SequencedMap<Long,Prepared> lockReceipts(String eventId) {
        idempotency.lockEvent(eventId);
        var receipts = new LinkedHashMap<Long,Prepared>();
        for (var key : idempotency.findByEventIdOrderByProgramId(eventId))
            receipts.put(key.getProgramId(), saved(key));
        return receipts;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Prepared> lockReceipt(String eventId, long program) {
        idempotency.lockEvent(eventId);
        return idempotency.findById(new IdempotencyKey.Target(eventId, program)).map(PolicyDelivery::saved);
    }

    private LedgerEarnRequest read(String snapshot) {
        try {
            return mapper.readValue(snapshot, LedgerEarnRequest.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot read capped grants", e);
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot store capped grants", e);
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Prepared prepare(LedgerEarnRequest request, List<ActiveRule> active) {
        if (request == null) return new Prepared(null, null, true);
        // Reject invalid totals before committing any cap usage.
        request.qualifyingTotal();
        request.redeemableTotal();
        String snapshot = json(request);
        if (Boolean.TRUE.equals(request.partial())) {
            int changed = db.update("""
                    update policy_decision set partial_request=?::jsonb
                     where event_id=? and program_id=? and state='WAITING_FACTS'
                       and delivered_partial is distinct from ?::jsonb
                    """, snapshot, request.eventId(), request.programId(), snapshot);
            // Other groups may still need facts after every available grant was delivered.
            return changed == 1 ? new Prepared(request, snapshot, true) : new Prepared(null, null, true);
        }
        var versions = active.stream().collect(Collectors.toMap(ActiveRule::ruleId, ActiveRule::version));
        idempotency.save(IdempotencyKey.of(request.eventId(), request.memberId(), request.programId(),
                snapshot, json(versions)));
        return new Prepared(request, snapshot, false);
    }

    /** Only outstanding requests cross the HTTP boundary, between the two local transactions. */
    public Optional<EarnResult> send(Prepared prepared) {
        if (prepared.snapshot == null) return Optional.empty();
        var request = prepared.request == null ? read(prepared.snapshot) : prepared.request;
        var entryIds = ledger.postEvent(request);
        return Optional.of(transactions.execute(tx -> confirm(request, prepared.snapshot, entryIds)));
    }

    private EarnResult confirm(LedgerEarnRequest request, String snapshot, List<Long> entryIds) {
        boolean partial = Boolean.TRUE.equals(request.partial());
        int confirmed = partial ? db.update("""
                update policy_decision set delivered_partial=partial_request
                 where event_id=? and program_id=? and state='WAITING_FACTS'
                   and partial_request=?::jsonb and delivered_partial is distinct from partial_request
                """, request.eventId(), request.programId(), snapshot)
                : idempotency.delivered(request.eventId(), request.programId(), snapshot);
        if (confirmed == 0) return EarnResult.replay();

        long qualifying = request.qualifyingTotal();
        long redeemable = request.redeemableTotal();
        if (!partial && !entryIds.isEmpty()) {
            var event = PointsEarnedEvent.of(request.eventId(), request.programId(), request.memberId(),
                    qualifying, redeemable, entryIds, request.occurredAt(), request.targetPrograms() != null);
            outbox.enqueue("earning", "PointsEarned", props.topics().pointsEarned(),
                    String.valueOf(request.memberId()), event);
        }
        return new EarnResult(false, entryIds, qualifying, redeemable);
    }

    @Scheduled(fixedDelayString = "${earning.delivery-poll:PT10S}")
    public void retryPending() {
        var pending = transactions.execute(tx ->
                idempotency.claimPending(props.recovery().batchSize(), props.recovery().retrySeconds()));
        for (String snapshot : pending) {
            try {
                send(new Prepared(null, snapshot, false));
            } catch (RuntimeException e) {
                log.warn("Earn delivery pending cause={}", e.getClass().getSimpleName());
            }
        }
    }

    // A pending final evaluation supersedes the confirmed partial, even before Core replies.
    private static final String PROGRESS = """
            coalesce(k.evaluation,d.delivered_partial::text) as evaluation,
            k.pending_request is not null or (d.state='WAITING_FACTS'
                and d.partial_request is distinct from d.delivered_partial) as delivery_pending
            """;

    record Progress(long qualifying, long redeemable, boolean pending, boolean incomplete) {}

    private Progress progress(ResultSet rs) throws SQLException, IOException {
        String evaluation = rs.getString("evaluation");
        boolean pending = rs.getBoolean("delivery_pending");
        long qualifying = 0, redeemable = 0;
        if (evaluation != null) {
            for (var grant : mapper.readTree(evaluation).path("grants")) {
                qualifying = Math.addExact(qualifying, grant.path("qualifyingDelta").asLong());
                redeemable = Math.addExact(redeemable, grant.path("redeemableDelta").asLong());
            }
        }
        return new Progress(qualifying, redeemable, pending,
                evaluation == null || pending || "WAITING_FACTS".equals(rs.getString("state")));
    }

    public record Queue(long pending, long oldestSeconds, boolean warning) {}

    public Queue queue(long program) {
        var bounds = props.recovery();
        return db.queryForObject("""
                select count(*), coalesce(greatest(0,extract(epoch from now()-min(started))),0)::bigint
                from (
                    select l.received_at as started from policy_decision d join earn_event_log l using(event_id)
                    where d.program_id=? and d.state in ('WAITING_FACTS','WAITING_CLOSE','REVIEW_LATE')
                    union all
                    select processed_at from idempotency_key where program_id=? and pending_request is not null
                ) outstanding
                """, (rs,n) -> new Queue(rs.getLong(1), rs.getLong(2),
                        rs.getLong(1) >= bounds.warningCount() || rs.getLong(2) >= 3600L * bounds.warningHours()), program, program);
    }

    public record Decision(String eventId, long ruleId, long epoch, String period, String state,
                           Awards.Result result, long qualifying, long redeemable, boolean deliveryPending, Instant retainUntil, ModuleRunner.Evidence module,
                           Map<String,PolicyFacts.Evidence> observations, Long activationRequestId,
                           Instant occurredAt, boolean evidenceMissing) {}

    @Transactional(readOnly = true)
    public Decision decision(long program, String eventId) {
        return db.query("""
                select d.rule_id,d.epoch,d.period,d.state,d.result::text,d.retain_until,
                       (d.facts->'_module.evidence')::text as evidence,
                       (select coalesce(jsonb_object_agg(substr(key,9),value),'{}')::text
                          from jsonb_each(d.facts) where starts_with(key,'_source.')) as observations,
                       r.activation_request_id,l.occurred_at,
                       r.dsl_json->'module'->>'digest' is distinct from d.facts->'_module.evidence'->>'digest' as evidence_missing,
                       %s
                  from policy_decision d left join idempotency_key k using(event_id,program_id)
                  join earning_rule r on r.rule_id=d.rule_id left join earn_event_log l on l.event_id=d.event_id
                 where d.program_id=? and d.event_id=?
                """.formatted(PROGRESS), (rs,n) -> {
            try {
                var progress = progress(rs);
                var retain = rs.getTimestamp("retain_until");
                var occurred = rs.getTimestamp("occurred_at");
                var evidence = rs.getString("evidence");
                return new Decision(eventId, rs.getLong("rule_id"), rs.getLong("epoch"), rs.getString("period"),
                        rs.getString("state"), mapper.readValue(rs.getString("result"), Awards.Result.class),
                        progress.qualifying(), progress.redeemable(), progress.pending(),
                        retain == null ? null : retain.toInstant(),
                        evidence == null ? null : mapper.readValue(evidence, ModuleRunner.Evidence.class),
                        mapper.readValue(rs.getString("observations"), new TypeReference<>() {}),
                        rs.getObject("activation_request_id", Long.class),
                        occurred == null ? null : occurred.toInstant(), rs.getBoolean("evidence_missing"));
            } catch (IOException ex) {
                throw new IllegalStateException("invalid saved decision", ex);
            }
        }, program, eventId).stream().findFirst().orElseThrow(() ->
                io.github.batnam.loyalty.earning.error.EarningException.notFound("DECISION_NOT_FOUND", "no decision"));
    }

    record HistoricalEvent(String subject, Instant occurredAt, Map<String,Object> facts, String eventId,
                           long customerId, String dsl, Progress progress) {}

    void history(long program, Policy policy, Instant from, Instant to, Consumer<HistoricalEvent> consume) {
        db.query("""
                select coalesce(k.member_id,d.member_id) as subject, l.occurred_at, coalesce(d.facts,l.payload)::text as facts,
                       l.event_id, l.customer_id, r.dsl_json::text, d.state, %s
                  from earn_event_log l
                  left join idempotency_key k on k.event_id=l.event_id and k.program_id=?
                  left join policy_decision d on d.event_id=l.event_id and d.program_id=?
                  left join earning_rule r on r.rule_id=d.rule_id
                 where l.source=? and l.occurred_at>=? and l.occurred_at<? and (k.event_id is not null or d.event_id is not null)
                 order by case when ? then l.occurred_at else coalesce(k.processed_at,d.evaluated_at) end,l.event_id limit 10001
                """.formatted(PROGRESS), rs -> {
            try {
                consume.accept(new HistoricalEvent(rs.getString("subject"), rs.getTimestamp("occurred_at").toInstant(),
                        mapper.readValue(rs.getString("facts"), new TypeReference<>() {}), rs.getString("event_id"),
                        rs.getLong("customer_id"), rs.getString("dsl_json"), progress(rs)));
            } catch (IOException ex) {
                throw new IllegalStateException("bad simulation input", ex);
            }
        }, program, program, policy.earnSource(), Timestamp.from(from), Timestamp.from(to), policy.closeAfterHours() > 0);
    }
}
