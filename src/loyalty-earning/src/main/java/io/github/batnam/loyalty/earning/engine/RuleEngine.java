package io.github.batnam.loyalty.earning.engine;

import io.github.batnam.loyalty.earning.caps.CapService;
import io.github.batnam.loyalty.earning.policy.PolicyEvaluator;
import io.github.batnam.loyalty.earning.policy.PolicyDelivery;
import io.github.batnam.loyalty.earning.policy.PolicyDelivery.Prepared;
import io.github.batnam.loyalty.earning.consume.EarnEvent;
import io.github.batnam.loyalty.earning.dsl.DslInterpreter;
import io.github.batnam.loyalty.earning.dsl.EarnOutcome;
import io.github.batnam.loyalty.earning.dsl.MemberContext;
import io.github.batnam.loyalty.earning.replay.EarnEventLogRepository;
import io.github.batnam.loyalty.earning.ledger.LedgerClient;
import io.github.batnam.loyalty.earning.ledger.LedgerEarnRequest;
import io.github.batnam.loyalty.earning.member.MemberRef;
import io.github.batnam.loyalty.earning.member.MemberResolver;
import io.github.batnam.loyalty.earning.rule.ActiveRule;
import io.github.batnam.loyalty.earning.rule.Rules;
import io.github.batnam.loyalty.earning.rule.SourceCapConfig;
import io.github.batnam.loyalty.earning.rule.SourceCaps;

import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.transaction.support.TransactionOperations;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * Snapshot all capped grants and their idempotency key in one local transaction.
 * Post to Core outside it. A lost response retries exactly the same evaluation,
 * even when the member's tier, available cap or active rules have changed.
 */
@Service
public class RuleEngine {

    private static final Logger log = LoggerFactory.getLogger(RuleEngine.class);

    private final EarnEventLogRepository sources;
    private final Rules rules;
    private final SourceCaps sourceCaps;
    private final DslInterpreter interpreter;
    private final CapService caps;
    private final PolicyEvaluator policies;
    private final MemberResolver members;
    private final LedgerClient ledger;
    private final PolicyDelivery delivery;
    private final TransactionOperations transactions;
    private final ObjectMapper mapper;

    public RuleEngine(Rules rules, SourceCaps sourceCaps,
                      DslInterpreter interpreter, CapService caps, LedgerClient ledger,
                      PolicyDelivery delivery, TransactionOperations transactions, ObjectMapper mapper,
                      EarnEventLogRepository sources, PolicyEvaluator policies, MemberResolver members) {
        this.members = members;
        this.policies = policies;
        this.sources = sources;
        this.transactions = transactions;
        this.mapper = mapper;
        this.rules = rules;
        this.sourceCaps = sourceCaps;
        this.interpreter = interpreter;
        this.caps = caps;
        this.ledger = ledger;
        this.delivery = delivery;
    }

    public EarnResult process(EarnEvent event, MemberRef member) {
        return processTargets(event, List.of(member), false).stream().findFirst().orElseGet(EarnResult::replay);
    }

    public List<EarnResult> processTargets(EarnEvent event, List<MemberRef> members, boolean scoped) {
        if (!scoped) {
            var next = transactions.execute(tx -> prepareLegacy(event, members));
            return next == null ? List.of() : delivery.send(next).stream().toList();
        }
        var plan = transactions.execute(tx -> freeze(event, members));
        if (plan.resolved()) return deliverAll(plan.receipts().values(), null);
        var programs = plan.targets().stream().map(t -> t.member().programId()).toList();
        List<Prepared> prepared = new ArrayList<>();
        RuntimeException failure = null;
        List<Long> excluded = new ArrayList<>();
        boolean waiting = false;
        for (var original : plan.targets()) {
            try {
                var saved = plan.receipts().get(original.member().programId());
                if (saved != null) {
                    prepared.add(saved);
                    continue;
                }
                var target = enrollment(event, original);
                if (target == null) {
                    excluded.add(original.member().programId());
                    continue;
                }
                if (target.member().memberId() == null) {
                    waiting = true;
                    continue;
                }
                if (target.rules().size() == 1 && target.rules().getFirst().epoch() != null)
                    policies.prefetch(target.member().programId(), event, rules.restore(target.rules().getFirst()).policy());
                var next = transactions.execute(tx -> prepare(event, target, programs));
                prepared.add(next);
                if (next.waiting()) waiting = true;
            } catch (RuntimeException error) {
                if (failure == null) failure = error;
            }
        }
        var delivered = deliverAll(prepared, failure);
        if (!waiting) {
            if (excluded.size() == programs.size()) {
                Object amount = event.payload().get("amount");
                ledger.noTargets(new LedgerClient.NoTargets(event.eventId(), event.customerId(), event.source(),
                        amount == null ? null : new BigDecimal(amount.toString()), currency(event), event.occurredAt()));
                sources.resolve(event.eventId(), "NO_ELIGIBLE_MEMBERS");
            } else {
                if (!excluded.isEmpty()) ledger.closeEnrollment(event.eventId(), excluded);
                sources.resolve(event.eventId(), "TARGETS");
            }
        }
        return delivered;
    }

