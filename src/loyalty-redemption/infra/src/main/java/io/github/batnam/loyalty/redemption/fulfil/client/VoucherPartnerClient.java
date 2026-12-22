package io.github.batnam.loyalty.redemption.fulfil.client;

import io.github.batnam.loyalty.redemption.fulfil.PartnerOutcome;
import io.github.batnam.loyalty.redemption.fulfil.VoucherProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.Map;
import java.util.Optional;

/**
 * Thin client to the external 3rd-Party Voucher provider used by {@code ThirdPartyVoucherAdapter}
 * (L3 §3.3). Provisioning is asynchronous: the partner accepts the request (202) and returns a
 * correlation ref; the actual voucher code arrives later via the webhook → bridge → resume path. Stubbed
 * by WireMock in tests.
 */
@Component
public class VoucherPartnerClient implements VoucherProvider {

    private final RestClient http;
    private final boolean lookupEnabled;

    public VoucherPartnerClient(@Qualifier("voucherPartnerRestClient") RestClient voucherPartnerRestClient,
                                @Value("${redemption.voucher-partner.lookup-enabled:false}") boolean lookupEnabled) {
        this.lookupEnabled = lookupEnabled;
        this.http = voucherPartnerRestClient;
    }

    /** Submit a provisioning request; returns the partner correlation ref the resume webhook carries. */
    public String provision(String sku, String customerRef) {
        ProvisionResponse resp = http.post()
                .uri("/provision")
                .header("Idempotency-Key", customerRef)
                .body(new ProvisionRequest(sku, customerRef))
                .retrieve()
                .body(ProvisionResponse.class);
        if (resp == null || !validReference(resp.externalRef())) {
            throw new IllegalStateException("voucher partner returned no correlation reference");
        }
        return resp.externalRef();
    }

    @Override
    public boolean supportsLookup() { return lookupEnabled; }

    @Override
    public Optional<PartnerOutcome> lookup(String ref) {
        if (!lookupEnabled || ref == null || ref.isBlank()) return Optional.empty();
        try {
            var status = http.get().uri("/provision/{ref}", ref).retrieve().body(ProvisionStatus.class);
            if (status == null || !ref.equals(status.externalRef())) return Optional.empty();
            if ("READY".equals(status.status()) && validReference(status.voucherCode())) {
                return Optional.of(new PartnerOutcome(true, ref, Map.of("voucherCode", status.voucherCode())));
            }
            if ("FAILED".equals(status.status()) && status.voucherCode() == null) {
                return Optional.of(new PartnerOutcome(false, ref, Map.of()));
            }
        } catch (RestClientException unavailable) {
            // A lookup failure is not a final rejection.
        }
        return Optional.empty();
    }

    private static boolean validReference(String value) {
        return value != null && !value.isBlank() && value.codePointCount(0, value.length()) <= 256;
    }

    private record ProvisionStatus(String externalRef, String status, String voucherCode) {}

    public record ProvisionRequest(String sku, String customerRef) {
    }

    public record ProvisionResponse(String externalRef) {
    }
}
