package io.github.batnam.loyalty.mobilebff.client;

import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.Reward;
import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.RewardPage;
import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.RewardSummary;
import io.github.batnam.loyalty.mobilebff.api.dto.MobileDtos.RedemptionResult;
import io.github.batnam.loyalty.mobilebff.error.BffException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * Anti-Corruption boundary to loyalty-redemption: the eligible reward catalogue and the two-phase
 * redemption Saga. The edge speaks {@code customerId} only; this client maps it to the internal contract
 * (Core lookup by customer and program) and carries {@code customerId}/{@code accountNumber} through for the
 * cashback disbursement — the Host Bank Payment Hub is addressed by CIF and account, never by Loyalty's
 * internal {@code memberId}. {@code Idempotency-Key} and the optional step-up token are forwarded
 * verbatim — redemption owns their semantics.
 */
@Component
public class RedemptionClient {

    private final RestClient redemption;
    private final CoreClient core;

    public RedemptionClient(@Qualifier("redemptionRestClient") RestClient redemptionRestClient, CoreClient core) {
        this.core = core;
        this.redemption = redemptionRestClient;
    }

    public RewardPage listEligibleRewards(long customerId, long programId, long cursor, int limit) {
        if (cursor < 0 || limit < 1 || limit > 100) {
            throw new BffException(HttpStatus.BAD_REQUEST, "INVALID_PAGE", "invalid cursor or limit");
        }
        long memberId = core.memberId(customerId, programId);
        // Redemption returns the eligible catalogue in ascending reward ID order.
        List<RewardSummary> items = redemption.get()
                .uri("/programs/{programId}/rewards/eligible?memberId={memberId}", programId, memberId)
                .retrieve()
                .body(new ParameterizedTypeReference<>() {});
        if (items == null) return new RewardPage(List.of(), null);
        var page = items.stream().filter(item -> item.rewardId() > cursor).limit(limit + 1).toList();
        if (page.size() <= limit) return new RewardPage(page, null);
        return new RewardPage(page.subList(0, limit), page.get(limit - 1).rewardId().toString());
    }

    public Reward getReward(long rewardId) {
        return redemption.get()
                .uri("/rewards/{rewardId}", rewardId)
                .retrieve()
                .body(Reward.class);
    }

    /**
     * Submit a redemption; propagate the upstream status (200 sync / 202 async) to the edge. The edge
     * passes only {@code customerId} (+ target CASA); this ACL maps it to the internal redemption contract —
     * Core's {@code customerId → memberId} lookup — while {@code customerId} (the CIF) and {@code accountNumber}
     * are what loyalty-redemption hands the Host Bank Payment Hub.
     */
    public RedeemOutcome redeem(long customerId, String accountNumber, long programId, long rewardId,
                                Integer rewardRevision, String idempotencyKey, String stepUpToken, boolean externalIdentity) {
        long memberId = core.memberId(customerId, programId);
        ResponseEntity<UpstreamRedemption> resp = redemption.post()
                .uri("/redemptions")
                .header("Idempotency-Key", idempotencyKey)
                .body(new SubmitBody(memberId, customerId, accountNumber, programId, rewardId, rewardRevision, stepUpToken, externalIdentity))
                .retrieve()
                .toEntity(UpstreamRedemption.class);
        return new RedeemOutcome(resp.getStatusCode().value(), toResult(resp.getBody()));
    }

    public RedemptionResult getRedemptionForMember(long redemptionId, long member, long program) {
        var result = redemption.get().uri("/redemptions/{id}", redemptionId).retrieve().body(UpstreamRedemption.class);
        if (result == null || !Long.valueOf(member).equals(result.memberId())
                || !Long.valueOf(program).equals(result.programId())) {
            throw new io.github.batnam.loyalty.mobilebff.error.BffException(
                    org.springframework.http.HttpStatus.NOT_FOUND, "REDEMPTION_NOT_FOUND", "unknown redemption");
        }
        return toResult(result);
    }

    public RedemptionResult getRedemption(long redemptionId) {
        return toResult(redemption.get()
                .uri("/redemptions/{redemptionId}", redemptionId)
                .retrieve()
                .body(UpstreamRedemption.class));
    }

    private static RedemptionResult toResult(UpstreamRedemption u) {
        if (u == null) {
            return null;
        }
        return new RedemptionResult(u.programId(), u.programCode(), u.redemptionId(), u.rewardId(),
                mapStatus(u.status()), u.externalRef());
    }

    /** Saga status (loyalty-redemption) → the customer-facing enum (loyalty-mobile-bff.yaml). */
    static String mapStatus(String sagaStatus) {
        if (sagaStatus == null) {
            return "PENDING";
        }
        return switch (sagaStatus) {
            case "COMMITTED" -> "COMPLETED";
            case "RELEASED" -> "FAILED";
            case "RECONCILING" -> "PENDING";
            case "RESERVED", "FULFILLING", "FAILED", "PENDING" -> sagaStatus;
            default -> "PENDING";
        };
    }

    public record RedeemOutcome(int statusCode, RedemptionResult result) {
    }

    private record SubmitBody(Long memberId, Long customerId, String accountNumber, Long programId,
                              Long rewardId, Integer rewardRevision, String stepUpToken, boolean externalIdentity) {
    }

    /** Subset of loyalty-redemption's RedemptionResponse the BFF maps from. */
    private record UpstreamRedemption(Long memberId, Long redemptionId, Long programId, String programCode, Long rewardId,
                                      String status, String externalRef) {
    }
}