    private List<EarnResult> deliverAll(Iterable<Prepared> requests, RuntimeException failure) {
        List<EarnResult> results = new ArrayList<>();
        for (var request : requests) {
            try {
                delivery.send(request).ifPresent(results::add);
            } catch (RuntimeException error) {
                if (failure == null) failure = error;
            }
        }
        if (failure != null) throw failure;
        return results;
    }

    private record Target(MemberRef member, List<Rules.Definition> rules, SourceCapConfig sourceCap) {}

    // Only the ordered Targets are frozen. Receipts are read afresh under the same event lock.
    private record Attempt(List<Target> targets, Map<Long,Prepared> receipts, boolean resolved) {}

    // An unenrolled customer has no member ID. Freeze only the permitted programs, never invent an account.
    private Target enrollment(EarnEvent event, Target target) {
        if ("HISTORY_UNKNOWN".equals(target.member().status())) {
            var repaired = members.activeAt(event.customerId(), event.occurredAt()).stream()
                    .filter(m -> m.programId().equals(target.member().programId())).findFirst();
            if (repaired.isEmpty()) return null;
            if (!repaired.get().isActive())
                return new Target(new MemberRef(null, target.member().programId(), "WAITING", null),
                        target.rules(), target.sourceCap());
            if (!target.member().memberId().equals(repaired.get().memberId()))
                throw new IllegalStateException("history repair changed member");
            return new Target(repaired.get(), target.rules(), target.sourceCap());
        }
        if (target.member().memberId() != null) return target;
        long program = target.member().programId();
        var policy = rules.restore(target.rules().getFirst()).policy();
        var window = members.enrollment(event.customerId(), program, event.occurredAt());
        int hours = switch (window.prior()) {
            case "FIRST" -> policy.lookbackHours();
            case "OPTED_OUT" -> policy.rejoinHours();
            case "UNKNOWN" -> throw new IllegalStateException("membership history unavailable");
            default -> 0;
        };
        if (hours == 0) return null;
        var end = event.occurredAt().plusSeconds(3600L * hours);
        var member = window.member();
        if (member == null) return Instant.now().isAfter(end) ? null : target;
        if (member.programId() != program || !member.isActive() || member.memberId() == null
                || member.activeSince() == null || !member.activeSince().isAfter(event.occurredAt()))
            throw new IllegalStateException("invalid enrollment evidence");
        if (member.activeSince().isAfter(end)) return null;
        var rate = target.rules();
        if (policy.enrollmentRate()) {
            rate = rules.snapshot(program, event.source(), member.activeSince());
            if (rate.size() != 1 || rate.getFirst().epoch() == null)
                throw new IllegalStateException("no policy at enrollment");
        } else {
            member = new MemberRef(member.memberId(), program, "ACTIVE", BigDecimal.ONE, null, member.activeSince());
        }
        return new Target(member, rate, target.sourceCap());
    }

    private Attempt freeze(EarnEvent event, List<MemberRef> members) {
        var receipts = delivery.lockReceipts(event.eventId());
        String state = sources.resolution(event.eventId());
        try {
            if ("PLANNED".equals(state)) {
                List<Target> targets = mapper.readValue(sources.plan(event.eventId()), new TypeReference<>() {});
                return new Attempt(targets, receipts, false);
            }
            if (state != null || !receipts.isEmpty()) return new Attempt(List.of(), receipts, true);
            var programs = members.stream().map(MemberRef::programId).toList();
            if (!programs.equals(programs.stream().distinct().sorted().toList())
                    || members.stream().anyMatch(m -> (!m.isActive() && !"HISTORY_UNKNOWN".equals(m.status()))
                    || m.memberId() == null || m.programId() <= 0)) {
                throw new IllegalArgumentException("unexpected earn target set");
            }
            var candidates = new ArrayList<>(members);
            for (long program : rules.enrollmentPrograms(event.source(), event.occurredAt())) {
                if (!programs.contains(program)) candidates.add(new MemberRef(null, program, "WAITING", null));
            }
            candidates.sort(java.util.Comparator.comparing(MemberRef::programId));
            var plan = candidates.stream().map(m -> new Target(m,
                    rules.snapshot(m.programId(), event.source(), event.occurredAt()),
                    sourceCaps.findForSource(m.programId(), event.source()).orElse(null))).toList();
            if (sources.freeze(event.eventId(), mapper.writeValueAsString(plan)) != 1) {
                throw new IllegalStateException("source event is missing");
            }
            return new Attempt(plan, receipts, false);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("cannot persist or read earn plan", error);
        }
    }

