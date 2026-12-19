package io.github.batnam.loyalty.core.api;

import io.github.batnam.loyalty.core.approval.ExpiryConversions;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/programs/{programId}/expiry-conversions")
public class ExpiryConversionController {
    private final ExpiryConversions conversions;

    public ExpiryConversionController(ExpiryConversions conversions) {
        this.conversions = conversions;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ExpiryConversions.Plan propose(@PathVariable long programId, @RequestHeader("X-Actor-Id") String actor,
                                          @RequestBody ExpiryConversions.Change change) {
        return conversions.propose(programId, actor, change);
    }

    @GetMapping("/{id}")
    public ExpiryConversions.Plan get(@PathVariable long programId, @PathVariable long id) {
        return conversions.get(programId, id);
    }

    public record Delivery(String receipt) {}

    @PostMapping("/{id}/notice")
    public ExpiryConversions.Plan notice(@PathVariable long programId, @PathVariable long id,
                                        @RequestHeader(value="X-Service-Key", required=false) String key,
                                        @RequestBody Delivery delivery) {
        return conversions.notice(programId, id, key, delivery.receipt());
    }
}
