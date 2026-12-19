package io.github.batnam.loyalty.adminbff.api;

import io.github.batnam.loyalty.adminbff.security.EmployeeIdentity;
import io.github.batnam.loyalty.adminbff.security.Roles;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

@RestController
@RequestMapping("/programs/{programId}/workflows")
public class WorkflowController {
    private final RestClient core;
    private final String key;

    public WorkflowController(@Qualifier("coreRestClient") RestClient core, @Value("${bank.workflow.key:}") String key) {
        this.core = core;
        this.key = key;
    }

    @PutMapping
    public Object configure(EmployeeIdentity caller, @PathVariable long programId, @RequestBody Object route,
                            @RequestAttribute("allowedPrograms") java.util.Set<Long> scope) {
        caller.requireAnyRole(Roles.ADMIN);
        return core.put().uri("/programs/{program}/workflows", programId)
                .header("X-Service-Key", key).header("X-Actor-Id", caller.userId()).body(route)
                .retrieve().body(Object.class);
    }

    @GetMapping("/{requestId}")
    public Object get(EmployeeIdentity caller, @PathVariable long programId, @PathVariable long requestId,
                      @RequestAttribute("allowedPrograms") java.util.Set<Long> scope) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER, Roles.CS_CHECKER, Roles.READONLY);
        return core.get().uri("/programs/{program}/workflows/{id}", programId, requestId)
                .header("X-Service-Key", key).retrieve().body(Object.class);
    }
}
