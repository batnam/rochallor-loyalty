package io.github.batnam.loyalty.core.approval;

/** Approval-request lifecycle (CONTEXT.md "Maker-Checker"; L3 §5). */
public enum ApprovalStatus {
    PENDING, APPLYING, REVIEW, APPLIED, REJECTED
}
