package io.github.batnam.loyalty.earning.policy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.batnam.loyalty.earning.api.dto.EarningDtos.RuleStatusRequest;
import io.github.batnam.loyalty.earning.audit.AuditLogWriter;
import io.github.batnam.loyalty.earning.error.EarningException;
import io.github.batnam.loyalty.earning.source.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** A checker approves a fixed set of edits. Releasing the resulting drafts remains a separate decision. */
@Service
public class FactUpgrades {
    public record Selection(long ruleId, int version) {}
    public record Change(int previousVersion, Policy.Fact replacement, List<Selection> rules) {}
    public record Dependency(long ruleId, int version, RuleStatus status, Policy.Fact fact) {}
    public record Impact(long redeemable, long qualifying, int evaluated, int missing) {}
    public record Item(Dependency original, Impact before, Impact after) {}
    public record Plan(long upgradeId, long programId, String maker, String status, int version, Long activationRequestId,
                       Policy.Fact replacement, List<Item> items) {}
    private record Proposal(Policy.Fact replacement, List<Item> items) {}

    private final RuleRepository rules;
    private final EarnSourceRegistry registry;
    private final PolicyPreview preview;
    private final PolicySettings settings;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final AuditLogWriter audit;

    public FactUpgrades(RuleRepository rules, EarnSourceRegistry registry, PolicyPreview preview, PolicySettings settings,
                        JdbcTemplate db, ObjectMapper mapper, AuditLogWriter audit) {
        this.rules = rules;
        this.registry = registry;
        this.preview = preview;
        this.settings = settings;
        this.db = db;
        this.mapper = mapper;
        this.audit = audit;
    }

    private Dependency dependency(EarningRule rule, String name, int version) {
        if (!PolicyCodec.isPolicy(rule.getDslJson()) || rule.getStatus() == RuleStatus.ARCHIVED) return null;
        return PolicyCodec.read(rule.getDslJson()).facts().stream()
                .filter(f -> f.name().equals(name) && f.version() == version).findFirst()
                .map(f -> new Dependency(rule.getRuleId(), rule.getVersion(), rule.getStatus(), f)).orElse(null);
    }

    public List<Dependency> dependencies(long program, String name, int version) {
        return rules.findByProgramId(program).stream().map(r -> dependency(r, name, version))
                .filter(Objects::nonNull).sorted(Comparator.comparingLong(Dependency::ruleId)).toList();
    }

    private ObjectNode replace(EarningRule rule, Policy.Fact replacement) {
        try {
            var json = (ObjectNode) mapper.readTree(rule.getDslJson());
            var facts = json.withArray("facts");
            for (int i=0; i<facts.size(); i++) {
                if (replacement.name().equals(facts.get(i).path("name").asText()))
                    facts.set(i, mapper.valueToTree(replacement));
            }
            if (rule.getStatus() == RuleStatus.ACTIVE) {
                json.put("previousRuleId", rule.getRuleId());
                json.put("reset", false);
            }
            return settings.resolve(rule.getProgramId(), rule.getCampaignId(), json);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("invalid stored policy", ex);
        }
    }

    private Impact impact(long program, String json, Instant end) {
        var result = preview.history(program, PolicyCodec.read(json), end.minus(Duration.ofDays(30)), end);
        return new Impact(result.totalRedeemable(), result.totalQualifying(), result.evaluated(), result.missing());
    }

