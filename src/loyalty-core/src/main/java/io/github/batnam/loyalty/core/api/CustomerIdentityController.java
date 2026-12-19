package io.github.batnam.loyalty.core.api;

import io.github.batnam.loyalty.core.member.CustomerIdentities;
import io.github.batnam.loyalty.core.member.CustomerIdentityStore.Identity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Keep external identifiers out of URLs and access logs. */
@RestController
public class CustomerIdentityController {
    private final CustomerIdentities customers;

    public CustomerIdentityController(CustomerIdentities customers) {
        this.customers = customers;
    }

    public record Request(String source, Object externalId) {
        String text() { return externalId instanceof String value ? value : null; }
    }

    @PostMapping("/v2/customer-identities")
    public Identity register(@RequestBody Request input) {
        return customers.resolve(input.source(), input.text(), true);
    }

    @PostMapping("/v2/customer-identities/lookup")
    public Identity lookup(@RequestBody Request input) {
        return customers.resolve(input.source(), input.text(), false);
    }

    @GetMapping("/v2/customer-identities/{customerId}")
    public Identity reverse(@PathVariable long customerId) {
        return customers.reverse(customerId);
    }
}
