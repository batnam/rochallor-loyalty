package io.github.batnam.loyalty.core.approval;

import io.github.batnam.loyalty.core.audit.AuditLogWriter;
import io.github.batnam.loyalty.core.workflow.RuleWorkflows;
import io.github.batnam.loyalty.core.workflow.WorkflowRelay;
import io.github.batnam.loyalty.core.error.CoreException;
import io.github.batnam.loyalty.core.ledger.AppendResult;
import io.github.batnam.loyalty.core.ledger.LedgerService;
import io.github.batnam.loyalty.core.member.MemberRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import org.springframework.transaction.support.TransactionOperations;

/** Records BEP decisions. Adjustments post locally and activations go to the draft owner. */
@Service
public class ApprovalRequestStore {

    private static final Logger log = LoggerFactory.getLogger(ApprovalRequestStore.class);

    @org.springframework.beans.factory.annotation.Value("${bank.id:local}")
    private String bank;

    private final WorkflowRelay relay;
    private final RuleWorkflows workflows;
    private final ApprovalRepository approvals;
    private final LedgerService ledger;
    private final AuditLogWriter audit;
    private final MemberRepository members;
    private final ExpiryConversions conversions;
    private final ActivationClient activations;
    private final TransactionOperations transactions;
    private final BankDecisionVerifier decisions;

    public ApprovalRequestStore(ApprovalRepository approvals, LedgerService ledger,
                                AuditLogWriter audit, MemberRepository members, ActivationClient activations,
                                TransactionOperations transactions, BankDecisionVerifier decisions, ExpiryConversions conversions,
                                RuleWorkflows workflows, WorkflowRelay relay) {
        this.relay = relay;
        this.workflows = workflows;
        this.conversions = conversions;
        this.transactions = transactions;
        this.decisions = decisions;
        this.approvals = approvals;
        this.ledger = ledger;
        this.audit = audit;
        this.members = members;
        this.activations = activations;
    }

    @Transactional(readOnly = true)
    public ApprovalRequest get(long id) {
        return approvals.findById(id).orElseThrow(() -> CoreException.notFound("APPROVAL_NOT_FOUND", "id=" + id));
    }

    @Transactional(readOnly = true)
    public List<ApprovalRequest> list(ApprovalStatus status, String type) {
        return approvals.findByStatusOrderByApprovalRequestIdDesc(status).stream()
                .filter(a -> type == null || type.equals(a.getRequestType())).toList();
    }

    @Transactional
    public ApprovalRequest create(String actor, long memberId, long programId, Long qualifyingDelta,
                                  Long redeemableDelta, String reason) {
        return create(actor, memberId, programId, qualifyingDelta, redeemableDelta, reason, null);
    }

    @Transactional
    public ApprovalRequest create(String actor, long memberId, long programId, Long qualifyingDelta,
                                  Long redeemableDelta, String reason, Long closureReviewId) {
        members.findById(memberId).filter(m -> m.getProgramId().equals(programId))
                .orElseThrow(() -> CoreException.notFound("MEMBER_NOT_FOUND", "member not in program"));
        var req = ApprovalRequest.adjustment(actor, memberId, programId, qualifyingDelta, redeemableDelta, reason);
        if (closureReviewId != null) {
            if (actor == null || actor.isBlank() || "system".equals(actor) || reason == null || reason.isBlank())
                throw CoreException.badRequest("INVALID_ADJUSTMENT", "closure correction requires a maker and reason");
            var review = approvals.findByApprovalRequestId(closureReviewId)
                    .filter(r -> "CLOSURE_REVIEW".equals(r.getRequestType())
                            && r.getMemberId() == memberId && r.getProgramId() == programId)
                    .orElseThrow(() -> CoreException.notFound("REVIEW_NOT_FOUND", "unknown closure review for member"));
            if (review.getStatus() != ApprovalStatus.REVIEW
                    || approvals.existsByClosureReviewIdAndStatusNot(closureReviewId, ApprovalStatus.REJECTED))
                throw CoreException.conflict("REVIEW_ASSIGNED", "closure review already has an adjustment");
            req.linkClosureReview(closureReviewId);
        }
        approvals.save(req);
        audit.record(actor, "ADJUSTMENT_REQUESTED", "approval_request",
                String.valueOf(req.getApprovalRequestId()), null,
                "delta(q=" + qualifyingDelta + ",r=" + redeemableDelta + ") reason=" + reason);
        return req;
    }

