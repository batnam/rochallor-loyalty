package io.github.batnam.loyalty.adminbff.api;

import io.github.batnam.loyalty.adminbff.security.EmployeeIdentity;
import io.github.batnam.loyalty.adminbff.security.Roles;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

@RestController
@RequestMapping("/programs/{programId}/modules")
public class ModuleController {
    private final RestClient earning;
    private final String key;

    public ModuleController(@Qualifier("earningRestClient") RestClient earning, @Value("${bank.modules.key:}") String key) {
        this.earning = earning;
        this.key = key;
    }

    @GetMapping("/catalog")
    public Object catalog(EmployeeIdentity caller, @PathVariable long programId,
                          @RequestAttribute(value = "allowedPrograms", required = false) java.util.Set<Long> scope) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER, Roles.CS_CHECKER, Roles.READONLY);
        if (key.isBlank() || scope == null) return java.util.List.of();
        return earning.get().uri("/programs/{p}/modules/catalog", programId)
                .header("X-Service-Key", key).retrieve().body(Object.class);
    }

    @GetMapping
    public Object inspect(EmployeeIdentity caller, @PathVariable long programId,
                          @RequestAttribute("allowedPrograms") java.util.Set<Long> scope) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER, Roles.CS_CHECKER);
        return earning.get().uri("/programs/{p}/modules", programId)
                .header("X-Service-Key", key).retrieve().body(Object.class);
    }

    @PostMapping
    public Object register(EmployeeIdentity caller, @PathVariable long programId, @RequestBody Object body,
                           @RequestAttribute("allowedPrograms") java.util.Set<Long> scope) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER);
        return earning.post().uri("/programs/{p}/modules", programId)
                .header("X-Service-Key", key).header("X-Actor-Id", caller.userId())
                .body(body).retrieve().body(Object.class);
    }

    @PostMapping("/{action:APPROVE|GRANT|RETIRE|REVOKE}")
    public Object review(EmployeeIdentity caller, @PathVariable long programId, @PathVariable String action,
                         @RequestBody Object body, @RequestAttribute("allowedPrograms") java.util.Set<Long> scope) {
        caller.requireAnyRole(action.equals("APPROVE") ? Roles.CS_CHECKER : Roles.ADMIN);
        return earning.post().uri("/programs/{p}/modules/{action}", programId, action)
                .header("X-Service-Key", key).header("X-Actor-Id", caller.userId())
                .body(body).retrieve().body(Object.class);
    }
}
