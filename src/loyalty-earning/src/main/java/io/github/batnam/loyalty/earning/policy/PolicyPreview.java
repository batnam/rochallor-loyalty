package io.github.batnam.loyalty.earning.policy;

import io.github.batnam.loyalty.earning.api.dto.EarningDtos.DryRunReport;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.earning.source.PolicyCodec;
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

    private final PolicyDelivery delivery;
    private final ObjectMapper mapper;

    private final SourceCaps caps;
    private final PolicySettings settings;

    private final PolicyFacts observations;
    private final BankModules modules;

    public PolicyPreview(PolicyDelivery delivery, ObjectMapper mapper, SourceCaps caps, PolicySettings settings, PolicyFacts observations, BankModules modules) {
        this.modules = modules;
        this.observations = observations;
        this.settings = settings;
        this.caps = caps;
        this.delivery = delivery;
        this.mapper = mapper;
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
        var bankZone = java.time.ZoneId.of(zone);
        delivery.history(program, policy, from, to, row -> {
            if (run.evaluated >= 10000) throw new IllegalArgumentException("narrow the simulation interval");
            var at = row.occurredAt().atZone(bankZone);
            var facts = row.dsl() == null ? PolicyFacts.eventFacts(row.facts(), at) : row.facts();
            if (policy.facts().stream().anyMatch(f -> f.source() != null)) {
                var original = row.dsl() == null ? List.<Policy.Fact>of() : PolicyCodec.read(row.dsl()).facts();
                observations.resolve(program, row.customerId(), row.occurredAt(), policy, original, facts);
            }
            int missing = run.missing;
            var previous = row.progress();
            run.add(new Sample(row.subject(), at.toLocalDate(), facts), previous.qualifying(), previous.redeemable(), row.eventId());
            if (missing == run.missing && previous.incomplete()) run.missing++;
        });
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