    private Prepared prepare(EarnEvent event, Target target, List<Long> programs) {
        // Another worker may have prepared this target during the remote membership lookup.
        var existing = delivery.lockReceipt(event.eventId(), target.member().programId());
        if (existing.isPresent()) return existing.get();
        var active = target.rules().stream().map(rules::restore).toList();
        return save(event, target.member(), active, programs, Optional.ofNullable(target.sourceCap()));
    }

    private Prepared prepareLegacy(EarnEvent event, List<MemberRef> members) {
        var previous = delivery.lockReceipts(event.eventId());
        if (previous.size() > 1 || "PLANNED".equals(sources.resolution(event.eventId()))) {
            throw new IllegalStateException("multi-program evaluation requires its original profile");
        }
        if (!previous.isEmpty()) return previous.firstEntry().getValue();
        if (sources.resolution(event.eventId()) != null) return null;
        if (members.isEmpty()) {
            sources.resolve(event.eventId(), "NO_ELIGIBLE_MEMBERS");
            return null;
        }
        MemberRef member = members.getFirst();
        var active = rules.findActiveForSource(member.programId(), event.source(), event.occurredAt());
        var next = save(event, member, active, null, sourceCaps.findForSource(member.programId(), event.source()));
        if (!next.waiting()) sources.resolve(event.eventId(), "TARGETS");
        return next;
    }

    private Prepared save(EarnEvent event, MemberRef member, List<ActiveRule> active,
                          List<Long> targets, Optional<SourceCapConfig> cap) {
        LedgerEarnRequest batch;
        if (!active.isEmpty() && active.getFirst().policy() != null) {
            var release = active.getFirst();
            batch = policies.evaluate(event, member, release, targets, cap);
            if (release.policy().shadow())
                batch = evaluate(event, member, active.subList(1, active.size()), targets, cap);
        } else {
            batch = evaluate(event, member, active, targets, cap);
        }
        return delivery.prepare(batch, active);
    }

    private LedgerEarnRequest evaluate(EarnEvent event, MemberRef member, List<ActiveRule> active,
                                       List<Long> targets, Optional<SourceCapConfig> sourceCap) {
        Instant now = event.occurredAt();
        long programId = member.programId();
        long memberId = member.memberId();
        MemberContext ctx = new MemberContext(null, member.earnMultiplier().doubleValue());

        List<LedgerEarnRequest.Grant> grants = new ArrayList<>();

        if (active.isEmpty()) {
            log.debug("no active rules for source '{}' on eventId={}", event.source(), event.eventId());
        }
        for (ActiveRule rule : active) {
            EarnOutcome out = interpreter.evaluate(rule.dsl(), event.payload(), ctx);
            if (out.isZero()) {
                continue;
            }
            long capPoints = Math.max(out.qualifyingDelta(), out.redeemableDelta());
            if (!caps.tryConsume(programId, rule.ruleId(), memberId, rule.dsl().caps(), capPoints, now)) {
                log.debug("cap exhausted: rule={} member={} — dropping fire", rule.ruleId(), memberId);
                continue;
            }
            long qualifying = out.qualifyingDelta();
            long redeemable = out.redeemableDelta();
            if (sourceCap.isPresent()) {
                // "More restrictive applies": bound this fire by what the source cap can still absorb.
                long granted = caps.tryConsumeSourceCap(programId, memberId, sourceCap.get(), capPoints, now);
                if (granted < capPoints) {
                    caps.credit(programId, rule.ruleId(), memberId, rule.dsl().caps(), capPoints - granted, now);
                    if (granted <= 0) {
                        log.debug("source cap exhausted: source={} member={} rule={} — dropping fire",
                                event.source(), memberId, rule.ruleId());
                        continue;
                    }
                    // Partial: scale each balance down to the granted total (floor).
                    qualifying = scaled(qualifying, granted, capPoints);
                    redeemable = scaled(redeemable, granted, capPoints);
                }
            }
            String sourceRef = event.eventId() + ":"
                    + (targets == null ? "" : programId + "." + memberId + ".") + rule.ruleId();
            grants.add(new LedgerEarnRequest.Grant(sourceRef, qualifying, redeemable, out.proportional()));
        }

        Object amount = event.payload().get("amount");
        return new LedgerEarnRequest(event.eventId(), event.customerId(), memberId, programId,
                event.source(), amount == null ? null : new BigDecimal(amount.toString()), currency(event), now, grants, targets);
    }

    private static long scaled(long points, long granted, long capPoints) {
        return BigInteger.valueOf(points).multiply(BigInteger.valueOf(granted))
                .divide(BigInteger.valueOf(capPoints)).longValueExact();
    }

    private static String currency(EarnEvent event) {
        Object c = event.payload().get("currency");
        return c == null ? null : String.valueOf(c);
    }
}
