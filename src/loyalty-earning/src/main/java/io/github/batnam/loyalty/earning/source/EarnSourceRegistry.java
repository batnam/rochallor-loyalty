package io.github.batnam.loyalty.earning.source;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.batnam.loyalty.earning.policy.PolicySettings;
import io.github.batnam.loyalty.earning.policy.PolicyPreview;
import io.github.batnam.loyalty.earning.policy.BankModules;
import io.github.batnam.loyalty.earning.audit.AuditLogWriter;
import io.github.batnam.loyalty.earning.dsl.DslValidator;
import io.github.batnam.loyalty.earning.error.EarningException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * The Earn Source Registry (L3 §4 component 3) — the only component that authors Earning Rules. On
 * create it runs the {@link DslValidator} schema gate (loyalty-earning.yaml: dslJson is validated at
 * save), persists a DRAFT, and writes an audit row. Status transitions are approval-gated: → ACTIVE
 * requires a {@code bepApprovalRef} (proof BEP approved the economic change); → ARCHIVED applies
 * directly. Every write is hash-chain audited.
 */
@Service
public class EarnSourceRegistry {

    private final EarnSourceRepository sources;
    private final RuleRepository rules;
    private final DslValidator validator;
    private final AuditLogWriter audit;
    private final PolicySettings settings;
    private final PolicyPreview preview;
    private final BankModules modules;

    public EarnSourceRegistry(EarnSourceRepository sources, RuleRepository rules,
                              DslValidator validator, AuditLogWriter audit, PolicySettings settings,
                              PolicyPreview preview, BankModules modules) {
        this.modules = modules;
        this.settings = settings;
        this.preview = preview;
        this.sources = sources;
        this.rules = rules;
        this.validator = validator;
        this.audit = audit;
    }


    private void release(EarningRule rule, Long requestId) {
        var policy = PolicyCodec.read(rule.getDslJson());
        if (requestId == null || policy.requiredApprovals() != 1)
            throw EarningException.conflict("APPROVAL_REQUIRED", "verified approval level unavailable");
        try {
            policy.checkExclusiveGroups();
        } catch (IllegalArgumentException conflict) {
            throw EarningException.conflict("EXCLUSIVE_CONFLICT", conflict.getMessage());
        }
        var program = rule.getProgramId();
        var source = rule.getEarnSourceId();
        try {
            modules.check(program, policy);
        } catch (EarningException revoked) {
            throw EarningException.conflict("STALE_MODULE", "module grant changed since drafting");
        }
        try {
            var checked = settings.resolve(program, rule.getCampaignId(), PolicyCodec.tree(rule.getDslJson()));
            if (!policy.equals(PolicyCodec.read(checked.toString()))) throw new IllegalArgumentException();
        } catch (IllegalArgumentException invalid) {
            throw EarningException.conflict("STALE_LIMITS", "resubmit under current deployment limits");
        }
        var limits = settings.limits(program, rule.getCampaignId());
        if (limits.stream().anyMatch(b -> b.singleApprovalMembers() != null || b.singleApprovalPoints() != null
                || b.singleApprovalAmount() != null)) {
            Instant end = Instant.now();
            var impact = preview.history(program, policy, end.minus(java.time.Duration.ofDays(30)), end);
            if (impact.missing() > 0 || impact.evaluated() == 0 || limits.stream().anyMatch(b ->
                    b.singleApprovalMembers() != null && impact.affectedMembers() > b.singleApprovalMembers()
                    || b.singleApprovalPoints() != null && impact.affectedPoints() > b.singleApprovalPoints()
                    || b.singleApprovalAmount() != null && (impact.affectedAmount() == null
                        || impact.affectedAmount().compareTo(b.singleApprovalAmount()) > 0)))
                throw EarningException.conflict("APPROVAL_REQUIRED", "insufficient impact evidence for one approval");
        }
        rules.lockPolicy(program + ":" + source);
        var previous = rules.findFirstByProgramIdAndEarnSourceIdAndPolicyEpochIsNotNullOrderByEffectiveFromDesc(
                program, source);
        if (!java.util.Objects.equals(previous.map(EarningRule::getRuleId).orElse(null), policy.previousRuleId()))
            throw EarningException.conflict("STALE_VERSION", "publish against the latest revision");
        Instant start = rule.getEffectiveFrom() == null ? Instant.now() : rule.getEffectiveFrom();
        if (rule.getEffectiveTo() != null && !start.isBefore(rule.getEffectiveTo()))
            throw EarningException.conflict("ILLEGAL_INTERVAL", "effective period has elapsed");
        if (previous.isPresent() && !java.util.Objects.equals(previous.get().getCampaignId(), rule.getCampaignId()))
            throw EarningException.conflict("CAMPAIGN_SCOPE", "successor must preserve campaign scope");
        if (previous.isPresent() && !start.isAfter(previous.get().getEffectiveFrom()))
            throw EarningException.conflict("ILLEGAL_INTERVAL", "start must follow the last release");
        if (!policy.reset() && previous.isPresent()
                && PolicyCodec.read(previous.get().getDslJson()).window() != policy.window())
            throw EarningException.conflict("WINDOW_CHANGE", "a different cap window requires an approved reset");
        long epoch = policy.reset() ? rule.getRuleId() : previous.map(EarningRule::getPolicyEpoch).orElse(rule.getRuleId());
        rule.release(epoch, start);
    }

    public record LimitChange(long ruleId, Long campaignId, RuleStatus status, Long currentLimit,
                              long newLimit, Instant mandatoryFrom) {}

