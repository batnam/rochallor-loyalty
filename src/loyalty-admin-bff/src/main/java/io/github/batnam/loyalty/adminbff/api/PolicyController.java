package io.github.batnam.loyalty.adminbff.api;

import io.github.batnam.loyalty.adminbff.api.dto.AdminDtos.ApprovalCreateRequest;
import io.github.batnam.loyalty.adminbff.client.ApprovalClient;
import io.github.batnam.loyalty.adminbff.security.EmployeeIdentity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import java.util.Map;
import io.github.batnam.loyalty.adminbff.security.Roles;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

@RestController
@RequestMapping("/programs/{programId}/policies")
public class PolicyController {
    private final RestClient earning;

    private final ApprovalClient approvals;

    public PolicyController(@Qualifier("earningRestClient") RestClient earning, ApprovalClient approvals) {
        this.earning = earning;
        this.approvals = approvals;
    }

    @GetMapping("/pending")
    public Object pending(EmployeeIdentity caller, @PathVariable long programId) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER, Roles.READONLY, Roles.CS_CHECKER);
        return earning.get().uri("/programs/{program}/policies/pending",programId).retrieve().body(Object.class);
    }

    @GetMapping("/limit-changes")
    public Object limits(EmployeeIdentity caller, @PathVariable long programId) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER, Roles.READONLY, Roles.CS_CHECKER);
        return earning.get().uri("/programs/{program}/policies/limit-changes", programId).retrieve().body(Object.class);
    }

    @GetMapping("/dependencies")
    public Object dependencies(EmployeeIdentity caller, @PathVariable long programId, @RequestParam String fact,
                               @RequestParam int version) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER, Roles.READONLY, Roles.CS_CHECKER);
        return earning.get().uri("/programs/{program}/policies/dependencies?fact={name}&version={version}",
                programId, fact, version).retrieve().body(Object.class);
    }

    @PostMapping("/upgrades")
    @ResponseStatus(HttpStatus.CREATED)
    public Object propose(EmployeeIdentity caller, @PathVariable long programId, @RequestBody Object body) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER);
        return earning.post().uri("/programs/{program}/policies/upgrades", programId)
                .header("X-Actor-Id",caller.userId()).body(body).retrieve().body(Object.class);
    }

    @GetMapping("/upgrades/{id}")
    public Object plan(EmployeeIdentity caller, @PathVariable long programId, @PathVariable long id) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER, Roles.READONLY, Roles.CS_CHECKER);
        return earning.get().uri("/programs/{program}/policies/upgrades/{id}", programId,id)
                .retrieve().body(Object.class);
    }

    @PostMapping("/upgrades/{id}/submit")
    public ResponseEntity<?> submit(EmployeeIdentity caller, @PathVariable long programId, @PathVariable long id) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER);
        if (!(plan(caller,programId,id) instanceof Map<?,?> detail) || !caller.userId().equals(detail.get("maker")))
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        var request = new ApprovalCreateRequest("FACT_UPGRADE", Map.of("upgradeId",id));
        return ResponseEntity.accepted().body(approvals.create(caller.userId(), request));
    }

    @GetMapping("/decisions")
    public Object decision(EmployeeIdentity caller, @PathVariable long programId, @RequestParam String eventId) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER, Roles.READONLY, Roles.CS_CHECKER);
        return earning.get().uri(uri -> uri.path("/programs/{program}/policies/decisions")
                        .queryParam("eventId", "{event}").build(programId, eventId)).retrieve().body(Object.class);
    }

    @PostMapping("/simulate")
    public Object simulate(EmployeeIdentity caller, @PathVariable long programId, @RequestBody Object body) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER, Roles.READONLY);
        return earning.post().uri("/programs/{program}/policies/simulate", programId).body(body)
                .retrieve().body(Object.class);
    }
}
