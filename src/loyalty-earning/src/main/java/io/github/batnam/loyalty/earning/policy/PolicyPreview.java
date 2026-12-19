package io.github.batnam.loyalty.earning.policy;

import com.fasterxml.jackson.core.type.TypeReference;
import io.github.batnam.loyalty.earning.api.dto.EarningDtos.DryRunReport;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.earning.source.PolicyCodec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import io.github.batnam.loyalty.earning.rule.SourceCaps;
import io.github.batnam.loyalty.earning.rule.SourceCapConfig;
import java.util.*;

@Service
public class PolicyPreview {
    public record Sample(String subject, LocalDate day, Map<String, Object> facts) {}
    public record Request(Object policy, List<Sample> samples, Instant from, Instant to, Long campaignId) {}
    public record Change(String eventId, long qualifying, long redeemable) {}
    public record Report(long totalQualifying, long totalRedeemable, long previousQualifying,
                         long previousRedeemable, int affectedMembers, int missing, int evaluated,
                         List<Awards.Result> samples, int matched, List<DryRunReport.Sample> examples, List<Change> changes, long affectedPoints,
                         java.math.BigDecimal affectedAmount, String currency, List<ModuleRunner.Evidence> modules) {}

    private final JdbcTemplate db;
    private final ObjectMapper mapper;

    private final SourceCaps caps;
    private final PolicySettings settings;

    private final PolicyFacts observations;
    private final BankModules modules;

    public PolicyPreview(JdbcTemplate db, ObjectMapper mapper, SourceCaps caps, PolicySettings settings, PolicyFacts observations, BankModules modules) {
        this.modules = modules;
        this.observations = observations;
        this.settings = settings;
        this.caps = caps;
        this.db = db;
        this.mapper = mapper;
    }

    public record Queue(long pending, long oldestSeconds, boolean warning) {}