    public List<LimitChange> limitChanges(long program) {
        var changes = new java.util.ArrayList<LimitChange>();
        for (var rule : rules.findByProgramId(program)) {
            if (rule.getStatus() == RuleStatus.ARCHIVED || !PolicyCodec.isPolicy(rule.getDslJson())) continue;
            var limit = PolicyCodec.read(rule.getDslJson()).limit();
            for (var bound : settings.limits(program,rule.getCampaignId())) {
                if (bound.maxPoints() != null && (limit == null || limit > bound.maxPoints()))
                    changes.add(new LimitChange(rule.getRuleId(), rule.getCampaignId(), rule.getStatus(),
                            limit, bound.maxPoints(), bound.mandatoryFrom()));
            }
        }
        return changes;
    }

    public List<EarnSource> listSources() {
        return sources.findAll();
    }

    public EarningRule getRule(long ruleId) {
        return rules.findById(ruleId)
                .orElseThrow(() -> EarningException.notFound("RULE_NOT_FOUND", "rule " + ruleId + " not found"));
    }

    public List<EarningRule> listRules(long programId, RuleStatus status, Long earnSourceId) {
        List<EarningRule> result = (status != null)
                ? rules.findByProgramIdAndStatus(programId, status)
                : rules.findByProgramId(programId);
        if (earnSourceId != null) {
            result = result.stream().filter(r -> earnSourceId.equals(r.getEarnSourceId())).toList();
        }
        return result;
    }

    @Transactional
    public EarningRule createRule(String actor, long programId, Long earnSourceId, JsonNode dslJson,
                                  Instant effectiveFrom, Instant effectiveTo, Long campaignId) {
        var source = sources.findById(earnSourceId)
                .orElseThrow(() -> EarningException.badRequest("EARN_SOURCE_UNKNOWN",
                        "earnSourceId " + earnSourceId + " is not in the catalogue"));

        if (dslJson.path("dslVersion").asInt() == 2) {
            try {
                dslJson = settings.resolve(programId, campaignId, dslJson);
                var spec = PolicyCodec.read(dslJson.toString());
                modules.check(programId, spec);
                if (!spec.earnSource().equals(source.getEarnSourceCode()))
                    throw new IllegalArgumentException("source does not match the selected catalogue entry");
                if (effectiveTo != null && !effectiveTo.isAfter(effectiveFrom == null ? Instant.now() : effectiveFrom))
                    throw new IllegalArgumentException("empty effective interval");
            } catch (IllegalArgumentException ex) {
                throw EarningException.badRequest("DSL_INVALID", ex.getMessage());
            }
        } else {
            validateLegacy(dslJson);
        }

        EarningRule rule = rules.save(EarningRule.draft(
                programId, earnSourceId, dslJson.toString(), effectiveFrom, effectiveTo, campaignId));
        audit.record(actor, "RuleCreated", "earning_rule", String.valueOf(rule.getRuleId()),
                null, dslJson.toString());
        return rule;
    }

    private void validateLegacy(JsonNode dslJson) {
        var errors = validator.validate(dslJson);
        if (!errors.isEmpty())
            throw EarningException.badRequest("DSL_INVALID", "DSL failed schema validation: " + errors);
    }

    @Transactional
    public EarningRule transitionStatus(String actor, long ruleId, RuleStatus target, String bepApprovalRef) {
        return transitionStatus(actor, ruleId, target, bepApprovalRef, null, null);
    }

    @Transactional
    public EarningRule transitionStatus(String actor, long ruleId, RuleStatus target, String bepApprovalRef,
                                         Long requestId, Integer version) {
        EarningRule rule = rules.findByRuleId(ruleId)
                .orElseThrow(() -> EarningException.notFound("RULE_NOT_FOUND", "rule " + ruleId + " not found"));
        String before = rule.getStatus().name();
        switch (target) {
            case ACTIVE -> {
                if (bepApprovalRef == null || bepApprovalRef.isBlank()) {
                    throw EarningException.conflict("APPROVAL_REQUIRED",
                            "activation requires a bepApprovalRef (approval-gated economic change)");
                }
                if (rule.getStatus() == RuleStatus.ARCHIVED) {
                    throw EarningException.conflict("ILLEGAL_TRANSITION", "cannot activate an archived rule");
                }
                if (requestId != null) {
                    if (version == null || rule.getVersion() != version) {
                        throw EarningException.conflict("STALE_VERSION", "rule version changed");
                    }
                    if (rule.getStatus() == RuleStatus.ACTIVE) {
                        if (requestId.equals(rule.getActivationRequestId())) return rule;
                        throw EarningException.conflict("OTHER_ACTIVATION", "rule already activated");
                    }
                    rule.recordActivation(requestId);
                }
                var dsl = PolicyCodec.tree(rule.getDslJson());
                if (dsl.path("dslVersion").asInt() == 2) release(rule, requestId);
                else validateLegacy(dsl);
                rule.activate();
            }
            case ARCHIVED -> {
                if (rule.getPolicyEpoch() != null)
                    throw EarningException.conflict("IMMUTABLE_RELEASE", "publish an approved successor instead");
                rule.archive();
            }
            case DRAFT -> throw EarningException.conflict("ILLEGAL_TRANSITION", "cannot transition back to DRAFT");
        }
        rules.save(rule);
        audit.record(actor, "RuleStatus:" + target, "earning_rule", String.valueOf(ruleId), before, target.name());
        return rule;
    }
}
