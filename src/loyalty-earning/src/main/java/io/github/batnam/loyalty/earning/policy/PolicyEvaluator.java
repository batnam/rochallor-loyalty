package io.github.batnam.loyalty.earning.policy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.earning.caps.CapService;
import io.github.batnam.loyalty.earning.consume.EarnEvent;
import io.github.batnam.loyalty.earning.ledger.LedgerEarnRequest;
import io.github.batnam.loyalty.earning.member.MemberRef;
import io.github.batnam.loyalty.earning.rule.ActiveRule;
import io.github.batnam.loyalty.earning.rule.SourceCapConfig;
import io.github.batnam.loyalty.earning.source.PolicyCodec;
import io.github.batnam.loyalty.earning.source.RuleRepository;
import io.github.batnam.loyalty.earning.source.RuleStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A v2 grant, consumption evidence and the enclosing delivery key commit together. */
@Service
public class PolicyEvaluator {
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final RuleRepository rules;
    private final CapService caps;
    private final ZoneId zone;
    private final PolicyFacts inputs;
    private final BankModules modules;
    private final PolicySettings settings;
    private final java.time.Clock clock;

    public PolicyEvaluator(JdbcTemplate db, ObjectMapper mapper, RuleRepository rules, CapService caps, PolicyFacts inputs, java.time.Clock clock,
                           PolicySettings settings, BankModules modules, @Value("${bank.zone:UTC}") String zone) {
        this.modules = modules;
        this.db = db;
        this.mapper = mapper;
        this.rules = rules;
        this.caps = caps;
        this.inputs = inputs;
        this.settings = settings;
        this.clock = clock;
        this.zone = ZoneId.of(zone);
    }

    public void prefetch(long program, EarnEvent event, Policy policy) {
        inputs.prefetch(program, event, policy);
    }

    String period(Policy spec, EarnEvent event) {
        var day = event.occurredAt().atZone(zone).toLocalDate();
        return switch (spec.window()) {
            case DAY -> day.toString();
            case MONTH -> YearMonth.from(day).toString();
            case LIFE -> "LIFE";
        };
    }

    Map<String, Object> facts(EarnEvent event, MemberRef member) {
        var values = new HashMap<>(event.payload());
        values.keySet().removeIf(key -> key.startsWith("_source."));
        values.remove("_module.evidence");
        values.remove("moduleGroup");
        var at = event.occurredAt().atZone(zone);
        values.put("hour", at.getHour());
        values.put("dayOfWeek", at.getDayOfWeek().getValue());
        boolean before = member.activeSince() != null && event.occurredAt().isBefore(member.activeSince());
        values.put("tier", before ? null : member.tierCode());
        values.put("multiplier", before ? null : member.earnMultiplier());
        values.put("membershipHours", member.activeSince() == null ? null :
                Duration.between(member.activeSince(), event.occurredAt()).toHours());
        return values;
    }