    public Queue queue(long program, io.github.batnam.loyalty.earning.config.EarningProperties.Recovery bounds) {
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
                select d.rule_id,d.epoch,d.period,d.state,d.result::text,
                       coalesce((select sum((g->>'qualifyingDelta')::bigint)
                                   from jsonb_array_elements(coalesce(k.evaluation::jsonb,d.delivered_partial)->'grants') g),0),
                       coalesce((select sum((g->>'redeemableDelta')::bigint)
                                   from jsonb_array_elements(coalesce(k.evaluation::jsonb,d.delivered_partial)->'grants') g),0),
                       k.pending_request is not null or (d.state='WAITING_FACTS'
                           and d.partial_request is distinct from d.delivered_partial), d.retain_until, (d.facts->'_module.evidence')::text,
                       (select coalesce(jsonb_object_agg(substr(key,9),value),'{}')::text
                          from jsonb_each(d.facts) where starts_with(key,'_source.')),
                       r.activation_request_id,l.occurred_at,
                       r.dsl_json->'module'->>'digest' is distinct from d.facts->'_module.evidence'->>'digest'
                  from policy_decision d left join idempotency_key k using(event_id,program_id)
                  join earning_rule r on r.rule_id=d.rule_id left join earn_event_log l on l.event_id=d.event_id
                 where d.program_id=? and d.event_id=?
                """, (rs,n) -> {
            try {
                return new Decision(eventId, rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        mapper.readValue(rs.getString(5), Awards.Result.class), rs.getLong(6), rs.getLong(7), rs.getBoolean(8),
                        rs.getTimestamp(9) == null ? null : rs.getTimestamp(9).toInstant(),
                        rs.getString(10) == null ? null : mapper.readValue(rs.getString(10), ModuleRunner.Evidence.class),
                        mapper.readValue(rs.getString(11),new TypeReference<>() {}),rs.getObject(12, Long.class),
                        rs.getTimestamp(13) == null ? null : rs.getTimestamp(13).toInstant(),rs.getBoolean(14));
            } catch (java.io.IOException ex) {
                throw new IllegalStateException("invalid saved decision", ex);
            }
        }, program, eventId).stream().findFirst().orElseThrow(() ->
                io.github.batnam.loyalty.earning.error.EarningException.notFound("DECISION_NOT_FOUND", "no decision"));
    }

    @Transactional
    public Report simulate(long program, Request request) {
        var policy = PolicyCodec.read(settings.resolve(program, request.campaignId(), mapper.valueToTree(request.policy())).toString());
        if (request.samples() != null) {
            if (request.samples().size() > 1000 || request.from() != null || request.to() != null)
                throw new IllegalArgumentException("choose up to 1000 samples or one historical interval");
            var run = new Run(program, policy, caps.findForSource(program, policy.earnSource()).orElse(null));
            for (var sample : request.samples()) {
                if (sample == null || sample.facts() == null) throw new IllegalArgumentException("facts required");
                run.add(sample, 0, 0, null);
            }
            return run.report();
        }
        return history(program, policy, request.from(), request.to());
    }

    public Report history(long program, Policy policy, Instant from, Instant to) {
        if (from == null || to == null || !from.isBefore(to)) throw new IllegalArgumentException("expected from < to");
        var run = new Run(program, policy, caps.findForSource(program, policy.earnSource()).orElse(null));
        db.query("""
                select coalesce(k.member_id,d.member_id), l.occurred_at, coalesce(d.facts,l.payload)::text,
                       coalesce(k.evaluation,d.delivered_partial::text), l.event_id, l.customer_id, r.dsl_json::text,
                       d.state='WAITING_FACTS' or k.pending_request is not null
                  from earn_event_log l
                  left join idempotency_key k on k.event_id=l.event_id and k.program_id=?
                  left join policy_decision d on d.event_id=l.event_id and d.program_id=?
                  left join earning_rule r on r.rule_id=d.rule_id
                 where l.source=? and l.occurred_at>=? and l.occurred_at<? and (k.event_id is not null or d.event_id is not null)
                 order by case when ? then l.occurred_at else coalesce(k.processed_at,d.evaluated_at) end,l.event_id limit 10001
                """, rs -> {
            if (run.evaluated >= 10000) throw new IllegalArgumentException("narrow the simulation interval");
            try {
                Map<String,Object> facts = mapper.readValue(rs.getString(3), new TypeReference<>() {});
                if (policy.facts().stream().anyMatch(f -> f.source() != null)) {
                    var original = rs.getString(7) == null ? List.<Policy.Fact>of() : PolicyCodec.read(rs.getString(7)).facts();
                    var event = new io.github.batnam.loyalty.earning.consume.EarnEvent(rs.getString(5),"history",
                            rs.getTimestamp(2).toInstant(),1,rs.getLong(6),policy.earnSource(),facts);
                    var mapped = new HashMap<String,Object>();
                    observations.populate(program,event,policy,mapped);
                    for (var fact : policy.facts()) {
                        if (fact.source() != null && !original.contains(fact)) facts.put(fact.name(),mapped.get(fact.name()));
                    }
                }
                var previous = mapper.readTree(rs.getString(4) == null ? "{}" : rs.getString(4));
                long q = 0, r = 0;
                for (var grant : previous.path("grants")) {
                    q = Math.addExact(q, grant.path("qualifyingDelta").asLong());
                    r = Math.addExact(r, grant.path("redeemableDelta").asLong());
                }
                int missing = run.missing;
                run.add(new Sample(rs.getString(1), rs.getTimestamp(2).toInstant().atZone(java.time.ZoneId.of(zone)).toLocalDate(), facts), q, r, rs.getString(5));
                if (missing == run.missing && (rs.getBoolean(8) || rs.getString(4) == null)) run.missing++;
            } catch (java.io.IOException ex) {
                throw new IllegalStateException("bad simulation input", ex);
            }
        }, program, program, policy.earnSource(), java.sql.Timestamp.from(from), java.sql.Timestamp.from(to), policy.closeAfterHours() > 0);
        return run.report();
    }

    @org.springframework.beans.factory.annotation.Value("${bank.zone:UTC}")
    private String zone;

    private final class Run {
        final Policy policy;
        record Bucket(String subject, String period) {}
        final Map<Bucket, Map<String,Long>> counters = new HashMap<>();
        final Set<String> affected = new HashSet<>();
        final List<Awards.Result> samples = new ArrayList<>();
        long qualifying, redeemable, previousQ, previousR, affectedPoints, affectedRedeemable;
        int missing, evaluated, matched;
        final List<DryRunReport.Sample> examples = new ArrayList<>();
        final List<Change> changes = new ArrayList<>();

        final SourceCapConfig source;
        final Map<Bucket, Long> sourceUsed = new HashMap<>();

        final long program;
        final List<ModuleRunner.Evidence> evidence = new ArrayList<>();

        Run(long program, Policy policy, SourceCapConfig source) {
            modules.check(program, policy);
            this.program = program;
            this.policy = policy;
            this.source = source;
        }

        long remaining(Bucket key, Long cap) {
            return cap == null ? Long.MAX_VALUE : Math.max(0, cap - sourceUsed.getOrDefault(key, 0L));
        }

        void add(Sample sample, long oldQ, long oldR, String eventId) {
            var day = new Bucket(sample.subject(), "D" + sample.day());
            var month = new Bucket(sample.subject(), "M" + (sample.day() == null ? "" : YearMonth.from(sample.day())));
            var life = new Bucket(sample.subject(), "L");
            var bucket = switch (policy.window()) { case DAY -> day; case MONTH -> month; case LIFE -> life; };
            var used = counters.computeIfAbsent(bucket, b -> new HashMap<>());
            long available = source == null ? Long.MAX_VALUE : Math.min(remaining(day, source.dailyCap()),
                    Math.min(remaining(month, source.monthlyCap()), remaining(life, source.lifetimeCap())));
            var facts = new HashMap<>(sample.facts());
            if (policy.module() != null) {
                var output = modules.classify(program, policy.module(), facts.get("mcc"));
                facts.put("moduleGroup", output.group());
                if (samples.size() < 100) evidence.add(output);
            }
            var result = policy.allocate(facts, used, used.getOrDefault(".total", 0L), available);
            if (!result.waiting().isEmpty()) missing++;
            long q = 0, r = 0;
            for (var benefit : policy.benefits()) {
                Long amount = result.grants().get(benefit.key());
                if (amount == null) continue;
                used.merge(".total", amount, Math::addExact);
                if (source != null) {
                    for (var period : List.of(day, month, life)) sourceUsed.merge(period, amount, Math::addExact);
                }
                used.merge(benefit.key(), amount, Math::addExact);
                used.merge(benefit.key() + ".uses", 1L, Math::addExact);
                if (benefit.balance() != Policy.Balance.REDEEMABLE) q = Math.addExact(q, amount);
                if (benefit.balance() != Policy.Balance.QUALIFYING) r = Math.addExact(r, amount);
            }
            if (q > 0 || r > 0) {
                matched++;
                if (eventId != null && examples.size() < 10) examples.add(new DryRunReport.Sample(eventId, q, r));
            }
            if (oldQ != q || oldR != r) {
                affected.add(sample.subject());
                affectedRedeemable = Math.addExact(affectedRedeemable, Math.abs(r - oldR));
                affectedPoints = Math.addExact(affectedPoints, Math.max(Math.abs(q - oldQ), Math.abs(r - oldR)));
                if (eventId != null && changes.size() < 100) changes.add(new Change(eventId, q - oldQ, r - oldR));
            }
            previousQ = Math.addExact(previousQ, oldQ);
            previousR = Math.addExact(previousR, oldR);
            qualifying = Math.addExact(qualifying, q);
            redeemable = Math.addExact(redeemable, r);
            evaluated++;
            if (samples.size() < 100) samples.add(result);
        }

        Report report() {
            var price = settings.valuation();
            return new Report(qualifying, redeemable, previousQ, previousR, affected.size(), missing, evaluated,
                    samples, matched, examples, changes, affectedPoints,
                    price == null ? null : price.amountPerPoint().multiply(java.math.BigDecimal.valueOf(affectedRedeemable)),
                    price == null ? null : price.currency(), evidence);
        }
    }
}