    @Transactional
    public ApprovalRequest requestActivation(String actor, String type, long targetId, String key, Integer version) {
        if (key != null) {
            if (!"RULE_ACTIVATION".equals(type) || !key.matches("[A-Za-z0-9_.:-]{1,128}"))
                throw CoreException.badRequest("INVALID_SUBMISSION", "invalid rule submission key");
            approvals.lockSubmission(bank + ":" + key);
            var prior = approvals.findBySubmissionBankAndSubmissionKey(bank, key);
            if (prior.isPresent()) {
                if (!prior.get().sameSubmission(actor, type, targetId, version))
                    throw CoreException.conflict("SUBMISSION_CONFLICT", "different proposal for this key");
                return prior.get();
            }
        }
        var target = activations.draft(type, targetId, version);
        var request = ApprovalRequest.activation(actor, type, target.programId(), targetId, target.revision());
        if (target.requirements() != null) request.pinRequirements(target.requirements());
        if (key != null) request.identify(bank, key, version);
        approvals.save(request);
        workflows.enqueue(request);
        audit.record(actor, type + "_REQUESTED", "approval_request",
                String.valueOf(request.getApprovalRequestId()), null, "target=" + targetId);
        return request;
    }

    /** Persist a verified decision before contacting the draft owner. A retry first checks its receipt. */
    public ApprovalRequest confirm(String actor, long approvalRequestId, String bepApprovalRef) {
        ApprovalRequest decision;
        try {
            relay.requireOpen(approvalRequestId);
            decision = transactions.execute(tx -> decide(actor, approvalRequestId, bepApprovalRef));
        } catch (CoreException failure) {
            blocked(actor, approvalRequestId, failure.code());
            throw failure;
        }
        if (decision.getStatus() != ApprovalStatus.APPLYING) return decision;
        return transactions.execute(tx -> {
            var req = require(actor, approvalRequestId, bepApprovalRef);
            if (req.getStatus() == ApprovalStatus.APPLIED) return req;
            if (req.getStatus() != ApprovalStatus.APPLYING) {
                throw CoreException.conflict("APPROVAL_NOT_PENDING", "decision changed");
            }
            try {
                activations.activate(req, actor);
            } catch (CoreException failure) {
                if (failure.status() != org.springframework.http.HttpStatus.CONFLICT) throw failure;
                req.activationConflict();
                audit.record(actor, "ACTIVATION_REVIEW", "approval_request",
                        String.valueOf(approvalRequestId), "APPLYING", failure.code());
                return req;
            }
            req.apply(actor, bepApprovalRef, null);
            audit.record(actor, req.getRequestType() + "_APPLIED", "approval_request",
                    String.valueOf(approvalRequestId), "APPLYING", "APPLIED");
            return req;
        });
    }

