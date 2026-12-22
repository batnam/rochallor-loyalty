package io.github.batnam.loyalty.core.approval;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.batnam.loyalty.core.error.CoreException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.Map;

/** Resolve a draft at submission, then send the approved change to its owner. */
@Component
public class ActivationClient {
    private final Owner rules;
    private final Owner upgrades;
    private final Owner rewards;

    public ActivationClient(@Value("${EARNING_BASE_URL:http://localhost:8082}") String earning,
                            @Value("${REDEMPTION_BASE_URL:http://localhost:8083}") String redemption) {
        rules = new Owner(RestClient.create(earning + "/rules"), Rule.class, "X-Actor-Id");
        upgrades = new Owner(RestClient.create(earning + "/fact-upgrades"), Upgrade.class, "X-Actor-Id");
        rewards = new Owner(RestClient.create(redemption + "/rewards"), Reward.class, "X-Actor");
    }

    private Owner owner(String type) {
        return switch (type) {
            case "RULE_ACTIVATION" -> rules;
            case "FACT_UPGRADE" -> upgrades;
            case "REWARD_CHANGE" -> rewards;
            default -> throw CoreException.badRequest("INVALID_TYPE", "unknown activation type");
        };
    }

    private record Owner(RestClient client, Class<? extends Target> type, String actorHeader) {
        Target get(long id) {
            return client.get().uri("/{id}", id).retrieve().body(type);
        }

        Target activate(ApprovalRequest request, String actor) {
            return client.patch().uri("/{id}", request.getTargetId())
                    .header(actorHeader, actor)
                    .body(Map.of("status", "ACTIVE", "bepApprovalRef", "approval-" + request.getApprovalRequestId(),
                            "approvalRequestId", request.getApprovalRequestId(), "expectedVersion", request.getTargetVersion()))
                    .retrieve().body(type);
        }
    }

    private interface Target {
        long programId();
        Long id();
        Integer revision();
        String status();
        Long activationRequestId();

        default Map<String, Object> requirements() { return null; }

        default boolean confirms(int revision, String policyVersion) {
            return Integer.valueOf(revision).equals(revision()) && "ACTIVE".equals(status());
        }
    }

    private record Upgrade(long programId, @JsonProperty("upgradeId") Long id, @JsonProperty("version") Integer revision,
                           String status, Long activationRequestId) implements Target {}

    private record Reward(long programId, @JsonProperty("rewardId") Long id, @JsonProperty("rewardRevision") Integer revision,
                          String status, Long activationRequestId) implements Target {
        @Override
        public boolean confirms(int version, String policyVersion) {
            return revision != null && (revision > version || revision == version
                    && ("ACTIVE".equals(status) || "ARCHIVED".equals(status)));
        }
    }

    private record Rule(long programId, @JsonProperty("ruleId") Long id, @JsonProperty("version") Integer revision,
                        String status, Long activationRequestId, Map<String, Object> dslJson, Long earnSourceId,
                        Long campaignId, String effectiveFrom, String effectiveTo) implements Target {
        @Override
        public boolean confirms(int version, String policyVersion) {
            if (!Integer.valueOf(version).equals(revision) || !("ACTIVE".equals(status) || "ARCHIVED".equals(status)))
                return false;
            if (policyVersion == null || policyVersion.equals(requirements().get("policyVersion"))) return true;
            // Earning assigns the release time when a v2 draft omitted its start.
            return effectiveFrom != null && dslJson != null && Integer.valueOf(2).equals(dslJson.get("dslVersion"))
                    && policyVersion.equals(requirements(null).get("policyVersion"));
        }

        @Override
        public Map<String, Object> requirements() { return requirements(effectiveFrom); }

        private Map<String, Object> requirements(String effectiveFrom) {
            var policy = dslJson == null ? Map.of() : dslJson;
            try {
                var canonical = new com.fasterxml.jackson.databind.ObjectMapper()
                        .enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                        .writeValueAsBytes(java.util.Arrays.asList(programId, earnSourceId, campaignId,
                                effectiveFrom, effectiveTo, policy));
                var digest = java.security.MessageDigest.getInstance("SHA-256").digest(canonical);
                return Map.of("revision", revision(), "policyVersion", java.util.HexFormat.of().formatHex(digest),
                        "levels", policy.getOrDefault("requiredApprovals", 1), "reason", "RULE_ACTIVATION",
                        "evidence", "BEP");
            } catch (java.io.IOException | java.security.NoSuchAlgorithmException ex) {
                throw new IllegalStateException("cannot identify rule", ex);
            }
        }
    }

