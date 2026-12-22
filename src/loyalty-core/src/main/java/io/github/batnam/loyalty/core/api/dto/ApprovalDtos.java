package io.github.batnam.loyalty.core.api.dto;

import io.github.batnam.loyalty.core.approval.ApprovalRequest;
import io.github.batnam.loyalty.core.approval.ApprovalStatus;

import java.time.Instant;

/** Approval request/confirm DTOs (Manual Adjustment via Maker-Checker delegated to BEP). */
public final class ApprovalDtos {

    private ApprovalDtos() {
    }

    public record Change(Long memberId, Long programId, Long qualifyingDelta, Long redeemableDelta,
                         String reason, Long ruleId, Long rewardId,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         Long upgradeId,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         Long cohortId,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         Long earnedEntryId,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         Long closureReviewId) {
    }

    public record CreateApprovalRequest(String type, Change payload,
                                        Long memberId, Long programId, Long qualifyingDelta,
                                        Long redeemableDelta, String reason) {
        public Change change() {
            return payload != null ? payload : new Change(memberId, programId, qualifyingDelta, redeemableDelta, reason,
                    null, null, null, null, null, null);
        }
    }

    public record ConfirmRequest(String decision, String bepApprovalRef) {
    }

    public record ApprovalResponse(
            Long approvalRequestId, Long memberId, Long programId, ApprovalStatus status,
            Long qualifyingDelta, Long redeemableDelta, String bepApprovalRef, Long ledgerEntryId,
            Long requestId, String type, Object payload, String requestedBy, Long appliedRef,
            Instant createdAt, Instant appliedAt, java.util.Map<String, Object> requirements) {

        public static ApprovalResponse from(ApprovalRequest a) {
            return new ApprovalResponse(a.getApprovalRequestId(), a.getMemberId(), a.getProgramId(),
                    a.getStatus(), a.getQualifyingDelta(), a.getRedeemableDelta(),
                    a.getBepApprovalRef(), a.getLedgerEntryId(),
                    a.getApprovalRequestId(), a.getRequestType(),
                    new Change(a.getMemberId(), a.getProgramId(), a.getQualifyingDelta(),
                            a.getRedeemableDelta(), a.getReason(),
                            "RULE_ACTIVATION".equals(a.getRequestType()) ? a.getTargetId() : null,
                            "REWARD_CHANGE".equals(a.getRequestType()) ? a.getTargetId() : null,
                            "FACT_UPGRADE".equals(a.getRequestType()) ? a.getTargetId() : null,
                            "EXPIRY_CHANGE".equals(a.getRequestType()) ? a.getTargetId() : null,
                            "CLOSURE_REVIEW".equals(a.getRequestType()) ? a.getTargetId() : null,
                            a.getClosureReviewId()),
                    a.getRequestedBy(), a.getStatus() == ApprovalStatus.APPLIED
                            ? (a.getLedgerEntryId() != null ? a.getLedgerEntryId() : a.getTargetId()) : null,
                    a.getCreatedAt(),
                    a.getStatus() == ApprovalStatus.APPLIED ? a.getUpdatedAt() : null, a.getRequirements());
        }
    }
}
