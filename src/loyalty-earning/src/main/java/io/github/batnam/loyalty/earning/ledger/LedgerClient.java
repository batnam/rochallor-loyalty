package io.github.batnam.loyalty.earning.ledger;

import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Arrays;
import java.util.List;

/** Core persists one complete earn plus all its rule grants in the same transaction. */
@Component
public class LedgerClient {
    private final RestClient core;

    public LedgerClient(RestClient coreRestClient) {
        this.core = coreRestClient;
    }

    public record NoTargets(String eventId, long customerId, String earnSourceCode, java.math.BigDecimal amount,
                            String currency, java.time.Instant occurredAt) {}

    public void closeEnrollment(String eventId, List<Long> excluded) {
        core.post().uri("/ledger/earn-events/close-enrollment")
                .body(java.util.Map.of("eventId", eventId, "excluded", excluded)).retrieve().toBodilessEntity();
    }

    public void noTargets(NoTargets event) {
        core.post().uri("/ledger/earn-events/no-targets").header("Idempotency-Key", event.eventId())
                .body(event).retrieve().toBodilessEntity();
    }

    public List<Long> postEvent(LedgerEarnRequest request) {
        LedgerEntryResponse[] entries = core.post().uri("/ledger/earn-events")
                .header("Idempotency-Key", request.eventId())
                .body(request).retrieve().body(LedgerEntryResponse[].class);
        if (entries == null || entries.length != request.grants().size()) {
            throw new IllegalStateException("incomplete ledger response for " + request.eventId());
        }
        return Arrays.stream(entries).map(LedgerEntryResponse::entryId).toList();
    }
}
