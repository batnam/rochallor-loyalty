package io.github.batnam.loyalty.earning.member;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.Optional;
import java.time.Instant;
import java.util.List;

/**
 * Resolves a customer-scoped EarnEvent to a loyalty-core Member (L3 §3.2: "resolution and per-Program
 * fan-out happen HERE"). Anti-corruption boundary — a thin REST call to core's {@code /members/lookup};
 * earning never reads the member table directly. A 404 means the customer isn't enrolled, so the event
 * is silently skipped (not an error).
 */
@Component
public class MemberResolver {

    private static final Logger log = LoggerFactory.getLogger(MemberResolver.class);

    private final RestClient core;

    public MemberResolver(RestClient coreRestClient) {
        this.core = coreRestClient;
    }

    public List<MemberRef> activeAt(long customerId, Instant occurredAt) {
        MemberRef[] result = core.get().uri(uri -> uri.path("/members/earn-targets").queryParam("includeGaps", true)
                        .queryParam("customerId", customerId).queryParam("occurredAt", occurredAt).build())
                .retrieve().body(MemberRef[].class);
        if (result == null) throw new IllegalStateException("membership lookup returned no body");
        return List.of(result);
    }

    public record EnrollmentWindow(String prior, MemberRef member) {}

    public EnrollmentWindow enrollment(long customerId, long programId, Instant occurredAt) {
        var window = core.get().uri(uri -> uri.path("/members/enrollment")
                        .queryParam("customerId", customerId).queryParam("programId", programId)
                        .queryParam("occurredAt", occurredAt).build())
                .retrieve().body(EnrollmentWindow.class);
        if (window == null || window.prior() == null) throw new IllegalStateException("missing enrollment history");
        return window;
    }

    public Optional<MemberRef> resolve(long programId, long customerId) {
        try {
            MemberRef ref = core.get()
                    .uri(uri -> uri.path("/members/lookup")
                            .queryParam("programId", programId)
                            .queryParam("customerId", customerId)
                            .build())
                    .retrieve()
                    .body(MemberRef.class);
            return Optional.ofNullable(ref);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) {
                log.debug("no member for programId={} customerId={} — skipping", programId, customerId);
                return Optional.empty();
            }
            throw e;
        }
    }
}