    String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("cannot save decision", ex);
        }
    }

    private String settlement(ActiveRule rule, EarnEvent event, MemberRef member, String period) {
        var policy = rule.policy();
        if (policy.closeAfterHours() == 0) return "APPLIED";
        var day = event.occurredAt().atZone(zone).toLocalDate();
        var boundary = policy.window() == Policy.Window.DAY ? day.plusDays(1) : day.withDayOfMonth(1).plusMonths(1);
        var close = boundary.atStartOfDay(zone).toInstant().plusSeconds(policy.closeAfterHours() * 3600L);
        if (clock.instant().isBefore(close)) return "WAITING_CLOSE";
        var received = db.queryForObject("select received_at from earn_event_log where event_id=?",
                java.sql.Timestamp.class, event.eventId()).toInstant();
        if (!received.isBefore(close)) {
            return received.isBefore(close.plusSeconds(3600L * policy.lateHours())) ? "REVIEW_LATE" : "OUTSIDE_WINDOW";
        }
        var start = (policy.window() == Policy.Window.DAY ? day : day.withDayOfMonth(1)).atStartOfDay(zone).toInstant();
        boolean unresolved = Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from earn_event_log l where l.customer_id=? and l.source=?
                   and l.occurred_at>=? and l.received_at<? and (l.occurred_at,l.event_id)<(?,?)
                   and (l.resolution is null or (l.resolution='PLANNED' and exists (
                        select 1 from jsonb_array_elements(l.target_snapshot::jsonb) t
                         where (t->'member'->>'programId')::bigint=?
                   ) and not exists(select 1 from policy_decision d where d.event_id=l.event_id and d.program_id=?)
                     and not exists(select 1 from idempotency_key k where k.event_id=l.event_id and k.program_id=?))))
                """, Boolean.class, event.customerId(), event.source(), java.sql.Timestamp.from(start),
                java.sql.Timestamp.from(close), java.sql.Timestamp.from(event.occurredAt()), event.eventId(),
                member.programId(), member.programId(), member.programId()));
        if (unresolved) return "WAITING_CLOSE";
        boolean earlier = Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from policy_decision d join earn_event_log l using(event_id)
                 where d.program_id=? and d.member_id=? and d.epoch=? and d.period=?
                   and d.state in ('WAITING_CLOSE','WAITING_FACTS')
                   and (l.occurred_at,l.event_id)<(?,?))
                """, Boolean.class, member.programId(), member.memberId(), rule.epoch(), period,
                java.sql.Timestamp.from(event.occurredAt()), event.eventId()));
        return earlier ? "WAITING_CLOSE" : "APPLIED";
    }

    private Awards.Result prior(EarnEvent event, long program, Policy policy, Map<String,Object> values) {
        return db.query("""
                select facts::text,result::text from policy_decision
                 where event_id=? and program_id=? and state in ('WAITING_FACTS','WAITING_CLOSE')
                """, rs -> {
            if (!rs.next()) return null;
            try {
                Map<String,Object> saved = mapper.readValue(rs.getString(1),
                        new com.fasterxml.jackson.core.type.TypeReference<>() {});
                inputs.restore(program, policy, saved, values);
                return mapper.readValue(rs.getString(2), Awards.Result.class);
            } catch (JsonProcessingException ex) {
                throw new IllegalStateException("invalid waiting decision", ex);
            }
        }, event.eventId(), program);
    }

    private void record(EarnEvent event, MemberRef member, ActiveRule rule, String period, Map<String,Object> facts,
                        Awards.Result result, String state) {
        int saved = db.update("""
                insert into policy_decision(event_id,program_id,member_id,rule_id,epoch,period,facts,result,state,retain_until)
                values (?,?,?,?,?,?,cast(? as jsonb),cast(? as jsonb),?,now()+cast(? as integer)*interval '24 hours')
                on conflict(event_id,program_id) do update set facts=excluded.facts,result=excluded.result,
                     state=excluded.state,evaluated_at=now(),retain_until=greatest(policy_decision.retain_until,excluded.retain_until)
                where policy_decision.rule_id=excluded.rule_id and policy_decision.state<>'APPLIED'
                """, event.eventId(), member.programId(), member.memberId(), rule.ruleId(),
                rule.epoch(), period, json(facts), json(result), state, rule.policy().historyDays());
        if (saved != 1) throw new IllegalStateException("decision version mismatch");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerEarnRequest evaluate(EarnEvent event, MemberRef member, ActiveRule rule,
                                      List<Long> targets, Optional<SourceCapConfig> source) {
        var policy = rule.policy();
        String period = period(policy, event);
        long program = member.programId();
        long id = member.memberId();
        rules.lockPolicy("usage:" + program + ":" + id + ":" + event.source());
        var consumed = new HashMap<String, Long>();
        db.query("""
                select g.key, sum(g.value::bigint - coalesce(r.returned,0)),
                       count(*) filter (where coalesce(r.returned,0) < g.value::bigint)
                  from policy_decision d
                  cross join lateral jsonb_each_text(d.result->'grants') g
                  left join returnable_grant r on d.event_id=r.event_id and d.program_id=r.program_id and r.benefit=g.key
                where d.program_id=? and d.member_id=? and d.epoch=? and d.period=? and d.event_id<>?
                  and (d.state=? or (d.state='WAITING_FACTS' and ?))
                group by g.key
                """, rs -> {
            consumed.put(rs.getString(1), rs.getLong(2));
            consumed.put(rs.getString(1) + ".uses", rs.getLong(3));
        }, program, id, rule.epoch(), period, event.eventId(), policy.shadow() ? "SHADOW" : "APPLIED", !policy.shadow());
        long spent = consumed.entrySet().stream().filter(e -> !e.getKey().endsWith(".uses"))
                .mapToLong(Map.Entry::getValue).reduce(0L, Math::addExact);
        var values = facts(event, member);
        var revision = rules.findById(rule.ruleId())
                .filter(r -> r.getProgramId() == program && r.getStatus() == RuleStatus.ACTIVE
                        && r.getVersion() == rule.version() && rule.epoch().equals(r.getPolicyEpoch())
                        && policy.earnSource().equals(event.source()) && policy.equals(PolicyCodec.read(r.getDslJson())));
        if (revision.isEmpty()) {
            if (!policy.shadow()) throw new IllegalStateException("frozen policy revision unavailable");
            record(event, member, rule, period, values, new Awards.Result(Map.of(), java.util.Set.of()), "SHADOW_ERROR");
            return null;
        }
        var campaign = revision.get().getCampaignId();
        long ceiling = settings.limits(program,campaign).stream()
                .filter(limit -> limit.mandatoryFrom() != null && !event.occurredAt().isBefore(limit.mandatoryFrom()))
                .mapToLong(limit -> Math.max(0, limit.maxPoints() - spent)).min().orElse(Long.MAX_VALUE);
        try {
            inputs.populate(program, event, policy, values);
        } catch (IllegalArgumentException invalid) {
            if (!policy.shadow()) throw invalid;
            record(event, member, rule, period, values, new Awards.Result(Map.of(), java.util.Set.of()), "SHADOW_ERROR");
            return null;
        }
        if (member.tierCode() != null && member.activeSince() != null && member.activeSince().isAfter(event.occurredAt())) {
            values.put("tier", member.tierCode());
            values.put("multiplier", member.earnMultiplier());
        }
        var prior = policy.shadow() ? null : prior(event, program, policy, values);
        if (policy.module() != null) modules.populate(program, policy.module(), values);
        if (policy.shadow()) {
            try {
                long available = source.map(cap -> caps.available(program,id,cap,event.occurredAt())).orElse(Long.MAX_VALUE);
                var predicted = policy.allocate(values, consumed, spent, Math.min(ceiling, available));
                record(event, member, rule, period, values, predicted, "SHADOW");
            } catch (IllegalArgumentException | ArithmeticException invalid) {
                record(event, member, rule, period, values, new Awards.Result(Map.of(), java.util.Set.of()), "SHADOW_ERROR");
            }
            return null;
        }
        var state = settlement(rule, event, member, period);
        var result = !"APPLIED".equals(state) ? new Awards.Result(Map.of(), java.util.Set.of())
                : policy.allocate(values, consumed, spent, ceiling);
        if ("WAITING_CLOSE".equals(state)) {
            record(event, member, rule, period, values, result, state);
            return null;
        }
        if (prior != null && !prior.waiting().isEmpty() && policy.limit() == null && ceiling == Long.MAX_VALUE && source.isEmpty()) {
            // A previously settled group, even one worth zero, cannot compete again after a refund.
            var combined = new HashMap<>(prior.grants());
            for (var benefit : policy.benefits()) {
                if (prior.waiting().contains(benefit.group()) && result.grants().containsKey(benefit.key()))
                    combined.put(benefit.key(), result.grants().get(benefit.key()));
            }
            var waiting = new java.util.TreeSet<>(result.waiting());
            waiting.retainAll(prior.waiting());
            result = new Awards.Result(combined, waiting);
        }
        boolean partial = !result.waiting().isEmpty();
        if (partial) {
            state = "WAITING_FACTS";
            if (source.isPresent() || result.grants().isEmpty()) {
                record(event, member, rule, period, values, new Awards.Result(Map.of(), result.waiting()), state);
                return null;
            }
        }
        long requested = result.grants().values().stream().reduce(0L, Math::addExact);
        if (source.isPresent() && requested > 0) {
            long allowed = caps.tryConsumeSourceCap(program, id, source.get(), requested, event.occurredAt());
            if (allowed < requested) result = policy.allocate(values, consumed, spent, allowed);
        }
        record(event, member, rule, period, values, result, state);

        var grants = new ArrayList<LedgerEarnRequest.Grant>();
        String prefix = event.eventId() + ":" + (targets == null ? "" : program + "." + id + ".");
        var recovery = new LedgerEarnRequest.Recovery(policy.floorQualifying(), policy.floorRedeemable(), policy.restoreCap());
        int index = 0;
        for (var benefit : policy.benefits()) {
            long points = result.grants().getOrDefault(benefit.key(), 0L);
            String ref = prefix + rule.ruleId() + (policy.benefits().size() == 1 ? "" : "." + index++);
            if (points > 0 && policy.restoreCap()) {
                db.update("""
                        insert into returnable_grant(source_ref,event_id,program_id,benefit,points,occurred_at,source_cap)
                        values (?,?,?,?,?,?,?::jsonb) on conflict(source_ref) do nothing
                        """, ref, event.eventId(), program, benefit.key(), points, java.sql.Timestamp.from(event.occurredAt()),
                        source.map(this::json).orElse(null));
            }
            if (points > 0) grants.add(new LedgerEarnRequest.Grant(ref,
                    benefit.balance() == Policy.Balance.REDEEMABLE ? 0 : points,
                    benefit.balance() == Policy.Balance.QUALIFYING ? 0 : points, benefit.proportional(), recovery, policy.expiryMonths()));
        }
        Object amount = event.payload().get("amount");
        var request = new LedgerEarnRequest(event.eventId(), event.customerId(), id, program, event.source(),
                amount == null ? null : new BigDecimal(amount.toString()), (String) values.get("currency"),
                event.occurredAt(), grants, targets, partial ? true : null);
        if (partial) {
            String snapshot = json(request);
            if (db.update("""
                    update policy_decision set partial_request=?::jsonb where event_id=? and program_id=?
                      and delivered_partial is distinct from ?::jsonb
                    """,snapshot,event.eventId(),program,snapshot) == 0) return null;
        }
        return request;
    }

    public void confirmPartial(LedgerEarnRequest request) {
        db.update("""
                update policy_decision set delivered_partial=partial_request
                 where event_id=? and program_id=? and partial_request=?::jsonb
                """,request.eventId(), request.programId(),json(request));
    }
}
