package io.github.batnam.loyalty.adminbff.api;

import io.github.batnam.loyalty.adminbff.security.EmployeeIdentity;
import io.github.batnam.loyalty.adminbff.security.Roles;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

@RestController
@RequestMapping("/programs/{programId}/expiry-conversions")
public class ExpiryConversionController {
    private final RestClient core;

    public ExpiryConversionController(@Qualifier("coreRestClient") RestClient core) {
        this.core = core;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Object propose(EmployeeIdentity caller, @PathVariable long programId, @RequestBody Object change) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER);
        return core.post().uri("/programs/{programId}/expiry-conversions", programId)
                .header("X-Actor-Id", caller.userId()).body(change).retrieve().body(Object.class);
    }

    @GetMapping("/{id}")
    public Object get(EmployeeIdentity caller, @PathVariable long programId, @PathVariable long id) {
        caller.requireAnyRole(Roles.CAMPAIGN_MANAGER, Roles.READONLY, Roles.CS_CHECKER);
        return core.get().uri("/programs/{programId}/expiry-conversions/{id}", programId, id)
                .retrieve().body(Object.class);
    }
}
