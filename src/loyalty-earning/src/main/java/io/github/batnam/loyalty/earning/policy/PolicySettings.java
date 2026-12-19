package io.github.batnam.loyalty.earning.policy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.batnam.loyalty.earning.source.PolicyCodec;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** Deployment-owned ceilings. A lower scope can narrow, but never relax a parent constraint. */
@ConfigurationProperties("bank.policy")
public record PolicySettings(Limits bank, Map<Long, Limits> programs, Map<Long, Limits> campaigns,
                             Map<String, Source> sources, Valuation valuation) {
    public record Valuation(String currency, BigDecimal amountPerPoint) {
        public Valuation {
            if (currency == null || !currency.matches("[A-Z]{3}") || amountPerPoint == null || amountPerPoint.signum() <= 0)
                throw new IllegalArgumentException("currency and positive point value required");
        }
    }
    public record Limits(Integer maxTokens, Integer lookbackHours, Integer rejoinHours, Long maxPoints,
                         Integer lateHours, Long singleApprovalPoints, Integer singleApprovalMembers,
                         BigDecimal singleApprovalAmount, java.time.Instant mandatoryFrom,
                         Map<String, String> lockedFields, Integer minHistoryDays) {
        public Limits {
            lockedFields = lockedFields == null ? Map.of() : Map.copyOf(lockedFields);
            if (minHistoryDays != null && (minHistoryDays < 30 || minHistoryDays > 36500)
                    || mandatoryFrom != null && maxPoints == null
                    || maxTokens != null && (maxTokens < 1 || maxTokens > 256)
                    || Stream.of(lookbackHours, rejoinHours, lateHours).anyMatch(n -> n != null && (n < 0 || n > 8760))
                    || maxPoints != null && maxPoints < 0 || singleApprovalPoints != null && singleApprovalPoints < 0
                    || singleApprovalMembers != null && singleApprovalMembers < 0
                    || singleApprovalAmount != null && singleApprovalAmount.signum() < 0)
                throw new IllegalArgumentException("invalid policy limit");
        }
    }
    public record Source(Set<Long> programs, Map<String, Expression.Type> fields, String serviceKey,
                         String url, Integer timeoutMillis, Map<String, String> units, boolean requireReference) {
        public Source {
            if (programs == null || fields == null || fields.isEmpty() || programs.isEmpty()
                    || serviceKey == null || serviceKey.isBlank()
                    || timeoutMillis != null && (timeoutMillis <= 0 || timeoutMillis > 5000))
                throw new IllegalArgumentException("incomplete policy source");
            units = units == null ? Map.of() : Map.copyOf(units);
            units.forEach((field, unit) -> {
                if (fields.get(field) != Expression.Type.NUMBER || !unit.matches("[A-Z][A-Z_0-9]{0,31}"))
                    throw new IllegalArgumentException("invalid source unit");
            });
        }

        boolean matches(Policy.Fact fact) {
            return fields.get(fact.field()) == fact.type() && java.util.Objects.equals(units.get(fact.field()), fact.unit());
        }

        @Override public String toString() { return "Source[redacted]"; }
    }

    public PolicySettings {
        programs = programs == null ? Map.of() : Map.copyOf(programs);
        campaigns = campaigns == null ? Map.of() : Map.copyOf(campaigns);
        sources = sources == null ? Map.of() : Map.copyOf(sources);
    }

    public Source source(long program, String key) {
        Source source = sources.get(key);
        if (source == null || !source.programs().contains(program))
            throw new IllegalArgumentException("unauthorized source or field");
        return source;
    }

    public java.util.List<Limits> limits(long program, Long campaign) {
        return Stream.of(bank, programs.get(program), campaign == null ? null : campaigns.get(campaign))
                .filter(java.util.Objects::nonNull).toList();
    }

    public ObjectNode resolve(long program, Long campaign, JsonNode json) {
        if (!(json instanceof ObjectNode object)) throw new IllegalArgumentException("policy required");
        ObjectNode effective = object.deepCopy();
        long cap = Long.MAX_VALUE;
        int tokens = 256;
        int minimumDays = 0;
        int early = bank == null || bank.lookbackHours() == null ? 0 : bank.lookbackHours();
        int rejoin = bank == null || bank.rejoinHours() == null ? 0 : bank.rejoinHours();
        int late = 8760;
        for (var bound : limits(program, campaign)) {
            if (bound.minHistoryDays() != null) minimumDays = Math.max(minimumDays, bound.minHistoryDays());
            if (bound.maxPoints() != null) cap = Math.min(cap, bound.maxPoints());
            if (bound.maxTokens() != null) tokens = Math.min(tokens, bound.maxTokens());
            if (bound.lookbackHours() != null) early = Math.min(early, bound.lookbackHours());
            if (bound.rejoinHours() != null) rejoin = Math.min(rejoin, bound.rejoinHours());
            if (bound.lateHours() != null) late = Math.min(late, bound.lateHours());
        }
        if (!effective.hasNonNull("limit") && cap < Long.MAX_VALUE) effective.put("limit", cap);
        if (!effective.hasNonNull("maxTokens") && tokens < 128) effective.put("maxTokens", tokens);
        if (minimumDays > 0 && !effective.hasNonNull("historyDays")) effective.put("historyDays", minimumDays);
        var policy = PolicyCodec.read(effective.toString());
        for (var bound : limits(program, campaign)) {
            if (!bound.lockedFields().isEmpty()) PolicyCodec.checkLocks(policy, bound.lockedFields());
        }
        if (policy.historyDays() != null && policy.historyDays() < minimumDays
                || policy.lookbackHours() > early || policy.rejoinHours() > rejoin || policy.lateHours() > late
                || policy.maxTokens() > tokens || policy.limit() != null && policy.limit() > cap)
            throw new IllegalArgumentException("policy exceeds deployment limit");
        for (var fact : policy.facts()) {
            if (fact.source() != null && !source(program, fact.source()).matches(fact))
                throw new IllegalArgumentException("unauthorized source field, unit or type");
        }
        return effective;
    }
}