    @Transactional
    public Plan propose(long program, String actor, Change change) {
        var next = change.replacement();
        if (next == null || next.name() == null || next.version() <= change.previousVersion()
                || change.rules() == null || change.rules().isEmpty() || change.rules().size() > 100
                || change.rules().stream().anyMatch(Objects::isNull)
                || change.rules().stream().map(Selection::ruleId).distinct().count() != change.rules().size())
            throw new IllegalArgumentException("select distinct policies and a newer fact");
        var items = new ArrayList<Item>();
        Instant end = Instant.now();
        for (var selected : change.rules().stream().sorted(Comparator.comparingLong(Selection::ruleId)).toList()) {
            var rule = registry.getRule(selected.ruleId());
            var dep = dependency(rule, next.name(), change.previousVersion());
            if (rule.getProgramId() != program || rule.getVersion() != selected.version() || dep == null
                    || dep.fact().type() != next.type() || !Objects.equals(dep.fact().unit(), next.unit())
                    || !items.isEmpty() && !items.getFirst().original().fact().equals(dep.fact()))
                throw stale();
            var after = replace(rule, next);
            items.add(new Item(dep, impact(program, rule.getDslJson(), end), impact(program, after.toString(), end)));
        }
        var proposal = mapper.valueToTree(new Proposal(next,items)).toString();
        long id = db.queryForObject("insert into fact_upgrade(program_id,maker,proposal) values (?,?,?::jsonb) returning upgrade_id",
                Long.class, program, actor, proposal);
        audit.record(actor,"UpgradeProposed","fact_upgrade",String.valueOf(id),null,proposal);
        return get(id,program);
    }

    public Plan get(long id, Long program) {
        var result = db.query("select program_id,maker,activation_request_id,proposal::text from fact_upgrade where upgrade_id=?",
                (rs,n) -> {
                    try {
                        var plan = mapper.readValue(rs.getString(4), Proposal.class);
                        Long receipt = rs.getObject(3, Long.class);
                        return new Plan(id, rs.getLong(1), rs.getString(2), receipt == null ? "DRAFT" : "ACTIVE",
                                1, receipt, plan.replacement(), plan.items());
                    } catch (JsonProcessingException ex) {
                        throw new IllegalStateException("invalid fact upgrade", ex);
                    }
                }, id);
        return result.stream().filter(p -> program == null || p.programId() == program).findFirst()
                .orElseThrow(() -> EarningException.notFound("UPGRADE_NOT_FOUND", "unknown upgrade"));
    }

    private static EarningException stale() {
        return EarningException.conflict("STALE_VERSION","reselect dependencies and simulate again");
    }

    @Transactional
    public Plan apply(long id, String actor, RuleStatusRequest approval) {
        db.queryForList("select upgrade_id from fact_upgrade where upgrade_id=? for update", id);
        var plan = get(id,null);
        if (!"ACTIVE".equals(approval.status()) || !Integer.valueOf(1).equals(approval.expectedVersion())
                || approval.approvalRequestId() == null || approval.bepApprovalRef() == null
                || approval.bepApprovalRef().isBlank() || actor.isBlank() || actor.equals(plan.maker())) throw stale();
        if (approval.approvalRequestId().equals(plan.activationRequestId())) return plan;
        if (plan.activationRequestId() != null) throw stale();
        for (var item : plan.items()) {
            var prior = item.original();
            var rule = rules.findByRuleId(prior.ruleId()).orElseThrow(FactUpgrades::stale);
            if (rule.getProgramId() != plan.programId() ||
                    !prior.equals(dependency(rule,prior.fact().name(),prior.fact().version()))) throw stale();
            var json = replace(rule,plan.replacement());
            if (rule.getStatus() == RuleStatus.DRAFT) {
                audit.record(actor,"FactUpgraded","earning_rule",String.valueOf(prior.ruleId()),rule.getDslJson(),json.toString());
                rule.reviseDraft(json.toString());
            } else {
                registry.createRule(actor,plan.programId(),rule.getEarnSourceId(),json,null,rule.getEffectiveTo(),rule.getCampaignId());
            }
        }
        db.update("update fact_upgrade set activation_request_id=?,applied_at=now() where upgrade_id=?",
                approval.approvalRequestId(),id);
        audit.record(actor,"UpgradeApplied","fact_upgrade",String.valueOf(id),null,approval.approvalRequestId().toString());
        return get(id,null);
    }
}
