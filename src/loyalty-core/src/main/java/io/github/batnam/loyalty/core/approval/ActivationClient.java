package io.github.batnam.loyalty.core.approval;

import io.github.batnam.loyalty.core.error.CoreException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.Map;

/** Resolve a draft at submission, then send the approved change to its owner. */
@Component
public class ActivationClient {
    private final RestClient rules;
    private final RestClient upgrades;
    private final RestClient rewards;

    public ActivationClient(@Value("${EARNING_BASE_URL:http://localhost:8082}") String earning,
                            @Value("${REDEMPTION_BASE_URL:http://localhost:8083}") String redemption) {
        rules = RestClient.create(earning + "/rules");
        upgrades = RestClient.create(earning + "/fact-upgrades");
        rewards = RestClient.create(redemption + "/rewards");
    }

    private RestClient owner(String type) {
        return switch (type) {
            case "RULE_ACTIVATION" -> rules;
            case "FACT_UPGRADE" -> upgrades;
            case "REWARD_CHANGE" -> rewards;
            default -> throw CoreException.badRequest("INVALID_TYPE", "unknown activation type");
        };
    }

    record Target(long programId, Long ruleId, String status, Integer version, Integer rewardRevision, Long activationRequestId,
                  Map<String, Object> dslJson, Long earnSourceId, Long campaignId,
                  String effectiveFrom, String effectiveTo) {
        Map<String, Object> requirements() {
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

        int revision() { return version != null ? version : rewardRevision; }
    }

    Target draft(String type, long id) {
        try {
            Target target = owner(type).get().uri("/{id}", id).retrieve().body(Target.class);
            if (target == null || !"DRAFT".equals(target.status())
                    || "RULE_ACTIVATION".equals(type) && !Long.valueOf(id).equals(target.ruleId())) {
                throw CoreException.conflict("NOT_DRAFT", "only a draft can be activated");
            }
            return target;
        } catch (HttpClientErrorException.NotFound e) {
            throw CoreException.notFound("TARGET_NOT_FOUND", "activation target not found");
        }
    }

    public boolean ruleReceipt(long program, long ruleId, long requestId) {
        var target = rules.get().uri("/{id}", ruleId).retrieve().body(Target.class);
        return matchesReceipt(target, program, ruleId, requestId);
    }

    private boolean matchesReceipt(Target target, long program, long ruleId, long requestId) {
        return target != null && target.programId() == program && Long.valueOf(ruleId).equals(target.ruleId())
                && Long.valueOf(requestId).equals(target.activationRequestId());
    }

    public void activate(ApprovalRequest request, String actor) {
        String actorHeader = "REWARD_CHANGE".equals(request.getRequestType()) ? "X-Actor" : "X-Actor-Id";
        try {
            Target current = owner(request.getRequestType()).get().uri("/{id}", request.getTargetId())
                    .retrieve().body(Target.class);
            // The owner wrote this receipt under the same lock as the version check and activation.
            // A later price change or archive must not erase a successful decision.
            boolean rule = "RULE_ACTIVATION".equals(request.getRequestType());
            if (rule && (current == null || !request.getTargetId().equals(current.ruleId())))
                throw CoreException.conflict("ACTIVATION_CONFLICT", "rule identity changed");
            if (current != null && current.programId() == request.getProgramId()
                    && request.getApprovalRequestId().equals(current.activationRequestId())) return;
            if (current == null || request.getTargetVersion() == null
                    || current.programId() != request.getProgramId()) {
                throw CoreException.conflict("STALE_VERSION", "draft version changed");
            }
            // A later approval can supersede the visible reward receipt. Only its owner can
            // acknowledge a retry for a previous version under the catalogue row lock.
            boolean priorReward = "REWARD_CHANGE".equals(request.getRequestType())
                    && current.revision() > request.getTargetVersion();
            if (request.getRequirements() != null && !current.requirements().equals(request.getRequirements())) {
                throw CoreException.conflict("STALE_VERSION", "rule content changed");
            }
            if (!priorReward && current.revision() != request.getTargetVersion()) {
                throw CoreException.conflict("STALE_VERSION", "draft version changed");
            }
            if (!priorReward && !"DRAFT".equals(current.status())) {
                throw CoreException.conflict("ACTIVATION_CONFLICT", "target is no longer this draft");
            }
            var response = owner(request.getRequestType()).patch().uri("/{id}", request.getTargetId())
                    .header(actorHeader, actor)
                    .body(Map.of("status", "ACTIVE", "bepApprovalRef", "approval-" + request.getApprovalRequestId(),
                            "approvalRequestId", request.getApprovalRequestId(), "expectedVersion", request.getTargetVersion()))
                    .retrieve();
            if (rule) {
                if (!matchesReceipt(response.body(Target.class), request.getProgramId(), request.getTargetId(),
                        request.getApprovalRequestId())) {
                    throw CoreException.conflict("ACTIVATION_CONFLICT", "rule activation receipt mismatch");
                }
            } else {
                response.toBodilessEntity();
            }
        } catch (HttpClientErrorException.Conflict | HttpClientErrorException.NotFound e) {
            throw CoreException.conflict("ACTIVATION_CONFLICT", "target can no longer be activated");
        } catch (org.springframework.web.client.RestClientException unavailable) {
            throw new CoreException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "ACTIVATION_PENDING", "retry with the original decision after checking the owner");
        }
    }
}
