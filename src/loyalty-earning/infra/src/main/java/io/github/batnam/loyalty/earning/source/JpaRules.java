package io.github.batnam.loyalty.earning.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.earning.dsl.DslParser;
import io.github.batnam.loyalty.earning.dsl.RuleDsl;
import io.github.batnam.loyalty.earning.rule.ActiveRule;
import io.github.batnam.loyalty.earning.rule.DryRunTarget;
import io.github.batnam.loyalty.earning.rule.Rules;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * JPA-backed adapter for the {@link Rules} port. Bridges the {@code earning_rule} /
 * {@code earn_source} persistence model to the pure evaluation types: it resolves the {@code earn_source}
 * catalogue, runs the hot-path query on {@link RuleRepository}, and — crucially — does the
 * {@code dsl_json} → {@link RuleDsl} parse here (Jackson + {@link DslParser}) so neither the
 * {@code :domain} interpreter nor the {@code :app} evaluation services ever touch JSON or Spring Data.
 */
@Component
public class JpaRules implements Rules {

    private final RuleRepository rules;
    private final EarnSourceRepository sources;
    private final ObjectMapper mapper;

    public JpaRules(RuleRepository rules, EarnSourceRepository sources, ObjectMapper mapper) {
        this.rules = rules;
        this.sources = sources;
        this.mapper = mapper;
    }

    @Override
    public List<ActiveRule> findActiveForSource(long programId, String earnSourceCode, Instant now) {
        return snapshot(programId, earnSourceCode, now).stream().map(this::restore).toList();
    }

    @Override
    public List<Long> enrollmentPrograms(String source, Instant occurredAt) {
        return rules.enrollmentPrograms(source, occurredAt);
    }

    @Override
    public ActiveRule restore(Definition rule) {
        if (rule.epoch() != null) {
            return new ActiveRule(rule.ruleId(), rule.version(), null, PolicyCodec.read(rule.dslJson()), rule.epoch());
        }
        return new ActiveRule(rule.ruleId(), rule.version(), parse(rule.ruleId(), rule.dslJson()));
    }

    @Override
    public List<Definition> snapshot(long programId, String earnSourceCode, Instant now) {
        Optional<EarnSource> source = sources.findByEarnSourceCode(earnSourceCode);
        if (source.isEmpty()) {
            return List.of();
        }
        var release = rules.policyAt(programId, source.get().getEarnSourceId(), now)
                .filter(r -> r.getEffectiveTo() == null || now.isBefore(r.getEffectiveTo()));
        var plan = new java.util.ArrayList<Definition>();
        if (release.isPresent()) {
            var r = release.get();
            // Decode each frozen definition inside its own program's failure boundary.
            boolean shadow = PolicyCodec.tree(r.getDslJson()).path("shadow").asBoolean(false);
            plan.add(new Definition(r.getRuleId(), r.getVersion(), r.getDslJson(), r.getPolicyEpoch()));
            if (!shadow) return List.copyOf(plan);
        }
        for (var legacy : rules.findActiveForSource(programId, source.get().getEarnSourceId(), now))
            plan.add(new Definition(legacy.getRuleId(), legacy.getVersion(), legacy.getDslJson()));
        return List.copyOf(plan);
    }

    @Override
    public Optional<DryRunTarget> findForDryRun(long ruleId) {
        return rules.findById(ruleId).flatMap(rule ->
                sources.findById(rule.getEarnSourceId())
                        .map(src -> new DryRunTarget(rule.getRuleId(), src.getEarnSourceCode(),
                                PolicyCodec.isPolicy(rule.getDslJson()) ? null : parse(rule.getRuleId(), rule.getDslJson()),
                                PolicyCodec.isPolicy(rule.getDslJson()) ? PolicyCodec.read(rule.getDslJson()) : null)));
    }


    private RuleDsl parse(long ruleId, String json) {
        try {
            JsonNode node = mapper.readTree(json);
            return DslParser.parse(node);
        } catch (Exception e) {
            throw new IllegalStateException("corrupt dsl_json for rule " + ruleId, e);
        }
    }
}