    record Draft(long programId, int revision, Map<String, Object> requirements) {}

    Draft draft(String type, long id, Integer expectedVersion) {
        try {
            return draft(owner(type).get(id), id, expectedVersion);
        } catch (HttpClientErrorException.NotFound e) {
            throw CoreException.notFound("TARGET_NOT_FOUND", "activation target not found");
        }
    }

    private static Draft draft(Target target, long id, Integer expectedVersion) {
        if (target == null || !Long.valueOf(id).equals(target.id()) || target.revision() == null
                || !"DRAFT".equals(target.status())) {
            throw CoreException.conflict("NOT_DRAFT", "only a matching draft can be activated");
        }
        if (expectedVersion != null && !expectedVersion.equals(target.revision()))
            throw CoreException.conflict("STALE_VERSION", "draft changed");
        return new Draft(target.programId(), target.revision(), target.requirements());
    }

    void checkDraft(ApprovalRequest request) {
        checkDraft(request, draft(request.getRequestType(), request.getTargetId(), request.getTargetVersion()));
    }

    private static void checkDraft(ApprovalRequest request, Draft draft) {
        if (request.getTargetVersion() == null || draft.programId() != request.getProgramId()
                || request.getRequirements() != null && !request.getRequirements().equals(draft.requirements())) {
            throw CoreException.conflict("STALE_VERSION", "resubmit the current draft for approval");
        }
    }

    private record Receipt(long programId, long targetId, int revision, long requestId, String policyVersion) {
        boolean sameTarget(Target target) {
            return target != null && target.programId() == programId && Long.valueOf(targetId).equals(target.id());
        }

        boolean matches(Target target) {
            return sameTarget(target) && Long.valueOf(requestId).equals(target.activationRequestId())
                    && target.confirms(revision, policyVersion);
        }

        boolean supersededReward(Target target) {
            return sameTarget(target) && target instanceof Reward && target.revision() != null && target.revision() > revision;
        }
    }

    public boolean ruleReceipt(long program, long ruleId, int revision, long requestId, String policyVersion) {
        return new Receipt(program, ruleId, revision, requestId, policyVersion).matches(rules.get(ruleId));
    }

    public void activate(ApprovalRequest request, String actor) {
        if (request.getTargetVersion() == null) throw CoreException.conflict("STALE_VERSION", "missing approved version");
        var owner = owner(request.getRequestType());
        var expected = new Receipt(request.getProgramId(), request.getTargetId(), request.getTargetVersion(),
                request.getApprovalRequestId(), request.getRequirements() == null ? null
                        : (String) request.getRequirements().get("policyVersion"));
        try {
            Target current = owner.get(request.getTargetId());
            if (expected.matches(current)) return;
            // Only Redemption can acknowledge an older approval under the catalogue row lock.
            boolean priorReward = expected.supersededReward(current);
            if (!priorReward) checkDraft(request, draft(current, request.getTargetId(), request.getTargetVersion()));
            Target result = owner.activate(request, actor);
            if (!expected.matches(result) && !(priorReward && expected.supersededReward(result))) {
                throw CoreException.conflict("ACTIVATION_CONFLICT", "activation receipt mismatch");
            }
        } catch (HttpClientErrorException.Conflict | HttpClientErrorException.NotFound e) {
            throw CoreException.conflict("ACTIVATION_CONFLICT", "target can no longer be activated");
        } catch (org.springframework.web.client.RestClientException unavailable) {
            throw new CoreException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "ACTIVATION_PENDING", "retry with the original decision after checking the owner");
        }
    }
}