    private ApprovalRequest decide(String actor, long approvalRequestId, String bepApprovalRef) {
        ApprovalRequest req = require(actor, approvalRequestId, bepApprovalRef);
        if (req.getStatus() == ApprovalStatus.APPLIED || req.getStatus() == ApprovalStatus.APPLYING) return req;
        if (!req.isPending()) throw CoreException.conflict("APPROVAL_NOT_PENDING", "status=" + req.getStatus());
        if ("EXPIRY_CHANGE".equals(req.getRequestType())) {
            decisions.verify(req, actor, "APPROVED", bepApprovalRef);
            conversions.approve(req);
            req.apply(actor,bepApprovalRef,null);
            audit.record(actor,"ExpiryApproved","expiry_conversion",String.valueOf(approvalRequestId),null,"AWAITING_NOTICE");
            return req;
        }
        if (req.getTargetId() != null) activations.checkDraft(req);
        decisions.verify(req, actor, "APPROVED", bepApprovalRef);
        if (req.getTargetId() != null) {
            req.beginActivation(actor, bepApprovalRef);
            audit.record(actor, req.getRequestType() + "_APPROVED", "approval_request",
                    String.valueOf(approvalRequestId), "PENDING", "APPLYING");
            return req;
        }
        long q = req.getQualifyingDelta() != null ? req.getQualifyingDelta() : 0;
        long r = req.getRedeemableDelta() != null ? req.getRedeemableDelta() : 0;
        var review = req.getClosureReviewId() == null ? null
                : approvals.findByApprovalRequestId(req.getClosureReviewId()).orElseThrow();
        Long cohort = null;
        if (review != null) {
            members.findByIdForUpdate(req.getMemberId()).orElseThrow();
            var remaining = approvals.reviewBalance(review.getTargetId());
            if (q < -remaining.getQualifying() || r < -remaining.getRedeemable())
                throw CoreException.conflict("STALE_CLOSURE_REVIEW", "recheck the grant, refunds and expiry");
            cohort = remaining.getCohortId();
        }
        AppendResult applied = ledger.appendAdjusted(req.getMemberId(), req.getProgramId(), q, r,
                req.getReason(), approvalRequestId, "approval-" + approvalRequestId, cohort);
        req.apply(actor, bepApprovalRef, applied.entry().entryId());
        if (review != null) review.apply(actor, bepApprovalRef, applied.entry().entryId());
        approvals.save(req);
        audit.record(actor, "ADJUSTMENT_APPLIED", "approval_request",
                String.valueOf(approvalRequestId), "PENDING",
                "APPLIED ledgerEntryId=" + applied.entry().entryId());
        log.debug("applied approvalRequestId={} ledgerEntryId={}", approvalRequestId, applied.entry().entryId());
        return req;
    }

    private void blocked(String actor, long request, String code) {
        transactions.executeWithoutResult(tx -> audit.record(actor, "DECISION_BLOCKED", "approval_request",
                Long.toString(request), null, code));
    }

    public ApprovalRequest reject(String actor, long approvalRequestId, String bepApprovalRef) {
        try {
            relay.requireOpen(approvalRequestId);
            return transactions.execute(tx -> rejectPending(actor, approvalRequestId, bepApprovalRef));
        } catch (CoreException failure) {
            blocked(actor, approvalRequestId, failure.code());
            throw failure;
        }
    }

    private ApprovalRequest rejectPending(String actor, long approvalRequestId, String bepApprovalRef) {
        ApprovalRequest req = require(actor, approvalRequestId, bepApprovalRef);
        if (req.getStatus() == ApprovalStatus.REJECTED) return req;   // idempotent
        if (!req.isPending()) {
            throw CoreException.conflict("APPROVAL_NOT_PENDING", "status=" + req.getStatus());
        }
        decisions.verify(req, actor, "REJECTED", bepApprovalRef);
        req.reject(actor, bepApprovalRef);
        approvals.save(req);
        audit.record(actor, req.getRequestType() + "_REJECTED", "approval_request",
                String.valueOf(approvalRequestId), "PENDING", "REJECTED");
        return req;
    }

    private ApprovalRequest require(String actor, long id, String bepApprovalRef) {
        if (bepApprovalRef == null || bepApprovalRef.isBlank() || bepApprovalRef.length() > 128) {
            throw CoreException.badRequest("BEP_REF_REQUIRED", "decision requires a bepApprovalRef");
        }
        ApprovalRequest request = approvals.findByApprovalRequestId(id)
                .orElseThrow(() -> CoreException.notFound("APPROVAL_NOT_FOUND", "id=" + id));
        if (request.getClosureReviewId() != null && (actor == null || actor.isBlank() || "system".equals(actor)))
            throw CoreException.conflict("MISSING_CHECKER", "closure correction requires an independent checker");
        if (request.getRequestedBy() == null || request.getRequestedBy().isBlank()) {
            throw CoreException.conflict("MISSING_MAKER", "resubmit with a verified maker");
        }
        if (actor.equals(request.getRequestedBy())) {
            throw CoreException.conflict("SAME_ACTOR", "maker cannot decide their own request");
        }
        if (!request.isPending() && (!actor.equals(request.getDecidedBy())
                || !request.matchesDecision(bepApprovalRef))) {
            throw CoreException.conflict("DECISION_CONFLICT", "another decision has already been recorded");
        }
        return request;
    }
}
