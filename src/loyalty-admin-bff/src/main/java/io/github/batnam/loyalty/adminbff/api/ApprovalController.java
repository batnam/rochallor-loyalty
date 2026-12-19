package io.github.batnam.loyalty.adminbff.api;

import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.ApprovalConfirmRequest;
import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.ApprovalCreateRequest;
import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.ApprovalRequest;
import io.github.batnam.loyalty.adminbff.client.ApprovalClient;
import io.github.batnam.loyalty.adminbff.security.EmployeeIdentity;
import io.github.batnam.loyalty.adminbff.security.Roles;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Approvals (loyalty-admin-bff.yaml). Money-equivalent and economic-config changes are raised here as
 * {@code PENDING} and applied via {@code confirm} once the bank's BEP Approval Workflow decides. Loyalty
 * does <strong>not</strong> implement maker-checker — BEP owns routing, Job Roles, 4-eyes, and caps. The
 * BFF forwards to loyalty-core's approval store (it keeps no state of its own).
 */
@RestController
public class ApprovalController {

    private final ApprovalClient approvals;

    public ApprovalController(ApprovalClient approvals) {
        this.approvals = approvals;
    }

    @PostMapping("/approval-requests")
    public ResponseEntity<ApprovalRequest> create(EmployeeIdentity caller,
                                                  @org.springframework.web.bind.annotation.RequestAttribute(
                                                          value = "allowedPrograms", required = false) java.util.Set<Long> scope,
                                                  @RequestBody ApprovalCreateRequest req) {
        if ("FACT_UPGRADE".equals(req.type())) return ResponseEntity.status(403).build();
        if (scope != null && (!"ADJUSTMENT".equals(req.type()) || !(req.payload() instanceof java.util.Map<?, ?> payload)
                || !(payload.get("programId") instanceof Number n) || !scope.contains(n.longValue()))) {
            return ResponseEntity.status(403).build();
        }
        if (req.type() == null || req.type().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        caller.requireAnyRole("ADJUSTMENT".equals(req.type()) ? Roles.CS_MAKER : Roles.CAMPAIGN_MANAGER);
        return ResponseEntity.status(HttpStatus.CREATED).body(approvals.create(caller.userId(), req));
    }

    @GetMapping("/approval-requests")
    public List<ApprovalRequest> list(EmployeeIdentity caller,
                                      @org.springframework.web.bind.annotation.RequestAttribute(
                                              value = "allowedPrograms", required = false) java.util.Set<Long> scope,
                                      @RequestParam(required = false, defaultValue = "PENDING") String status,
                                      @RequestParam(required = false) String type) {
        caller.requireAnyRole(Roles.CS_MAKER, Roles.CS_CHECKER, Roles.CAMPAIGN_MANAGER, Roles.READONLY);
        return approvals.list(status, type).stream().filter(item -> scope == null
                || item.payload() instanceof java.util.Map<?, ?> payload
                && payload.get("programId") instanceof Number n && scope.contains(n.longValue())).toList();
    }

    /** BEP verifies its approval assertion upstream. Only the checker role may forward a decision. */
    @PostMapping("/approval-requests/{requestId}/confirm")
    public ApprovalRequest confirm(EmployeeIdentity caller, @PathVariable long requestId,
                                   @RequestBody ApprovalConfirmRequest req) {
        caller.requireAnyRole(Roles.CS_CHECKER);
        return approvals.confirm(caller.userId(), requestId, req);
    }
}
