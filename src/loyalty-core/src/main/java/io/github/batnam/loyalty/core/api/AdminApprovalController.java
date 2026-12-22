package io.github.batnam.loyalty.core.api;

import io.github.batnam.loyalty.core.api.dto.ApprovalDtos.ApprovalResponse;
import io.github.batnam.loyalty.core.api.dto.ApprovalDtos.ConfirmRequest;
import io.github.batnam.loyalty.core.api.dto.ApprovalDtos.CreateApprovalRequest;
import io.github.batnam.loyalty.core.approval.ApprovalRequestStore;
import io.github.batnam.loyalty.core.approval.ApprovalStatus;
import io.github.batnam.loyalty.core.error.CoreException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Admin BFF endpoint for adjustments and draft activations awaiting a BEP decision. */
@RestController
@RequestMapping("/approval-requests")
public class AdminApprovalController {

    private final ApprovalRequestStore approvals;

    public AdminApprovalController(ApprovalRequestStore approvals) {
        this.approvals = approvals;
    }

    @GetMapping("/{id}")
    public ApprovalResponse get(@PathVariable long id) {
        return ApprovalResponse.from(approvals.get(id));
    }

    @GetMapping
    public List<ApprovalResponse> list(@RequestParam(defaultValue = "PENDING") ApprovalStatus status,
                                       @RequestParam(required = false) String type) {
        return approvals.list(status, type).stream().map(ApprovalResponse::from).toList();
    }

    @PostMapping
    public ResponseEntity<ApprovalResponse> create(
            @RequestHeader(value = "X-Actor-Id", defaultValue = "system") String actor,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestHeader(value = "X-Expected-Version", required = false) Integer version,
            @RequestBody CreateApprovalRequest req) {
        var change = req.change();
        if ("RULE_ACTIVATION".equals(req.type()) || "REWARD_CHANGE".equals(req.type()) || "FACT_UPGRADE".equals(req.type())) {
            Long target = switch (req.type()) {
                case "RULE_ACTIVATION" -> change.ruleId();
                case "FACT_UPGRADE" -> change.upgradeId();
                default -> change.rewardId();
            };
            if (target == null) {
                throw CoreException.badRequest("MISSING_TARGET", "approval target required");
            }
            var pending = approvals.requestActivation(actor, req.type(), target, key, version);
            return ResponseEntity.status(HttpStatus.CREATED).body(ApprovalResponse.from(pending));
        }
        if ((req.type() != null && !"ADJUSTMENT".equals(req.type())) || change.memberId() == null
                || change.programId() == null || (change.qualifyingDelta() == null && change.redeemableDelta() == null)) {
            throw CoreException.badRequest("INVALID_ADJUSTMENT", "expected member, program and adjustment delta");
        }
        var created = approvals.create(actor, change.memberId(), change.programId(),
                change.qualifyingDelta(), change.redeemableDelta(), change.reason(), change.closureReviewId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApprovalResponse.from(created));
    }

    @PostMapping("/{id}/confirm")
    public ApprovalResponse confirm(
            @RequestHeader(value = "X-Actor-Id", defaultValue = "system") String actor,
            @PathVariable long id, @RequestBody ConfirmRequest req) {
        if ("REJECTED".equals(req.decision())) {
            return ApprovalResponse.from(approvals.reject(actor, id, req.bepApprovalRef()));
        }
        if (!"APPROVED".equals(req.decision())) {
            throw CoreException.badRequest("INVALID_DECISION", "expected APPROVED or REJECTED");
        }
        return ApprovalResponse.from(approvals.confirm(actor, id, req.bepApprovalRef()));
    }

    @PostMapping("/{id}/reject")
    public ApprovalResponse reject(
            @RequestHeader(value = "X-Actor-Id", defaultValue = "system") String actor,
            @PathVariable long id, @RequestBody ConfirmRequest req) {
        return ApprovalResponse.from(approvals.reject(actor, id, req.bepApprovalRef()));
    }
}
